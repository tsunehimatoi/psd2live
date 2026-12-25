"""Dependency-free Streamable HTTP MCP client for PSD2Live.

Uses only the Python standard library so ComfyUI custom nodes need no extra
packages. Enforces loopback-only endpoints so bearer tokens are never sent
to remote hosts.
"""

from __future__ import annotations

import base64
import ctypes
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

try:
    import winreg
except ImportError:  # pragma: no cover - Windows only
    winreg = None


def _env(primary: str, legacy: str) -> str | None:
    value = os.environ.get(primary)
    if value and value.strip():
        return value.strip()
    fallback = os.environ.get(legacy)
    if fallback and fallback.strip():
        return fallback.strip()
    return None


DEFAULT_PORT = 23871
REQUEST_TIMEOUT_SECONDS = float(_env("P2L_MCP_TIMEOUT", "PSD2LIVE_MCP_TIMEOUT") or "60")
ENDPOINT_ENV = "P2L_MCP_ENDPOINT"
LEGACY_ENDPOINT_ENV = "PSD2LIVE_MCP_ENDPOINT"
TOKEN_ENV = "P2L_MCP_TOKEN"
LEGACY_TOKEN_ENV = "PSD2LIVE_MCP_TOKEN"
RUNTIME_FILE_ENV = "P2L_MCP_RUNTIME_FILE"
LEGACY_RUNTIME_FILE_ENV = "PSD2LIVE_MCP_RUNTIME_FILE"
PREFS_FILE_ENV = "P2L_PREFS_FILE"
LEGACY_PREFS_FILE_ENV = "PSD2LIVE_PREFS_FILE"
PREFS_DIR_ENV = "P2L_PREFS_DIR"
LEGACY_PREFS_DIR_ENV = "PSD2LIVE_PREFS_DIR"
LOCAL_HOSTS = {"127.0.0.1", "localhost", "::1"}
TRANSIENT_HTTP_STATUSES = {408, 425, 429, 502, 503, 504}
JAVA_PREFS_SUBKEY = r"Software\JavaSoft\Prefs\io\github\psd2live\agent"
AGENT_PREFS_NODE = "/io/github/psd2live/agent"


class McpError(RuntimeError):
    """Raised on HTTP, JSON-RPC, or PSD2Live operation failure."""

    def __init__(self, message: str, detail: Any = None):
        super().__init__(message)
        self.detail = detail


def _decode_java_preferences_value(value: str) -> str:
    """Decode the slash escaping used by Java Preferences on Windows."""
    result: list[str] = []
    index = 0
    while index < len(value):
        if value[index] == "/" and index + 1 < len(value):
            index += 1
            result.append("/" if value[index] == "/" else value[index].upper())
        else:
            result.append(value[index])
        index += 1
    return "".join(result)


def _has_preferences_override() -> bool:
    return bool(
        _env(PREFS_FILE_ENV, LEGACY_PREFS_FILE_ENV)
        or _env(PREFS_DIR_ENV, LEGACY_PREFS_DIR_ENV)
    )


def _preferences_file_path() -> Path:
    file_override = _env(PREFS_FILE_ENV, LEGACY_PREFS_FILE_ENV)
    if file_override:
        return Path(file_override)
    dir_override = _env(PREFS_DIR_ENV, LEGACY_PREFS_DIR_ENV)
    if dir_override:
        return Path(dir_override) / "preferences.json"
    return Path.home() / ".psd2live" / "preferences.json"


def _read_preferences_json(name: str) -> str | None:
    """Read a value PSD2Live saved in its JSON preferences store."""
    path = _preferences_file_path()
    try:
        if not path.is_file():
            return None
        data = json.loads(path.read_text(encoding="utf-8-sig"))
        nodes = data.get("nodes") if isinstance(data, dict) else None
        agent = nodes.get(AGENT_PREFS_NODE) if isinstance(nodes, dict) else None
        value = agent.get(name) if isinstance(agent, dict) else None
        return str(value) if isinstance(value, str) and value else None
    except (OSError, json.JSONDecodeError, ValueError):
        return None


def _read_windows_registry(name: str) -> str | None:
    """Read a value PSD2Live saved in its legacy Java Preferences node on Windows."""
    if winreg is None:
        return None
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, JAVA_PREFS_SUBKEY) as key:
            value, _ = winreg.QueryValueEx(key, name)
        return _decode_java_preferences_value(str(value))
    except OSError:
        return None


def _read_saved_preference(name: str) -> str | None:
    """Read a saved MCP preference from preferences.json, falling back to legacy Windows Registry only before migration."""
    path = _preferences_file_path()
    if path.is_file():
        return _read_preferences_json(name)
    if _has_preferences_override():
        return None
    return _read_windows_registry(name)


def _is_pid_alive(pid: int) -> bool:
    """Return True if a process with the given PID appears to be running."""
    if not isinstance(pid, int) or pid <= 0:
        return False
    if os.name == "nt":
        try:
            kernel32 = ctypes.windll.kernel32
            process_query_limited = 0x1000
            still_active = 259
            handle = kernel32.OpenProcess(process_query_limited, False, pid)
            if not handle:
                return False
            try:
                exit_code = ctypes.c_ulong()
                if not kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                    return False
                return exit_code.value == still_active
            finally:
                kernel32.CloseHandle(handle)
        except Exception:
            pass
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False


def require_local_endpoint(endpoint: str) -> str:
    """Ensure the MCP endpoint is a local HTTP loopback URL."""
    cleaned = (endpoint or "").strip()
    parsed = urllib.parse.urlparse(cleaned)
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "http" or host not in LOCAL_HOSTS:
        raise ValueError(
            "PSD2Live MCP endpoint must be an http URL on 127.0.0.1, localhost, or ::1"
        )
    return cleaned


def runtime_file_path() -> Path:
    """Return the path to PSD2Live's cross-platform MCP runtime metadata file."""
    override = _env(RUNTIME_FILE_ENV, LEGACY_RUNTIME_FILE_ENV)
    if override:
        return Path(override)
    return Path.home() / ".psd2live" / "mcp-runtime.json"


def read_runtime_info(
    path: str | Path | None = None,
    *,
    check_pid: bool = True,
) -> dict[str, Any] | None:
    """Read and validate ~/.psd2live/mcp-runtime.json if present and live."""
    target = Path(path) if path is not None else runtime_file_path()
    try:
        raw = target.read_text(encoding="utf-8")
        data = json.loads(raw)
    except (OSError, json.JSONDecodeError):
        return None
    if not isinstance(data, dict):
        return None

    pid = data.get("pid")
    if check_pid and pid is not None:
        try:
            pid_int = int(pid)
        except (TypeError, ValueError):
            return None
        if not _is_pid_alive(pid_int):
            return None

    endpoint = data.get("endpoint")
    if isinstance(endpoint, str) and endpoint.strip():
        try:
            endpoint = require_local_endpoint(endpoint)
        except ValueError:
            return None
    else:
        endpoint = None

    token = data.get("token")
    if not isinstance(token, str) or not token.strip():
        token = None

    return {
        "pid": pid,
        "endpoint": endpoint,
        "profile": data.get("profile"),
        "token": token,
    }


def discover_endpoint(
    endpoint: str | None = None,
    *,
    runtime_path: str | Path | None = None,
    check_pid: bool = True,
) -> str:
    """Discover PSD2Live's local MCP endpoint across Windows, macOS, and Linux."""
    if endpoint and endpoint.strip():
        return require_local_endpoint(endpoint)

    env_endpoint = _env(ENDPOINT_ENV, LEGACY_ENDPOINT_ENV)
    if env_endpoint:
        return require_local_endpoint(env_endpoint)

    if runtime_path is not None:
        info = read_runtime_info(runtime_path, check_pid=check_pid)
        if info and info.get("endpoint"):
            return str(info["endpoint"])

    saved_port = _read_preferences_json("agent_mcp_port")
    if saved_port and saved_port.isdigit():
        return require_local_endpoint(f"http://127.0.0.1:{saved_port}/mcp")

    info = read_runtime_info(runtime_path, check_pid=check_pid)
    if info and info.get("endpoint"):
        return str(info["endpoint"])

    if not _has_preferences_override() and not _preferences_file_path().is_file():
        legacy_port = _read_windows_registry("agent_mcp_port")
        if legacy_port and legacy_port.isdigit():
            return require_local_endpoint(f"http://127.0.0.1:{legacy_port}/mcp")

    return f"http://127.0.0.1:{DEFAULT_PORT}/mcp"


def discover_token(
    token: str | None = None,
    *,
    runtime_path: str | Path | None = None,
    check_pid: bool = True,
) -> str | None:
    """Discover PSD2Live's MCP bearer token from argument, env, preferences.json, runtime file, or legacy registry."""
    if token and token.strip():
        return token.strip()

    env_token = _env(TOKEN_ENV, LEGACY_TOKEN_ENV)
    if env_token:
        return env_token

    if runtime_path is not None:
        info = read_runtime_info(runtime_path, check_pid=check_pid)
        if info and info.get("token"):
            return str(info["token"])

    saved_token = _read_preferences_json("agent_mcp_bearer_token")
    if saved_token and saved_token.strip():
        return saved_token.strip()

    info = read_runtime_info(runtime_path, check_pid=check_pid)
    if info and info.get("token"):
        return str(info["token"])

    if not _has_preferences_override() and not _preferences_file_path().is_file():
        legacy_token = _read_windows_registry("agent_mcp_bearer_token")
        if legacy_token and legacy_token.strip():
            return legacy_token.strip()

    return None


def _build_headers(
    token: str,
    session_id: str | None,
    protocol_version: str | None,
) -> dict[str, str]:
    headers = {
        "Accept": "application/json, text/event-stream",
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
    }
    if session_id:
        headers["Mcp-Session-Id"] = session_id
    if protocol_version:
        headers["MCP-Protocol-Version"] = protocol_version
    return headers


def _parse_response_body(body: str, content_type: str) -> dict[str, Any] | None:
    if not body.strip():
        return None
    if "text/event-stream" not in content_type.lower():
        parsed = json.loads(body)
        return parsed if isinstance(parsed, dict) else None

    reply: dict[str, Any] | None = None
    event_lines: list[str] = []
    for line in body.splitlines() + [""]:
        if line.startswith("data:"):
            event_lines.append(line[5:].lstrip())
        elif not line and event_lines:
            payload = "\n".join(event_lines).strip()
            event_lines.clear()
            if not payload:
                continue
            parsed = json.loads(payload)
            if isinstance(parsed, dict) and "id" in parsed:
                reply = parsed
    return reply


class Client:
    """Streamable HTTP MCP client for PSD2Live operations."""

    def __init__(
        self,
        endpoint: str | None = None,
        token: str | None = None,
        *,
        timeout: float = REQUEST_TIMEOUT_SECONDS,
        runtime_path: str | Path | None = None,
    ):
        self.endpoint = discover_endpoint(endpoint, runtime_path=runtime_path)
        resolved_token = discover_token(token, runtime_path=runtime_path)
        if not resolved_token:
            raise McpError(
                f"PSD2Live MCP token was not found. Start PSD2Live or set {TOKEN_ENV}."
            )
        self.token = resolved_token
        self.timeout = float(timeout)
        self.session_id: str | None = None
        self.protocol_version = "2025-03-26"
        self._ids = 0
        self._tools: dict[str, dict[str, Any]] | None = None

    def __enter__(self) -> "Client":
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    def close(self) -> None:
        if not self.session_id:
            return
        request = urllib.request.Request(
            self.endpoint,
            headers=_build_headers(self.token, self.session_id, self.protocol_version),
            method="DELETE",
        )
        try:
            with urllib.request.urlopen(request, timeout=min(self.timeout, 2.0)):
                pass
        except (urllib.error.HTTPError, urllib.error.URLError, TimeoutError, OSError):
            pass
        finally:
            self.session_id = None

    def _post(self, message: dict[str, Any]) -> dict[str, Any] | None:
        data = json.dumps(message).encode("utf-8")
        request = urllib.request.Request(
            self.endpoint,
            data=data,
            headers=_build_headers(self.token, self.session_id, self.protocol_version),
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                self.session_id = response.headers.get("Mcp-Session-Id", self.session_id)
                body = response.read().decode("utf-8")
                content_type = response.headers.get("Content-Type", "")
        except urllib.error.HTTPError as error:
            detail = error.read().decode("utf-8", errors="replace").strip()
            raise McpError(
                f"PSD2Live MCP returned HTTP {error.code}: {detail}"
            ) from error
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            raise McpError(
                f"Cannot reach PSD2Live MCP at {self.endpoint}: {error}"
            ) from error

        return _parse_response_body(body, content_type)

    def _initialize(self) -> None:
        self._rpc(
            "initialize",
            {
                "protocolVersion": self.protocol_version,
                "capabilities": {},
                "clientInfo": {"name": "comfyui-psd2live-bridge", "version": "1.0.0"},
            },
        )
        self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def _rpc(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        if self.session_id is None and method != "initialize":
            self._initialize()
        self._ids += 1
        reply = self._post(
            {
                "jsonrpc": "2.0",
                "id": self._ids,
                "method": method,
                "params": params,
            }
        )
        if reply is None:
            raise McpError(f"No reply to {method}")
        if "error" in reply:
            err = reply["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise McpError(f"{method} failed: {msg}", err)
        return reply["result"]

    def _schemas(self) -> dict[str, dict[str, Any]]:
        if self._tools is None:
            result = self._rpc("tools/list", {})
            schemas: dict[str, dict[str, Any]] = {}
            for tool in result.get("tools", []):
                if not isinstance(tool, dict) or not isinstance(tool.get("name"), str):
                    continue
                props = (
                    tool.get("inputSchema", {})
                    .get("properties", {})
                    .get("request", {})
                    .get("properties", {})
                )
                schemas[tool["name"]] = props if isinstance(props, dict) else {}
            self._tools = schemas
        return self._tools

    def tools(self) -> set[str]:
        return set(self._schemas())

    def _tool(self, name: str, arguments: dict[str, Any]) -> tuple[dict[str, Any], list[bytes]]:
        result = self._rpc("tools/call", {"name": name, "arguments": arguments})
        content = result.get("content", [])
        images = [
            base64.b64decode(part["data"])
            for part in content
            if isinstance(part, dict) and part.get("type") == "image" and "data" in part
        ]
        data = result.get("structuredContent")
        if data is None:
            texts = [
                part["text"]
                for part in content
                if isinstance(part, dict) and part.get("type") == "text" and "text" in part
            ]
            try:
                data = json.loads(texts[0]) if texts else {}
            except json.JSONDecodeError:
                data = {"ok": not result.get("isError"), "data": {"text": "\n".join(texts)}}
        if not isinstance(data, dict):
            data = {"ok": not result.get("isError"), "data": data}
        if result.get("isError") or not data.get("ok", True):
            error = data.get("error", data)
            message = error.get("message", error) if isinstance(error, dict) else error
            raise McpError(f"{name}: {message}", error)
        return data, images

    def call(
        self,
        operation: str,
        request: dict[str, Any] | None = None,
        *,
        wait_ms: int | None = None,
    ) -> tuple[dict[str, Any], list[bytes]]:
        """Invoke a PSD2Live operation, waiting for any background job to complete."""
        req = dict(request or {})
        available = self.tools()
        if operation in available:
            fields = self._schemas()[operation]
            if "workspace_call" not in available:
                if "request_id" in fields:
                    req.setdefault("request_id", f"comfy-{uuid.uuid4().hex}")
                if "project_id" in fields and "project_id" not in req:
                    req["project_id"] = self.project()["project_id"]
            data, images = self._tool(operation, {"request": req})
        else:
            arguments: dict[str, Any] = {"operation": operation, "request": req}
            if wait_ms is not None:
                arguments["wait_ms"] = wait_ms
            data, images = self._tool("workspace_call", arguments)

        payload = data.get("data", data)
        while (
            isinstance(payload, dict)
            and str(payload.get("id", "")).startswith("job-")
            and "terminal" in payload
            and not payload["terminal"]
        ):
            wait_args: dict[str, Any] = {"request": {"id": payload["id"], "timeout_ms": 30000}}
            wait_tool = "job_wait"
            if wait_tool not in available:
                wait_tool = "workspace_call"
                wait_args["operation"] = "job_wait"
            data, more_images = self._tool(wait_tool, wait_args)
            images.extend(more_images)
            payload = data.get("data", data)

        if (
            isinstance(payload, dict)
            and payload.get("terminal")
            and str(payload.get("id", "")).startswith("job-")
        ):
            if payload.get("status") != "completed":
                err = payload.get("error") or {}
                err_msg = err.get("message", "") if isinstance(err, dict) else str(err)
                raise McpError(f"{operation} {payload.get('status')}: {err_msg}", payload)
            payload = payload.get("result", payload)

        return (payload if isinstance(payload, dict) else {"value": payload}), images

    def project(self) -> dict[str, Any]:
        return self.call("workspace_inspect", {"scope": "project"})[0]

    def state(self) -> str:
        return str(self.project()["state"])

    def edit(self, operation: str, **request: Any) -> dict[str, Any]:
        request.setdefault("state", self.state())
        return self.call(operation, request)[0]

    def apply_edits(
        self,
        edits: list[dict[str, Any]],
        *,
        summary: str | None = None,
        state: str | None = None,
    ) -> dict[str, Any]:
        req: dict[str, Any] = {
            "state": state or self.state(),
            "edits": edits,
        }
        if summary:
            req["summary"] = summary
        return self.call("workspace_apply_edits", req)[0]

    def list_layers(self, *, page_size: int = 64) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        offset = 0
        while True:
            page = self.call(
                "workspace_inspect",
                {"scope": "layers", "offset": offset, "limit": page_size},
            )[0]
            batch = page.get("items", [])
            if isinstance(batch, list):
                items.extend(batch)
            next_offset = page.get("next")
            if next_offset is None or not batch:
                break
            offset = int(next_offset)
        return items

    def get_layer_texture(self, layer_id: str) -> dict[str, Any]:
        return self.call("layer_get_texture", {"layer_id": layer_id})[0]

    def list_materials(
        self,
        *,
        recursive: bool = True,
        query: str | None = None,
        page_size: int = 128,
    ) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        offset = 0
        while True:
            req: dict[str, Any] = {"recursive": recursive, "offset": offset, "limit": page_size}
            if query:
                req["query"] = query
            page = self.call("material_list", req)[0]
            batch = page.get("items", [])
            if isinstance(batch, list):
                items.extend(batch)
            next_offset = page.get("next")
            if next_offset is None or not batch:
                break
            offset = int(next_offset)
        return items

    def export_material_png(
        self,
        material_id: str,
        out_path: str | Path,
        *,
        state: str | None = None,
    ) -> dict[str, Any]:
        return self.call(
            "material_export_png",
            {
                "state": state or self.state(),
                "id": material_id,
                "path": str(Path(out_path).resolve()),
            },
        )[0]

    def export_layer_png(
        self,
        layer_id: str,
        out_path: str | Path,
        *,
        material_id: str | None = None,
        state: str | None = None,
    ) -> dict[str, Any]:
        resolved_path = str(Path(out_path).resolve())
        current_state = state or self.state()
        try:
            return self.call(
                "layer_export_png",
                {"state": current_state, "layer_id": layer_id, "path": resolved_path},
            )[0]
        except McpError:
            if not material_id:
                raise
            return self.export_material_png(material_id, resolved_path, state=current_state)

    def replace_layer_image(
        self,
        layer_id: str,
        *,
        path: str | Path | None = None,
        png_bytes: bytes | None = None,
        material_id: str | None = None,
        fit: str = "stretch",
        rebuild_mesh: bool = False,
        auto_pack_atlas: bool = False,
        state: str | None = None,
    ) -> dict[str, Any]:
        current_state = state or self.state()
        edit_req: dict[str, Any] = {
            "layer_id": layer_id,
            "fit": fit,
            "rebuild_mesh": bool(rebuild_mesh),
        }
        if auto_pack_atlas:
            if png_bytes is not None:
                edit_req["png_base64"] = base64.b64encode(png_bytes).decode("ascii")
            elif material_id is not None:
                edit_req["material_id"] = material_id
            elif path is not None:
                edit_req["png_base64"] = base64.b64encode(Path(path).read_bytes()).decode("ascii")
            else:
                raise ValueError("Provide path, png_bytes, or material_id")
            return self.apply_edits(
                [
                    {"operation": "layer_replace_image", "request": edit_req},
                    {"operation": "atlas_pack", "request": {"shape": "mesh"}},
                ],
                summary=f"Replace layer {layer_id} and pack atlas",
                state=current_state,
            )

        if path is not None:
            edit_req["path"] = str(Path(path).resolve())
        elif png_bytes is not None:
            edit_req["png_base64"] = base64.b64encode(png_bytes).decode("ascii")
        elif material_id is not None:
            edit_req["material_id"] = material_id
        else:
            raise ValueError("Provide path, png_bytes, or material_id")

        edit_req["state"] = current_state
        return self.call("layer_replace_image", edit_req)[0]

    def replace_material_image(
        self,
        material_id: str,
        *,
        path: str | Path | None = None,
        png_bytes: bytes | None = None,
        fit: str = "stretch",
        rebuild_mesh: bool = False,
        auto_pack_atlas: bool = False,
        state: str | None = None,
    ) -> dict[str, Any]:
        current_state = state or self.state()
        edit_req: dict[str, Any] = {
            "id": material_id,
            "fit": fit,
            "rebuild_mesh": bool(rebuild_mesh),
        }
        if auto_pack_atlas:
            if png_bytes is not None:
                edit_req["png_base64"] = base64.b64encode(png_bytes).decode("ascii")
            elif path is not None:
                edit_req["png_base64"] = base64.b64encode(Path(path).read_bytes()).decode("ascii")
            else:
                raise ValueError("Provide path or png_bytes")
            return self.apply_edits(
                [
                    {"operation": "material_replace_image", "request": edit_req},
                    {"operation": "atlas_pack", "request": {"shape": "mesh"}},
                ],
                summary=f"Replace material {material_id} and pack atlas",
                state=current_state,
            )

        if path is not None:
            edit_req["path"] = str(Path(path).resolve())
        elif png_bytes is not None:
            edit_req["png_base64"] = base64.b64encode(png_bytes).decode("ascii")
        else:
            raise ValueError("Provide path or png_bytes")

        edit_req["state"] = current_state
        return self.call("material_replace_image", edit_req)[0]

    def import_materials(
        self,
        paths: list[str | Path],
        *,
        folder_id: str | None = None,
        state: str | None = None,
    ) -> dict[str, Any]:
        req: dict[str, Any] = {
            "state": state or self.state(),
            "paths": [str(Path(p).resolve()) for p in paths],
        }
        if folder_id is not None:
            req["folder_id"] = folder_id
        return self.call("material_import", req)[0]

    def import_layout(
        self,
        manifest_path: str | Path,
        *,
        discard_unsaved: bool = False,
    ) -> dict[str, Any]:
        return self.call(
            "project_import_layout",
            {
                "path": str(Path(manifest_path).resolve()),
                "discard_unsaved": bool(discard_unsaved),
            },
        )[0]


PSD2LiveClient = Client

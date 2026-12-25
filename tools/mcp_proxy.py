"""Bridge a stdio MCP client to PSD2Live's Streamable HTTP endpoint.

Use PSD2Live's HTTP endpoint directly whenever the host supports Streamable
HTTP. This dependency-free bridge is a compatibility fallback for stdio-only
hosts. It keeps stdout reserved for line-delimited JSON-RPC messages.
"""

from __future__ import annotations

import base64
import ctypes
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

try:
    import winreg
except ImportError:  # pragma: no cover - only available on Windows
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
INSTANCES_DIR_ENV = "P2L_MCP_INSTANCES_DIR"
LEGACY_INSTANCES_DIR_ENV = "PSD2LIVE_MCP_INSTANCES_DIR"
INSTANCE_SELECT_ENV = "P2L_MCP_INSTANCE"
LEGACY_INSTANCE_SELECT_ENV = "PSD2LIVE_MCP_INSTANCE"
PROJECT_SELECT_ENV = "P2L_MCP_PROJECT"
LEGACY_PROJECT_SELECT_ENV = "PSD2LIVE_MCP_PROJECT"
PREFS_FILE_ENV = "P2L_PREFS_FILE"
LEGACY_PREFS_FILE_ENV = "PSD2LIVE_PREFS_FILE"
PREFS_DIR_ENV = "P2L_PREFS_DIR"
LEGACY_PREFS_DIR_ENV = "PSD2LIVE_PREFS_DIR"
AGENT_PREFS_NODE = "/io/github/psd2live/agent"
MAX_MATERIAL_IMPORT_PATHS = 64
MAX_BATCH_EDITS = 128
TRANSIENT_HTTP_STATUSES = {408, 425, 429, 502, 503, 504}
SAFE_PROTOCOL_METHODS = {
    "initialize",
    "ping",
    "tools/list",
    "resources/list",
    "resources/read",
    "resources/templates/list",
    "notifications/initialized",
    "notifications/cancelled",
}
# Read-only tools, used until the server's tools/list arrives and replaces this set
# with every tool it marks read-only or idempotent.
SAFE_PSD2LIVE_TOOLS = {
    "workspace_inspect",
    "workspace_list_operations",
    "workspace_get_operation",
    "history_list",
    "job_get",
    "job_list",
}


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


def _read_saved(name: str) -> str | None:
    """Read a value PSD2Live saved in preferences.json, falling back to legacy Windows Registry only before migration."""
    path = _preferences_file_path()
    if path.is_file():
        return _read_preferences_json(name)
    if _has_preferences_override():
        return None
    if winreg is None:
        return None
    try:
        with winreg.OpenKey(
            winreg.HKEY_CURRENT_USER,
            r"Software\JavaSoft\Prefs\io\github\psd2live\agent",
        ) as key:
            raw, _ = winreg.QueryValueEx(key, name)
        return _decode_java_preferences_value(str(raw))
    except (OSError, TypeError, ValueError):
        return None


def _runtime_file_path() -> Path:
    override = _env(RUNTIME_FILE_ENV, LEGACY_RUNTIME_FILE_ENV)
    if override:
        return Path(override)
    return Path.home() / ".psd2live" / "mcp-runtime.json"


def _instances_dir_path() -> Path:
    override = _env(INSTANCES_DIR_ENV, LEGACY_INSTANCES_DIR_ENV)
    if override:
        return Path(override)
    return Path.home() / ".psd2live" / "instances"


def _discover_instances(instances_dir: Path | None = None) -> list[dict]:
    """Return live running PSD2Live instances from ~/.psd2live/instances/*.json, sorted by lastActiveAt desc."""
    directory = instances_dir or _instances_dir_path()
    if not directory.is_dir():
        return []
    found: list[dict] = []
    try:
        entries = list(directory.glob("*.json"))
    except OSError:
        return []
    for entry in entries:
        try:
            data = json.loads(entry.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        if not isinstance(data, dict):
            continue
        if not _is_pid_alive(data.get("pid")):
            continue
        endpoint = data.get("mcpEndpoint")
        if isinstance(endpoint, str) and endpoint:
            try:
                require_local_endpoint(endpoint)
            except SystemExit:
                continue
        found.append(data)
    found.sort(key=lambda item: int(item.get("lastActiveAt") or 0), reverse=True)
    return found


def select_instance(
    instances: list[dict],
    instance_selector: str | None = None,
    project_selector: str | None = None,
) -> dict | None:
    """Select one live instance with an MCP endpoint by instance ID/PID, project name/path, or most recent activity."""
    with_mcp = [item for item in instances if isinstance(item.get("mcpEndpoint"), str) and item.get("mcpEndpoint")]
    if not with_mcp:
        return None
    if instance_selector:
        needle = instance_selector.strip().lower()
        for item in with_mcp:
            if str(item.get("instanceId", "")).lower() == needle or str(item.get("pid", "")) == needle:
                return item
        return None
    if project_selector:
        needle = project_selector.strip().lower()
        for item in with_mcp:
            name = str(item.get("projectName") or "").lower()
            path = str(item.get("projectFile") or "").lower()
            if needle in name or needle in path:
                return item
        return None
    return with_mcp[0]


def _is_pid_alive(pid: object) -> bool:
    if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
        return False
    if sys.platform == "win32":
        kernel32 = ctypes.windll.kernel32
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        ERROR_ACCESS_DENIED = 5
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return kernel32.GetLastError() == ERROR_ACCESS_DENIED
        try:
            exit_code = ctypes.c_ulong()
            if not kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                return False
            return exit_code.value == STILL_ACTIVE
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False


def _read_runtime_info(path: Path | None = None) -> dict | None:
    """Read live session discovery metadata from ~/.psd2live/mcp-runtime.json if its PID is alive."""
    target = path or _runtime_file_path()
    try:
        raw = target.read_text(encoding="utf-8")
        data = json.loads(raw)
    except (OSError, json.JSONDecodeError):
        return None
    if not isinstance(data, dict):
        return None
    if not _is_pid_alive(data.get("pid")):
        return None
    endpoint = data.get("endpoint")
    if isinstance(endpoint, str) and endpoint:
        require_local_endpoint(endpoint)
    return data


def get_token() -> str | None:
    token = _env(TOKEN_ENV, LEGACY_TOKEN_ENV) or _read_saved("agent_mcp_bearer_token")
    if token:
        return token
    runtime = _read_runtime_info()
    if runtime:
        runtime_token = runtime.get("token")
        if isinstance(runtime_token, str) and runtime_token:
            return runtime_token
    return None


def require_local_endpoint(endpoint: str) -> str:
    """The proxy sends the bearer token. It only talks to this machine."""
    parsed = urllib.parse.urlparse(endpoint)
    host = (parsed.hostname or "").lower()
    if parsed.scheme != "http" or host not in {"127.0.0.1", "localhost", "::1"}:
        raise SystemExit("P2L_MCP_ENDPOINT / PSD2LIVE_MCP_ENDPOINT must be an http URL on 127.0.0.1, localhost, or ::1")
    return endpoint


def get_endpoint(
    instance_selector: str | None = None,
    project_selector: str | None = None,
) -> str:
    endpoint = _env(ENDPOINT_ENV, LEGACY_ENDPOINT_ENV)
    if endpoint and not instance_selector and not project_selector:
        return require_local_endpoint(endpoint)
    inst_sel = instance_selector or _env(INSTANCE_SELECT_ENV, LEGACY_INSTANCE_SELECT_ENV)
    proj_sel = project_selector or _env(PROJECT_SELECT_ENV, LEGACY_PROJECT_SELECT_ENV)
    instances = _discover_instances()
    if instances:
        chosen = select_instance(instances, inst_sel, proj_sel)
        if chosen and isinstance(chosen.get("mcpEndpoint"), str):
            if len(instances) > 1 and not inst_sel and not proj_sel:
                label = chosen.get("projectName") or chosen.get("instanceId")
                sys.stderr.write(f"[mcp_proxy] Multiple instances running ({len(instances)}); targeting {label} at {chosen['mcpEndpoint']}\n")
            return require_local_endpoint(chosen["mcpEndpoint"])
        if inst_sel or proj_sel:
            raise SystemExit(f"No running PSD2Live instance matched selector (instance={inst_sel!r}, project={proj_sel!r})")
    runtime = _read_runtime_info()
    if runtime:
        runtime_endpoint = runtime.get("endpoint")
        if isinstance(runtime_endpoint, str) and runtime_endpoint:
            return require_local_endpoint(runtime_endpoint)
    port = _read_saved("agent_mcp_port")
    return f"http://127.0.0.1:{port if port and port.isdigit() else DEFAULT_PORT}/mcp"


ENDPOINT = get_endpoint()


def _is_retry_safe(message: object) -> bool:
    if not isinstance(message, dict):
        return False
    method = message.get("method")
    if method in SAFE_PROTOCOL_METHODS:
        return True
    if method != "tools/call":
        return False
    params = message.get("params")
    return isinstance(params, dict) and params.get("name") in SAFE_PSD2LIVE_TOOLS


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


def _write_message(message: str) -> None:
    message = message.strip()
    if message:
        sys.stdout.write(message + "\n")
        sys.stdout.flush()


def _write_json_payload(payload: str) -> None:
    payload = payload.strip()
    if not payload:
        return
    try:
        parsed = json.loads(payload)
    except json.JSONDecodeError as error:
        sys.stderr.write(f"PSD2Live MCP returned invalid JSON: {error}\n")
        return
    _learn_safe_tools(parsed)
    _write_message(json.dumps(parsed, separators=(",", ":"), ensure_ascii=False))


def _learn_safe_tools(message: object) -> None:
    """Writes repeat their request ID, so the server marks them idempotent and a retry recovers the result."""
    result = message.get("result") if isinstance(message, dict) else None
    tools = result.get("tools") if isinstance(result, dict) else None
    if not isinstance(tools, list):
        return
    for tool in tools:
        if not isinstance(tool, dict) or not isinstance(tool.get("name"), str):
            continue
        hints = tool.get("annotations")
        if isinstance(hints, dict) and (hints.get("readOnlyHint") or hints.get("idempotentHint")):
            SAFE_PSD2LIVE_TOOLS.add(tool["name"])
        else:
            SAFE_PSD2LIVE_TOOLS.discard(tool["name"])


def _write_http_body(body: str, content_type: str) -> None:
    if "text/event-stream" not in content_type.lower():
        _write_json_payload(body)
        return

    # Streamable HTTP may return one or more SSE events. A stdio client expects
    # each JSON-RPC message as exactly one line without SSE framing.
    event_data: list[str] = []
    for line in body.splitlines() + [""]:
        if line.startswith("data:"):
            event_data.append(line[5:].lstrip())
        elif not line and event_data:
            _write_json_payload("\n".join(event_data))
            event_data.clear()


def _write_rpc_error(request_id: object, message: str) -> None:
    if request_id is None:
        return
    _write_message(
        json.dumps(
            {
                "jsonrpc": "2.0",
                "id": request_id,
                "error": {"code": -32000, "message": message},
            },
            separators=(",", ":"),
            ensure_ascii=False,
        )
    )


def _retry_delay(error: urllib.error.HTTPError | None = None) -> float:
    if error is not None:
        retry_after = error.headers.get("Retry-After")
        if retry_after:
            try:
                return min(max(float(retry_after), 0.0), 2.0)
            except ValueError:
                pass
    return 0.2


def _close_session(
    session_id: str | None,
    token: str,
    protocol_version: str | None,
    endpoint: str | None = None,
) -> None:
    if not session_id:
        return
    request = urllib.request.Request(
        endpoint or ENDPOINT,
        headers=_build_headers(token, session_id, protocol_version),
        method="DELETE",
    )
    try:
        with urllib.request.urlopen(request, timeout=min(REQUEST_TIMEOUT_SECONDS, 2.0)):
            pass
    except (urllib.error.HTTPError, urllib.error.URLError, TimeoutError, OSError):
        # Session cleanup is best effort during process shutdown.
        pass


def main() -> int:
    endpoint = get_endpoint()
    token = get_token()
    if not token:
        sys.stderr.write(
            "PSD2Live MCP token was not found. Start PSD2Live once or set "
            f"{TOKEN_ENV} for this process.\n"
        )
        return 2

    session_id: str | None = None
    protocol_version: str | None = None

    try:
        for raw_line in sys.stdin:
            line = raw_line.strip()
            if not line:
                continue

            try:
                message = json.loads(line)
            except json.JSONDecodeError as error:
                sys.stderr.write(f"Invalid JSON-RPC input: {error}\n")
                continue

            request_id = message.get("id") if isinstance(message, dict) else None
            method = message.get("method") if isinstance(message, dict) else None
            if method == "initialize":
                # A fresh initialize starts a fresh HTTP session. Reusing a stale
                # session header causes otherwise valid reconnects to fail.
                session_id = None
                params = message.get("params") or {}
                if isinstance(params, dict):
                    value = params.get("protocolVersion")
                    if isinstance(value, str):
                        protocol_version = value

            retry_safe = _is_retry_safe(message)
            transient_retried = False
            auth_refreshed = False

            while True:
                request = urllib.request.Request(
                    endpoint,
                    data=line.encode("utf-8"),
                    headers=_build_headers(token, session_id, protocol_version),
                    method="POST",
                )
                try:
                    with urllib.request.urlopen(
                        request,
                        timeout=REQUEST_TIMEOUT_SECONDS,
                    ) as response:
                        session_id = response.headers.get("Mcp-Session-Id", session_id)
                        body = response.read().decode("utf-8")
                        _write_http_body(body, response.headers.get("Content-Type", ""))
                    break
                except urllib.error.HTTPError as error:
                    detail = error.read().decode("utf-8", errors="replace").strip()

                    # Authentication failed before a tool can run. Refresh once,
                    # and retry only when the credential actually changed.
                    if error.code in {401, 403} and not auth_refreshed:
                        refreshed_token = get_token()
                        auth_refreshed = True
                        if refreshed_token and refreshed_token != token:
                            token = refreshed_token
                            continue

                    if error.code == 404 and session_id and method != "initialize":
                        session_id = None
                        summary = (
                            "PSD2Live MCP session expired. Initialize a new MCP session, "
                            "then call workspace_inspect before resuming."
                        )
                    elif (
                        error.code in TRANSIENT_HTTP_STATUSES
                        and retry_safe
                        and not transient_retried
                    ):
                        transient_retried = True
                        time.sleep(_retry_delay(error))
                        continue
                    else:
                        summary = f"PSD2Live MCP returned HTTP {error.code}"
                        if detail:
                            summary += f": {detail}"
                        if not retry_safe and error.code in TRANSIENT_HTTP_STATUSES:
                            summary += (
                                ". The write commit state may be unknown; reconnect and check "
                                "workspace_inspect/history_list before retrying"
                            )

                    sys.stderr.write(summary + "\n")
                    _write_rpc_error(request_id, summary)
                    if method == "initialize":
                        return 1
                    break
                except (urllib.error.URLError, TimeoutError, OSError) as error:
                    if retry_safe and not transient_retried:
                        transient_retried = True
                        time.sleep(_retry_delay())
                        continue

                    summary = f"Cannot reach PSD2Live MCP at {endpoint}: {error}"
                    if not retry_safe:
                        summary += (
                            ". The write commit state is unknown; reconnect and check "
                            "workspace_inspect/history_list before retrying"
                        )
                    sys.stderr.write(summary + "\n")
                    _write_rpc_error(request_id, summary)
                    if method == "initialize":
                        return 1
                    break
    finally:
        _close_session(session_id, token, protocol_version, endpoint=endpoint)

    return 0


class McpError(RuntimeError):
    """An operation that answered ok false, or a JSON-RPC or HTTP failure."""

    def __init__(self, message: str, detail: object = None):
        super().__init__(message)
        self.detail = detail


class Client:
    """Call PSD2Live operations from a script, over one Streamable HTTP session.

    Works with both tool profiles: an operation listed as its own tool is called directly, any other through
    workspace_call. Background operations are waited for. Images an operation returns come back as PNG bytes.

        with Client() as p2l:
            state = p2l.state()
            p2l.edit("material_crop", id="ref", canvas_rect={...}, new_id="head")
            data, images = p2l.call("view_render_model", {"scope": "canvas"})
    """

    def __init__(self, endpoint: str | None = None, token: str | None = None, timeout: float = REQUEST_TIMEOUT_SECONDS):
        self.endpoint = require_local_endpoint(endpoint) if endpoint else get_endpoint()
        self.token = token or get_token()
        if not self.token:
            raise McpError(f"PSD2Live MCP token was not found. Start PSD2Live once or set {TOKEN_ENV}.")
        self.timeout = timeout
        self.session_id: str | None = None
        self.protocol_version = "2025-03-26"
        self._ids = 0
        self._tools: dict[str, dict] | None = None

    def __enter__(self) -> "Client":
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    def close(self) -> None:
        _close_session(self.session_id, self.token, self.protocol_version, endpoint=self.endpoint)
        self.session_id = None

    def _post(self, message: dict) -> dict | None:
        request = urllib.request.Request(
            self.endpoint,
            data=json.dumps(message).encode("utf-8"),
            headers=_build_headers(self.token, self.session_id, self.protocol_version),
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                self.session_id = response.headers.get("Mcp-Session-Id", self.session_id)
                body = response.read().decode("utf-8")
                content_type = response.headers.get("Content-Type", "")
        except urllib.error.HTTPError as error:
            raise McpError(f"PSD2Live MCP returned HTTP {error.code}: {error.read().decode('utf-8', 'replace').strip()}") from error
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            raise McpError(f"Cannot reach PSD2Live MCP at {self.endpoint}: {error}") from error
        if not body.strip():
            return None
        if "text/event-stream" not in content_type.lower():
            return json.loads(body)
        reply = None
        for line in body.splitlines():
            if line.startswith("data:") and line[5:].strip():
                parsed = json.loads(line[5:].strip())
                if isinstance(parsed, dict) and "id" in parsed:
                    reply = parsed
        return reply

    def _rpc(self, method: str, params: dict) -> dict:
        if self.session_id is None and method != "initialize":
            self._initialize()
        self._ids += 1
        reply = self._post({"jsonrpc": "2.0", "id": self._ids, "method": method, "params": params})
        if reply is None:
            raise McpError(f"No reply to {method}")
        if "error" in reply:
            raise McpError(f"{method} failed: {reply['error'].get('message')}", reply["error"])
        return reply["result"]

    def _initialize(self) -> None:
        self._rpc("initialize", {"protocolVersion": self.protocol_version, "capabilities": {},
                                 "clientInfo": {"name": "psd2live-script", "version": "1"}})
        self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def tools(self) -> set[str]:
        return set(self._schemas())

    def _schemas(self) -> dict[str, dict]:
        """Each tool's request properties, by tool name."""
        if self._tools is None:
            self._tools = {tool["name"]: tool.get("inputSchema", {}).get("properties", {}).get("request", {}).get("properties", {})
                           for tool in self._rpc("tools/list", {}).get("tools", [])}
        return self._tools

    def _tool(self, name: str, arguments: dict) -> tuple[dict, list[bytes]]:
        result = self._rpc("tools/call", {"name": name, "arguments": arguments})
        images = [base64.b64decode(part["data"]) for part in result.get("content", []) if part.get("type") == "image"]
        data = result.get("structuredContent")
        if data is None:
            texts = [part["text"] for part in result.get("content", []) if part.get("type") == "text"]
            try:
                data = json.loads(texts[0]) if texts else {}
            except json.JSONDecodeError:
                data = {"ok": not result.get("isError"), "data": {"text": "\n".join(texts)}}
        if result.get("isError") or not data.get("ok", True):
            error = data.get("error", data)
            raise McpError(f"{name}: {error.get('message', error) if isinstance(error, dict) else error}", error)
        return data, images

    def call(self, operation: str, request: dict | None = None, wait_ms: int | None = None) -> tuple[dict, list[bytes]]:
        """Run one operation; returns its data (a finished job's result for background operations) and images.

        wait_ms is for background operations only; they are waited for until they end either way."""
        request = dict(request or {})
        if operation in self.tools():
            fields = self._schemas()[operation]
            if "workspace_call" not in self.tools():
                # The full profile asks edits for their identity; the core profile fills it in.
                if "request_id" in fields:
                    request.setdefault("request_id", f"script-{uuid.uuid4().hex}")
                if "project_id" in fields and "project_id" not in request:
                    request["project_id"] = self.project()["project_id"]
            data, images = self._tool(operation, {"request": request})
        else:
            arguments = {"operation": operation, "request": request}
            if wait_ms is not None:
                arguments["wait_ms"] = wait_ms
            data, images = self._tool("workspace_call", arguments)
        payload = data.get("data", data)
        while isinstance(payload, dict) and str(payload.get("id", "")).startswith("job-") and "terminal" in payload and not payload["terminal"]:
            arguments = {"request": {"id": payload["id"], "timeout_ms": 30000}}
            tool = "job_wait"
            if tool not in self.tools():
                tool = "workspace_call"
                arguments["operation"] = "job_wait"
            data, more = self._tool(tool, arguments)
            images += more
            payload = data.get("data", data)
        if isinstance(payload, dict) and payload.get("terminal") and str(payload.get("id", "")).startswith("job-"):
            if payload.get("status") != "completed":
                raise McpError(f"{operation} {payload.get('status')}: {payload.get('error', {}).get('message', '')}", payload)
            payload = payload.get("result", payload)
        return payload, images

    def project(self) -> dict:
        return self.call("workspace_inspect", {"scope": "project"})[0]

    def state(self) -> str:
        return self.project()["state"]

    def edit(self, operation: str, **request: object) -> dict:
        """A document edit with the current state filled in; returns the result."""
        request.setdefault("state", self.state())
        return self.call(operation, request)[0]

    def list_layer_textures(self, page: int | None = None) -> list[dict]:
        """Fetch each layer's texture geometry/raster view enriched with its linked material_id."""
        atlas_req = {"page": page} if page is not None else {}
        atlas = self.call("atlas_get", atlas_req)[0]
        tile_layer_ids = [
            tile["layer_id"]
            for tile in atlas.get("tiles", [])
            if isinstance(tile, dict) and "layer_id" in tile
        ]
        layer_meta: dict[str, dict] = {}
        offset = 0
        while True:
            inspected = self.call("workspace_inspect", {"scope": "layers", "offset": offset, "limit": 64})[0]
            for item in inspected.get("items", []):
                if isinstance(item, dict) and "id" in item:
                    layer_meta[item["id"]] = item
            nxt = inspected.get("next")
            if nxt is None or nxt <= offset:
                break
            offset = int(nxt)
        if page is not None:
            layer_ids = tile_layer_ids
        else:
            seen: set[str] = set()
            layer_ids = []
            for lid in tile_layer_ids + list(layer_meta.keys()):
                if lid not in seen:
                    seen.add(lid)
                    layer_ids.append(lid)
        results: list[dict] = []
        for layer_id in layer_ids:
            texture = dict(self.call("layer_get_texture", {"layer_id": layer_id})[0])
            meta = layer_meta.get(layer_id)
            if meta is not None:
                texture["material_id"] = meta.get("material_id")
                if "tags" in meta and "tags" not in texture:
                    texture["tags"] = meta["tags"]
                if "role" in meta and "role" not in texture:
                    texture["role"] = meta["role"]
            results.append(texture)
        return results

    def export_material_png(
        self,
        material_id: str,
        out_path: str | os.PathLike[str],
        state: str | None = None,
    ) -> dict:
        """Write a material item's raw Straight RGBA PNG to out_path and wait for completion."""
        abs_path = os.path.abspath(os.fspath(out_path))
        return self.call(
            "material_export_png",
            {"state": state or self.state(), "id": material_id, "path": abs_path},
        )[0]

    def export_layer_png(
        self,
        layer_id: str,
        out_path: str | os.PathLike[str],
        state: str | None = None,
    ) -> dict:
        """Write a source layer's raw Straight RGBA PNG to out_path without modifying the project."""
        abs_path = os.path.abspath(os.fspath(out_path))
        return self.call(
            "layer_export_png",
            {"state": state or self.state(), "layer_id": layer_id, "path": abs_path},
        )[0]

    def replace_layers_batch(
        self,
        replacements: list[dict] | dict[str, str | os.PathLike[str]],
        *,
        fit: str = "stretch",
        rebuild_mesh: bool = False,
        auto_pack: bool = True,
        pack_shape: str = "mesh",
        summary: str | None = None,
    ) -> dict:
        """Replace layers or shared materials in an atomic batch, chunking local paths through material_import."""
        if isinstance(replacements, dict):
            entries = [{"layer_id": layer_id, "path": path} for layer_id, path in replacements.items()]
        else:
            entries = [dict(entry) for entry in replacements]
        if not entries:
            return {"applied": False, "edit_count": 0, "changed": []}

        current_state: str | None = None
        path_indices = [
            idx for idx, entry in enumerate(entries)
            if "layer_id" in entry and "path" in entry and "material_id" not in entry and "png_base64" not in entry
        ]
        for start in range(0, len(path_indices), MAX_MATERIAL_IMPORT_PATHS):
            chunk_indices = path_indices[start:start + MAX_MATERIAL_IMPORT_PATHS]
            chunk_paths = [os.path.abspath(os.fspath(entries[idx]["path"])) for idx in chunk_indices]
            if current_state is None:
                current_state = self.state()
            imported = self.call("material_import", {"state": current_state, "paths": chunk_paths})[0]
            current_state = imported.get("state", current_state)
            material_ids = [
                item[len("material:"):]
                for item in imported.get("changed", [])
                if isinstance(item, str) and item.startswith("material:")
            ]
            if len(material_ids) != len(chunk_indices):
                raise McpError(
                    f"material_import returned {len(material_ids)} material(s) for {len(chunk_indices)} path(s)",
                    imported,
                )
            for idx, material_id in zip(chunk_indices, material_ids):
                entries[idx]["material_id"] = material_id

        edits: list[dict] = []
        for entry in entries:
            entry_fit = entry.get("fit", fit)
            entry_rebuild = bool(entry.get("rebuild_mesh", rebuild_mesh))
            if "layer_id" in entry:
                req: dict[str, object] = {
                    "layer_id": entry["layer_id"],
                    "fit": entry_fit,
                    "rebuild_mesh": entry_rebuild,
                }
                if "material_id" in entry:
                    req["material_id"] = entry["material_id"]
                elif "png_base64" in entry:
                    req["png_base64"] = entry["png_base64"]
                else:
                    raise ValueError("Layer replacement entry must specify path, material_id, or png_base64")
                edits.append({"operation": "layer_replace_image", "request": req})
            elif "material_id" in entry or "id" in entry:
                material_id = entry.get("material_id") or entry["id"]
                req = {
                    "id": material_id,
                    "fit": entry_fit,
                    "rebuild_mesh": entry_rebuild,
                }
                if "png_base64" in entry:
                    req["png_base64"] = entry["png_base64"]
                elif "staging" in entry:
                    req["staging"] = entry["staging"]
                elif "path" in entry:
                    abs_path = os.path.abspath(os.fspath(entry["path"]))
                    with open(abs_path, "rb") as fh:
                        req["png_base64"] = base64.b64encode(fh.read()).decode("ascii")
                else:
                    raise ValueError("Material replacement entry must specify path, png_base64, or staging")
                edits.append({"operation": "material_replace_image", "request": req})
            else:
                raise ValueError("Replacement entry must specify layer_id or material_id")

        if auto_pack:
            edits.append({"operation": "atlas_pack", "request": {"shape": pack_shape}})

        if current_state is None:
            current_state = self.state()

        last_result: dict = {"applied": False, "edit_count": 0, "changed": []}
        for start in range(0, len(edits), MAX_BATCH_EDITS):
            chunk = edits[start:start + MAX_BATCH_EDITS]
            batch_req: dict[str, object] = {"state": current_state, "edits": chunk}
            if summary:
                batch_req["summary"] = summary
            last_result = self.call("workspace_apply_edits", batch_req)[0]
            current_state = last_result.get("state", current_state)
        return last_result


def _cli(arguments: list[str]) -> int:
    """`call <operation> [json | @file] [--edit] [--out DIR]` and `operations`, for shells and scripts."""
    out = None
    if "--out" in arguments:
        index = arguments.index("--out")
        out = arguments[index + 1]
        del arguments[index:index + 2]
    edit = "--edit" in arguments
    if edit:
        arguments.remove("--edit")
    with Client() as client:
        if arguments[0] == "operations":
            print("\n".join(sorted(client.tools())))
            return 0
        if len(arguments) < 2:
            sys.stderr.write("Usage: mcp_proxy.py call <operation> [json | @file] [--edit] [--out DIR]\n")
            return 2
        raw = arguments[2] if len(arguments) > 2 else "{}"
        request = json.load(open(raw[1:], encoding="utf-8")) if raw.startswith("@") else json.loads(raw)
        try:
            if edit:
                request.setdefault("state", client.state())
            data, images = client.call(arguments[1], request)
        except McpError as error:
            sys.stderr.write(f"{error}\n")
            print(json.dumps(error.detail, ensure_ascii=False, indent=1))
            return 1
        print(json.dumps(data, ensure_ascii=False, indent=1))
        for index, png in enumerate(images):
            directory = out or os.getcwd()
            os.makedirs(directory, exist_ok=True)
            path = os.path.join(directory, f"{arguments[1]}_{int(time.time() * 1000)}_{index}.png")
            with open(path, "wb") as file:
                file.write(png)
            print(f"image {path}")
    return 0


if __name__ == "__main__":
    argv = list(sys.argv[1:])
    if "--list-instances" in argv:
        print(json.dumps(_discover_instances(), ensure_ascii=False, indent=2))
        raise SystemExit(0)
    if "--instance" in argv:
        idx = argv.index("--instance")
        if idx + 1 < len(argv):
            os.environ[INSTANCE_SELECT_ENV] = argv[idx + 1]
            del argv[idx:idx + 2]
            ENDPOINT = get_endpoint()
    if "--project" in argv:
        idx = argv.index("--project")
        if idx + 1 < len(argv):
            os.environ[PROJECT_SELECT_ENV] = argv[idx + 1]
            del argv[idx:idx + 2]
            ENDPOINT = get_endpoint()
    if argv and argv[0] in {"call", "operations"}:
        raise SystemExit(_cli(argv))
    raise SystemExit(main())

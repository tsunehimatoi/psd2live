"""Unit tests for ComfyUI-PSD2Live-Bridge (runs without ComfyUI or torch)."""

from __future__ import annotations

import base64
import importlib.util
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest import mock

import numpy as np


BRIDGE_DIR = Path(__file__).resolve().parent.parent
WORKFLOWS_DIR = BRIDGE_DIR / "workflows"


def _load_bridge_package():
    """Load the hyphenated custom-node directory as a proper Python package."""
    pkg_name = "comfyui_psd2live_bridge_pkg"
    if pkg_name in sys.modules:
        return sys.modules[pkg_name]
    spec = importlib.util.spec_from_file_location(
        pkg_name,
        BRIDGE_DIR / "__init__.py",
        submodule_search_locations=[str(BRIDGE_DIR)],
    )
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules[pkg_name] = module
    spec.loader.exec_module(module)
    return module


BRIDGE_PKG = _load_bridge_package()
mcp_client = importlib.import_module(f"{BRIDGE_PKG.__name__}.mcp_client")
alpha_utils = importlib.import_module(f"{BRIDGE_PKG.__name__}.alpha_utils")
nodes = importlib.import_module(f"{BRIDGE_PKG.__name__}.nodes")


class MockTensor:
    """Minimal torch.Tensor stand-in for testing ComfyUI tensor conversions."""

    def __init__(self, array: np.ndarray):
        self._array = np.asarray(array, dtype=np.float32)

    def detach(self) -> "MockTensor":
        return self

    def cpu(self) -> "MockTensor":
        return self

    def numpy(self) -> np.ndarray:
        return self._array


def _make_sample_rgba(width: int = 32, height: int = 32, shift_x: int = 0, shift_y: int = 0) -> np.ndarray:
    """Create a Straight RGBA test sprite with transparent exterior and colored interior."""
    rgba = np.zeros((height, width, 4), dtype=np.uint8)
    y0 = max(0, 8 + shift_y)
    y1 = min(height, 24 + shift_y)
    x0 = max(0, 6 + shift_x)
    x1 = min(width, 22 + shift_x)
    if y1 > y0 and x1 > x0:
        rgba[y0:y1, x0:x1, 0] = 220
        rgba[y0:y1, x0:x1, 1] = 80
        rgba[y0:y1, x0:x1, 2] = 40
        rgba[y0:y1, x0:x1, 3] = 255
    return rgba


class MockMcpServer:
    """In-process local HTTP mock implementing PSD2Live Streamable HTTP MCP."""

    def __init__(
        self,
        *,
        token: str = "test-bearer-token-0123456789abcdef0123456789",
        use_sse: bool = False,
        full_profile: bool = False,
        support_layer_export: bool = True,
        async_jobs: bool = True,
    ):
        self.token = token
        self.use_sse = use_sse
        self.full_profile = full_profile
        self.support_layer_export = support_layer_export
        self.async_jobs = async_jobs

        self.project_id = "proj_demo_001"
        self.state_seq = 1
        self.session_closed = False
        self.calls: list[tuple[str, dict[str, Any]]] = []
        self.last_imported_layout: dict[str, Any] | None = None
        self.last_replaced_png: bytes | None = None
        self._jobs: dict[str, dict[str, Any]] = {}
        self._job_counter = 0

        self.layer_pixels: dict[str, np.ndarray] = {
            "layer_hair": _make_sample_rgba(32, 32),
            "layer_eye": _make_sample_rgba(16, 16),
            "layer_big": _make_sample_rgba(64, 64),
            "layer_svg": _make_sample_rgba(24, 24),
        }
        self.layers = [
            {
                "id": "layer_hair",
                "name": "Hair_Front",
                "visible": True,
                "role": "hair",
                "side": "none",
                "type": "preset",
                "parameter": "",
                "switch_id": 0,
                "tags": ["hair", "front"],
                "material_id": "mat_hair",
            },
            {
                "id": "layer_eye",
                "name": "Eye_L",
                "visible": True,
                "role": "eye",
                "side": "left",
                "type": "preset",
                "parameter": "",
                "switch_id": 0,
                "tags": ["eye"],
                "material_id": "mat_eye",
            },
            {
                "id": "layer_big",
                "name": "Body_Large",
                "visible": True,
                "role": "body",
                "side": "none",
                "type": "preset",
                "parameter": "",
                "switch_id": 0,
                "tags": ["body"],
                "material_id": "mat_big",
            },
            {
                "id": "layer_svg",
                "name": "Ribbon_Vector",
                "visible": True,
                "role": "accessory",
                "side": "none",
                "type": "preset",
                "parameter": "",
                "switch_id": 0,
                "tags": ["vector"],
                "material_id": "mat_svg",
            },
        ]
        self.materials = [
            {"id": "mat_hair", "name": "Hair_Front", "kind": "bitmap", "width": 32, "height": 32, "tags": [], "references": 1},
            {"id": "mat_eye", "name": "Eye_L", "kind": "bitmap", "width": 16, "height": 16, "tags": [], "references": 2},
            {"id": "mat_big", "name": "Body_Large", "kind": "bitmap", "width": 64, "height": 64, "tags": [], "references": 1},
            {"id": "mat_svg", "name": "Ribbon_Vector", "kind": "vector", "width": 24, "height": 24, "tags": [], "references": 1},
        ]
        self.selection = "layer:layer_eye"

        server_ref = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: object) -> None:
                return

            def _check_auth(self) -> bool:
                auth = self.headers.get("Authorization", "")
                if auth != f"Bearer {server_ref.token}":
                    self.send_response(401)
                    self.send_header("Content-Type", "text/plain")
                    self.end_headers()
                    self.wfile.write(b"Unauthorized")
                    return False
                return True

            def do_DELETE(self) -> None:
                if not self._check_auth():
                    return
                server_ref.session_closed = True
                self.send_response(204)
                self.end_headers()

            def do_POST(self) -> None:
                if not self._check_auth():
                    return
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                message = json.loads(raw)
                method = message.get("method")
                req_id = message.get("id")

                if method == "notifications/initialized":
                    self.send_response(202)
                    self.send_header("Mcp-Session-Id", "sess-mock-1")
                    self.end_headers()
                    return

                reply = server_ref._handle_rpc(req_id, method, message.get("params") or {})
                encoded = json.dumps(reply).encode("utf-8")

                self.send_response(200)
                self.send_header("Mcp-Session-Id", "sess-mock-1")
                if server_ref.use_sse:
                    self.send_header("Content-Type", "text/event-stream")
                    body = b"event: message\ndata: " + encoded + b"\n\n"
                else:
                    self.send_header("Content-Type", "application/json")
                    body = encoded
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self._httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._httpd.server_address[1]
        self.endpoint = f"http://127.0.0.1:{self.port}/mcp"
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)

    @property
    def current_state(self) -> str:
        return f"state-{self.state_seq}"

    def start(self) -> "MockMcpServer":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()

    def __enter__(self) -> "MockMcpServer":
        return self.start()

    def __exit__(self, *_: object) -> None:
        self.stop()

    def _next_job(self, result: dict[str, Any], *, failed: bool = False) -> dict[str, Any]:
        self._job_counter += 1
        job_id = f"job-{self._job_counter}"
        if self.async_jobs:
            self._jobs[job_id] = {
                "id": job_id,
                "terminal": True,
                "status": "failed" if failed else "completed",
                "result": result,
                "error": {"message": "Simulated job failure"} if failed else None,
            }
            return {"id": job_id, "terminal": False, "status": "running"}
        return {
            "id": job_id,
            "terminal": True,
            "status": "failed" if failed else "completed",
            "result": result,
            "error": {"message": "Simulated job failure"} if failed else None,
        }

    def _tool_list(self) -> list[dict[str, Any]]:
        if self.full_profile:
            return [
                {"name": "workspace_inspect", "inputSchema": {"properties": {"request": {"properties": {"scope": {}}}}}},
                {"name": "layer_get_texture", "inputSchema": {"properties": {"request": {"properties": {"layer_id": {}}}}}},
                {"name": "layer_export_png", "inputSchema": {"properties": {"request": {"properties": {"state": {}, "layer_id": {}, "path": {}}}}}},
                {"name": "layer_replace_image", "inputSchema": {"properties": {"request": {"properties": {"request_id": {}, "project_id": {}, "state": {}, "layer_id": {}}}}}},
                {"name": "job_wait", "inputSchema": {"properties": {"request": {"properties": {"id": {}}}}}},
            ]
        return [
            {"name": "workspace_inspect", "inputSchema": {"properties": {"request": {"properties": {"scope": {}}}}}},
            {"name": "workspace_call", "inputSchema": {"properties": {"operation": {}, "request": {}}}},
            {"name": "job_wait", "inputSchema": {"properties": {"request": {"properties": {"id": {}}}}}},
        ]

    def _handle_rpc(self, req_id: Any, method: str, params: dict[str, Any]) -> dict[str, Any]:
        if method == "initialize":
            return {"jsonrpc": "2.0", "id": req_id, "result": {"protocolVersion": "2025-03-26", "capabilities": {}}}
        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": self._tool_list()}}
        if method == "tools/call":
            tool_name = params["name"]
            args = params.get("arguments") or {}
            if tool_name == "workspace_call":
                op = args["operation"]
                req = args.get("request") or {}
            else:
                op = tool_name
                req = args.get("request") or {}
            return self._dispatch_operation(req_id, op, req)
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Unknown method: {method}"}}

    def _ok(self, req_id: Any, data: dict[str, Any]) -> dict[str, Any]:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "content": [{"type": "text", "text": json.dumps({"ok": True, "data": data})}],
                "structuredContent": {"ok": True, "data": data},
            },
        }

    def _err(self, req_id: Any, message: str) -> dict[str, Any]:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "isError": True,
                "content": [{"type": "text", "text": json.dumps({"ok": False, "error": {"message": message}})}],
                "structuredContent": {"ok": False, "error": {"message": message}},
            },
        }

    def _dispatch_operation(self, req_id: Any, op: str, req: dict[str, Any]) -> dict[str, Any]:
        self.calls.append((op, dict(req)))

        if op == "job_wait":
            job = self._jobs.get(req["id"])
            if job is None:
                return self._err(req_id, f"Unknown job: {req['id']}")
            return self._ok(req_id, job)

        if op == "workspace_inspect":
            scope = req.get("scope", "project")
            if scope == "project":
                return self._ok(
                    req_id,
                    {
                        "scope": "project",
                        "project_id": self.project_id,
                        "state": self.current_state,
                        "loaded": True,
                        "busy": False,
                        "canvas": [1024, 1024],
                        "layers": len(self.layers),
                        "parameters": 4,
                        "selection": self.selection,
                    },
                )
            if scope == "layers":
                offset = int(req.get("offset", 0))
                limit = int(req.get("limit", 64))
                page = self.layers[offset : offset + limit]
                out: dict[str, Any] = {
                    "scope": "layers",
                    "project_id": self.project_id,
                    "state": self.current_state,
                    "items": page,
                    "total": len(self.layers),
                }
                if offset + limit < len(self.layers):
                    out["next"] = offset + limit
                return self._ok(req_id, out)

        if op == "material_list":
            return self._ok(
                req_id,
                {
                    "path": [],
                    "total": len(self.materials),
                    "folders": [],
                    "items": self.materials,
                },
            )

        if op == "layer_get_texture":
            lid = req["layer_id"]
            if lid not in self.layer_pixels:
                return self._err(req_id, f"Layer not found: {lid}")
            rgba = self.layer_pixels[lid]
            h, w = rgba.shape[:2]
            name = next((item["name"] for item in self.layers if item["id"] == lid), lid)
            return self._ok(
                req_id,
                {
                    "project_id": self.project_id,
                    "state": self.current_state,
                    "revision": f"rev-{self.state_seq}",
                    "layer_id": lid,
                    "name": name,
                    "canvas_rect": {"left": 10.0, "top": 20.0, "width": float(w), "height": float(h)},
                    "bounds": {"left": 10, "top": 20, "width": w, "height": h},
                    "raster": {"width": w, "height": h},
                    "native_density": {"x": 1.0, "y": 1.0},
                    "deleted": False,
                    "atlas_fit": 1.0,
                },
            )

        if op == "layer_export_png":
            if not self.support_layer_export:
                return self._err(req_id, "Unknown operation: layer_export_png")
            lid = req["layer_id"]
            rgba = self.layer_pixels[lid]
            out_path = Path(req["path"])
            alpha_utils.save_rgba_png(rgba, out_path)
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "state": self.current_state,
                        "path": str(out_path),
                        "bytes": out_path.stat().st_size,
                        "width": int(rgba.shape[1]),
                        "height": int(rgba.shape[0]),
                    }
                ),
            )

        if op == "material_export_png":
            mid = req["id"]
            layer_match = next((item["id"] for item in self.layers if item.get("material_id") == mid), None)
            if layer_match is None:
                return self._err(req_id, f"Material not found: {mid}")
            rgba = self.layer_pixels[layer_match]
            out_path = Path(req["path"])
            alpha_utils.save_rgba_png(rgba, out_path)
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "state": self.current_state,
                        "path": str(out_path),
                        "bytes": out_path.stat().st_size,
                        "width": int(rgba.shape[1]),
                        "height": int(rgba.shape[0]),
                    }
                ),
            )

        if op in {"layer_replace_image", "material_replace_image"}:
            if "path" in req:
                self.last_replaced_png = Path(req["path"]).read_bytes()
            elif "png_base64" in req:
                self.last_replaced_png = base64.b64decode(req["png_base64"])
            self.state_seq += 1
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "project_id": self.project_id,
                        "state": self.current_state,
                        "applied": True,
                        "notices": [],
                    }
                ),
            )

        if op == "workspace_apply_edits":
            edits = req.get("edits", [])
            for edit in edits:
                if edit.get("operation") in {"layer_replace_image", "material_replace_image"}:
                    b64 = edit.get("request", {}).get("png_base64")
                    if b64:
                        self.last_replaced_png = base64.b64decode(b64)
            self.state_seq += 1
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "project_id": self.project_id,
                        "state": self.current_state,
                        "applied": True,
                        "edit_count": len(edits),
                        "changed": [f"edit:{i}" for i in range(len(edits))],
                        "notices": [],
                    }
                ),
            )

        if op == "material_import":
            paths = req.get("paths", [])
            for p in paths:
                if not Path(p).is_file():
                    return self._err(req_id, f"Missing file: {p}")
            self.state_seq += 1
            changed = [f"material:mat_imp_{i}" for i in range(len(paths))]
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "project_id": self.project_id,
                        "state": self.current_state,
                        "applied": True,
                        "changed": changed,
                    }
                ),
            )

        if op == "project_import_layout":
            manifest_path = Path(req["path"])
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            # Verify every referenced PNG exists beside manifest with matching dimensions.
            for entry in manifest["layers"]:
                img_path = manifest_path.parent / entry["image"]["path"]
                rgba = alpha_utils.load_rgba_png(img_path)
                assert rgba.shape[1] == entry["image"]["width"]
                assert rgba.shape[0] == entry["image"]["height"]
            self.last_imported_layout = manifest
            self.project_id = "proj_layout_imported"
            self.state_seq += 1
            return self._ok(
                req_id,
                self._next_job(
                    {
                        "project_id": self.project_id,
                        "state": self.current_state,
                    }
                ),
            )

        if op == "fail_job_demo":
            return self._ok(req_id, self._next_job({}, failed=True))

        return self._err(req_id, f"Unhandled operation: {op}")


class TestMcpClient(unittest.TestCase):
    def test_require_local_endpoint_accepts_loopback(self) -> None:
        for url in (
            "http://127.0.0.1:23871/mcp",
            "http://localhost:8188/mcp",
            "http://[::1]:23871/mcp",
        ):
            self.assertEqual(mcp_client.require_local_endpoint(url), url)

    def test_require_local_endpoint_rejects_non_loopback_and_non_http(self) -> None:
        for bad in (
            "http://example.com:23871/mcp",
            "http://192.168.1.50:23871/mcp",
            "https://127.0.0.1:23871/mcp",
            "file:///tmp/mcp",
            "",
        ):
            with self.assertRaises(ValueError):
                mcp_client.require_local_endpoint(bad)

    def test_decode_java_preferences_value(self) -> None:
        self.assertEqual(
            mcp_client._decode_java_preferences_value("/abc//def_/x"),
            "Abc/def_X",
        )

    def test_runtime_json_discovery_live_and_stale_pid(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            runtime_file = Path(tmp) / "mcp-runtime.json"
            runtime_file.write_text(
                json.dumps(
                    {
                        "pid": os.getpid(),
                        "endpoint": "http://127.0.0.1:24999/mcp",
                        "profile": "core",
                        "token": "runtime-token-12345",
                    }
                ),
                encoding="utf-8",
            )
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop(mcp_client.ENDPOINT_ENV, None)
                os.environ.pop(mcp_client.TOKEN_ENV, None)
                with mock.patch.object(mcp_client, "_read_windows_registry", return_value=None):
                    self.assertEqual(
                        mcp_client.discover_endpoint(runtime_path=runtime_file),
                        "http://127.0.0.1:24999/mcp",
                    )
                    self.assertEqual(
                        mcp_client.discover_token(runtime_path=runtime_file),
                        "runtime-token-12345",
                    )

            # Stale PID should be ignored.
            with mock.patch.object(mcp_client, "_is_pid_alive", return_value=False):
                self.assertIsNone(mcp_client.read_runtime_info(runtime_file, check_pid=True))

            # Remote endpoint in runtime file must be rejected.
            runtime_file.write_text(
                json.dumps({"pid": os.getpid(), "endpoint": "http://10.0.0.2:23871/mcp"}),
                encoding="utf-8",
            )
            info = mcp_client.read_runtime_info(runtime_file, check_pid=True)
            self.assertIsNone(info)

    def test_preferences_json_overrides_bom_and_no_stale_registry_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            prefs_file = root / "preferences.json"
            # Write with UTF-8 BOM and only token (missing agent_mcp_port, matching first launch).
            prefs_file.write_text(
                json.dumps(
                    {
                        "version": 1,
                        "nodes": {
                            "/io/github/psd2live/agent": {
                                "agent_mcp_bearer_token": "tok_bom_12345",
                            }
                        },
                    }
                ),
                encoding="utf-8-sig",
            )
            runtime_file = root / "mcp-runtime.json"
            runtime_file.write_text(
                json.dumps(
                    {
                        "pid": os.getpid(),
                        "endpoint": "http://127.0.0.1:24123/mcp",
                        "token": "runtime_tok_999",
                    }
                ),
                encoding="utf-8",
            )

            with (
                mock.patch.dict(
                    os.environ,
                    {
                        mcp_client.PREFS_FILE_ENV: str(prefs_file),
                        mcp_client.RUNTIME_FILE_ENV: str(runtime_file),
                    },
                    clear=False,
                ),
                mock.patch.object(
                    mcp_client,
                    "_read_windows_registry",
                    side_effect=AssertionError("Legacy registry must not be queried when preferences.json exists or override is set"),
                ),
            ):
                os.environ.pop(mcp_client.ENDPOINT_ENV, None)
                os.environ.pop(mcp_client.TOKEN_ENV, None)
                os.environ.pop(mcp_client.PREFS_DIR_ENV, None)
                self.assertEqual(mcp_client._read_saved_preference("agent_mcp_bearer_token"), "tok_bom_12345")
                self.assertIsNone(mcp_client._read_saved_preference("agent_mcp_port"))
                # Missing port in preferences.json falls through to live mcp-runtime.json instead of legacy registry.
                self.assertEqual(mcp_client.discover_endpoint(), "http://127.0.0.1:24123/mcp")
                self.assertEqual(mcp_client.discover_token(), "tok_bom_12345")

            # Live runtime info takes priority over legacy Windows Registry even when preferences.json is absent.
            missing_prefs = root / "absent.json"
            with (
                mock.patch.dict(os.environ, {mcp_client.RUNTIME_FILE_ENV: str(runtime_file)}, clear=False),
                mock.patch.object(mcp_client, "_preferences_file_path", return_value=missing_prefs),
                mock.patch.object(mcp_client, "_read_windows_registry", return_value="29999"),
            ):
                os.environ.pop(mcp_client.ENDPOINT_ENV, None)
                os.environ.pop(mcp_client.TOKEN_ENV, None)
                os.environ.pop(mcp_client.PREFS_FILE_ENV, None)
                os.environ.pop(mcp_client.PREFS_DIR_ENV, None)
                self.assertEqual(mcp_client.discover_endpoint(), "http://127.0.0.1:24123/mcp")
                self.assertEqual(mcp_client.discover_token(), "runtime_tok_999")

    def test_client_json_and_sse_and_job_polling(self) -> None:
        for use_sse in (False, True):
            with MockMcpServer(use_sse=use_sse, async_jobs=True) as srv:
                with mcp_client.Client(endpoint=srv.endpoint, token=srv.token) as client:
                    proj = client.project()
                    self.assertEqual(proj["project_id"], "proj_demo_001")
                    self.assertEqual(client.state(), "state-1")

                    # Failed job raises McpError.
                    with self.assertRaises(mcp_client.McpError):
                        client.call("fail_job_demo", {})

                self.assertTrue(srv.session_closed)

    def test_client_auth_failure_and_full_profile(self) -> None:
        with MockMcpServer(full_profile=True) as srv:
            with mcp_client.Client(endpoint=srv.endpoint, token="wrong-token") as bad:
                with self.assertRaises(mcp_client.McpError):
                    bad.project()

            with mcp_client.Client(endpoint=srv.endpoint, token=srv.token) as client:
                with tempfile.TemporaryDirectory() as tmp:
                    p = Path(tmp) / "img.png"
                    alpha_utils.save_rgba_png(_make_sample_rgba(16, 16), p)
                    res = client.replace_layer_image("layer_hair", path=p)
                    self.assertTrue(res["applied"])
                    # Full profile auto-fills request_id and project_id.
                    replace_calls = [req for op, req in srv.calls if op == "layer_replace_image"]
                    self.assertEqual(len(replace_calls), 1)
                    self.assertIn("request_id", replace_calls[0])
                    self.assertEqual(replace_calls[0]["project_id"], "proj_demo_001")

    def test_export_layer_png_falls_back_to_material_export(self) -> None:
        with MockMcpServer(support_layer_export=False) as srv:
            with mcp_client.Client(endpoint=srv.endpoint, token=srv.token) as client:
                with tempfile.TemporaryDirectory() as tmp:
                    out = Path(tmp) / "hair.png"
                    res = client.export_layer_png("layer_hair", out, material_id="mat_hair")
                    self.assertEqual(res["width"], 32)
                    self.assertTrue(out.is_file())


class TestAlphaUtils(unittest.TestCase):
    def test_bleed_alpha_fills_transparent_border_without_modifying_opaque_or_alpha(self) -> None:
        rgba = np.zeros((16, 16, 4), dtype=np.uint8)
        rgba[6:10, 6:10] = [200, 100, 50, 255]
        bled = alpha_utils.bleed_alpha_rgba(rgba, radius=3)

        # Opaque interior and alpha channel remain identical.
        np.testing.assert_array_equal(bled[:, :, 3], rgba[:, :, 3])
        np.testing.assert_array_equal(bled[6:10, 6:10, :3], rgba[6:10, 6:10, :3])
        # Adjacent transparent pixels receive the opaque edge color.
        np.testing.assert_array_equal(bled[5, 6, :3], np.array([200, 100, 50], dtype=np.uint8))
        np.testing.assert_array_equal(bled[3, 6, :3], np.array([200, 100, 50], dtype=np.uint8))
        # Outside bleed radius stays zero.
        np.testing.assert_array_equal(bled[0, 0, :3], np.array([0, 0, 0], dtype=np.uint8))

    def test_merge_straight_rgba_resizes_alpha_and_zeroes_transparent_rgb(self) -> None:
        rgb = np.full((32, 32, 3), 0.75, dtype=np.float32)
        mask = np.zeros((16, 16), dtype=np.float32)
        mask[4:12, 4:12] = 1.0

        merged = alpha_utils.merge_straight_rgba(rgb, mask, zero_transparent_rgb=True)
        self.assertEqual(merged.shape, (32, 32, 4))
        self.assertEqual(merged.dtype, np.uint8)
        # Transparent corner must have R=G=B=0.
        np.testing.assert_array_equal(merged[0, 0], np.array([0, 0, 0, 0], dtype=np.uint8))
        # Opaque center retains RGB and alpha=255.
        self.assertEqual(int(merged[16, 16, 3]), 255)
        self.assertGreater(int(merged[16, 16, 0]), 180)

    def test_clamp_to_16mp(self) -> None:
        small = _make_sample_rgba(32, 32)
        out_small, clamped_small = alpha_utils.clamp_to_16mp(small)
        self.assertFalse(clamped_small)
        self.assertEqual(out_small.shape, (32, 32, 4))

        # Test clamping with explicit budget (fast in unit tests) and verify zero transparent RGB.
        img = _make_sample_rgba(120, 80)
        clamped, did_clamp = alpha_utils.clamp_to_16mp(img, max_pixels=2400)
        self.assertTrue(did_clamp)
        self.assertLessEqual(clamped.shape[0] * clamped.shape[1], 2400)
        transparent = clamped[:, :, 3] == 0
        self.assertTrue(np.all(clamped[transparent, :3] == 0))

    def test_check_alignment_detects_shift_and_shift_rgba_corrects_it(self) -> None:
        ref = _make_sample_rgba(64, 64, shift_x=0, shift_y=0)
        shifted = _make_sample_rgba(64, 64, shift_x=5, shift_y=-4)

        report = alpha_utils.check_alignment(ref, shifted, max_drift_px=3.0, thumb_size=64)
        self.assertAlmostEqual(report["dx"], 5.0, delta=1.5)
        self.assertAlmostEqual(report["dy"], -4.0, delta=1.5)
        self.assertTrue(report["drifted"])
        self.assertIn("ALIGNMENT_DRIFT", report["warning"])

        fixed = alpha_utils.shift_rgba(shifted, -int(round(report["dx"])), -int(round(report["dy"])))
        after = alpha_utils.check_alignment(ref, fixed, max_drift_px=2.0, thumb_size=64)
        self.assertLessEqual(after["drift_px"], 1.0)
        self.assertGreater(after["iou"], 0.95)


class TestBridgeNodes(unittest.TestCase):
    def test_package_mappings_export_all_seven_nodes(self) -> None:
        expected = {
            "PSD2LiveConnect",
            "PSD2LiveLoadLayer",
            "PSD2LiveLoadBatch",
            "PSD2LiveAlphaBleedSplit",
            "PSD2LiveMergeStraightRGBA",
            "PSD2LiveReplaceLayer",
            "PSD2LivePushLayout",
        }
        self.assertEqual(set(BRIDGE_PKG.NODE_CLASS_MAPPINGS.keys()), expected)
        self.assertEqual(set(BRIDGE_PKG.NODE_DISPLAY_NAME_MAPPINGS.keys()), expected)

    def test_connect_and_load_layer_and_replace_layer_e2e(self) -> None:
        with MockMcpServer() as srv:
            connect_node = nodes.PSD2LiveConnect()
            (handle,) = connect_node.connect(endpoint=srv.endpoint, token=srv.token, project_hint="proj_demo")
            self.assertEqual(handle["project_id"], "proj_demo_001")

            # Mismatched project hint must raise.
            with self.assertRaises(mcp_client.McpError):
                connect_node.connect(endpoint=srv.endpoint, token=srv.token, project_hint="other_proj")

            # Load by fuzzy layer_name.
            load_node = nodes.PSD2LiveLoadLayer()
            image, mask, meta = load_node.load_layer(handle, bleed_alpha=True, layer_name="hair")
            img_np = alpha_utils.from_comfy_image(image)
            mask_np = alpha_utils.from_comfy_mask(mask)
            self.assertEqual(img_np.shape, (1, 32, 32, 3))
            self.assertEqual(mask_np.shape, (1, 32, 32))
            self.assertEqual(meta["layer_id"], "layer_hair")
            self.assertEqual(meta["material_id"], "mat_hair")

            # Alpha Bleed & Split node on MockTensor input.
            split_node = nodes.PSD2LiveAlphaBleedSplit()
            bled_img, bled_mask = split_node.bleed_and_split(MockTensor(img_np), bleed_radius=4, mask=MockTensor(mask_np))
            self.assertEqual(alpha_utils.from_comfy_image(bled_img).shape, (1, 32, 32, 3))
            self.assertEqual(alpha_utils.from_comfy_mask(bled_mask).shape, (1, 32, 32))

            # Simulate 2x RGB upscale and merge Straight RGBA.
            up_rgb = np.repeat(np.repeat(alpha_utils.from_comfy_image(bled_img), 2, axis=1), 2, axis=2)
            merge_node = nodes.PSD2LiveMergeStraightRGBA()
            (rgba_up,) = merge_node.merge(MockTensor(up_rgb), bled_mask, zero_transparent_rgb=True)
            rgba_up_np = alpha_utils.from_comfy_image(rgba_up)
            self.assertEqual(rgba_up_np.shape, (1, 64, 64, 4))

            # Replace single layer.
            replace_node = nodes.PSD2LiveReplaceLayer()
            status, new_state = replace_node.replace_layer(
                handle,
                meta,
                MockTensor(rgba_up_np),
                fit="stretch",
                rebuild_mesh=False,
                auto_pack_atlas=False,
            )
            self.assertIn("layer:layer_hair", status)
            self.assertIn("64x64", status)
            self.assertEqual(new_state, "state-2")
            self.assertIsNotNone(srv.last_replaced_png)
            decoded = alpha_utils.png_bytes_to_rgba(srv.last_replaced_png)
            self.assertEqual(decoded.shape, (64, 64, 4))

            # Replace shared material + auto_pack_atlas atomically.
            status_mat, state_mat = replace_node.replace_layer(
                handle,
                meta,
                MockTensor(rgba_up_np),
                fit="contain",
                rebuild_mesh=False,
                auto_pack_atlas=True,
                replace_shared_material=True,
            )
            self.assertIn("material:mat_hair", status_mat)
            self.assertEqual(state_mat, "state-3")
            batch_calls = [req for op, req in srv.calls if op == "workspace_apply_edits"]
            self.assertEqual(len(batch_calls), 1)
            ops = [e["operation"] for e in batch_calls[0]["edits"]]
            self.assertEqual(ops, ["material_replace_image", "atlas_pack"])

            # Alignment drift detection & auto-fix on PSD2LiveReplaceLayer.
            shifted_rgba = _make_sample_rgba(32, 32, shift_x=3, shift_y=-2).astype(np.float32) / 255.0
            status_fixed, _ = replace_node.replace_layer(
                handle,
                meta,
                MockTensor(shifted_rgba[np.newaxis, ...]),
                check_alignment=True,
                auto_fix_drift=True,
                max_drift_px=6.0,
            )
            self.assertIn("AUTO_ALIGNED", status_fixed)

            big_shift_rgba = _make_sample_rgba(32, 32, shift_x=10, shift_y=0).astype(np.float32) / 255.0
            status_warn, _ = replace_node.replace_layer(
                handle,
                meta,
                MockTensor(big_shift_rgba[np.newaxis, ...]),
                check_alignment=True,
                auto_fix_drift=False,
                max_drift_px=4.0,
            )
            self.assertIn("ALIGNMENT_DRIFT", status_warn)

            handle["client"].close()

    def test_load_batch_filtering(self) -> None:
        with MockMcpServer() as srv:
            (handle,) = nodes.PSD2LiveConnect().connect(endpoint=srv.endpoint, token=srv.token)
            batch_node = nodes.PSD2LiveLoadBatch()

            # max_long_edge=32 & skip_vector=True -> keeps layer_hair (32) and layer_eye (16);
            # skips layer_big (64) and layer_svg (vector).
            imgs, masks, metas = batch_node.load_batch(
                handle,
                scope="all",
                max_long_edge=32,
                skip_vector=True,
            )
            self.assertEqual([m["layer_id"] for m in metas], ["layer_hair", "layer_eye"])
            self.assertEqual(len(imgs), 2)
            self.assertEqual(len(masks), 2)

            # scope="selected" -> only layer_eye.
            _, _, sel_metas = batch_node.load_batch(handle, scope="selected", max_long_edge=0, skip_vector=True)
            self.assertEqual([m["layer_id"] for m in sel_metas], ["layer_eye"])

            # scope="tag" -> only hair.
            _, _, tag_metas = batch_node.load_batch(
                handle, scope="tag", max_long_edge=0, skip_vector=True, tag_filter="hair"
            )
            self.assertEqual([m["layer_id"] for m in tag_metas], ["layer_hair"])

            handle["client"].close()

    def test_push_layout_new_and_add_to_current(self) -> None:
        with MockMcpServer() as srv:
            (handle,) = nodes.PSD2LiveConnect().connect(endpoint=srv.endpoint, token=srv.token)
            push_node = nodes.PSD2LivePushLayout()

            layer_a = _make_sample_rgba(32, 32).astype(np.float32) / 255.0
            layer_b = _make_sample_rgba(32, 32, shift_x=2).astype(np.float32) / 255.0
            batch = MockTensor(np.stack([layer_a, layer_b], axis=0))

            # Mode 1: new_layout
            proj_id, status = push_node.push_layout(
                handle,
                batch,
                layer_names="Hair_Back\nHair_Front",
                target_mode="new_layout",
                project_name="unit_layout",
            )
            self.assertEqual(proj_id, "proj_layout_imported")
            self.assertIn("2 layer(s)", status)
            self.assertIsNotNone(srv.last_imported_layout)
            assert srv.last_imported_layout is not None
            self.assertEqual(srv.last_imported_layout["format"], "psd2live-layout")
            self.assertEqual(srv.last_imported_layout["version"], 1)
            self.assertEqual(
                [l["name"] for l in srv.last_imported_layout["layers"]],
                ["Hair_Back", "Hair_Front"],
            )

            # Mode 2: add_to_current
            proj_id2, status2 = push_node.push_layout(
                handle,
                batch,
                layer_names="Part_A, Part_B",
                target_mode="add_to_current",
            )
            self.assertEqual(proj_id2, "proj_layout_imported")
            self.assertIn("Added 2 layer(s)", status2)
            ops = [op for op, _ in srv.calls]
            self.assertIn("material_import", ops)
            self.assertIn("workspace_apply_edits", ops)

            handle["client"].close()


class TestStarterWorkflows(unittest.TestCase):
    EXPECTED_WORKFLOWS = {
        "01_seedvr2_alpha_safe_upscale.json": {
            "PSD2LiveConnect",
            "PSD2LiveLoadLayer",
            "PSD2LiveAlphaBleedSplit",
            "PSD2LiveMergeStraightRGBA",
            "PSD2LiveReplaceLayer",
        },
        "02_spandrel_anime_upscale_batch.json": {
            "PSD2LiveConnect",
            "PSD2LiveLoadBatch",
            "PSD2LiveMergeStraightRGBA",
            "PSD2LiveReplaceLayer",
        },
        "03_inpaint_reveal_and_peel.json": {
            "PSD2LiveConnect",
            "PSD2LiveLoadLayer",
            "PSD2LiveAlphaBleedSplit",
            "PSD2LiveMergeStraightRGBA",
            "PSD2LiveReplaceLayer",
        },
        "04_qwen_layered_to_layout.json": {
            "PSD2LiveConnect",
            "PSD2LivePushLayout",
        },
    }

    def test_all_starter_workflows_are_valid_graphs(self) -> None:
        for filename, required_types in self.EXPECTED_WORKFLOWS.items():
            path = WORKFLOWS_DIR / filename
            self.assertTrue(path.is_file(), f"Missing starter workflow: {path}")
            data = json.loads(path.read_text(encoding="utf-8"))
            self.assertIn("nodes", data)
            self.assertIn("links", data)
            nodes_by_id = {node["id"]: node for node in data["nodes"]}
            node_ids = set(nodes_by_id.keys())
            node_types = {node["type"] for node in data["nodes"]}
            self.assertTrue(
                required_types.issubset(node_types),
                f"{filename} missing nodes {required_types - node_types}",
            )
            self.assertGreaterEqual(data["last_node_id"], max(node_ids))
            link_ids = {link[0] for link in data["links"]}
            self.assertEqual(len(link_ids), len(data["links"]), f"{filename} duplicate link IDs")
            self.assertGreaterEqual(data["last_link_id"], max(link_ids))

            for link in data["links"]:
                self.assertEqual(len(link), 6, f"{filename} malformed link {link}")
                link_id, src_id, src_slot, dst_id, dst_slot, _ = link
                self.assertIn(src_id, node_ids, f"{filename} link references missing src {src_id}")
                self.assertIn(dst_id, node_ids, f"{filename} link references missing dst {dst_id}")
                self.assertIn(
                    link_id,
                    nodes_by_id[src_id]["outputs"][src_slot]["links"],
                    f"{filename} output slot missing link {link_id}",
                )
                self.assertEqual(
                    nodes_by_id[dst_id]["inputs"][dst_slot]["link"],
                    link_id,
                    f"{filename} input slot mismatch for link {link_id}",
                )


if __name__ == "__main__":
    unittest.main()

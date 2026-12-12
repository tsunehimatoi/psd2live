import base64
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[0]))
import mcp_proxy
from mcp_proxy import Client, McpError


class RuntimeDiscoveryTest(unittest.TestCase):
    def test_reads_live_runtime_file_on_non_windows(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime_path = Path(tmp) / "mcp-runtime.json"
            runtime_path.write_text(
                json.dumps({"pid": os.getpid(), "endpoint": "http://127.0.0.1:24567/mcp", "profile": "core"}),
                encoding="utf-8",
            )
            env = {k: v for k, v in os.environ.items() if k != "PSD2LIVE_MCP_ENDPOINT"}
            env["PSD2LIVE_MCP_RUNTIME_FILE"] = str(runtime_path)
            with patch.dict(os.environ, env, clear=True), patch.object(mcp_proxy, "_read_saved", return_value=None):
                self.assertEqual(mcp_proxy.get_endpoint(), "http://127.0.0.1:24567/mcp")

    def test_ignores_stale_pid_and_falls_back_to_registry_or_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime_path = Path(tmp) / "mcp-runtime.json"
            runtime_path.write_text(
                json.dumps({"pid": 99999999, "endpoint": "http://127.0.0.1:24567/mcp", "profile": "core"}),
                encoding="utf-8",
            )
            env = {k: v for k, v in os.environ.items() if k != "PSD2LIVE_MCP_ENDPOINT"}
            env["PSD2LIVE_MCP_RUNTIME_FILE"] = str(runtime_path)
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(mcp_proxy, "_is_pid_alive", return_value=False),
                patch.object(mcp_proxy, "_read_saved", return_value="23999"),
            ):
                self.assertEqual(mcp_proxy.get_endpoint(), "http://127.0.0.1:23999/mcp")
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(mcp_proxy, "_is_pid_alive", return_value=False),
                patch.object(mcp_proxy, "_read_saved", return_value=None),
            ):
                self.assertEqual(mcp_proxy.get_endpoint(), f"http://127.0.0.1:{mcp_proxy.DEFAULT_PORT}/mcp")

    def test_rejects_non_local_endpoint_in_runtime_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime_path = Path(tmp) / "mcp-runtime.json"
            runtime_path.write_text(
                json.dumps({"pid": os.getpid(), "endpoint": "http://evil.example:23871/mcp", "profile": "core"}),
                encoding="utf-8",
            )
            env = {k: v for k, v in os.environ.items() if k != "PSD2LIVE_MCP_ENDPOINT"}
            env["PSD2LIVE_MCP_RUNTIME_FILE"] = str(runtime_path)
            with patch.dict(os.environ, env, clear=True):
                with self.assertRaises(SystemExit):
                    mcp_proxy.get_endpoint()

    def test_env_endpoint_takes_precedence_over_runtime_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime_path = Path(tmp) / "mcp-runtime.json"
            runtime_path.write_text(
                json.dumps({"pid": os.getpid(), "endpoint": "http://127.0.0.1:24567/mcp", "profile": "core"}),
                encoding="utf-8",
            )
            with patch.dict(
                os.environ,
                {
                    "PSD2LIVE_MCP_ENDPOINT": "http://localhost:25000/mcp",
                    "PSD2LIVE_MCP_RUNTIME_FILE": str(runtime_path),
                },
            ):
                self.assertEqual(mcp_proxy.get_endpoint(), "http://localhost:25000/mcp")


class ClientAssetHelpersTest(unittest.TestCase):
    def make_client(self):
        client = Client(endpoint="http://127.0.0.1:23871/mcp", token="test-token")
        client._tools = {"workspace_call": {}}
        return client

    def test_list_layer_textures_enriches_with_material_id_and_pagination(self):
        client = self.make_client()

        def fake_call(operation, request=None, wait_ms=None):
            if operation == "atlas_get":
                return ({"tiles": [{"layer_id": "eye_l"}, {"layer_id": "hair"}]}, [])
            if operation == "workspace_inspect" and request.get("offset") == 0:
                return (
                    {
                        "items": [{"id": "eye_l", "material_id": "mat_eye", "tags": ["eye"], "role": "eye"}],
                        "total": 2,
                        "next": 1,
                    },
                    [],
                )
            if operation == "workspace_inspect" and request.get("offset") == 1:
                return (
                    {
                        "items": [{"id": "hair", "tags": ["hair"], "role": "hair"}],
                        "total": 2,
                    },
                    [],
                )
            if operation == "layer_get_texture":
                lid = request["layer_id"]
                return ({"layer_id": lid, "raster": {"width": 128, "height": 128}}, [])
            raise AssertionError(f"Unexpected operation {operation} {request}")

        client.call = Mock(side_effect=fake_call)
        textures = client.list_layer_textures()
        self.assertEqual([t["layer_id"] for t in textures], ["eye_l", "hair"])
        self.assertEqual(textures[0]["material_id"], "mat_eye")
        self.assertEqual(textures[0]["role"], "eye")
        self.assertIsNone(textures[1]["material_id"])

    def test_export_material_and_layer_png_pass_absolute_paths(self):
        client = self.make_client()
        calls = []

        def fake_call(operation, request=None, wait_ms=None):
            calls.append((operation, request))
            if operation == "workspace_inspect":
                return ({"state": "st-1"}, [])
            return ({"state": "st-1", "path": request["path"], "bytes": 123, "width": 16, "height": 16}, [])

        client.call = Mock(side_effect=fake_call)
        with tempfile.TemporaryDirectory() as tmp:
            mat_out = Path(tmp) / "mat.png"
            layer_out = Path(tmp) / "layer.png"
            r1 = client.export_material_png("mat_1", mat_out)
            r2 = client.export_layer_png("layer_1", layer_out, state="st-explicit")
            self.assertEqual(r1["bytes"], 123)
            self.assertEqual(r2["width"], 16)
            self.assertEqual(
                calls[1],
                ("material_export_png", {"state": "st-1", "id": "mat_1", "path": os.path.abspath(str(mat_out))}),
            )
            self.assertEqual(
                calls[2],
                ("layer_export_png", {"state": "st-explicit", "layer_id": "layer_1", "path": os.path.abspath(str(layer_out))}),
            )

    def test_replace_layers_batch_chunks_material_import_and_commits_atomically(self):
        client = self.make_client()
        recorded = []
        state_counter = [0]

        def fake_call(operation, request=None, wait_ms=None):
            recorded.append((operation, request))
            if operation == "workspace_inspect":
                return ({"state": "st-0"}, [])
            if operation == "material_import":
                state_counter[0] += 1
                paths = request["paths"]
                changed = [f"material:imp_{state_counter[0]}_{i}" for i in range(len(paths))]
                return ({"state": f"st-{state_counter[0]}", "applied": True, "changed": changed}, [])
            if operation == "workspace_apply_edits":
                state_counter[0] += 1
                return (
                    {
                        "state": f"st-{state_counter[0]}",
                        "applied": True,
                        "edit_count": len(request["edits"]),
                        "changed": [],
                    },
                    [],
                )
            raise AssertionError(f"Unexpected operation {operation}")

        client.call = Mock(side_effect=fake_call)
        with tempfile.TemporaryDirectory() as tmp:
            # 66 layer path replacements -> should chunk material_import into 64 + 2, then 1 atomic batch of 67 edits (66 + atlas_pack).
            replacements = {}
            for i in range(66):
                p = Path(tmp) / f"layer_{i}.png"
                p.write_bytes(b"png")
                replacements[f"layer_{i}"] = p

            result = client.replace_layers_batch(replacements, auto_pack=True, summary="Upscale 66 layers")
            self.assertTrue(result["applied"])
            self.assertEqual(result["edit_count"], 67)

            import_calls = [req for op, req in recorded if op == "material_import"]
            self.assertEqual([len(req["paths"]) for req in import_calls], [64, 2])
            self.assertEqual(import_calls[0]["state"], "st-0")
            self.assertEqual(import_calls[1]["state"], "st-1")

            batch_calls = [req for op, req in recorded if op == "workspace_apply_edits"]
            self.assertEqual(len(batch_calls), 1)
            self.assertEqual(batch_calls[0]["state"], "st-2")
            self.assertEqual(batch_calls[0]["summary"], "Upscale 66 layers")
            edits = batch_calls[0]["edits"]
            self.assertEqual(edits[0]["operation"], "layer_replace_image")
            self.assertEqual(edits[0]["request"]["material_id"], "imp_1_0")
            self.assertEqual(edits[65]["request"]["material_id"], "imp_2_1")
            self.assertEqual(edits[-1], {"operation": "atlas_pack", "request": {"shape": "mesh"}})

    def test_replace_layers_batch_supports_shared_material_replace_image(self):
        client = self.make_client()
        recorded = []

        def fake_call(operation, request=None, wait_ms=None):
            recorded.append((operation, request))
            if operation == "workspace_inspect":
                return ({"state": "st-0"}, [])
            if operation == "workspace_apply_edits":
                return ({"state": "st-1", "applied": True, "edit_count": len(request["edits"]), "changed": []}, [])
            raise AssertionError(f"Unexpected {operation}")

        client.call = Mock(side_effect=fake_call)
        with tempfile.TemporaryDirectory() as tmp:
            img = Path(tmp) / "shared.png"
            img.write_bytes(b"fake-png-bytes")
            res = client.replace_layers_batch(
                [{"material_id": "mat_shared", "path": img, "fit": "contain"}],
                auto_pack=False,
            )
            self.assertTrue(res["applied"])
            batch_req = [req for op, req in recorded if op == "workspace_apply_edits"][0]
            self.assertEqual(len(batch_req["edits"]), 1)
            edit = batch_req["edits"][0]
            self.assertEqual(edit["operation"], "material_replace_image")
            self.assertEqual(edit["request"]["id"], "mat_shared")
            self.assertEqual(edit["request"]["fit"], "contain")
            self.assertEqual(base64.b64decode(edit["request"]["png_base64"]), b"fake-png-bytes")

    def test_replace_layers_batch_raises_on_material_import_count_mismatch(self):
        client = self.make_client()

        def fake_call(operation, request=None, wait_ms=None):
            if operation == "workspace_inspect":
                return ({"state": "st-0"}, [])
            if operation == "material_import":
                return ({"state": "st-1", "changed": []}, [])
            raise AssertionError(operation)

        client.call = Mock(side_effect=fake_call)
        with self.assertRaises(McpError):
            client.replace_layers_batch({"layer_a": "/tmp/a.png"})


if __name__ == "__main__":
    unittest.main()

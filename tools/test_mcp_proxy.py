import sys
import unittest
from pathlib import Path
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[0]))
import json
import os
import tempfile
import mcp_proxy
from mcp_proxy import Client, McpError, select_instance, _discover_instances


class ClientJobTest(unittest.TestCase):
    def client(self, tools):
        client = Client(token="test-token")
        client._tools = {name: {} for name in tools}
        return client

    def test_core_jobs_use_the_gateway_for_every_poll(self):
        client = self.client(["workspace_call", "job"])
        running = {"ok": True, "data": {"id": "job-1", "terminal": False}}
        done = {"ok": True, "data": {"id": "job-1", "terminal": True,
                                     "status": "completed", "result": {"state": "next"}}}
        client._tool = Mock(side_effect=[(running, [b"first"]), (running, []), (done, [b"last"])])
        self.assertEqual(client.call("project_create", {"state": "old"}, wait_ms=0),
                         ({"state": "next"}, [b"first", b"last"]))
        self.assertEqual(client._tool.call_args_list[0].args,
                         ("workspace_call", {"operation": "project_create", "request": {"state": "old"}, "wait_ms": 0}))
        for call in client._tool.call_args_list[1:]:
            self.assertEqual(call.args, ("workspace_call", {"operation": "job_wait",
                                                          "request": {"id": "job-1", "timeout_ms": 30000}}))

    def test_full_jobs_use_the_published_wait_tool(self):
        client = self.client(["project_create", "job_wait"])
        client._tool = Mock(side_effect=[
            ({"data": {"id": "job-2", "terminal": False}}, []),
            ({"data": {"id": "job-2", "terminal": True, "status": "completed", "result": {"ok": 1}}}, [])])
        self.assertEqual(client.call("project_create"), ({"ok": 1}, []))
        self.assertEqual(client._tool.call_args.args,
                         ("job_wait", {"request": {"id": "job-2", "timeout_ms": 30000}}))

    def test_failed_job_keeps_its_error(self):
        client = self.client(["workspace_call"])
        failure = {"id": "job-3", "terminal": True, "status": "failed", "error": {"message": "failed edit"}}
        client._tool = Mock(side_effect=[({"data": {"id": "job-3", "terminal": False}}, []), ({"data": failure}, [])])
        with self.assertRaises(McpError) as raised:
            client.call("project_create")
        self.assertIn("failed edit", str(raised.exception))


class MultiInstanceDiscoveryTest(unittest.TestCase):
    def test_discovers_live_instances_and_selects_by_project_or_recency(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pid = os.getpid()
            (root / "a.json").write_text(json.dumps({
                "instanceId": "gui-a",
                "pid": pid,
                "projectName": "Hero.psd2live",
                "projectFile": "C:/models/Hero.psd2live",
                "mcpEndpoint": "http://127.0.0.1:23871/mcp",
                "lastActiveAt": 1000,
            }), encoding="utf-8")
            (root / "b.json").write_text(json.dumps({
                "instanceId": "gui-b",
                "pid": pid,
                "projectName": "Mascot.psd2live",
                "projectFile": "C:/models/Mascot.psd2live",
                "mcpEndpoint": "http://127.0.0.1:23872/mcp",
                "lastActiveAt": 2000,
            }), encoding="utf-8")
            (root / "dead.json").write_text(json.dumps({
                "instanceId": "gui-dead",
                "pid": 99999999,
                "projectName": "Dead.psd2live",
                "mcpEndpoint": "http://127.0.0.1:23873/mcp",
                "lastActiveAt": 9999,
            }), encoding="utf-8")

            live = _discover_instances(root)
            self.assertEqual([item["instanceId"] for item in live], ["gui-b", "gui-a"])
            self.assertEqual(select_instance(live)["instanceId"], "gui-b")
            self.assertEqual(select_instance(live, project_selector="hero")["instanceId"], "gui-a")
            self.assertEqual(select_instance(live, instance_selector="gui-a")["mcpEndpoint"], "http://127.0.0.1:23871/mcp")


if __name__ == "__main__":
    unittest.main()

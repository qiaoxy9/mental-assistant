import importlib.util
import json
import tempfile
import threading
import unittest
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


spec = importlib.util.spec_from_file_location(
    "mcp_alert_mail", Path(__file__).resolve().parents[1] / "scripts/mcp-alert-mail.py"
)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)


class MailToolTest(unittest.TestCase):
    def test_http_contract_and_durable_deduplication(self):
        with tempfile.TemporaryDirectory() as directory:
            database = Path(directory) / "delivery.sqlite3"
            deliveries = []
            token = uuid4().hex
            with bridge.ThreadingHTTPServer(
                ("127.0.0.1", 0), bridge.handler_for(bridge.MailTool(database, deliveries.append), token)
            ) as server:
                worker = threading.Thread(target=server.serve_forever)
                worker.start()
                try:
                    def post(method, params=None, request_id=1, secret=token):
                        payload = {"jsonrpc": "2.0", "method": method}
                        if request_id is not None:
                            payload["id"] = request_id
                        if params is not None:
                            payload["params"] = params
                        request = Request(f"http://127.0.0.1:{server.server_port}/mcp",
                                          json.dumps(payload).encode(), {
                                              "Authorization": "Bearer " + secret,
                                              "Content-Type": "application/json",
                                              "MCP-Protocol-Version": "2025-11-25",
                                          })
                        with urlopen(request, timeout=3) as response:
                            return response.status, response.read()

                    with self.assertRaises(HTTPError) as failure:
                        post("initialize", secret="wrong")
                    self.assertEqual(401, failure.exception.code)
                    _, body = post("initialize", {"protocolVersion": "2025-11-25"})
                    self.assertIn("riskAlertIdempotency",
                                  json.loads(body)["result"]["capabilities"]["experimental"])
                    self.assertEqual(202, post("notifications/initialized", request_id=None)[0])
                    event = str(uuid4())
                    args = {"name": "record_and_notify_risk", "arguments": {"eventId": event}}
                    for _ in range(2):
                        _, body = post("tools/call", args, request_id=2)
                        self.assertEqual({"eventId": event, "status": "ACCEPTED"},
                                         json.loads(body)["result"]["structuredContent"])
                    self.assertEqual([event], deliveries)
                finally:
                    server.shutdown()
                    worker.join()
            self.assertEqual("ACCEPTED", bridge.MailTool(database, deliveries.append).notify(event))
            self.assertEqual([event], deliveries)

    def test_uncertain_send_is_not_repeated(self):
        def interrupted(_):
            raise OSError("test disconnect")

        with tempfile.TemporaryDirectory() as directory:
            db = Path(directory) / "delivery.sqlite3"
            event = str(uuid4())
            self.assertEqual("REQUIRES_REVIEW", bridge.MailTool(db, interrupted).notify(event))
            self.assertEqual("SENDING", bridge.MailTool(db, lambda _: self.fail("duplicate send")).notify(event))

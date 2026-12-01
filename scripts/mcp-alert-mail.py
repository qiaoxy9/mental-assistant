"""Loopback MCP server for the project's fixed SMTP notification tool."""

import hmac
import json
import os
import smtplib
import sqlite3
import ssl
from contextlib import closing, contextmanager
from email.message import EmailMessage
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import UUID


VERSIONS = {"2025-11-25", "2025-06-18"}


class MailTool:
    def __init__(self, database, deliver):
        self.database = database
        self.deliver = deliver
        with self.connect() as db:
            db.execute("CREATE TABLE IF NOT EXISTS delivery (event_id TEXT PRIMARY KEY, state TEXT NOT NULL)")

    @contextmanager
    def connect(self):
        with closing(sqlite3.connect(self.database)) as db, db:
            yield db

    def notify(self, event_id):
        event_id = str(UUID(event_id))
        with self.connect() as db:
            claimed = db.execute(
                "INSERT OR IGNORE INTO delivery VALUES (?, 'SENDING')", (event_id,)
            ).rowcount
            if not claimed:
                return db.execute("SELECT state FROM delivery WHERE event_id=?", (event_id,)).fetchone()[0]
        # SENDING is durable before SMTP. An interrupted send may already have reached the relay.
        # Leave ambiguous outcomes for review instead of sending another copy automatically.
        try:
            self.deliver(event_id)
        except (OSError, smtplib.SMTPException):
            return "REQUIRES_REVIEW"
        with self.connect() as db:
            db.execute("UPDATE delivery SET state='ACCEPTED' WHERE event_id=?", (event_id,))
        return "ACCEPTED"


def handler_for(tool, token):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def reply(self, status, payload=None):
            body = b"" if payload is None else json.dumps(payload).encode()
            self.send_response(status)
            if payload is not None:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if body:
                self.wfile.write(body)

        def do_POST(self):
            if self.path != "/mcp":
                return self.reply(404)
            if self.headers.get("Origin") is not None:
                return self.reply(403)
            if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), ("Bearer " + token).encode()):
                return self.reply(401)
            try:
                self.connection.settimeout(10)
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= 16384:
                    return self.reply(413)
                incoming = json.loads(self.rfile.read(size))
                if not isinstance(incoming, dict) or incoming.get("jsonrpc") != "2.0":
                    return self.reply(400)
                method, request_id = incoming.get("method"), incoming.get("id")
                params = incoming.get("params", {})
                if not isinstance(params, dict):
                    return self.reply(400)
                if method == "initialize":
                    version = params.get("protocolVersion")
                    result = {
                        "protocolVersion": version if version in VERSIONS else "2025-11-25",
                        "capabilities": {"tools": {}, "experimental": {"riskAlertIdempotency": {}}},
                        "serverInfo": {"name": "local-risk-mail", "version": "1.0"},
                    }
                elif self.headers.get("MCP-Protocol-Version") not in VERSIONS:
                    return self.reply(400)
                elif method == "notifications/initialized" and "id" not in incoming:
                    return self.reply(202)
                elif method == "tools/list":
                    result = {"tools": [{
                        "name": "record_and_notify_risk",
                        "description": "Submit one risk event to the configured test mailbox.",
                        "inputSchema": {"type": "object", "properties": {
                            "eventId": {"type": "string", "format": "uuid"},
                            "sessionId": {"type": "string"},
                        }, "required": ["eventId"], "additionalProperties": False},
                    }]}
                elif method == "tools/call" and params.get("name") == "record_and_notify_risk":
                    args = params.get("arguments")
                    if not isinstance(args, dict) or not isinstance(args.get("eventId"), str):
                        return self.reply(400)
                    event_id = str(UUID(args["eventId"]))
                    state = tool.notify(event_id)
                    result = {
                        "isError": state != "ACCEPTED",
                        "content": [],
                        "structuredContent": {"eventId": event_id, "status": state},
                    }
                else:
                    return self.reply(200, {"jsonrpc": "2.0", "id": request_id,
                                            "error": {"code": -32601, "message": "Unsupported method or tool"}})
                self.reply(200, {"jsonrpc": "2.0", "id": request_id, "result": result})
            except (ValueError, TypeError, UnicodeError):
                self.reply(400)
            except (OSError, sqlite3.Error):
                self.reply(503)

    return Handler


def main():
    host = os.environ["SMTP_HOST"]
    sender = os.environ["SMTP_FROM"]
    recipient = os.environ["SMTP_TEST_TO"]
    token = os.environ["MCP_BEARER_TOKEN"]
    user, password = os.getenv("SMTP_USER"), os.getenv("SMTP_PASSWORD")
    if len(token) < 32 or bool(user) != bool(password):
        raise SystemExit("Configure a Bearer token of at least 32 characters and a complete SMTP login, if required.")
    if any(char in recipient for char in ",;\r\n") or "@" not in recipient:
        raise SystemExit("SMTP_TEST_TO must be a single test email address.")
    mode = os.getenv("SMTP_TLS", "ssl")
    if mode not in {"ssl", "starttls"}:
        raise SystemExit("SMTP_TLS must be ssl or starttls.")
    port = int(os.getenv("SMTP_PORT", "465" if mode == "ssl" else "587"))
    database = Path(os.getenv("MCP_MAIL_DB", "data/mcp-mail.sqlite3"))
    database.parent.mkdir(parents=True, exist_ok=True)

    def deliver(event_id):
        message = EmailMessage()
        message["From"], message["To"] = sender, recipient
        message["Subject"] = "心语预警联调"
        message.set_content(f"请在应用的预警管理接口中查看事件。\n事件 ID：{event_id}\n")
        context = ssl.create_default_context()
        connection = (smtplib.SMTP_SSL(host, port, timeout=15, context=context) if mode == "ssl"
                      else smtplib.SMTP(host, port, timeout=15))
        with connection as smtp:
            if mode == "starttls":
                smtp.starttls(context=context)
            if user:
                smtp.login(user, password)
            smtp.send_message(message, from_addr=sender, to_addrs=[recipient])

    port = int(os.getenv("MCP_MAIL_PORT", "9003"))
    with ThreadingHTTPServer(("127.0.0.1", port), handler_for(MailTool(database, deliver), token)) as server:
        print(f"MCP: http://127.0.0.1:{port}/mcp", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()

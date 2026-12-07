#!/usr/bin/env python3
"""Minimal webhook receiver for the MCP Events webhook delivery mode (stdlib only).

It does what a receiving endpoint must do:
  - verify the Standard Webhooks signature on the raw body (several signatures are accepted during a rotation),
  - reject stale timestamps (> 5 min), deduplicate on `webhook-id`,
  - answer the `verification` challenge by echoing it,
  - print events and control envelopes (`gap`, `terminated`), and keep the last `cursor` in a file.

Usage: WEBHOOK_SECRET=whsec_... ./webhook-receiver.py [port] [cursor-file]
"""
import base64
import hashlib
import hmac
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8099
CURSOR_FILE = sys.argv[2] if len(sys.argv) > 2 else None
SECRET = os.environ["WEBHOOK_SECRET"]
KEY = base64.b64decode(SECRET.removeprefix("whsec_"))
SEEN = set()


def verified(headers, body: bytes) -> bool:
    msg_id, ts = headers.get("webhook-id", ""), headers.get("webhook-timestamp", "")
    if not msg_id or not ts.isdigit() or abs(time.time() - int(ts)) > 300:
        return False
    signed = f"{msg_id}.{ts}.".encode() + body
    expected = base64.b64encode(hmac.new(KEY, signed, hashlib.sha256).digest()).decode()
    return any(hmac.compare_digest(sig, "v1," + expected)
               for sig in headers.get("webhook-signature", "").split())


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body=b""):
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if not verified(self.headers, body):
            print("! rejected: bad signature or stale timestamp", flush=True)
            return self.reply(401)
        message = json.loads(body)
        kind = message.get("type")
        if kind == "verification":
            print("• endpoint verified", flush=True)
            return self.reply(200, json.dumps({"challenge": message["challenge"]}).encode())
        if self.headers["webhook-id"] in SEEN:
            print(f"  (duplicate {self.headers['webhook-id']} ignored)", flush=True)
            return self.reply(200)
        SEEN.add(self.headers["webhook-id"])
        if kind:
            print(f"• {kind}: {json.dumps(message)}", flush=True)
        else:
            print(f"• {message['eventId']} {json.dumps(message['data'])} "
                  f"[sub {self.headers.get('X-MCP-Subscription-Id')}]", flush=True)
        if CURSOR_FILE and message.get("cursor"):
            with open(CURSOR_FILE, "w") as f:
                f.write(message["cursor"])
        self.reply(200)


print(f"webhook receiver listening on :{PORT}", flush=True)
HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()

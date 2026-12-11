# SPDX-License-Identifier: Apache-2.0
"""Explicit EDITH webhook -> already paired official Muse Linux gadget.
No pairing, remote shell, credential extraction, task retry or background polling.
"""
import hmac
import json
import os
import socket
import time
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer

MAX_REQUEST = 8192
# The official Linux SDK buffers a reply up to 1 MiB (linux/README.md: "Buffered
# SDK replies are limited to 1 MiB") and answers with one JSON line, so a smaller
# read bound would drop a reply the SDK did deliver and report it as unknown.
MAX_SDK_RESPONSE = 1024 * 1024 + 4096
SDK_SOCKET = '/run/musegadget/musegadget.sock'


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate key')
        result[key] = value
    return result


def parse_request(raw):
    data = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_object)
    if not isinstance(data, dict) or set(data) != {'message'}:
        raise ValueError('message required')
    message = data['message']
    if (not isinstance(message, str) or not message.strip() or len(message) > 2000
            or any(0xD800 <= ord(c) <= 0xDFFF for c in message)):
        raise ValueError('invalid message')
    return message


def submit(message, socket_path=SDK_SOCKET):
    # One new side chat per approved operation: never consume another chat's reply.
    session_id = str(uuid.uuid4())
    receipt = {'session_id': session_id, 'effect_verified': False}
    request = json.dumps({'message': message, 'session_id': session_id,
                          'wait': 12}, ensure_ascii=False).encode('utf-8') + b'\n'
    attempted = False
    deadline = time.monotonic() + 17
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(2)
            client.connect(socket_path)
            attempted = True
            client.settimeout(max(0.001, deadline - time.monotonic()))
            client.sendall(request)
            response = bytearray()
            while b'\n' not in response:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or len(response) >= MAX_SDK_RESPONSE:
                    raise ValueError('response deadline or size')
                client.settimeout(remaining)
                chunk = client.recv(min(4096, MAX_SDK_RESPONSE - len(response)))
                if not chunk:
                    raise ValueError('incomplete response')
                response.extend(chunk)
        data = json.loads(response.split(b'\n', 1)[0], object_pairs_hook=unique_object)
        if not isinstance(data, dict):
            raise ValueError('invalid SDK result')
    except (OSError, ValueError, RecursionError):
        return (502 if attempted else 503), dict(receipt, state='unknown' if attempted else 'not_submitted')
    if data.get('ok') is not True:
        if data.get('sent') != 'unknown' and data.get('error') == 'not connected to the Muse':
            return 503, dict(receipt, state='not_submitted')
        return 502, dict(receipt, state='unknown')
    # Upstream MuseTurn._acknowledged_message_ids accepts result-wrapped ACKs
    # and reply_to_message_id. Its owned-chat contract also requires the exact
    # session_id and is_thread=true; do not attribute a reply to another chat.
    ack = data.get('response')
    ack = ack.get('result', ack) if isinstance(ack, dict) else None
    if (not isinstance(ack, dict) or ack.get('session_id') != session_id
            or ack.get('is_thread') is not True):
        return 502, dict(receipt, state='unknown')
    ids = {}
    for key in ('message_id', 'reply_to_message_id'):
        value = ack.get(key)
        if (isinstance(value, str) and value.strip() and len(value) <= 256
                and all(ord(c) >= 32 and not 127 <= ord(c) <= 159 and not 0xD800 <= ord(c) <= 0xDFFF for c in value)):
            ids[key] = value
    if not ids:
        return 502, dict(receipt, state='unknown')
    receipt.update(ids)
    reply = data.get('reply')
    if isinstance(reply, str) and reply.strip():
        # A final chat reply is not evidence that its requested external work completed.
        partial = data.get('partial', False) is not False
        return (202 if partial else 200), dict(receipt, state='partial_reply' if partial else 'reply_received',
                                               reply=reply[:1500], reply_truncated=len(reply) > 1500)
    return 202, dict(receipt, state='accepted_no_reply')


def handler_for(token, socket_path=SDK_SOCKET):
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(5)
            super().setup()

        def log_message(self, *args):
            pass  # Do not log user prompts, credentials or provider responses.

        def respond(self, status, payload):
            raw = json.dumps(payload, ensure_ascii=False).encode('utf-8', errors='replace')
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Cache-Control', 'no-store')
            self.send_header('Content-Length', str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            if self.path != '/muse/delegate':
                return self.respond(404, {'state': 'not_submitted'})
            supplied = self.headers.get_all('Authorization') or []
            if len(supplied) != 1 or not hmac.compare_digest(supplied[0].encode('utf-8'), ('Bearer ' + token).encode('utf-8')):
                return self.respond(401, {'state': 'not_submitted'})
            try:
                lengths = self.headers.get_all('Content-Length') or []
                if (len(lengths) != 1 or not lengths[0].isascii() or not lengths[0].isdecimal()
                        or self.headers.get('Transfer-Encoding') is not None
                        or self.headers.get_content_type() != 'application/json'):
                    raise ValueError('invalid headers')
                length = int(lengths[0])
                if not 1 <= length <= MAX_REQUEST:
                    raise ValueError('invalid length')
                raw = self.rfile.read(length)
                if len(raw) != length:
                    raise ValueError('incomplete body')
                message = parse_request(raw)
            except (OSError, ValueError, RecursionError):
                return self.respond(400, {'state': 'not_submitted'})
            status, payload = submit(message, socket_path)
            self.respond(status, payload)
    return Handler


def main():
    token = os.environ.get('EDITH_MUSE_BRIDGE_TOKEN', '')
    if not (32 <= len(token) <= 256 and token.isascii() and all(33 <= ord(c) <= 126 for c in token)):
        raise SystemExit('Set EDITH_MUSE_BRIDGE_TOKEN to a strong secret (32–256 printable ASCII characters).')
    # Never expose plaintext HTTP on a LAN. Existing approved TLS proxy is optional.
    with HTTPServer(('127.0.0.1', 8789), handler_for(token)) as server:
        server.serve_forever()


if __name__ == '__main__':
    main()

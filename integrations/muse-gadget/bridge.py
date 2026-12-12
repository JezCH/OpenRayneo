# SPDX-License-Identifier: Apache-2.0
"""Explicit EDITH webhook -> already paired official Muse Linux gadget.
No pairing, remote shell, credential extraction, task retry or background polling.
"""
import hmac
import json
import os
import socket
import subprocess
import sys
import time
import threading
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer, ThreadingHTTPServer
from pathlib import Path

from history import (current_pairing_binding, issue_ticket, owner_bound_key,
                     owner_matches, verify_ticket)
from report import report_key, report_message, report_path

MAX_REQUEST = 8192
# The official Linux SDK buffers a reply up to 1 MiB (linux/README.md: "Buffered
# SDK replies are limited to 1 MiB") and answers with one JSON line, so a smaller
# read bound would drop a reply the SDK did deliver and report it as unknown.
MAX_SDK_RESPONSE = 1024 * 1024 + 4096
SDK_SOCKET = '/run/musegadget/musegadget.sock'
MAX_HTTP_WORKERS = 8
ADMISSION_TIMEOUT = 3
MAX_EDITH_BODY_BYTES = 16_384
MAX_EDITH_PREVIEW_UNITS = 4096


def response_body(payload):
    """Keep the entire JSON receipt within the existing Android webhook preview."""
    def serialize(value):
        return json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8', errors='replace')

    def fits(raw):
        return (len(raw) <= MAX_EDITH_BODY_BYTES
                and len(raw.decode('utf-8').encode('utf-16-le')) <= 2 * MAX_EDITH_PREVIEW_UNITS)

    raw = serialize(payload)
    if fits(raw):
        return raw
    # Only shorten user-visible text, never an ACK ID, ticket, state or path.
    for key in ('reply', 'preview'):
        text = payload.get(key)
        if not isinstance(text, str):
            continue
        candidate = dict(payload, **{key: '', key + '_truncated': True})
        raw = serialize(candidate)
        if not fits(raw):
            return None
        low, high = 0, len(text)
        while low < high:
            mid = (low + high + 1) // 2
            candidate[key] = text[:mid]
            attempt = serialize(candidate)
            if fits(attempt):
                low, raw = mid, attempt
            else:
                high = mid - 1
        return raw
    return None


class BridgeServer(ThreadingHTTPServer):
    # Bound HTTP parsing/response workers; never queue work for an SDK slot.
    # Keep HTTPServer imported for the existing single-request test harness.
    daemon_threads = True

    def __init__(self, *args, **kwargs):
        self._workers = threading.BoundedSemaphore(MAX_HTTP_WORKERS)
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        if not self._workers.acquire(blocking=False):
            self.shutdown_request(request)  # Saturated: no handler, no SDK dispatch.
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._workers.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._workers.release()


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


def submit(message, socket_path=SDK_SOCKET, report=False):
    # One new side chat per approved operation: never consume another chat's reply.
    session_id = str(uuid.uuid4())
    receipt = {'session_id': session_id, 'effect_verified': False}
    if report:
        message = report_message(message, session_id)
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
        error = data.get('error')
        # These exact local SDK error contracts occur before send() is invoked.
        # Any explicit sent marker or other error remains uncertain.
        if (data.get('ok') is False and 'sent' not in data and isinstance(error, str)
                and (error == 'not connected to the Muse'
                     or error == 'another request on this chat was still waiting for its answer; this message was not sent'
                     or (error.startswith("could not follow Muse's replies (")
                         and error.endswith('); the message was not sent')))):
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


def readback(session_id, ids, vm_id, report=False, *, expected_owner):
    # The already authorized local SDK account may run this read-only child.
    # No privilege elevation or second registering control session. Its wall
    # clock budget leaves margin for EDITH's existing 20-second HTTP read limit.
    unavailable = 'report_unavailable' if report else 'history_unavailable'
    try:
        env = dict(os.environ, EDITH_MUSE_HISTORY_VM_ID=vm_id)
        env.pop('EDITH_MUSE_BRIDGE_TOKEN', None)
        env.pop('EDITH_MUSE_HISTORY_SIGNING_KEY', None)
        result = subprocess.run([sys.executable, str(Path(__file__).with_name('history.py'))],
                                input=json.dumps({'session_id': session_id, 'ids': ids, 'report': report,
                                                  'expected_owner': expected_owner}),
                                text=True, encoding='utf-8', stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=17, check=True,
                                env=env)
        row = json.loads(result.stdout)
        if row['status'] not in (200, 502) or not isinstance(row['payload'], dict):
            raise ValueError('invalid result')
        return row['status'], row['payload']
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        return 502, {'state': unavailable, 'effect_verified': False}


def handler_for(token, socket_path=SDK_SOCKET, history_vm_id=None, history_signing_key=None,
                reports_enabled=False):
    # The HTTP bearer is known to the phone. It must NEVER sign readback receipts.
    if history_vm_id or history_signing_key:
        if (not history_vm_id or not history_signing_key or history_signing_key == token
                or not 32 <= len(history_signing_key) <= 256 or not history_signing_key.isascii()
                or not all(33 <= ord(c) <= 126 for c in history_signing_key)):
            raise ValueError('History requires an exact VM and a separate host-only signing key')
    if reports_enabled and not (history_vm_id and history_signing_key):
        raise ValueError('Report mode requires the existing history configuration')
    # Bind the optional readback bridge to one already-approved SDK pairing.
    # The ordinary delegate-only bridge still does not import the SDK.
    expected_owner = None
    if history_vm_id:
        try:
            expected_owner = current_pairing_binding()
        except Exception:
            raise ValueError('History requires a readable current SDK pairing with owner support') from None
        history_signing_key = owner_bound_key(history_signing_key, expected_owner)
    report_signing_key = report_key(history_signing_key) if reports_enabled else None
    upstream_slot = threading.Lock()
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.admitted_at = time.monotonic()
            self.request.settimeout(3)
            super().setup()

        def log_message(self, *args):
            pass  # Do not log user prompts, credentials or provider responses.

        def respond(self, status, payload):
            raw = response_body(payload)
            if raw is None:
                # An unexpected metadata overflow cannot be repaired by losing
                # an ACK or ticket. Do not imply the original work was not sent.
                status = 502
                state = ('history_unavailable' if self.path == '/muse/history' else
                         'report_unavailable' if self.path == '/muse/report' else 'unknown')
                raw = response_body({'state': state, 'reason': 'response_limit', 'effect_verified': False})
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Cache-Control', 'no-store')
            self.send_header('Content-Length', str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            if self.path not in ('/muse/delegate', '/muse/history', '/muse/delegate-report', '/muse/report'):
                return self.respond(404, {'state': 'not_submitted'})
            supplied = self.headers.get_all('Authorization') or []
            if len(supplied) != 1 or not hmac.compare_digest(supplied[0].encode('utf-8'), ('Bearer ' + token).encode('utf-8')):
                return self.respond(401, {'state': 'not_submitted'})
            is_report = self.path in ('/muse/delegate-report', '/muse/report')
            is_read = self.path in ('/muse/history', '/muse/report')
            if is_report and not reports_enabled:
                return self.respond(503, {'state': 'report_disabled', 'effect_verified': False})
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
                if is_read:
                    if not history_vm_id:
                        return self.respond(503, {'state': 'history_disabled', 'effect_verified': False})
                    data = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_object)
                    if not isinstance(data, dict) or set(data) != {'ticket'}:
                        raise ValueError('receipt required')
                    key = report_signing_key if is_report else history_signing_key
                    session_id, ids = verify_ticket(data['ticket'], key, history_vm_id)
                else:
                    message = parse_request(raw)
            except (OSError, ValueError, RecursionError):
                return self.respond(400, {'state': 'not_submitted'})
            if time.monotonic() - self.admitted_at >= ADMISSION_TIMEOUT:
                return self.respond(503, {'state': 'not_submitted', 'reason': 'admission_expired',
                                          'effect_verified': False})
            if not upstream_slot.acquire(blocking=False):
                return self.respond(503, {'state': 'not_submitted', 'reason': 'bridge_busy',
                                          'effect_verified': False})
            try:
                if expected_owner and not owner_matches(expected_owner):
                    return self.respond(503, {'state': 'not_submitted', 'reason': 'pairing_changed',
                                              'effect_verified': False})
                if is_read:
                    if is_report:
                        status, payload = readback(session_id, ids, history_vm_id, report=True, expected_owner=expected_owner)
                    else:
                        status, payload = readback(session_id, ids, history_vm_id, expected_owner=expected_owner)
                else:
                    if is_report:
                        status, payload = submit(message, socket_path, report=True)
                    else:
                        status, payload = submit(message, socket_path)
                    if expected_owner and not owner_matches(expected_owner):
                        return self.respond(502, {'state': 'unknown', 'reason': 'pairing_changed',
                                                  'effect_verified': False})
                    ticket = issue_ticket(payload, history_signing_key, history_vm_id)
                    if ticket:
                        # Keep the receipt first; respond() budgets the complete JSON.
                        payload = {'history_ticket': ticket, **payload}
                    if is_report:
                        ticket = issue_ticket(payload, report_signing_key, history_vm_id)
                        if ticket:
                            payload = {'report_ticket': ticket, 'report_path': report_path(payload['session_id']), **payload}
                if expected_owner and not owner_matches(expected_owner):
                    status, payload = 502, {'state': 'report_unavailable' if is_report and is_read else
                                            'history_unavailable' if is_read else 'unknown',
                                            'reason': 'pairing_changed', 'effect_verified': False}
            finally:
                upstream_slot.release()
            self.respond(status, payload)
    return Handler


def main():
    token = os.environ.get('EDITH_MUSE_BRIDGE_TOKEN', '')
    if not (32 <= len(token) <= 256 and token.isascii() and all(33 <= ord(c) <= 126 for c in token)):
        raise SystemExit('Set EDITH_MUSE_BRIDGE_TOKEN to a strong secret (32–256 printable ASCII characters).')
    socket_path = os.environ.get('MUSEGADGET_SOCKET') or SDK_SOCKET
    if not os.path.isabs(socket_path):
        raise SystemExit('MUSEGADGET_SOCKET must be an absolute local Unix socket path.')
    # Never expose plaintext HTTP on a LAN. Existing approved TLS proxy is optional.
    with BridgeServer(('127.0.0.1', 8789), handler_for(
            token, socket_path=socket_path, history_vm_id=os.environ.get('EDITH_MUSE_HISTORY_VM_ID'),
            history_signing_key=os.environ.get('EDITH_MUSE_HISTORY_SIGNING_KEY'),
            reports_enabled=os.environ.get('EDITH_MUSE_REPORTS') == '1')) as server:
        server.serve_forever()


if __name__ == '__main__':
    main()

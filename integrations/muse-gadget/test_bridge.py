#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Mock tests for the EDITH -> Muse bridge.

They run the real handler against a scripted AF_UNIX server standing in for the
official Muse Gadget SDK socket: no Muse account, device, network or paid service.

    python3 integrations/muse-gadget/test_bridge.py
"""
import http.client
import importlib.util
import json
import os
import socket
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE = os.path.join(HERE, 'bridge.py')
_spec = importlib.util.spec_from_file_location('muse_bridge_under_test', BRIDGE)
bridge = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(bridge)

TOKEN = 'T' * 48


class FakeSdk:
    """One JSON line in, one scripted JSON line (or silence) out."""

    def __init__(self, behaviour):
        self.behaviour = behaviour
        self.requests = []
        self.connections = 0
        self.dir = tempfile.mkdtemp(prefix='muse-sdk-')
        self.path = os.path.join(self.dir, 'musegadget.sock')
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.bind(self.path)
        self.sock.listen(4)
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        while True:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            with conn:
                self.connections += 1
                buf = b''
                conn.settimeout(5)
                try:
                    while b'\n' not in buf:
                        chunk = conn.recv(4096)
                        if not chunk:
                            break
                        buf += chunk
                except OSError:
                    pass
                try:
                    request = json.loads(buf.split(b'\n', 1)[0].decode('utf-8'))
                except ValueError:
                    request = {}
                self.requests.append(request)
                payload = self.behaviour(request)
                if payload is None:
                    continue                      # close without answering
                try:
                    conn.sendall(payload)
                except OSError:
                    pass

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def ack_response(reply='muse answered', partial=None, session_echo=True, is_thread=True):
    def behaviour(request):
        body = {'ok': True, 'status': 200, 'response': {'result': {
            'session_id': request.get('session_id') if session_echo else 'another-chat',
            'is_thread': is_thread, 'message_id': 'm-1', 'reply_to_message_id': 'm-0'}}}
        if reply is not None:
            body['reply'] = reply
        if partial is not None:
            body['partial'] = partial
        return (json.dumps(body, ensure_ascii=True) + '\n').encode('utf-8')
    return behaviour


class BridgeTest(unittest.TestCase):
    behaviour = staticmethod(ack_response())

    def setUp(self):
        self.sdk = FakeSdk(type(self).behaviour)
        self.httpd = bridge.HTTPServer(('127.0.0.1', 0), bridge.handler_for(TOKEN, self.sdk.path))
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.sdk.close()

    def post(self, body, headers=None, path='/muse/delegate', method='POST', raw_headers=None):
        conn = http.client.HTTPConnection('127.0.0.1', self.port, timeout=30)
        payload = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode('utf-8')
        if raw_headers is not None:
            conn.putrequest(method, path)
            for key, value in raw_headers:
                conn.putheader(key, value)
            conn.endheaders(payload)
        else:
            sent = {'Authorization': 'Bearer ' + TOKEN, 'Content-Type': 'application/json'}
            sent.update(headers or {})
            conn.request(method, path, payload, sent)
        response = conn.getresponse()
        raw = response.read()
        conn.close()
        return response.status, json.loads(raw)

    # -- permission boundary -------------------------------------------------
    def test_missing_or_wrong_token_never_reaches_the_sdk(self):
        for header in ({'Authorization': ''}, {'Authorization': 'Bearer nope'}):
            status, body = self.post({'message': 'x'}, headers=header)
            self.assertEqual(status, 401)
            self.assertEqual(body, {'state': 'not_submitted'})
        self.assertEqual(self.sdk.connections, 0)

    def test_other_path_and_query_are_rejected(self):
        for path in ('/muse/other', '/muse/delegate?token=1'):
            self.assertEqual(self.post({'message': 'x'}, path=path)[0], 404)
        self.assertEqual(self.sdk.connections, 0)

    def test_ambiguous_or_oversized_requests_are_rejected(self):
        cases = [
            [('Authorization', 'Bearer ' + TOKEN), ('Content-Type', 'application/json'),
             ('Transfer-Encoding', 'chunked')],
            [('Authorization', 'Bearer ' + TOKEN), ('Content-Type', 'text/plain'),
             ('Content-Length', '13')],
            [('Authorization', 'Bearer ' + TOKEN), ('Content-Type', 'application/json'),
             ('Content-Length', '13'), ('Content-Length', '13')],
        ]
        for raw in cases:
            self.assertEqual(self.post(b'{"message":"x"}', raw_headers=raw)[0], 400)
        self.assertEqual(self.post(b'{"message":"' + b'a' * 9000 + b'"}')[0], 400)
        self.assertEqual(self.sdk.connections, 0)

    def test_body_must_be_exactly_one_bounded_message(self):
        for raw in (b'{not json', b'{"message":"a","message":"b"}',
                    b'{"message":"a","model":"x"}', b'{"msg":"a"}',
                    b'{"message":1}', b'{"message":"  "}',
                    json.dumps({'message': '\uac00' * 2001}, ensure_ascii=False).encode('utf-8'),
                    b'{"message":"a\\ud800b"}'):
            self.assertEqual(self.post(raw)[0], 400, raw[:40])
        self.assertEqual(self.sdk.connections, 0)

    # -- dispatch contract ---------------------------------------------------
    def test_one_isolated_side_chat_per_call(self):
        status, body = self.post({'message': '\uac00' * 2000})
        self.assertEqual(status, 200)
        self.assertEqual(body['state'], 'reply_received')
        self.assertIs(body['effect_verified'], False)
        wire = self.sdk.requests[0]
        self.assertEqual(set(wire), {'message', 'session_id', 'wait'})
        self.assertEqual(wire['wait'], 12)
        self.assertEqual(len(wire['message']), 2000)
        self.post({'message': 'second'})
        self.assertNotEqual(wire['session_id'], self.sdk.requests[1]['session_id'])

    def test_no_retry_on_failure(self):
        self.sdk.behaviour = lambda request: (json.dumps({'ok': False, 'error': 'boom'}) + '\n').encode()
        status, body = self.post({'message': 'x'})
        self.assertEqual((status, body['state']), (502, 'unknown'))
        self.assertEqual(self.sdk.connections, 1)

    def test_sdk_disconnected_is_not_submitted(self):
        self.sdk.behaviour = lambda request: (
            json.dumps({'ok': False, 'error': 'not connected to the Muse'}) + '\n').encode()
        status, body = self.post({'message': 'x'})
        self.assertEqual((status, body['state']), (503, 'not_submitted'))

    def test_unreachable_socket_is_not_submitted(self):
        missing = os.path.join(tempfile.mkdtemp(prefix='muse-missing-'), 'gadget.sock')
        httpd = bridge.HTTPServer(('127.0.0.1', 0), bridge.handler_for(TOKEN, missing))
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            conn = http.client.HTTPConnection('127.0.0.1', httpd.server_address[1], timeout=20)
            conn.request('POST', '/muse/delegate', b'{"message":"x"}',
                         {'Authorization': 'Bearer ' + TOKEN, 'Content-Type': 'application/json'})
            response = conn.getresponse()
            self.assertEqual(response.status, 503)
            self.assertEqual(json.loads(response.read())['state'], 'not_submitted')
            conn.close()
        finally:
            httpd.shutdown()
            httpd.server_close()

    # -- acknowledgement identity -------------------------------------------
    def test_unowned_acknowledgement_never_returns_a_reply(self):
        for behaviour in (ack_response(session_echo=False, reply='secret answer'),
                          ack_response(is_thread=False, reply='secret answer')):
            self.sdk.behaviour = behaviour
            status, body = self.post({'message': 'x'})
            self.assertEqual((status, body['state']), (502, 'unknown'))
            self.assertNotIn('secret answer', json.dumps(body))

    def test_acknowledgement_alone_is_accepted_without_reply(self):
        self.sdk.behaviour = ack_response(reply=None)
        self.assertEqual(self.post({'message': 'x'}), (202, {
            'session_id': self.sdk.requests[0]['session_id'], 'effect_verified': False,
            'state': 'accepted_no_reply', 'message_id': 'm-1', 'reply_to_message_id': 'm-0'}))

    def test_partial_marker_keeps_reply_partial(self):
        for marker in (True, 'yes', 1):
            self.sdk.behaviour = ack_response(partial=marker)
            status, body = self.post({'message': 'x'})
            self.assertEqual((status, body['state']), (202, 'partial_reply'))

    # -- bounded read --------------------------------------------------------
    def test_long_delivered_reply_is_not_reported_as_unknown(self):
        # The official SDK buffers replies up to 1 MiB (linux/README.md), and a
        # Korean reply of 12,000 characters is ~72 KB once JSON-escaped.
        self.sdk.behaviour = ack_response(reply='\uac00' * 12000)
        status, body = self.post({'message': 'x'})
        self.assertEqual(status, 200)
        self.assertEqual(body['state'], 'reply_received')
        self.assertEqual(len(body['reply']), 1500)
        self.assertIs(body['reply_truncated'], True)

    def test_reply_far_beyond_the_sdk_buffer_stays_unknown(self):
        self.sdk.behaviour = ack_response(reply='a' * (2 * 1024 * 1024))
        status, body = self.post({'message': 'x'})
        self.assertEqual((status, body['state']), (502, 'unknown'))


if __name__ == '__main__':
    unittest.main(verbosity=2)

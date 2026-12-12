# SPDX-License-Identifier: Apache-2.0
"""Optional, explicit readback of an EDITH-originated Muse side chat.
Uses the official SDK's paired-device read API; never sends a new chat message.
"""
import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
import re
import sys
import time
import uuid
from urllib.parse import urlencode

MAX_AGE = 7 * 24 * 60 * 60


def pairing_binding(config, pairing):
    # Official SDK keeps pairing_owner stable through token refresh but assigns
    # a different identity to a fresh pairing. Never expose credentials or owner IDs.
    if config.pairing_problem(pairing) is not None:
        raise RuntimeError('pairing unavailable')
    owner = config.pairing_owner(pairing)
    if not isinstance(owner, str) or not owner or not config.pairing_is(owner):
        raise RuntimeError('pairing owner unavailable')
    return hashlib.sha256(owner.encode('utf-8')).hexdigest()


def current_pairing_binding():
    from musegadget import config
    return pairing_binding(config, config.load_json(config.PAIRING_FILE))


def owner_matches(expected):
    try:
        return hmac.compare_digest(current_pairing_binding(), expected)
    except Exception:
        return False


def owner_bound_key(key, binding):
    return hmac.new(key.encode('ascii'), b'edith-muse-owner-v1\0' + binding.encode('ascii'),
                    hashlib.sha256).hexdigest()


def valid_id(value):
    return (isinstance(value, str) and 0 < len(value) <= 256
            and bool(value.strip()) and all(32 <= ord(c) < 127 for c in value))


def valid_session(value):
    try:
        return isinstance(value, str) and str(uuid.UUID(value)) == value
    except (ValueError, AttributeError):
        return False


def encode(data):
    return base64.urlsafe_b64encode(data).decode('ascii').rstrip('=')


def decode(data):
    return base64.b64decode(data + '=' * (-len(data) % 4), altchars=b'-_', validate=True)


def mac(key, vm_id, payload):
    return hmac.new(key.encode(), b'edith-muse-history-v1\0' + vm_id.encode() + b'\0' + payload,
                    hashlib.sha256).digest()


def issue_ticket(receipt, key, vm_id, now=None):
    if not key or not vm_id or not valid_session(receipt.get('session_id')):
        return None
    ids = [receipt[k] for k in ('message_id', 'reply_to_message_id') if valid_id(receipt.get(k))]
    if not ids:
        return None
    payload = json.dumps({'s': receipt['session_id'], 'i': ids, 't': int(time.time() if now is None else now)},
                         separators=(',', ':')).encode()
    ticket = encode(payload) + '.' + encode(mac(key, vm_id, payload))
    return ticket if len(ticket) <= 1200 else None


def verify_ticket(ticket, key, vm_id, now=None):
    if not key or not vm_id or not isinstance(ticket, str) or len(ticket) > 1200:
        raise ValueError('invalid receipt')
    if not re.fullmatch(r'[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+', ticket):
        raise ValueError('invalid receipt')
    p, signature = ticket.split('.')
    payload = decode(p)
    if not hmac.compare_digest(decode(signature), mac(key, vm_id, payload)):
        raise ValueError('invalid receipt')
    row = json.loads(payload)
    age = (time.time() if now is None else now) - row['t']
    if (not valid_session(row['s']) or not isinstance(row['i'], list) or not 1 <= len(row['i']) <= 2
            or not all(valid_id(i) for i in row['i']) or not 0 <= age <= MAX_AGE):
        raise ValueError('expired or invalid receipt')
    return row['s'], row['i']


def read_history_response(response, session_id, ids):
    """One newest canonical row; require explicit original-message lineage."""
    result = {'session_id': session_id, 'effect_verified': False}
    if not isinstance(response, dict) or response.get('ok') is not True:
        return 502, dict(result, state='history_unavailable')
    body = response.get('response')
    if not isinstance(body, dict) or body.get('ok') is not True:
        return 502, dict(result, state='history_unavailable')
    body = body.get('result')
    if not isinstance(body, dict):
        return 502, dict(result, state='history_unavailable')
    if 'chat_events' in body and 'messages' not in body:
        rows = body['chat_events']
        event_format = True
    elif 'messages' in body and 'chat_events' not in body:
        rows = body['messages']
        event_format = False
    else:
        return 502, dict(result, state='history_unavailable')
    if not isinstance(rows, list) or len(rows) > 1:
        return 502, dict(result, state='history_unavailable')
    if not rows or not isinstance(rows[0], dict):
        return 200, dict(result, state='history_unconfirmed')
    row = rows[0]
    payload = row.get('payload') if event_format else row
    if not isinstance(payload, dict):
        return 200, dict(result, state='history_unconfirmed')
    for scope in (body, row, payload):
        if 'session_id' in scope and scope['session_id'] != session_id:
            return 200, dict(result, state='history_unconfirmed')
    assistant = (row.get('event_name') == 'message.assistant' if event_format
                 else row.get('role') == 'assistant')
    if not assistant:
        return 200, dict(result, state='history_unconfirmed')
    parents = [scope[k] for scope in (row, payload) for k in ('reply_to_message_id', 'parent_message_id')
               if k in scope and scope[k] is not None]
    if not parents or not all(valid_id(p) and p in ids for p in parents):
        return 200, dict(result, state='history_unconfirmed')
    text = payload.get('display_text', payload.get('content', payload.get('text')))
    if not isinstance(text, str) or not text.strip():
        return 200, dict(result, state='history_unconfirmed')
    text = ''.join(c for c in text if c in '\n\t' or (ord(c) >= 32 and not 127 <= ord(c) <= 159
                                                   and not 0xD800 <= ord(c) <= 0xDFFF))
    if not text.strip():
        return 200, dict(result, state='history_unconfirmed')
    return 200, dict(result, state='history_reply_observed', reply=text[:1200], reply_truncated=len(text) > 1200)


async def query(session_id, ids, vm_id, report=False, *, expected_owner):
    # Official cli.py voice-call's non-registering transport, but read-only.
    # Read only the current account's existing SDK pairing. No sudo, re-pair,
    # refresh, credential export, default VM fallback, or permission changes.
    logging.disable(logging.CRITICAL)
    from musegadget import __version__, config, muse_api, server_hosts, tls
    from musegadget.link_client import DeviceDescription, LinkSession
    tls.client_context()
    pairing = config.load_json(config.PAIRING_FILE)
    if not hmac.compare_digest(pairing_binding(config, pairing), expected_owner):
        raise RuntimeError('pairing changed')
    owner = config.pairing_owner(pairing)

    def still_owned():
        return config.pairing_is(owner)

    def require_owner():
        if not still_owned():
            raise RuntimeError('pairing changed')

    require_owner()
    vms, status = await asyncio.to_thread(muse_api.fetch_vms_with_status, pairing['access_token'],
                                         muse_api.api_root(pairing.get('api_url_v2', '')))
    require_owner()
    session_id_of = muse_api.vm_session_id
    matches = [vm for vm in vms if session_id_of(vm) == vm_id] if status == 200 else []
    if len(matches) != 1:
        raise RuntimeError('exact VM unavailable')
    vm = matches[0]
    session = LinkSession(noise_host=server_hosts.noise_host(pairing.get('noise_host')),
                          vm_id=vm_id, vm_auth_token=vm['vm_auth_token'], app_id='hatch-web',
                          register_device=False,
                          device=DeviceDescription(pairing['node_id'], 'EDITH history', __version__, {}),
                          run_command=lambda *unused: {'ok': False, 'error': 'unsupported command'},
                          owner_guard=still_owned)
    stop = asyncio.Event()
    connection = asyncio.create_task(session.run(stop))
    try:
        await session.wait_transport_ready(8)
        require_owner()
        if report:
            from musegadget.noise import Header
            from report import read_report
            result = await asyncio.wait_for(read_report(session, session_id, Header), 5)
        else:
            path = '/chat/history?' + urlencode({'limit': 1, 'session_id': session_id})
            response = await session.request('GET', path, timeout=5)
            result = read_history_response(response, session_id, ids)
        require_owner()
        return result
    finally:
        stop.set()
        try:
            await asyncio.wait_for(connection, 1)
        except (Exception, asyncio.CancelledError):
            connection.cancel()


def main():
    # Called only by the bridge after verifying an authenticated receipt. stdin
    # avoids placing identifiers in process arguments. Parent enforces wall time.
    report = False
    try:
        row = json.loads(sys.stdin.read(4096))
        report = row.get('report') is True
        vm_id = os.environ.get('EDITH_MUSE_HISTORY_VM_ID', '')
        expected_owner = row.get('expected_owner')
        if (not isinstance(expected_owner, str) or not re.fullmatch(r'[0-9a-f]{64}', expected_owner)
                or not vm_id or not valid_session(row['session_id']) or not isinstance(row['ids'], list)
                or not 1 <= len(row['ids']) <= 2 or not all(valid_id(i) for i in row['ids'])):
            raise ValueError('invalid request')
        if report:
            status, payload = asyncio.run(query(row['session_id'], row['ids'], vm_id, report=True, expected_owner=expected_owner))
        else:
            status, payload = asyncio.run(query(row['session_id'], row['ids'], vm_id, expected_owner=expected_owner))
    except Exception:
        status, payload = 502, {'state': 'report_unavailable' if report else 'history_unavailable', 'effect_verified': False}
    print(json.dumps({'status': status, 'payload': payload}, ensure_ascii=False))


if __name__ == '__main__':
    main()

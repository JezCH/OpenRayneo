# SPDX-License-Identifier: Apache-2.0
"""Explicit single-report preview for an ACK-bound EDITH Muse side chat."""
import codecs
import hashlib
import hmac
import re
import uuid

MAX_BYTES = 4096
MAX_CHARS = 1000


def report_path(session_id):
    if not isinstance(session_id, str) or str(uuid.UUID(session_id)) != session_id:
        raise ValueError('invalid report session')
    return f'gadget-data/edith/{session_id}/report.md'


def report_key(history_key):
    # Existing history tickets do not authorize file reads, and vice versa.
    return hmac.new(history_key.encode(), b'edith-muse-report-v1', hashlib.sha256).hexdigest()


def report_message(message, session_id):
    return (message + '\n\n[EDITH approved report mode] Save the requested report as UTF-8 Markdown at '
            + report_path(session_id) + '. Create the parent directory if needed. '
            'Do not modify other files merely to deliver the report. Return a short summary in this chat.')


async def read_report(session, session_id, header_type):
    """Read only the fixed Markdown path. Never request an arbitrary file."""
    path = report_path(session_id)
    result = {'session_id': session_id, 'effect_verified': False}
    async with session.stream_http('GET', '/fs/raw/' + path, headers=[
            header_type('Range', f'bytes=0-{MAX_BYTES - 1}'),
            header_type('Accept-Encoding', 'identity')], max_buffer_bytes=65536) as stream:
        if stream.status == 404:
            return 200, dict(result, state='report_not_found')
        if stream.status not in (200, 206, 416):
            return 502, dict(result, state='report_unavailable')
        headers = {}
        for header in stream.headers:
            headers.setdefault(header.key.lower(), []).append(header.value)
        if headers.get('content-encoding', ['identity']) != ['identity']:
            return 502, dict(result, state='report_unavailable')
        if stream.status == 416:
            if headers.get('content-range') == ['bytes */0']:
                return 200, dict(result, state='report_empty')
            return 502, dict(result, state='report_unavailable')
        total = None
        if stream.status == 206:
            ranges = headers.get('content-range', [])
            match = re.fullmatch(r'bytes 0-([0-9]{1,15})/([0-9]{1,15})', ranges[0]) if len(ranges) == 1 else None
            if not match:
                return 502, dict(result, state='report_unavailable')
            end, total = map(int, match.groups())
            if total < 1 or end != min(MAX_BYTES, total) - 1:
                return 502, dict(result, state='report_unavailable')
        elif 'content-range' in headers:
            return 502, dict(result, state='report_unavailable')
        raw = bytearray()
        async for chunk in stream:
            if len(raw) + len(chunk) > MAX_BYTES:
                return 502, dict(result, state='report_unavailable')
            raw.extend(chunk)
        if total is not None and len(raw) != min(MAX_BYTES, total):
            return 502, dict(result, state='report_unavailable')
        total = len(raw) if total is None else total
        try:
            text = codecs.getincrementaldecoder('utf-8')().decode(raw, final=len(raw) == total)
        except UnicodeError:
            return 502, dict(result, state='report_unavailable')
        if any(c not in '\n\r\t' and (ord(c) < 32 or 127 <= ord(c) <= 159) for c in text):
            return 502, dict(result, state='report_unavailable')
        # A file may exist before Muse has written the report. Only classify a
        # fully observed blank file as empty; a bounded blank prefix is not proof.
        if len(raw) == total and not text.strip():
            return 200, dict(result, state='report_empty')
        return 200, dict(result, state='report_preview_observed', preview=text[:MAX_CHARS],
                         preview_truncated=len(raw) < total or len(text) > MAX_CHARS,
                         bytes_read=len(raw), reported_total_bytes=total)

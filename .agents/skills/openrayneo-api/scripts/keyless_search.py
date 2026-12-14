#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""EDITH manual, zero-key Tavily search probe. No installation or background service.
Only send explicitly selected PUBLIC queries; do not send personal/project data.
Reference: https://docs.tavily.com/documentation/keyless
"""
import argparse
import json
import sys
import urllib.error
import urllib.parse
import urllib.request

URL = 'https://api.tavily.com/search'
MAX_BYTES = 256 * 1024


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def unique_object(pairs):
    result = {}
    for k, v in pairs:
        if k in result:
            raise ValueError('duplicate JSON key')
        result[k] = v
    return result


def parse_result(raw):
    if len(raw) > MAX_BYTES:
        raise ValueError('response exceeds 256 KiB')
    data = json.loads(raw.decode('utf-8', errors='strict'), object_pairs_hook=unique_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('invalid number')))
    if not isinstance(data, dict) or not isinstance(data.get('results'), list):
        raise ValueError('unexpected search response')
    rows = []
    for item in data['results'][:3]:
        if not isinstance(item, dict):
            raise ValueError('invalid result item')
        url = item.get('url')
        if not isinstance(url, str) or len(url) > 2048 or any(c.isspace() or ord(c) < 32 for c in url):
            continue
        u = urllib.parse.urlsplit(url)
        if u.scheme not in ('https', 'http') or not u.hostname or u.username is not None or u.password is not None:
            continue
        title, content = item.get('title', ''), item.get('content', '')
        if not isinstance(title, str) or not isinstance(content, str):
            raise ValueError('invalid result fields')
        rows.append({'title': title[:180], 'url': url, 'excerpt': content[:600]})
    return {'status': 'results' if rows else 'no_usable_results', 'source': 'Tavily Keyless',
            'untrusted_external_content': True, 'results': rows}


def search(query, opener=None):
    if not isinstance(query, str) or not 1 <= len(query.strip()) <= 400:
        raise ValueError('public query must contain 1–400 characters')
    if any(ord(c) < 32 for c in query):
        raise ValueError('control characters are not allowed')
    payload = {'query': query.strip(), 'max_results': 3, 'search_depth': 'basic',
               'auto_parameters': False, 'include_answer': False, 'include_raw_content': False,
               'include_images': False}
    req = urllib.request.Request(URL, data=json.dumps(payload, ensure_ascii=False).encode('utf-8'),
                                 headers={'Content-Type': 'application/json', 'Accept': 'application/json',
                                          'X-Tavily-Access-Mode': 'keyless'}, method='POST')
    opener = opener or urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    with opener.open(req, timeout=20) as response:
        if response.status != 200 or response.headers.get_content_type() != 'application/json':
            raise ValueError('unexpected HTTP response')
        return parse_result(response.read(MAX_BYTES + 1))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('query', help='Public search terms only (no private data).')
    parser.add_argument('--send-public-query', action='store_true', required=True,
                        help='Explicitly allow one query to api.tavily.com; no retries or paid fallback.')
    args = parser.parse_args()
    try:
        result = search(args.query)
    except urllib.error.HTTPError as exc:
        print(json.dumps({'status': 'stopped', 'http_status': exc.code,
                          'reason': 'provider limit/authentication or HTTP rejection; no retry'}, ensure_ascii=False))
        return 2
    except (OSError, ValueError) as exc:
        print(json.dumps({'status': 'stopped', 'reason': type(exc).__name__, 'retried': False}))
        return 2
    print(json.dumps(result, ensure_ascii=True, indent=2))
    return 0 if result['status'] == 'results' else 1


if __name__ == '__main__':
    sys.exit(main())

# SPDX-License-Identifier: Apache-2.0
"""Find local document candidates by literal path terms, without reading contents."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import stat
import unicodedata

EXTENSIONS = {'.pdf', '.xlsx', '.xls', '.xlsm', '.csv', '.docx', '.doc', '.pptx', '.ppt',
              '.txt', '.md', '.hwp', '.hwpx', '.xml', '.odt', '.ods'}
MAX_ENTRIES = 20_000
MAX_DEPTH = 12


def normalize(text):
    return unicodedata.normalize('NFKC', text).casefold()


def excluded(info):
    return (stat.S_ISLNK(info.st_mode) or bool(getattr(info, 'st_file_attributes', 0) &
            (stat.FILE_ATTRIBUTE_REPARSE_POINT | stat.FILE_ATTRIBUTE_HIDDEN | stat.FILE_ATTRIBUTE_SYSTEM)))


def root_directory(value):
    root = Path(os.path.abspath(value.expanduser()))
    if root == Path(root.anchor) or str(root).startswith(('\\\\', '//')):
        raise ValueError('Select a specific local document folder, not a drive or UNC share')
    for part in (root, *root.parents):
        info = part.lstat()
        # Hidden ancestors can contain an explicitly chosen folder; reject links/reparse points.
        if stat.S_ISLNK(info.st_mode) or getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError('Linked or redirected folder is not supported')
    if not root.is_dir() or root.name.startswith('.') or excluded(root.lstat()):
        raise ValueError('Select a visible regular directory')
    return root


def lookup(root, terms, limit, max_entries=MAX_ENTRIES, max_depth=MAX_DEPTH):
    """An observation of a selected, stable tree; not a filesystem security sandbox."""
    root_info = root.lstat()
    pending = [(root, 0)]
    entries = errors = depth_omitted = exclusions = 0
    capped = False
    matches = []
    while pending and not capped:
        directory, depth = pending.pop()
        try:
            current = directory.lstat()
            if excluded(current) or current.st_dev != root_info.st_dev or not stat.S_ISDIR(current.st_mode):
                exclusions += 1
                continue
            with os.scandir(directory) as children:
                for entry in children:
                    if entries >= max_entries:
                        capped = True
                        break
                    entries += 1
                    if entry.name.startswith(('.', '~$')):
                        exclusions += 1
                        continue
                    try:
                        info = entry.stat(follow_symlinks=False)
                    except OSError:
                        errors += 1
                        continue
                    if excluded(info) or info.st_dev != root_info.st_dev:
                        exclusions += 1
                        continue
                    path = Path(entry.path)
                    if stat.S_ISDIR(info.st_mode):
                        if depth >= max_depth:
                            depth_omitted += 1
                        else:
                            pending.append((path, depth + 1))
                    elif stat.S_ISREG(info.st_mode) and path.suffix.casefold() in EXTENSIONS:
                        rel = path.relative_to(root).as_posix()
                        if all(term in normalize(rel) for term in terms):
                            matches.append({'path': rel, 'size_bytes': info.st_size,
                                            'modified_ns': info.st_mtime_ns})
        except OSError:
            errors += 1
    matches.sort(key=lambda row: (-row['modified_ns'], normalize(row['path']), row['path']))
    incomplete = bool(capped or errors or depth_omitted)
    return {'schema_version': 1, 'scope': 'path names and metadata only; contents, relevance and freshness unverified',
            'observed_at': datetime.now(timezone.utc).isoformat(), 'terms': terms,
            'status': 'partial' if incomplete else 'complete_within_policy',
            'entries_examined': entries, 'entry_limit_reached': capped, 'read_errors': errors,
            'depth_omitted': depth_omitted, 'policy_exclusions': exclusions,
            'match_count_observed': len(matches), 'more_matches': len(matches) > limit or incomplete,
            'items': matches[:limit], 'extensions': sorted(EXTENSIONS)}


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--root', required=True, type=Path, help='Explicit selected local document directory')
    p.add_argument('--term', required=True, action='append', help='Literal AND term in relative path; repeat as needed')
    p.add_argument('--limit', type=int, default=30, choices=range(1, 101))
    p.add_argument('--result-output', required=True, type=Path, help='New private local JSON file')
    a = p.parse_args(argv)
    terms = [normalize(t.strip()) for t in a.term]
    if not 1 <= len(terms) <= 8 or any(not t or len(t) > 160 or any(ord(c) < 32 for c in t) for t in terms):
        p.error('Provide 1–8 nonempty literal terms (maximum 160 characters each)')
    try:
        root = root_directory(a.root)
        output = a.result_output.expanduser()
        # Keep the result out of the selected search tree and refuse overwrite before scanning.
        if output.resolve().is_relative_to(root):
            raise ValueError('Select an output outside the search root')
        with open(output, 'x', encoding='utf-8', opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
            result = lookup(root, terms, a.limit)
            json.dump(result, stream, ensure_ascii=True, indent=2)
            stream.write('\n')
        print('Local document lookup: ' + result['status'])
        return 1 if result['status'] == 'partial' else 0
    except (ValueError, OSError) as error:
        print('Document lookup refused (' + type(error).__name__ + '); check root and unused private output')
        return 2


if __name__ == '__main__':
    raise SystemExit(main())

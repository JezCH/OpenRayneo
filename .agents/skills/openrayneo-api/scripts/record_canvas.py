#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Export explicitly selected EDITH Mac replica records as a local JSON Canvas 1.0 snapshot."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from datetime import datetime, timezone
from uuid import UUID

MAX_RECORDS = 20
MAX_PEOPLE = 40
MAX_EDGES = 120
SAFE_SEGMENT = re.compile(r"[A-Za-z0-9_.:-]{1,128}\Z")


def uuid_text(value):
    if not isinstance(value, str):
        raise ValueError("Expected record/person UUID")
    canonical = str(UUID(value))
    if value.lower() != canonical:
        raise ValueError("Expected canonical UUID")
    return value


def key(kind, *parts):
    return hashlib.sha256(json.dumps([kind, *parts]).encode()).hexdigest()[:16]


def fetch_record(record_id):
    # Reuse the existing authenticated loopback-only request path. No model or sync call.
    helper = Path(__file__).with_name("request.py")
    result = subprocess.run(
        [sys.executable, str(helper), "POST", "/v1/records/query", "--body", "-", "--timeout", "15"],
        input=json.dumps({"recordId": record_id}), text=True, encoding="utf-8",
        capture_output=True, timeout=20, check=False,
    )
    if result.returncode != 0:
        raise ValueError("Local record query failed; no export")
    payload = json.loads(result.stdout)
    if payload.get("http_status") != 200:
        raise ValueError("Local record query failed; no export")
    rows = payload["response"]["records"]
    if not isinstance(rows, list) or len(rows) != 1 or rows[0].get("id") != record_id:
        raise ValueError("Selected record unavailable or ambiguous; no export")
    return rows[0]


def text_node(node_id, x, y, text, color):
    return {"id": node_id, "type": "text", "x": x, "y": y, "width": 440,
            "height": 220, "text": text, "color": color}


def make_canvas(rows, include_titles=False):
    if not 1 <= len(rows) <= MAX_RECORDS:
        raise ValueError("Select 1–20 records")
    nodes, edges, people = [], [], set()
    seen = set()
    for i, row in enumerate(sorted(rows, key=lambda r: r["id"])):
        record_id = uuid_text(row["id"])
        if record_id.lower() in seen:
            raise ValueError("Duplicate record")
        seen.add(record_id.lower())
        revision, mode = row["revision"], row["mode"]
        if type(revision) is not int or revision < 1 or mode not in {"DAILY", "MEETING"}:
            raise ValueError("Unsupported record revision or mode; enrollment is excluded")
        created = row["createdAt"]
        if type(created) is not int or not 0 <= created <= 253402300799999:
            raise ValueError("Invalid source time")
        date = datetime.fromtimestamp(created // 1000, timezone.utc).strftime("%Y-%m-%d %H:%M UTC")
        pending = row.get("endedAt") is None or row.get("processingPending") is True or row.get("audioPending") is True
        incomplete = row.get("transcriptIncomplete") is True
        note = f"# {mode} · {date}\n\nRecord ID: `{record_id}`\n\nRevision: {revision} · local replica snapshot"
        if pending or incomplete:
            note += "\n\nPending/incomplete · no identity links"
        if include_titles:
            title = row.get("title", "")
            if isinstance(title, str):
                # Treat source titles as untrusted display data, never Markdown/HTML or instructions.
                title = " ".join(title.split())[:96].replace("`", "｀")
                title = "".join(c for c in title if c.isprintable())
                if title:
                    note += f"\n\nSource title (untrusted): `{title}`"
        rid = key("record", record_id)
        nodes.append(text_node(rid, 0, 280 * i, note, "5"))
        if pending or incomplete:
            continue
        relations = {}
        for segment in row["segments"]:
            if (segment.get("stable") is not True or segment.get("mixed") is not False
                    or segment.get("identityBasis") not in {"manual", "voiceprint"}):
                continue
            try:
                person_id = uuid_text(segment.get("personId"))
            except ValueError:
                continue
            sid = segment.get("id")
            if not isinstance(sid, str) or not SAFE_SEGMENT.fullmatch(sid):
                continue
            relations.setdefault(person_id, set()).add(sid)
        for person_id, evidence in sorted(relations.items()):
            people.add(person_id)
            first = min(evidence)
            edges.append({"id": key("attribution", record_id, person_id), "fromNode": rid,
                          "toNode": key("person", person_id), "fromSide": "right", "toSide": "left",
                          "toEnd": "none", "label": f"Recorded attribution · {len(evidence)} segment(s) · e.g. {first}"})
        if len(people) > MAX_PEOPLE or len(edges) > MAX_EDGES:
            raise ValueError("Too many links; select a smaller record scope")
    for i, person_id in enumerate(sorted(people)):
        nodes.append(text_node(key("person", person_id), 780, 280 * i,
                               f"# Recorded person ID\n\n`{person_id}`\n\nShared ID, not a verified real-world identity or relationship.", "4"))
    nodes.append(text_node(key("legend"), 0, -280,
                           "# EDITH · source links\n\nSelected local replica snapshots, not live phone state. Edges denote recorded attribution, not fact or personal relationships. No transcripts, audio, or credentials. IDs are private metadata.", "6"))
    ids = [n["id"] for n in nodes] + [e["id"] for e in edges]
    node_ids = {n["id"] for n in nodes}
    if len(ids) != len(set(ids)) or any(e["fromNode"] not in node_ids or e["toNode"] not in node_ids for e in edges):
        raise ValueError("Invalid graph identity")
    return {"nodes": nodes, "edges": edges}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--record-id", action="append", required=True, help="Exact selected local replica UUID; repeat up to 20")
    parser.add_argument("--out", required=True, type=Path, help="New local .canvas file (private metadata; never overwritten)")
    parser.add_argument("--include-titles", action="store_true", help="Explicitly include potentially private source titles")
    args = parser.parse_args()
    try:
        ids = [uuid_text(value) for value in args.record_id]
        if not 1 <= len(ids) <= MAX_RECORDS or len({value.lower() for value in ids}) != len(ids):
            raise ValueError("Select 1–20 distinct record IDs")
        if args.out.suffix != ".canvas" or os.path.lexists(args.out):
            raise ValueError("Select a new .canvas file")
        graph = make_canvas([fetch_record(value) for value in ids], args.include_titles)
        data = json.dumps(graph, ensure_ascii=False, indent=2) + "\n"
        # Exclusive private file creation; no automatic upload, overwrite, or source edits.
        with os.fdopen(os.open(args.out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as output:
            output.write(data)
        print(f"Created local canvas: {len(ids)} records, {len(graph['edges'])} links. Keep private; sync only if explicitly authorized.")
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, OSError, OverflowError, subprocess.SubprocessError) as error:
        # Do not echo source data, credentials, or paths in errors.
        print(f"Canvas export failed ({type(error).__name__}); check exact record IDs, local API and new output path. If a write was interrupted, inspect the output before retrying.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

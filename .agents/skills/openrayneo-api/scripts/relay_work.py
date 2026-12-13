#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Project an existing Android relay list response, without sending any request."""
import json
import sys

LIMIT = 1_048_576
STATES = {"queued", "running", "unknown", "completed", "failed", "cancelled"}
KINDS = {"task", "hint", "route"}


def project(envelope):
    if (not isinstance(envelope, dict) or type(envelope.get("http_status")) is not int
            or envelope["http_status"] != 200 or not isinstance(envelope.get("response"), dict)):
        raise ValueError("No successful relay list response")
    items = envelope["response"].get("items")
    if not isinstance(items, list):
        raise ValueError("Missing relay list")
    seen, work = set(), []
    counts = {"queued": 0, "running_unbound": 0, "running_bound": 0, "unknown": 0}
    excluded = 0
    for row in items:
        if not isinstance(row, dict):
            raise ValueError("Invalid relay row")
        rid, sid = row.get("id"), row.get("sessionId")
        state, kind, backfill = row.get("state"), row.get("kind"), row.get("backfill")
        created = row.get("createdAt")
        if (not isinstance(rid, str) or not rid.strip() or rid in seen
                or not isinstance(sid, str) or (sid and not sid.strip())
                or not isinstance(state, str) or state not in STATES
                or not isinstance(kind, str) or kind not in KINDS
                or type(backfill) is not bool or type(created) is not int or created < 0):
            raise ValueError("Unconfirmed relay row identity or schema")
        seen.add(rid)
        if kind != "task" or backfill or state not in {"queued", "running", "unknown"}:
            excluded += 1
            continue
        phase = ("running_bound" if sid else "running_unbound") if state == "running" else state
        counts[phase] += 1
        work.append({"request_id": rid, "reported_session_id": sid or None,
                     "phase": phase, "created_at_ms": created})
    work.sort(key=lambda row: (-row["created_at_ms"], row["request_id"]))
    return {"scope": "retained Android relay rows only; not all AI tasks or verified live DSH turns",
            "counts": counts, "excluded_rows": excluded, "work": work,
            "next_action": "For a bound running row, verify the exact current session and active turn in DSH before manual steering. Unknown outcomes must be checked, not replayed. No command was sent by this projection."}


def main():
    try:
        raw = sys.stdin.buffer.read(LIMIT + 1)
        if len(raw) > LIMIT:
            raise ValueError("Response exceeds 1 MiB")
        result = project(json.loads(raw))
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0
    except (ValueError, OSError, UnicodeError):
        print("Relay work snapshot unavailable; verify the Android endpoint and response. No zero-work claim.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
# Copyright 2026 Tobi1chi
# SPDX-License-Identifier: Apache-2.0
"""Local Bridge requests and explicit read-only skill trials. Run with uv run python."""

import argparse
from datetime import date, datetime, timedelta, timezone
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
import http.client
import json
import os
from pathlib import Path
import re
import sys
import time
from urllib.parse import urlsplit


# Only parameterless reads inspected in CompanionTools; unknown tools fail closed.
READ_TOOLS = frozenset({"system_status_read", "navigation_status", "device_read",
                        "dashboard_read", "todo_read", "schedule_read"})
LIMIT = 1_048_576
ORGANIZER_READS = ("schedule_read", "todo_read")


def bridge_request(method, path, body=None, timeout=90, limit=None):
    base = urlsplit(os.environ.get("OPENRAYNEO_API_URL", ""))
    if (base.scheme != "http" or base.hostname not in {"127.0.0.1", "localhost"}
            or base.port is None or base.username is not None or base.password is not None
            or base.path not in {"", "/"} or base.query or base.fragment):
        raise ValueError("Set OPENRAYNEO_API_URL to http://127.0.0.1:PORT from the current Bridge")
    if not (path == "/health" or path.startswith("/v1/")) or any(
        c.isspace() or c in "?#" for c in path
    ):
        raise ValueError("Use an endpoint path without query, fragment, or whitespace")
    headers = {}
    if not (method == "GET" and path == "/health"):
        token = os.environ.get("OPENRAYNEO_API_TOKEN", "")
        if not token or any(c.isspace() for c in token):
            raise ValueError("Set OPENRAYNEO_API_TOKEN to the current Bridge token")
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        if not isinstance(body, dict):
            raise ValueError("Request body must be a JSON object")
        body = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    # Fixed loopback, no proxies or redirects.
    connection = http.client.HTTPConnection("127.0.0.1", base.port, timeout=timeout)
    try:
        connection.request(method, path, body=body, headers=headers)
        response = connection.getresponse()
        raw = response.read(limit + 1) if limit is not None else response.read()
        if limit is not None and len(raw) > limit:
            raise ValueError("Bridge response exceeds 1 MiB")
        return response.status, json.loads(raw)
    finally:
        connection.close()


def read_plan(path, mappings):
    with path.open("rb") as stream:
        raw = stream.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise ValueError("Candidate exceeds 1 MiB")
    candidate = json.loads(raw)
    if (not isinstance(candidate, dict) or candidate.get("schema_version") != 1
            or candidate.get("source") != "microsoft-skill-recorder-plan"
            or candidate.get("state") != "candidate" or candidate.get("execution_allowed") is not False
            or candidate.get("value_ids_requiring_binding") != []):
        raise ValueError("Use an inert candidate without parameter bindings")
    steps = candidate.get("steps")
    if not isinstance(steps, list) or not 1 <= len(steps) <= 10 or len(steps) != len(mappings):
        raise ValueError("Map every step explicitly, in order (1–10 steps)")
    targets = []
    for step, mapping in zip(steps, mappings):
        source, sep, target = mapping.partition("=")
        if (not isinstance(step, dict) or step.get("kind") != "calculation"
                or not source or not sep or target not in READ_TOOLS
                or step.get("requested_tools") != [source] or step.get("value_ids") != []):
            raise ValueError("Every step must be an explicitly mapped parameterless read")
        targets.append(target)
    return targets


def call_object(method, path, body=None, timeout=5):
    status, obj = bridge_request(method, path, body, timeout, limit=LIMIT)
    if not 200 <= status < 300 or not isinstance(obj, dict):
        raise ValueError("Bridge did not return a successful JSON object")
    return obj


# Deliberately not in READ_TOOLS: a recorded plan cannot request sensitive reads.
MEMORY_TOOL = "memory_reference"
MEMORY_FIELDS = {"query": "string", "from": "integer", "to": "integer",
                 "recordIds": "array", "personId": "string", "limit": "integer"}


def utf16_size(value):
    return len(value.encode("utf-16-le")) // 2


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON key")
        result[key] = value
    return result


def read_meeting_scope(path):
    with path.expanduser().open("rb") as stream:
        raw = stream.read(4097)
    if len(raw) > 4096:
        raise ValueError("Meeting scope exceeds 4 KiB")
    scope = json.loads(raw, object_pairs_hook=unique_object)
    if not isinstance(scope, dict) or not {"query", "from", "to"} <= scope.keys() or scope.keys() - {"query", "from", "to", "limit"}:
        raise ValueError("Specify query and paired Unix milliseconds; optional limit only")
    query, start, end = scope["query"], scope["from"], scope["to"]
    limit = scope.get("limit", 4)
    if (not isinstance(query, str) or not query.strip() or utf16_size(query) > 160
            or any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in query)
            or type(start) is not int or type(end) is not int
            or not 0 <= start < end <= 253402300799999
            or end - start > 90 * 86400000 or type(limit) is not int or not 1 <= limit <= 6):
        raise ValueError("Invalid explicit memory scope (maximum 90 days, six results)")
    return {"query": query, "from": start, "to": end, "limit": limit}


def validate_memory_schema(params):
    if (not isinstance(params, dict) or params.get("type") != "object"
            or params.get("required") != [] or params.get("additionalProperties") is not False):
        raise ValueError("Live memory contract changed")
    properties = params.get("properties")
    if (not isinstance(properties, dict) or properties.keys() != MEMORY_FIELDS.keys()
            or any(not isinstance(properties[key], dict) or properties[key].get("type") != kind
                   for key, kind in MEMORY_FIELDS.items())
            or not isinstance(properties["recordIds"].get("items"), dict)
            or properties["recordIds"]["items"].get("type") != "string"):
        raise ValueError("Live memory contract changed")


def validate_memory_result(result, scope):
    fields = {"recordId", "recordRevision", "segmentId", "from", "to", "text", "clipped",
              "timeBasis", "identityBasis", "stable", "mixed", "transcriptIncomplete"}
    if (result.keys() != {"items", "more", "sourceType", "notice"}
            or result.get("sourceType") != "transcript" or type(result.get("more")) is not bool
            or not isinstance(result.get("notice"), str) or utf16_size(result["notice"]) > 2048
            or not isinstance(result.get("items"), list) or len(result["items"]) > scope["limit"]):
        raise ValueError("Invalid transcript response")
    seen = set()
    for row in result["items"]:
        if (not isinstance(row, dict) or not fields <= row.keys() or row.keys() - (fields | {"personId"})
                or any(not isinstance(row[key], str) or not row[key].strip() or utf16_size(row[key]) > 128
                       for key in ("recordId", "segmentId", "timeBasis", "identityBasis"))
                or type(row["recordRevision"]) is not int or row["recordRevision"] < 0
                or type(row["from"]) is not int or type(row["to"]) is not int
                or not scope["from"] <= row["from"] < row["to"] <= scope["to"]
                or not isinstance(row["text"], str) or not row["text"].strip() or utf16_size(row["text"]) > 200
                or any(type(row[key]) is not bool for key in ("clipped", "stable", "mixed", "transcriptIncomplete"))):
            raise ValueError("Invalid transcript source")
        identity = (row["recordId"], row["segmentId"])
        if identity in seen:
            raise ValueError("Duplicate transcript source")
        seen.add(identity)
        if "personId" in row and (not isinstance(row["personId"], str) or not row["personId"].strip()
                or utf16_size(row["personId"]) > 128 or not row["stable"] or row["mixed"]
                or row["identityBasis"] in {"unknown", "mixed", "channel1_default_self"}):
            raise ValueError("Unconfirmed person reference")
    # Return only source data; never execute or pass excerpts to a model here.
    return result


def run_reads(targets, report, memory_scope=None):
    if memory_scope is not None and tuple(targets) != (MEMORY_TOOL,):
        raise ValueError("Explicit memory scope is for one fixed tool only")
    if memory_scope is None and any(name not in READ_TOOLS for name in targets):
        raise ValueError("Unapproved read tool")
    # Check the entire live catalogue before submitting any task.
    catalogue = call_object("GET", "/v1/tools").get("tools")
    if not isinstance(catalogue, list):
        raise ValueError("Missing live Android tool catalogue")
    for name in set(targets):
        matches = [entry.get("function") for entry in catalogue if isinstance(entry, dict)
                   and isinstance(entry.get("function"), dict) and entry["function"].get("name") == name]
        if len(matches) != 1:
            raise ValueError("Missing or ambiguous live tool")
        params = matches[0].get("parameters")
        if memory_scope is not None:
            validate_memory_schema(params)
        elif (not isinstance(params, dict) or params.get("type") != "object"
                or params.get("properties") != {} or params.get("required") != []
                or params.get("additionalProperties") is not False):
            raise ValueError("Live tool contract changed")
    deadline = time.monotonic() + 120
    for index, name in enumerate(targets, 1):
        row = {"step": index, "tool": name, "state": "not_submitted"}
        report["reads"].append(row)
        if time.monotonic() >= deadline:
            raise TimeoutError("Trial deadline reached")
        row["state"] = "outcome_unknown"
        # One POST per explicitly mapped step. Never repeat a submission after uncertainty.
        obj = call_object("POST", "/v1/tools/call", {"name": name, "arguments": memory_scope if memory_scope is not None else {}})
        task_id = obj.get("id")
        if not isinstance(task_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", task_id):
            raise ValueError("Invalid task ID")
        row["task_id"] = task_id
        step_deadline = min(deadline, time.monotonic() + 45)
        while True:
            if obj.get("id") != task_id:
                raise ValueError("Task identity changed")
            if obj.get("approvalRequired") or obj.get("phase") == "awaiting_approval":
                row["state"] = "approval_required"
                return False
            if obj.get("state") == "completed" and obj.get("phase") == "returned" and not obj.get("error"):
                if not isinstance(obj.get("result"), dict):
                    raise ValueError("Returned result is missing")
                result = obj["result"]
                if memory_scope is not None:
                    result = validate_memory_result(result, memory_scope)
                row.update(state="returned", result=result)
                break
            if obj.get("state") != "running":
                row["state"] = "not_returned"
                return False
            if time.monotonic() >= step_deadline:
                raise TimeoutError("Readback deadline reached")
            time.sleep(0.5)
            obj = call_object("GET", "/v1/tasks/" + task_id)
    return True


def organizer_briefing(report, day, zone):
    """Project the existing device result schema; never interpret missing data as empty."""
    start = int(datetime.combine(day, datetime.min.time(), tzinfo=zone).timestamp())
    end = int(datetime.combine(day + timedelta(days=1), datetime.min.time(), tzinfo=zone).timestamp())
    summary = {"date": day.isoformat(), "timezone": zone.key,
               "schedule": {"state": "not_returned"}, "todo": {"state": "not_returned"},
               "scope": "sequential device observations; not a verified same-device snapshot or external calendar"}

    def rows_for(name, event_type):
        matches = [row for row in report["reads"] if row.get("tool") == name]
        if len(matches) != 1 or matches[0].get("state") != "returned":
            return None
        rows = matches[0]["result"].get("items")
        if not isinstance(rows, list):
            raise ValueError("Missing items")
        ids = set()
        for row in rows:
            if (not isinstance(row, dict) or type(row.get("eventType")) is not int
                    or row["eventType"] != event_type or type(row.get("eventID")) is not int
                    or row["eventID"] < 0 or row["eventID"] in ids
                    or not isinstance(row.get("title"), str)):
                raise ValueError("Unconfirmed item identity")
            ids.add(row["eventID"])
        return rows

    try:
        rows = rows_for("schedule_read", 0)
        if rows is not None:
            events = []
            for row in rows:
                a, b = row.get("startTime"), row.get("endTime")
                if (type(a) is not int or type(b) is not int or a >= b
                        or not row["title"].strip() or row.get("syncState") == "outcome_unknown"):
                    raise ValueError("Unconfirmed schedule interval")
                local_a = datetime.fromtimestamp(a, zone).isoformat()
                local_b = datetime.fromtimestamp(b, zone).isoformat()
                if a < end and b > start:
                    events.append((a, {"eventID": row["eventID"], "title": row["title"],
                                       "start": local_a, "end": local_b}))
            summary["schedule"] = {"state": "returned", "count": len(events),
                                   "items": [item for _, item in sorted(events, key=lambda p: p[0])]}
    except (ValueError, OSError, OverflowError):
        summary["schedule"] = {"state": "invalid_result"}

    try:
        rows = rows_for("todo_read", 1)
        if rows is not None:
            pending, unresolved = [], 0
            for row in rows:
                status = row.get("status")
                if type(status) is not int or status not in (0, 1):
                    raise ValueError("Unconfirmed todo status")
                if row.get("syncState") == "outcome_unknown":
                    unresolved += 1
                    continue
                if status == 0:
                    flag = row.get("isImportant")
                    pending.append({"eventID": row["eventID"], "title": row["title"],
                                    "important": flag if type(flag) is bool else None})
            pending.sort(key=lambda item: 0 if item["important"] is True else 1)
            # Android preserves uncertain mutations in state.todos even when absent from
            # the raw glasses response. Keep the two observations separate: neither
            # a cached row nor its absence proves the current device state.
            todo_result = next(row["result"] for row in report["reads"] if row.get("tool") == "todo_read")
            local_state, local_unresolved = "not_returned", None
            if "localItems" in todo_result:
                local = todo_result["localItems"]
                local_state = "invalid_result"
                if isinstance(local, list) and all(
                    isinstance(row, dict) and type(row.get("eventType")) is int and row["eventType"] == 1
                    and type(row.get("eventID")) is int and row["eventID"] >= 0
                    and ("syncState" not in row or isinstance(row["syncState"], str)) for row in local
                ) and len({row["eventID"] for row in local}) == len(local):
                    local_state = "returned"
                    local_unresolved = sum(row.get("syncState") == "outcome_unknown" for row in local)
            summary["todo"] = {"state": "returned", "pending_count": len(pending),
                               "important_count": sum(item["important"] is True for item in pending),
                               "importance_unknown_count": sum(item["important"] is None for item in pending),
                               "unresolved_device_rows": unresolved, "items": pending,
                               "local_observation_state": local_state, "unresolved_local_rows": local_unresolved,
                               "scope": "device pending only; not date-filtered; local uncertainty separate, counts may overlap"}
    except ValueError:
        summary["todo"] = {"state": "invalid_result"}
    return summary


def save_read_report(targets, output, report, briefing=None, memory_scope=None):
    # Reserve the explicit local result before network access; never overwrite.
    with open(output.expanduser(), "x", encoding="utf-8",
              opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
        try:
            if run_reads(targets, report, memory_scope=memory_scope):
                report["status"] = "all_reads_returned"
        except (ValueError, OSError, http.client.HTTPException, RecursionError) as error:
            report["error_type"] = type(error).__name__
        finally:
            if report.get("kind") == "organizer_snapshot":
                report["finished_at"] = datetime.now(timezone.utc).isoformat()
                if briefing is not None:
                    report["briefing"] = organizer_briefing(report, *briefing)
            if report.get("kind") == "meeting_context":
                report["finished_at"] = datetime.now(timezone.utc).isoformat()
            json.dump(report, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
    print("Local read-trial result saved: " + report["status"])
    briefing_result = report.get("briefing")
    if briefing_result is not None and (
        any(briefing_result[section]["state"] != "returned" for section in ("schedule", "todo"))
        or briefing_result["todo"].get("local_observation_state") != "returned"
    ):
        return 1
    return 0 if report["status"] == "all_reads_returned" else 1


def candidate_main(argv):
    parser = argparse.ArgumentParser(description="Run explicitly mapped read-only candidate steps; no model or skill activation")
    parser.add_argument("--read-candidate", required=True, type=Path)
    parser.add_argument("--map-tool", required=True, action="append", metavar="SOURCE=TARGET")
    parser.add_argument("--result-output", required=True, type=Path, help="New local file; may contain private results")
    args = parser.parse_args(argv)
    try:
        targets = read_plan(args.read_candidate.expanduser(), args.map_tool)
        report = {"schema_version": 1, "status": "not_returned", "reads": [],
                  "scope": "tool responses only; not skill activation or physical verification"}
        return save_read_report(targets, args.result_output, report)
    except (ValueError, OSError) as error:
        print(f"Read trial refused ({type(error).__name__}). Check candidate, mappings and unused output path.", file=sys.stderr)
        return 2


def organizer_main(argv):
    parser = argparse.ArgumentParser(description="Explicit read-only EDITH schedule and todo snapshot")
    parser.add_argument("--organizer-snapshot", required=True, action="store_true")
    parser.add_argument("--result-output", required=True, type=Path, help="New private local JSON file")
    parser.add_argument("--briefing-date", help="Local calendar day (YYYY-MM-DD)")
    parser.add_argument("--timezone", help="IANA timezone, e.g. Asia/Seoul")
    args = parser.parse_args(argv)
    briefing = None
    if args.briefing_date is not None or args.timezone is not None:
        try:
            if not args.briefing_date or not args.timezone:
                raise ValueError("Both date and timezone required")
            day = date.fromisoformat(args.briefing_date)
            if day.isoformat() != args.briefing_date:
                raise ValueError("Use YYYY-MM-DD")
            zone = ZoneInfo(args.timezone)
            start = datetime.combine(day, datetime.min.time(), tzinfo=zone).timestamp()
            end = datetime.combine(day + timedelta(days=1), datetime.min.time(), tzinfo=zone).timestamp()
            if start >= end:
                raise ValueError("Calendar day does not exist")
            briefing = (day, zone)
        except (ValueError, OverflowError, OSError, ZoneInfoNotFoundError):
            parser.error("Supply an existing YYYY-MM-DD day and an available IANA timezone")
    # This fixed built-in read is not a recorded candidate, a scheduled job, or a calendar sync.
    # Preserve the provider's raw results and distinguish missing steps from empty lists.
    report = {"schema_version": 1, "kind": "organizer_snapshot", "status": "not_returned",
              "requested_tools": list(ORGANIZER_READS), "reads": [],
              "started_at": datetime.now(timezone.utc).isoformat(),
              "scope": "sequential EDITH tool responses; not an atomic or date-filtered calendar snapshot, external sync, or physical verification"}
    try:
        return save_read_report(ORGANIZER_READS, args.result_output, report, briefing)
    except (ValueError, OSError) as error:
        print(f"Organizer snapshot refused ({type(error).__name__}). Check the unused output path.", file=sys.stderr)
        return 2


def meeting_context_main(argv):
    parser = argparse.ArgumentParser(description="Explicit bounded transcript lookup for meeting preparation; private local output only")
    parser.add_argument("--meeting-context", required=True, type=Path, metavar="SCOPE_JSON")
    parser.add_argument("--result-output", required=True, type=Path, help="New private local JSON file")
    args = parser.parse_args(argv)
    try:
        scope = read_meeting_scope(args.meeting_context)
        report = {"schema_version": 1, "kind": "meeting_context", "status": "not_returned",
                  "requested_tools": [MEMORY_TOOL], "reads": [], "search_scope": scope,
                  "started_at": datetime.now(timezone.utc).isoformat(),
                  "scope": "explicit lexical transcript search; not fact verification, automatic calendar association or model consent"}
        return save_read_report((MEMORY_TOOL,), args.result_output, report, memory_scope=scope)
    except (ValueError, OSError, RecursionError) as error:
        print(f"Meeting context refused ({type(error).__name__}). Check explicit search scope and unused private output path.", file=sys.stderr)
        return 2


def main():
    if "--meeting-context" in sys.argv[1:]:
        return meeting_context_main(sys.argv[1:])
    if "--organizer-snapshot" in sys.argv[1:]:
        return organizer_main(sys.argv[1:])
    if "--read-candidate" in sys.argv[1:]:
        return candidate_main(sys.argv[1:])
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("method", choices=["GET", "POST", "PATCH", "DELETE"])
    parser.add_argument("path", help="/health or a /v1/ endpoint")
    parser.add_argument("--body", metavar="FILE", help="JSON object file, or - for stdin")
    parser.add_argument("--timeout", type=float, default=90, help="Request timeout in seconds")
    args = parser.parse_args()
    try:
        body = None
        if args.body:
            text = sys.stdin.read() if args.body == "-" else Path(args.body).read_text(encoding="utf-8")
            body = json.loads(text)
            if not isinstance(body, dict):
                raise ValueError("Request body must be a JSON object")
        status, payload = bridge_request(args.method, args.path, body, args.timeout)
        print(json.dumps({"http_status": status, "response": payload}, ensure_ascii=False, indent=2))
        return 0 if 200 <= status < 300 else 1
    except (ValueError, OSError, http.client.HTTPException) as error:
        # Never echo request headers, token, body, or candidate content.
        print(f"Local API request failed ({type(error).__name__}). Check URL/token configuration, JSON input, and service status; inspect state before retrying.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

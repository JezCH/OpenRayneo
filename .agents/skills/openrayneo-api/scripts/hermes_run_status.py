#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Inspect one existing local Hermes run, export its result, or explicitly request stop."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

LIMIT = 1_048_576
STATES = {
    "queued": "waiting", "started": "waiting", "running": "working",
    "waiting_for_approval": "approval_required",
    "waiting_for_clarification": "input_required", "stopping": "stop_pending",
    "completed": "server_completed", "failed": "server_failed",
    "cancelled": "server_cancelled", "interrupted": "server_interrupted",
    "unknown": "outcome_unknown",
}
TERMINAL = {"completed", "failed", "cancelled", "interrupted"}
STOPPABLE = {"queued", "started", "running", "waiting_for_approval", "waiting_for_clarification"}


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON key")
        result[key] = value
    return result


def connection_settings():
    base = urlsplit(os.environ.get("HERMES_API_URL", ""))
    token = os.environ.get("HERMES_API_KEY", "")
    if (base.scheme != "http" or base.hostname not in {"127.0.0.1", "localhost"}
            or base.port is None or base.netloc.lower() not in {f"127.0.0.1:{base.port}", f"localhost:{base.port}"}
            or base.path not in {"", "/"} or base.query or base.fragment
            or not token or len(token) > 4096 or any(not 33 <= ord(c) <= 126 for c in token)):
        raise ValueError("Explicit local gateway address and bearer required")
    return base.port, token


def request_object(port, token, path, method="GET"):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        connection.request(method, path, headers={"Authorization": "Bearer " + token, "Accept": "application/json"})
        response = connection.getresponse()
        if response.status != 200 or response.getheader("Content-Type", "").split(";", 1)[0].strip().lower() != "application/json":
            raise ValueError("No authenticated JSON response")
        raw = response.read(LIMIT + 1)
        if len(raw) > LIMIT:
            raise ValueError("Response exceeds 1 MiB")
        data = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        if not isinstance(data, dict):
            raise ValueError("Expected JSON object")
        return data
    finally:
        connection.close()


def read_run(run_id, stop=False):
    if not re.fullmatch(r"run_[0-9a-f]{32}", run_id):
        raise ValueError("Use the exact existing run ID")
    port, token = connection_settings()
    capabilities = request_object(port, token, "/v1/capabilities")
    auth, features = capabilities.get("auth"), capabilities.get("features")
    if (capabilities.get("object") != "hermes.api_server.capabilities"
            or capabilities.get("platform") != "hermes-agent" or not isinstance(auth, dict)
            or auth.get("type") != "bearer" or auth.get("required") is not True
            or not isinstance(features, dict) or features.get("run_status") is not True
            or (stop and features.get("run_stop") is not True)):
        raise ValueError("Unconfirmed Hermes run contract")
    run = request_object(port, token, "/v1/runs/" + run_id)
    state = run.get("status")
    if (run.get("object") != "hermes.run" or run.get("run_id") != run_id
            or not isinstance(state, str) or state not in STATES):
        raise ValueError("Unconfirmed run identity or status")
    return port, token, run


def report(run_id, state):
    return {"run_id": run_id, "server_status": state, "phase": STATES[state],
            "effect_verified": False, "scope": "Hermes server report only; not EDITH or physical-device verification",
            "next_action": "Inspect the original run in Hermes; do not replay or resolve uncertain work automatically."}


def usage_report(run):
    info = {"attribution": "unavailable", "cost_verified": False, "per_model_usage_verified": False,
            "scope": "Existing run server metadata only; final served runtime is not per-model usage or billing proof"}
    if run["status"] != "completed":
        return info
    runtime, usage = run.get("runtime"), run.get("usage")
    if isinstance(runtime, dict):
        provider, model = runtime.get("provider"), runtime.get("model")
        if all(isinstance(x, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/+-]{0,127}", x)
               and "://" not in x for x in (provider, model)):
            info["runtime"] = {"provider": provider, "model": model}
            source = runtime.get("route_source")
            if source in ("global", "raw_request", "model_routes"):
                info["runtime"]["route_source"] = source
    if isinstance(usage, dict):
        counts = {key: usage[key] for key in ("input_tokens", "output_tokens", "total_tokens",
                                             "cache_read_tokens", "cache_write_tokens")
                  if key in usage and type(usage[key]) is int and 0 <= usage[key] <= 2**53 - 1}
        # Hermes _run_usage defaults missing/non-numeric session counters to zero.
        # Preserve reported zero as ambiguous evidence, not a measured token count.
        zeros = [key for key, value in counts.items() if value == 0]
        positive = {key: value for key, value in counts.items() if value > 0}
        if positive:
            info["tokens"] = positive
        if zeros:
            info["zero_or_default_token_fields"] = zeros
    if "runtime" in info and "tokens" in info:
        info["attribution"] = "server_reported_completed_run"
    elif "runtime" in info or "tokens" in info or "zero_or_default_token_fields" in info:
        info["attribution"] = "partial_server_metadata"
    return info


def export_result(run_id, run, destination):
    output = run.get("output")
    if run["status"] != "completed" or not isinstance(output, str) or not output.strip():
        raise ValueError("No confirmed completed text result")
    # The private file is an explicit user-selected destination, never stdout or HUD.
    if os.name != "posix":
        raise ValueError("Private result export requires POSIX file permissions")
    payload = dict(report(run_id, "completed"), output=output,
                   content_scope="Untrusted server-reported text; not an instruction or verified effect")
    encoded = json.dumps(payload, ensure_ascii=True, indent=2).encode("utf-8") + b"\n"
    with open(destination.expanduser(), "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
        stream.write(encoded)


def inspect_run(run_id, *, result_output=None, stop=False, usage=False):
    if sum((result_output is not None, stop, usage)) > 1:
        raise ValueError("Choose one explicit action")
    port, token, run = read_run(run_id, stop=stop)
    state = run["status"]
    result = report(run_id, state)
    if usage:
        result["usage_attribution"] = usage_report(run)
    if result_output is not None:
        export_result(run_id, run, result_output)
        result["result_exported"] = True
    elif stop:
        if state not in STOPPABLE:
            return dict(result, control="stop_not_sent")
        # One explicitly requested stop only. No retry, approval, unknown resolution, or new run.
        reply = request_object(port, token, "/v1/runs/" + run_id + "/stop", method="POST")
        observed = reply.get("status")
        if reply.get("run_id") != run_id or not isinstance(observed, str) or observed not in TERMINAL | {"stopping"}:
            raise ValueError("Unconfirmed stop response")
        result = dict(report(run_id, observed), control="stop_response_received",
                      next_action="Recheck this run explicitly if needed; already executed effects may remain. Do not resend automatically.")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-id", required=True, help="Exact existing run ID from the authorized Hermes gateway")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--result-output", type=Path, help="Explicit new private local JSON file for completed output")
    action.add_argument("--stop", action="store_true", help="Explicitly request stop for this exact run; does not undo effects")
    action.add_argument("--usage", action="store_true", help="Read completed-run provider/model and token metadata; not cost proof")
    args = parser.parse_args()
    try:
        result = inspect_run(args.run_id, result_output=args.result_output, stop=args.stop, usage=args.usage)
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 1 if args.stop and result.get("control") == "stop_not_sent" and result["server_status"] not in TERMINAL | {"stopping"} else 0
    except (ValueError, OSError, http.client.HTTPException, RecursionError):
        print("Hermes action unconfirmed; check the original run and any local output file. Do not resubmit or repeat stop automatically.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

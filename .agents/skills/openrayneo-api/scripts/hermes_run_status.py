#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read one explicitly selected Hermes run on an existing local gateway; no inference."""
import argparse
import http.client
import json
import os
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


def get_object(port, token, path):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        connection.request("GET", path, headers={"Authorization": "Bearer " + token, "Accept": "application/json"})
        response = connection.getresponse()
        if response.status != 200 or response.getheader("Content-Type", "").split(";", 1)[0].strip().lower() != "application/json":
            raise ValueError("No authenticated JSON status response")
        raw = response.read(LIMIT + 1)
        if len(raw) > LIMIT:
            raise ValueError("Response exceeds 1 MiB")
        data = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        if not isinstance(data, dict):
            raise ValueError("Expected JSON object")
        return data
    finally:
        connection.close()


def inspect_run(run_id):
    if not re.fullmatch(r"run_[0-9a-f]{32}", run_id):
        raise ValueError("Use the exact existing run ID")
    port, token = connection_settings()
    capabilities = get_object(port, token, "/v1/capabilities")
    auth, features = capabilities.get("auth"), capabilities.get("features")
    if (capabilities.get("object") != "hermes.api_server.capabilities"
            or capabilities.get("platform") != "hermes-agent" or not isinstance(auth, dict)
            or auth.get("type") != "bearer" or auth.get("required") is not True
            or not isinstance(features, dict) or features.get("run_status") is not True):
        raise ValueError("Unconfirmed Hermes run-status contract")
    run = get_object(port, token, "/v1/runs/" + run_id)
    state = run.get("status")
    if (run.get("object") != "hermes.run" or run.get("run_id") != run_id
            or not isinstance(state, str) or state not in STATES):
        raise ValueError("Unconfirmed run identity or status")
    # Never emit output, tool previews, approval prompts, credentials or session history.
    return {"run_id": run_id, "server_status": state, "phase": STATES[state],
            "effect_verified": False, "scope": "Hermes server report only; not EDITH or physical-device verification",
            "next_action": "Inspect the original run in Hermes; do not replay or resolve uncertain work automatically."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-id", required=True, help="Exact existing run ID from the authorized Hermes gateway")
    args = parser.parse_args()
    try:
        print(json.dumps(inspect_run(args.run_id), ensure_ascii=False, indent=2))
        return 0  # Observation succeeded, NOT the run or its effects.
    except (ValueError, OSError, http.client.HTTPException, RecursionError):
        print("Hermes status unconfirmed; verify the original local gateway and run. Do not resubmit.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

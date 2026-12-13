#!/usr/bin/env -S uv run python
# Copyright 2026 Tobi1chi
# SPDX-License-Identifier: Apache-2.0
"""Run a local authenticated Codex endpoint for OpenRayneo Android."""
import argparse
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import subprocess
import sys



def recorded_skill_candidate(source):
    """Import a reviewed-format Skill Recorder plan as inert, local candidate data."""
    with source.open("rb") as stream:
        raw = stream.read(1_048_577)
    if len(raw) > 1_048_576:
        raise ValueError("Recorded plan exceeds 1 MiB")
    data = json.loads(raw)
    if not isinstance(data, dict):
        raise ValueError("Expected a plan or version-1 skill.json object")
    plan = data.get("plan") if data.get("version") == 1 else data
    if not isinstance(plan, dict):
        raise ValueError("A structured plan is required; raw skill instructions are not accepted")
    def text(value, limit, required=True):
        if not isinstance(value, str) or len(value) > limit or (required and not value.strip()):
            raise ValueError("Invalid plan text")
        return value
    name = text(plan.get("name"), 60)
    if not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", name):
        raise ValueError("Invalid normalized skill name")
    values = plan.get("values")
    if not isinstance(values, list) or len(values) > 100:
        raise ValueError("Expected current structured values array")
    ids = []
    for value in values:
        if not isinstance(value, dict):
            raise ValueError("Invalid value definition")
        key = value.get("id")
        if not isinstance(key, str) or not re.fullmatch(r"[a-z0-9_]{1,40}", key) or key in ids:
            raise ValueError("Invalid or duplicate value ID")
        ids.append(key)
    steps = plan.get("steps")
    if not isinstance(steps, list) or not 1 <= len(steps) <= 100:
        raise ValueError("Expected 1–100 structured steps")
    ordered = []
    for step in steps:
        if not isinstance(step, dict) or step.get("kind") not in ("calculation", "action"):
            raise ValueError("Every step must declare calculation or action")
        description = text(step.get("text"), 4000)
        title = text(step.get("title", ""), 200, required=False)
        tools = step.get("tools", [])
        if not isinstance(tools, list) or len(tools) > 32:
            raise ValueError("Invalid requested tools array")
        tools = [text(tool, 200) for tool in tools]
        refs = list(dict.fromkeys(re.findall(r"\{\{\s*([a-z0-9_]+)\s*\}\}", title + "\n" + description, re.I)))
        if any(ref.lower() not in ids for ref in refs):
            raise ValueError("Step references an undeclared value")
        ordered.append({"kind": step["kind"], "title": title, "text": description,
                        "requested_tools": tools, "value_ids": [ref.lower() for ref in refs]})
    # Never import literal values, generated instructions, claimed approvals or allowed-tools.
    # Step text is still untrusted and may contain private information: keep the candidate local.
    return {"schema_version": 1, "state": "candidate", "execution_allowed": False,
            "source": "microsoft-skill-recorder-plan", "name": name,
            "value_ids_requiring_binding": ids, "steps": ordered,
            "requires": ["local privacy review", "current tool and permission mapping",
                         "approved parameter bindings", "test and independent effect readback",
                         "existing EDITH approval and receipt boundary"]}


def save_recorded_skill_candidate(source, destination):
    candidate = recorded_skill_candidate(source)
    payload = json.dumps(candidate, ensure_ascii=False, indent=2) + "\n"
    # Explicit destination, exclusive creation: no installation, activation or overwrite.
    with open(destination, "x", encoding="utf-8",
              opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
        stream.write(payload)


def main():
    if any(arg == "--reconcile-candidate" or arg.startswith("--reconcile-candidate=") for arg in sys.argv[1:]):
        from recorded_csv_reconcile import main as reconcile_main
        raise SystemExit(reconcile_main(sys.argv[1:]))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, default=Path.cwd())
    parser.add_argument("--port", type=int, default=4500)
    parser.add_argument("--config-dir", type=Path, default=Path.home() / ".config" / "openrayneo")
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--phone-config", type=Path, help="Write an import file; contains a device access token")
    parser.add_argument("--recorded-plan", type=Path, help="Local Skill Recorder plan JSON or skill.json; no model call")
    parser.add_argument("--candidate-output", type=Path, help="New local JSON file; not an installed skill (review for sensitive text)")
    args = parser.parse_args()
    if args.recorded_plan is not None or args.candidate_output is not None:
        if args.recorded_plan is None or args.candidate_output is None or args.prepare_only or args.phone_config:
            parser.error("Use --recorded-plan and --candidate-output together, separately from server setup")
        try:
            save_recorded_skill_candidate(args.recorded_plan.expanduser(), args.candidate_output.expanduser())
        except (OSError, ValueError, UnicodeError):
            parser.error("Could not import plan: check current schema, input readability and unused output path")
        print("Local candidate saved; review private text, tool mapping and evidence. No skill activated.")
        return
    workspace = args.workspace.expanduser().resolve(strict=True)
    if not workspace.is_dir() or not 1024 <= args.port <= 65535:
        parser.error("Use a workspace directory and a port between 1024 and 65535")
    executable = shutil.which("codex")
    if executable is None:
        parser.error("Install Codex CLI and sign in on this computer first")
    config = args.config_dir.expanduser().resolve()
    config.mkdir(parents=True, exist_ok=True, mode=0o700)
    token_file = config / "phone-token"
    if not token_file.exists():
        with open(token_file, "x", opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
            stream.write(secrets.token_urlsafe(32))
    token_file.chmod(0o600)
    if args.phone_config:
        export = args.phone_config.expanduser().resolve()
        export.parent.mkdir(parents=True, exist_ok=True)
        data = {"codexUrl": f"ws://127.0.0.1:{args.port}", "codexToken": token_file.read_text().strip(), "codexCwd": str(workspace)}
        with open(export, "w", opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
            json.dump(data, stream, ensure_ascii=False, indent=2)
        export.chmod(0o600)
        print(f"Phone import file: {export}", flush=True)
    print(f"Endpoint: ws://127.0.0.1:{args.port}; workspace: {workspace}", flush=True)
    print(f"USB forwarding: adb reverse tcp:{args.port} tcp:{args.port}", flush=True)
    if args.prepare_only:
        return
    command = [executable, "app-server", "--listen", f"ws://127.0.0.1:{args.port}",
               "--ws-auth", "capability-token", "--ws-token-file", str(token_file),
               "-c", 'approval_policy="on-request"', "-c", 'sandbox_mode="workspace-write"']
    process = subprocess.Popen(command, cwd=workspace)
    try:
        raise SystemExit(process.wait())
    except KeyboardInterrupt:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


if __name__ == "__main__":
    main()

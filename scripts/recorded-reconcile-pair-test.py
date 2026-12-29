#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline regression test for recorded_csv_reconcile.pair whitespace handling.

Run: python3 scripts/recorded-reconcile-pair-test.py
"""
import importlib.util
import json
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("recorded_csv_reconcile", HERE / "recorded_csv_reconcile.py")
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

checks = 0

def ok(condition, label):
    global checks
    checks += 1
    if not condition:
        raise AssertionError(label)

ok(mod.pair("id=ID") == ("id", "ID"), "unspaced mapping unchanged")
ok(mod.pair(" id = ID ") == ("id", "ID"), "spaces around = and edges are stripped")
ok(mod.pair("src=/tmp/a b.csv") == ("src", "/tmp/a b.csv"), "internal path space preserved")
for bad in ("idID", " = ID", "id = ", "   "):
    try:
        mod.pair(bad)
    except mod.ReconcileError:
        ok(True, "rejects " + repr(bad))
    else:
        ok(False, "rejects " + repr(bad))

with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    (root / "candidate.json").write_text(json.dumps({
        "schema_version": 1, "source": "microsoft-skill-recorder-plan", "state": "candidate",
        "execution_allowed": False, "value_ids_requiring_binding": ["src", "dst"],
        "steps": [{"kind": "calculation", "requested_tools": ["recorder"], "value_ids": ["src", "dst"]}],
    }), encoding="utf-8")
    (root / "expected.csv").write_text("id,amount\na,100\nb,200\n", encoding="utf-8")
    (root / "actual.csv").write_text("ID,amount\na,100\nb,200\n", encoding="utf-8")
    out = root / "result.json"
    code = mod.main([
        "--reconcile-candidate", str(root / "candidate.json"),
        "--map-tool", " recorder = csv_reconcile ",
        "--expected", f" src = {root / 'expected.csv'} ",
        "--actual", f" dst = {root / 'actual.csv'} ",
        "--key", " id = ID ",
        "--amount", " amount = amount ",
        "--scale", "0",
        "--result-output", str(out),
    ])
    ok(code == 0, "spaced end-to-end reconciliation exits 0")
    ok(json.loads(out.read_text(encoding="utf-8"))["status"] == "matched", "spaced trial reports matched")

print(f"RECONCILE_PAIR_TEST_OK checks={checks}")

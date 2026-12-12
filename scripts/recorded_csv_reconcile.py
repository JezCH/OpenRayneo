# SPDX-License-Identifier: Apache-2.0
"""Explicit local CSV reconciliation trial for an inert EDITH skill candidate."""
import argparse
import csv
import io
import json
import os
from pathlib import Path
import re
import stat

MAX_BYTES = 16 * 1024 * 1024
MAX_ROWS = 100_000


class ReconcileError(ValueError):
    """Safe diagnostic: only fixed messages and logical record numbers."""


def local_bytes(path, limit):
    if not stat.S_ISREG(path.stat().st_mode):
        raise ReconcileError("Expected a regular local file")
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(limit + 1)
        after = os.fstat(stream.fileno())
    if len(raw) > limit or (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
        raise ReconcileError("Input exceeded limit or changed while reading")
    return raw


def pair(value):
    left, sep, right = value.partition("=")
    if not sep or not left.strip() or not right.strip():
        raise ReconcileError("Expected LEFT=RIGHT mapping")
    return left, right


def validate_candidate(path, source_tool, file_ids):
    obj = json.loads(local_bytes(path, 1_048_576))
    if (not isinstance(obj, dict) or obj.get("schema_version") != 1
            or obj.get("source") != "microsoft-skill-recorder-plan"
            or obj.get("state") != "candidate" or obj.get("execution_allowed") is not False):
        raise ReconcileError("Expected inactive recorded candidate")
    if len(set(file_ids)) != 2 or any(not re.fullmatch(r"[a-z0-9_]{1,40}", i) for i in file_ids):
        raise ReconcileError("Bind two distinct declared file IDs")
    declared = obj.get("value_ids_requiring_binding")
    steps = obj.get("steps")
    if (not isinstance(declared, list) or sorted(declared, key=str) != sorted(file_ids)
            or not isinstance(steps, list) or len(steps) != 1 or not isinstance(steps[0], dict)):
        raise ReconcileError("Only a complete single-step candidate with two file bindings is supported")
    step = steps[0]
    refs = step.get("value_ids")
    if (step.get("kind") != "calculation" or step.get("requested_tools") != [source_tool]
            or not isinstance(refs, list) or sorted(refs, key=str) != sorted(file_ids)):
        raise ReconcileError("Candidate does not match the explicitly selected reconciliation tool and files")


def minor_units(value, scale):
    # Exact integer arithmetic; no float, silent rounding, exponent, or currency guessing.
    value = value.strip()
    m = re.fullmatch(r"([+-]?)([0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.([0-9]+))?", value)
    if not m:
        raise ReconcileError("Invalid amount")
    sign, whole, fraction = m.groups()
    fraction = (fraction or "").rstrip("0")
    whole = whole.replace(",", "")
    if len(whole) > 20 or len(fraction) > scale:
        raise ReconcileError("Amount exceeds declared precision")
    units = int(whole) * 10**scale + int(fraction.ljust(scale, "0") or "0")
    return -units if sign == "-" else units


def money(units, scale):
    sign = "-" if units < 0 else ""
    n = abs(units)
    if not scale:
        return sign + str(n)
    return f"{sign}{n // 10**scale}.{n % 10**scale:0{scale}d}"


def read_rows(path, encoding, keys, amounts, scale, side):
    raw = local_bytes(path, MAX_BYTES)
    text = raw.decode(encoding)
    if "\x00" in text:
        raise ReconcileError(f"{side}: NUL in CSV")
    reader = csv.reader(io.StringIO(text, newline=""), strict=True)
    header = next(reader, None)
    if (not header or any(not col.strip() for col in header) or len(set(header)) != len(header)
            or not set(keys + amounts) <= set(header)):
        raise ReconcileError(f"{side}: missing, empty, or duplicate header")
    key_idx = [header.index(k) for k in keys]
    amount_idx = [header.index(k) for k in amounts]
    rows = {}
    for record, row in enumerate(reader, 2):
        if record > MAX_ROWS + 1 or len(row) != len(header):
            raise ReconcileError(f"{side}: row limit or width error at record {record}")
        key = tuple(row[i] for i in key_idx)
        if any(not k.strip() for k in key):
            raise ReconcileError(f"{side}: blank key at record {record}")
        if key in rows:
            raise ReconcileError(f"{side}: duplicate key at records {rows[key][0]} and {record}")
        try:
            values = tuple(minor_units(row[i], scale) for i in amount_idx)
        except ValueError:
            raise ReconcileError(f"{side}: invalid amount at record {record}") from None
        rows[key] = (record, values)
    return rows


def compare(expected, actual, keys, amounts, scale):
    missing = [{"expected_record": expected[k][0]} for k in expected if k not in actual]
    unexpected = [{"actual_record": actual[k][0]} for k in actual if k not in expected]
    changed = []
    matched = 0
    for k, (left_record, left) in expected.items():
        if k not in actual:
            continue
        right_record, right = actual[k]
        differences = [{"expected_column": pair_[0], "actual_column": pair_[1],
                        "delta_actual_minus_expected": money(r - l, scale)}
                       for pair_, l, r in zip(amounts, left, right) if l != r]
        if differences:
            changed.append({"expected_record": left_record, "actual_record": right_record,
                            "differences": differences})
        else:
            matched += 1
    totals = []
    for i, (lcol, rcol) in enumerate(amounts):
        l = sum(row[1][i] for row in expected.values())
        r = sum(row[1][i] for row in actual.values())
        totals.append({"expected_column": lcol, "actual_column": rcol, "expected": money(l, scale),
                       "actual": money(r, scale), "delta_actual_minus_expected": money(r-l, scale)})
    return {"schema_version": 1, "status": "differences" if missing or unexpected or changed else "matched",
            "scope": "selected CSV keys and amount columns only; not ERP verification or skill activation",
            "record_numbering": "logical CSV records including header as 1", "scale": scale,
            "key_columns": keys, "counts": {"expected": len(expected), "actual": len(actual),
                       "matched": matched, "missing": len(missing), "unexpected": len(unexpected), "changed": len(changed)},
            "missing": missing, "unexpected": unexpected, "changed": changed, "totals": totals}


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--reconcile-candidate", required=True, type=Path)
    p.add_argument("--map-tool", required=True, help="SOURCE=csv_reconcile")
    p.add_argument("--expected", required=True, help="DECLARED_ID=local CSV path")
    p.add_argument("--actual", required=True, help="DECLARED_ID=local CSV path")
    p.add_argument("--key", action="append", required=True, help="Expected column=actual column")
    p.add_argument("--amount", action="append", required=True, help="Expected column=actual column")
    p.add_argument("--scale", type=int, choices=range(5), required=True, help="Minor-unit decimal places; KRW usually 0")
    p.add_argument("--expected-encoding", choices=["utf-8-sig", "cp949"], default="utf-8-sig")
    p.add_argument("--actual-encoding", choices=["utf-8-sig", "cp949"], default="utf-8-sig")
    p.add_argument("--result-output", required=True, type=Path)
    a = p.parse_args(argv)
    try:
        source, target = pair(a.map_tool)
        if target != "csv_reconcile":
            raise ReconcileError("Only csv_reconcile is supported")
        left_id, left_path = pair(a.expected)
        right_id, right_path = pair(a.actual)
        validate_candidate(a.reconcile_candidate.expanduser(), source, [left_id, right_id])
        keys, amounts = [pair(v) for v in a.key], [pair(v) for v in a.amount]
        if len(keys) > 8 or len(amounts) > 8:
            raise ReconcileError("At most eight key and eight amount columns")
        for side in (0, 1):
            cols = [v[side] for v in keys + amounts]
            if len(cols) != len(set(cols)):
                raise ReconcileError("Repeated or overlapping column mapping")
        left, right = Path(left_path).expanduser(), Path(right_path).expanduser()
        if left.samefile(right):
            raise ReconcileError("Expected and actual must be distinct files")
        expected = read_rows(left, a.expected_encoding, [v[0] for v in keys], [v[0] for v in amounts], a.scale, "expected")
        actual = read_rows(right, a.actual_encoding, [v[1] for v in keys], [v[1] for v in amounts], a.scale, "actual")
        report = compare(expected, actual, keys, amounts, a.scale)
        # No input edits, external transmission, model call, or automatic activation.
        with open(a.result_output.expanduser(), "x", encoding="utf-8",
                  opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
            json.dump(report, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
        print("Local reconciliation: " + report["status"])
        return 0 if report["status"] == "matched" else 1
    except ReconcileError as error:
        print("Reconciliation refused: " + str(error))
        return 2
    except (OSError, ValueError, csv.Error) as error:
        # No raw rows, paths, keys, or amounts on stdout/stderr.
        print("Reconciliation refused (" + type(error).__name__ + "); check candidate, mappings, CSV data and new output path.")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

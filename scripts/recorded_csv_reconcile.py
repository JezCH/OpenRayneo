# SPDX-License-Identifier: Apache-2.0
"""Explicit local CSV/XLSX/PDF/tax XML reconciliation trial for an inert EDITH skill candidate."""
import argparse
import csv
import io
import json
import os
from pathlib import Path
import re
import stat
from zipfile import ZipFile, BadZipFile

MAX_BYTES = 16 * 1024 * 1024
MAX_ROWS = 100_000
MAX_XLSX_COLUMNS = 256
MAX_XLSX_EXPANDED = 64 * 1024 * 1024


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
    return index_rows(csv.reader(io.StringIO(text, newline=""), strict=True),
                      keys, amounts, scale, side)


def xlsx_cell(cell, *, amount=False):
    value = getattr(cell, "value", None)
    kind = getattr(cell, "data_type", None)
    if kind == "s" and isinstance(value, str) and "\x00" not in value:
        return value
    # Excel numeric identifiers may have lost leading zeros. Only text IDs.
    # Accept exact integer amounts within Excel's 15-digit precision; decimal
    # amounts must be explicit text, not binary floats or cached formulas.
    if amount and kind == "n" and type(value) is int and abs(value) < 10**15:
        return str(value)
    raise ReconcileError("Excel selected cell must be literal text or an exact integer amount")


def read_xlsx_rows(path, sheet, keys, amounts, scale, side):
    try:
        from openpyxl import DEFUSEDXML, load_workbook
        from openpyxl.utils.exceptions import InvalidFileException
        from defusedxml.common import DefusedXmlException
    except ImportError:
        raise ReconcileError("Excel mode requires an existing openpyxl and defusedxml installation") from None
    if not DEFUSEDXML:
        raise ReconcileError("Excel mode requires defusedxml enabled")
    raw = local_bytes(path, MAX_BYTES)
    workbook = None
    try:
        with ZipFile(io.BytesIO(raw)) as archive:
            entries = archive.infolist()
            if (len(entries) > 2048 or sum(e.file_size for e in entries) > MAX_XLSX_EXPANDED
                    or len({e.filename for e in entries}) != len(entries)):
                raise ReconcileError("Excel archive exceeds bounds or has duplicate entries")
        workbook = load_workbook(io.BytesIO(raw), read_only=True, data_only=False, keep_links=False)
        if sheet not in workbook.sheetnames:
            raise ReconcileError("Selected Excel worksheet not found")
        ws = workbook[sheet]
        if not hasattr(ws, "reset_dimensions"):
            raise ReconcileError("Selected Excel object is not a worksheet")
        # Some exporters understate the dimension. Do not silently truncate rows.
        ws.reset_dimensions()
        rows = index_rows(ws.iter_rows(), keys, amounts, scale, side, xlsx=True)
        return rows
    except ReconcileError:
        raise
    except (BadZipFile, InvalidFileException, DefusedXmlException, ValueError,
            TypeError, KeyError, IndexError, OSError, SyntaxError) as error:
        raise ReconcileError(f"{side}: invalid Excel file ({type(error).__name__})") from None
    finally:
        if workbook is not None:
            workbook.close()


def index_rows(reader, keys, amounts, scale, side, xlsx=False):
    header = next(reader, None)
    if xlsx:
        if not header or len(header) > MAX_XLSX_COLUMNS:
            raise ReconcileError(f"{side}: missing or oversized Excel header")
        header = [xlsx_cell(c) for c in header]
    if (not header or any(not col.strip() for col in header) or len(set(header)) != len(header)
            or not set(keys + amounts) <= set(header)):
        raise ReconcileError(f"{side}: missing, empty, or duplicate header")
    key_idx = [header.index(k) for k in keys]
    amount_idx = [header.index(k) for k in amounts]
    rows = {}
    for record, row in enumerate(reader, 2):
        if record > MAX_ROWS + 1 or len(row) > len(header) or (not xlsx and len(row) != len(header)):
            raise ReconcileError(f"{side}: row limit or width error at record {record}")
        if xlsx:
            row = tuple(row) + (None,) * (len(header) - len(row))
            try:
                key = tuple(xlsx_cell(row[i]) for i in key_idx)
            except ReconcileError:
                raise ReconcileError(f"{side}: invalid Excel key at row {record}") from None
        else:
            key = tuple(row[i] for i in key_idx)
        if any(not k.strip() for k in key):
            raise ReconcileError(f"{side}: blank key at record {record}")
        if key in rows:
            raise ReconcileError(f"{side}: duplicate key at records {rows[key][0]} and {record}")
        try:
            values = tuple(minor_units(xlsx_cell(row[i], amount=True) if xlsx else row[i], scale)
                           for i in amount_idx)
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
    p.add_argument("--map-tool", required=True, help="SOURCE=csv_reconcile or SOURCE=table_reconcile")
    p.add_argument("--expected", required=True, help="DECLARED_ID=local CSV/XLSX/PDF path or selected tax XML source")
    p.add_argument("--actual", required=True, help="DECLARED_ID=local CSV/XLSX path")
    p.add_argument("--key", action="append", required=True, help="Expected column=actual column")
    p.add_argument("--amount", action="append", required=True, help="Expected column=actual column")
    p.add_argument("--scale", type=int, choices=range(5), required=True, help="Minor-unit decimal places; KRW usually 0")
    p.add_argument("--expected-encoding", choices=["utf-8-sig", "cp949"], default="utf-8-sig")
    p.add_argument("--actual-encoding", choices=["utf-8-sig", "cp949"], default="utf-8-sig")
    p.add_argument("--expected-sheet", help="Explicit worksheet name for expected .xlsx")
    p.add_argument("--actual-sheet", help="Explicit worksheet name for actual .xlsx")
    p.add_argument("--expected-tax-xml", action="store_true", help="Explicit KEC tax XML file or directory, ordinary 0101 only")
    p.add_argument("--expected-pdf-template", type=Path, help="Explicit fixed-form JSON template for expected PDF")
    p.add_argument("--result-output", required=True, type=Path)
    a = p.parse_args(argv)
    try:
        source, target = pair(a.map_tool)
        if target not in {"csv_reconcile", "table_reconcile"}:
            raise ReconcileError("Only csv_reconcile and table_reconcile are supported")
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
        xml_input = a.expected_tax_xml
        if (xml_input and (target != "table_reconcile" or a.scale != 0 or a.expected_sheet is not None
                           or a.expected_pdf_template is not None or a.expected_encoding != "utf-8-sig"
                           or right.suffix.lower() not in {".csv", ".xlsx"})):
            raise ReconcileError("Tax XML requires table_reconcile, scale 0 and actual CSV/XLSX")
        if not xml_input and (left.suffix.lower() == ".xml" or left.is_dir() or right.suffix.lower() == ".xml"):
            raise ReconcileError("XML is supported only as explicit expected tax XML")
        pdf_input = not xml_input and left.suffix.lower() == ".pdf"
        if (pdf_input != (a.expected_pdf_template is not None) or right.suffix.lower() == ".pdf"
                or (pdf_input and (target != "table_reconcile" or a.expected_sheet is not None
                                  or a.expected_encoding != "utf-8-sig"))):
            raise ReconcileError("Expected PDF requires table_reconcile and an explicit template; actual must be CSV/XLSX")
        inputs = [(left, a.expected_sheet, a.expected_encoding, "expected"),
                  (right, a.actual_sheet, a.actual_encoding, "actual")]
        # Validate both format choices before reading either input.
        for path, sheet, encoding, side in inputs:
            if side == "expected" and xml_input:
                continue
            excel = path.suffix.lower() == ".xlsx"
            if excel != (sheet is not None) or (excel and (target != "table_reconcile" or encoding != "utf-8-sig")):
                raise ReconcileError(f"{side}: Excel requires table_reconcile and an explicit sheet; no CSV encoding")
            if path.suffix.lower() in {".xls", ".xlsm", ".xlsb"}:
                raise ReconcileError("Only .xlsx Excel files are supported")
        tables = []
        for index, (path, sheet, encoding, side) in enumerate(inputs):
            columns = ([v[index] for v in keys], [v[index] for v in amounts])
            if index == 0 and xml_input:
                from recorded_tax_xml import read_batch
                cols = columns[0] + columns[1]
                try:
                    rows, xml_names = read_batch(path, *columns, local_bytes, MAX_BYTES)
                except ValueError as error:
                    raise ReconcileError(str(error)) from None
                tables.append(index_rows(iter([cols] + rows), *columns, a.scale, side))
            elif index == 0 and pdf_input:
                from recorded_pdf_fields import extract_forms
                cols = columns[0] + columns[1]
                try:
                    rows = extract_forms(local_bytes(path, MAX_BYTES),
                                         local_bytes(a.expected_pdf_template.expanduser(), 64 * 1024), cols)
                except ValueError as error:
                    raise ReconcileError(str(error)) from None
                tables.append(index_rows(iter([cols] + rows), *columns, a.scale, side))
            else:
                tables.append(read_xlsx_rows(path, sheet, *columns, a.scale, side) if sheet is not None
                              else read_rows(path, encoding, *columns, a.scale, side))
        expected, actual = tables
        if not expected and not actual:
            raise ReconcileError("Both inputs have no data rows; no comparison evidence")
        report = compare(expected, actual, keys, amounts, a.scale)
        if a.expected_sheet is not None or a.actual_sheet is not None:
            report["scope"] = "selected CSV/XLSX keys and amount columns only; not ERP verification or skill activation"
            report["record_numbering"] = "logical CSV record or worksheet row, header as 1"
            report["inputs"] = {side: {"format": "xlsx", "sheet": sheet} if sheet is not None
                                else {"format": "csv"} for _, sheet, _, side in inputs}
        if pdf_input:
            report["scope"] = "selected fixed PDF text fields and CSV/XLSX values only; not visual or ERP verification"
            report["record_numbering"] = "expected_record = PDF page + 1; actual_record = CSV record or worksheet row"
            report.setdefault("inputs", {"actual": {"format": "csv"}})["expected"] = {"format": "pdf", "one_form_per_page": True}
            for item in report["missing"] + report["changed"]:
                item["expected_page"] = item["expected_record"] - 1
        if xml_input:
            report["scope"] = "selected KEC 0101 XML fields and CSV/XLSX values only; signature, tax status and ERP unverified"
            report["record_numbering"] = "expected_record = selected XML ordinal + 1; actual_record = CSV record or worksheet row"
            report.setdefault("inputs", {"actual": {"format": "csv"}})["expected"] = {"format": "tax_xml", "files": xml_names}
            for item in report["missing"] + report["changed"]:
                item["expected_file"] = xml_names[item["expected_record"] - 2]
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

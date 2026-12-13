# SPDX-License-Identifier: Apache-2.0
"""Read selected local KEC general tax invoice XML exports; no signature verification."""
import re
import stat
from datetime import date

NS = "{urn:kr:or:kec:standard:Tax:ReusableAggregateBusinessInformationEntitySchemaModule:1:0}"
KEYS = {"IssueID", "IssueDateTime"}
AMOUNTS = {"ChargeTotalAmount", "TaxTotalAmount", "GrandTotalAmount"}
MAX_XML_FILES = 1000
MAX_XML_BYTES = 1024 * 1024


def read_invoice(raw):
    try:
        from defusedxml.ElementTree import fromstring, ParseError
        from defusedxml.common import DefusedXmlException
    except ImportError:
        raise ValueError("XML mode requires an existing defusedxml installation") from None
    try:
        root = fromstring(raw, forbid_dtd=True, forbid_entities=True, forbid_external=True)
    except (ParseError, DefusedXmlException, LookupError, ValueError):
        raise ValueError("Invalid or unsafe tax XML") from None
    if root.tag != NS + "TaxInvoice":
        raise ValueError("Unsupported tax XML root or namespace")

    def one(parent, name):
        # Exact namespace and direct path; never search arbitrary descendants.
        matches = parent.findall(NS + name)
        if len(matches) != 1:
            raise ValueError("Missing or repeated tax XML field: " + name)
        return matches[0]

    def literal(parent, name):
        node = one(parent, name)
        if len(node) or node.attrib or not node.text or node.text != node.text.strip():
            raise ValueError("Invalid tax XML literal: " + name)
        return node.text

    doc = one(root, "TaxInvoiceDocument")
    if literal(doc, "TypeCode") != "0101" or any(doc.find(NS + n) is not None for n in (
            "AmendmentStatusCode", "OriginalIssueID", "ReferencedImportDocument")):
        raise ValueError("Only ordinary non-amended tax invoices (0101) are supported")
    issue = literal(doc, "IssueID")
    day = literal(doc, "IssueDateTime")
    if not re.fullmatch(r"[0-9]{16}[a-z0-9]{8}", issue) or not re.fullmatch(r"[0-9]{8}", day):
        raise ValueError("Invalid tax XML approval number or date")
    try:
        date(int(day[:4]), int(day[4:6]), int(day[6:]))
    except ValueError:
        raise ValueError("Invalid tax XML calendar date") from None
    if issue[:8] != day:
        raise ValueError("Tax XML approval date differs from issue date")
    summation = one(one(root, "TaxInvoiceTradeSettlement"), "SpecifiedMonetarySummation")
    values = {"IssueID": issue, "IssueDateTime": day}
    for name in sorted(AMOUNTS):
        value = literal(summation, name)
        if not re.fullmatch(r"-?[0-9]{1,17}", value):
            raise ValueError("Invalid whole-won tax XML amount: " + name)
        values[name] = value
    if int(values["ChargeTotalAmount"]) + int(values["TaxTotalAmount"]) != int(values["GrandTotalAmount"]):
        raise ValueError("Tax XML supply plus tax differs from total")
    return values


def read_batch(path, keys, amounts, local_bytes, total_limit):
    if ("IssueID" not in keys or not set(keys) <= KEYS or not set(amounts) <= AMOUNTS
            or not {"ChargeTotalAmount", "TaxTotalAmount"} <= set(amounts)):
        raise ValueError("XML requires IssueID key and ChargeTotalAmount/TaxTotalAmount mappings")
    def inventory():
        if path.is_symlink():
            raise ValueError("Select a non-symlink XML file or directory")
        if path.is_dir():
            files = sorted((p for p in path.iterdir() if p.suffix.lower() == ".xml"), key=lambda p: p.name)
        else:
            files = [path] if path.suffix.lower() == ".xml" else []
        if not 1 <= len(files) <= MAX_XML_FILES:
            raise ValueError("Select 1–1000 regular XML files in one non-recursive batch")
        # Capture file identity and metadata for the entire selected batch, not
        # just membership. Earlier files can change while later files are read.
        snapshot = []
        for file in files:
            info = file.lstat()
            if not stat.S_ISREG(info.st_mode):
                raise ValueError("Select 1–1000 regular XML files in one non-recursive batch")
            snapshot.append((file, info.st_dev, info.st_ino, info.st_size,
                             info.st_mtime_ns, info.st_ctime_ns))
        return snapshot
    snapshot = inventory()
    files = [entry[0] for entry in snapshot]
    rows, names, ids, total = [], [], set(), 0
    for index, file in enumerate(files, 1):
        try:
            raw = local_bytes(file, min(MAX_XML_BYTES, total_limit - total))
            total += len(raw)
            values = read_invoice(raw)
            if values["IssueID"] in ids:
                raise ValueError("Repeated approval number in XML batch")
            ids.add(values["IssueID"])
            rows.append([values[c] for c in keys + amounts])
            names.append(file.name)
        except (ValueError, OSError) as error:
            # Do not disclose file names or raw XML in terminal diagnostics.
            reason = str(error) if isinstance(error, ValueError) else type(error).__name__
            raise ValueError(f"XML file {index}: {reason}") from None
    if inventory() != snapshot:
        raise ValueError("XML batch membership or file metadata changed while reading")
    return rows, names

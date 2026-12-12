# SPDX-License-Identifier: Apache-2.0
"""Read one explicitly mapped, fixed-layout text form per PDF page."""
import io
import json
import math


def extract_forms(raw, template_raw, columns):
    """Return literal rows and page provenance; never infer a field or skip a page."""
    try:
        import pdfplumber
    except ImportError:
        raise ValueError("PDF mode requires an existing pdfplumber installation") from None
    template = json.loads(template_raw)
    if not isinstance(template, dict) or set(template) != {"version", "page_size", "fields"} or template["version"] != 1:
        raise ValueError("Invalid PDF field template")
    size = template["page_size"]
    fields = template["fields"]
    def number(v):
        return type(v) in (int, float) and math.isfinite(v)
    if (not isinstance(size, list) or len(size) != 2 or not all(number(v) and 0 < v <= 2000 for v in size)
            or not isinstance(fields, dict) or set(fields) != set(columns)):
        raise ValueError("PDF template must map every selected column and exact page size")
    boxes = []
    def box(value):
        if (not isinstance(value, list) or len(value) != 4 or not all(number(v) for v in value)
                or not (0 <= value[0] < value[2] <= size[0] and 0 <= value[1] < value[3] <= size[1])):
            raise ValueError("Invalid PDF field region")
        for old in boxes:
            if max(old[0], value[0]) < min(old[2], value[2]) and max(old[1], value[1]) < min(old[3], value[3]):
                raise ValueError("Overlapping PDF field regions")
        boxes.append(value)
        return tuple(value)
    specs = []
    for col in columns:
        field = fields[col]
        if (not isinstance(field, dict) or set(field) != {"label", "label_box", "value_box"}
                or not isinstance(field["label"], str) or not field["label"].strip()
                or len(field["label"]) > 100):
            raise ValueError("Each PDF field needs a literal label and two regions")
        specs.append((field["label"], box(field["label_box"]), box(field["value_box"])))
    rows = []
    def region(page, bbox):
        # crop includes partial characters; do not accept a clipped number or ID.
        cropped = page.crop(bbox)
        full = page.within_bbox(bbox)
        if len(cropped.chars) != len(full.chars):
            raise ValueError("PDF region clips text")
        chars = full.chars
        if not chars or len(chars) > 256 or any(not c.get("upright") for c in chars):
            raise ValueError("Missing or unsupported PDF field text")
        if len(full.dedupe_chars().chars) != len(chars):
            raise ValueError("Duplicate text in PDF field")
        text = full.extract_text().strip()
        if not text or len(text) > 200 or any(ord(c) < 32 for c in text) or "\ufffd" in text or "(cid:" in text:
            raise ValueError("PDF field is not a single readable line")
        return text
    try:
        with pdfplumber.open(io.BytesIO(raw)) as pdf:
            if not 1 <= len(pdf.pages) <= 100:
                raise ValueError("PDF page count outside supported range")
            for page in pdf.pages:
                try:
                    if (page.rotation != 0 or tuple(page.bbox[:2]) != (0, 0)
                            or abs(page.width - size[0]) > 0.1 or abs(page.height - size[1]) > 0.1):
                        raise ValueError("PDF page layout differs from template")
                    if len(page.chars) > 20000:
                        raise ValueError("PDF page text exceeds bound")
                    values = []
                    for label, label_box, value_box in specs:
                        if region(page, label_box) != label:
                            raise ValueError("PDF field label mismatch")
                        values.append(region(page, value_box))
                    rows.append(values)
                except ValueError as error:
                    raise ValueError(f"PDF page {page.page_number}: {error}") from None
                finally:
                    page.close()
    except ValueError:
        raise
    except Exception as error:
        # Third-party parser failures can include source content; never print it.
        raise ValueError("PDF parsing failed (" + type(error).__name__ + ")") from None
    return rows

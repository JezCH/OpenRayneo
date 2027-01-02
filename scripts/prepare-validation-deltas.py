#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Produce direct-to-current patches from exact, verified previous APKs.
No publication; only the explicit existing publication job can release these files.
"""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parent
SIGNER = "ed9341632021ba4129608624a86309155b8373f01ec9b16dff2e5863eb440965"
PACKAGE = "com.openrayneo.android.validation"
MAX = 1900 * 1024 * 1024
LIMIT = 3
# Preserve the last confirmed installed build for the next approved update.
# The release owner must clear/replace this pin when a newer install is confirmed.
PINNED_BASELINE_CODE = 4026

def run(*args, timeout=180):
    return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT, timeout=timeout)

def digest(file):
    hashed = hashlib.sha256()
    with file.open("rb") as stream:
        while chunk := stream.read(1024 * 1024):
            hashed.update(chunk)
    return hashed.hexdigest()

def load(directory, tools):
    m = json.loads((directory / "update-manifest.json").read_text())
    apk = directory / "OpenRayneo-validation.apk"
    assert m["schemaVersion"] == 1 and m["channel"] == "validation" and m["packageName"] == PACKAGE
    assert m["signerSha256"] == SIGNER and m["abi"] == "arm64-v8a"
    assert m["apkAssetName"] == apk.name
    assert 0 < apk.stat().st_size <= MAX and m["apkSize"] == apk.stat().st_size
    assert m["apkSha256"] == digest(apk)
    certs = run(str(tools / "apksigner"), "verify", "--print-certs", str(apk))
    assert re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", certs, re.M) == [SIGNER]
    badging = run(str(tools / "aapt"), "dump", "badging", str(apk))
    assert re.search(r"^package: name='([^']+)' versionCode='(\d+)'", badging, re.M).groups() == (PACKAGE, str(m["versionCode"]))
    return m, apk

def release_baselines(code):
    repo = os.environ["GH_REPO"]
    assert repo == "JezCH/OpenRayneo"
    releases = json.loads(run("gh", "api", f"repos/{repo}/releases?per_page=30", timeout=30))
    tags = set()
    for row in releases:
        match = re.fullmatch(r"validation-v(\d+)", row.get("tag_name", ""))
        if match and row.get("prerelease") and not row.get("draft") and int(match[1]) < code:
            tags.add((int(match[1]), row["tag_name"]))
    ranked = sorted(tags, reverse=True)
    selected = ranked[:LIMIT]
    pinned = next((row for row in ranked if row[0] == PINNED_BASELINE_CODE), None)
    if pinned is not None and pinned not in selected:
        # Replace the oldest default slot; do not add a fourth download.
        selected[-1] = pinned
    return [("release", tag) for _, tag in selected]

def artifact_baselines(code):
    repo = os.environ["GH_REPO"]
    assert repo == "JezCH/OpenRayneo"
    runs = json.loads(run("gh", "api", f"repos/{repo}/actions/workflows/android-apk.yml/runs?branch=wearable%2Fvalidation-package&status=success&per_page=10", timeout=30))
    return [("artifact", str(row["id"])) for row in runs["workflow_runs"]
            if row["event"] == "push" and row["head_branch"] == "wearable/validation-package"
            and int(row["run_number"]) + 1000 < code]

def discover(fn, code):
    try:
        return fn(code)
    except (subprocess.SubprocessError, ValueError, KeyError, OSError) as e:
        print(f"{fn.__name__} unavailable; full APK retained ({type(e).__name__})", flush=True)
        return []

def build_delta(source, directory, tools, current, target, seen=()):
    kind, ref = source
    code = current["versionCode"]
    started = time.monotonic()
    patch = None
    try:
        with tempfile.TemporaryDirectory(prefix="delta-base-") as tmp:
            folder = Path(tmp)
            if kind == "release":
                run("gh", "release", "download", ref, "--repo", os.environ["GH_REPO"],
                    "--pattern", "OpenRayneo-validation.apk", "--pattern", "update-manifest.json",
                    "--dir", tmp, timeout=120)
            else:
                run("gh", "run", "download", ref, "--repo", os.environ["GH_REPO"],
                    "--pattern", "openrayneo-validation-update-*", "--dir", tmp, timeout=120)
            downloaded = time.monotonic()
            manifests = list(folder.rglob("update-manifest.json"))
            assert len(manifests) == 1
            previous, base = load(manifests[0].parent, tools)
            version = previous["versionCode"]
            if kind == "release":
                assert ref == f"validation-v{version}"
            if version >= code or version in seen:
                return None
            # Each release has a distinct version; artifact fallback runs serially.
            patch = directory / f"delta-{version}-to-{code}.orp"
            metrics = json.loads(run("python3", str(ROOT / "apk-delta.py"), "create", str(base), str(target), str(patch)))
            if patch.stat().st_size >= current["apkSize"] * 0.85:
                patch.unlink()
                print(f"Skipping inefficient delta {version} to {code}", flush=True)
                return None
            restored = folder / "restored.apk"
            run("python3", str(ROOT / "apk-delta.py"), "restore", str(base), str(restored), str(patch))
            assert restored.stat().st_size == current["apkSize"] and digest(restored) == current["apkSha256"]
            certs = run(str(tools / "apksigner"), "verify", "--print-certs", str(restored))
            assert re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", certs, re.M) == [SIGNER]
            result = {"algorithm": "raw-copy-v1", "baseVersionCode": version,
                "baseApkSize": previous["apkSize"], "baseApkSha256": previous["apkSha256"],
                "patchAssetName": patch.name, "patchSize": patch.stat().st_size, "patchSha256": digest(patch)}
            print(f"Verified delta {version} to {code}: " + json.dumps(metrics)
                  + f" download={downloaded-started:.1f}s total={time.monotonic()-started:.1f}s", flush=True)
            return result
    except (OSError, ValueError, AssertionError, KeyError, AttributeError, subprocess.SubprocessError) as e:
        if patch is not None:
            patch.unlink(missing_ok=True)
        print(f"Baseline {kind} {ref} unavailable/invalid; full APK retained ({type(e).__name__}): {str(e)[:400]}", flush=True)
        return None

def main(directory, tools):
    started = time.monotonic()
    current, target = load(directory, tools)
    code = current["versionCode"]
    patches = []
    sources = discover(release_baselines, code)
    # At most two workers. Reserve worst-case base, restored file and literal patch
    # for each worker, plus 1 GiB headroom. Never assume runner disks are empty.
    per_worker = MAX + 2 * current["apkSize"] + 32 * 1024 * 1024
    available = min(shutil.disk_usage(tempfile.gettempdir()).free, shutil.disk_usage(directory).free)
    workers = 2 if len(sources) > 1 and available >= 2 * per_worker + 1024**3 else 1
    print(f"Delta preparation: workers={workers}, freeBytes={available}", flush=True)
    with ThreadPoolExecutor(max_workers=workers) as pool:
        # map preserves newest-first order regardless of completion order.
        for result in pool.map(lambda source: build_delta(source, directory, tools, current, target), sources):
            if result is not None:
                patches.append(result)
    seen = {p["baseVersionCode"] for p in patches}
    # Private artifact lookup is unnecessary when all public patches are ready.
    # Preserve the previous private candidate window, but do not start another
    # optional download after the preparation budget has already elapsed.
    if len(patches) < LIMIT:
        for source in discover(artifact_baselines, code):
            if time.monotonic() - started >= 180:
                print("::warning::Private delta fallback budget exhausted; full APK retained.", flush=True)
                break
            result = build_delta(source, directory, tools, current, target, seen)
            if result is not None:
                patches.append(result)
                seen.add(result["baseVersionCode"])
            if len(patches) >= LIMIT:
                break
    current["deltas"] = patches
    (directory / "update-manifest.json").write_text(json.dumps(current, indent=2) + "\n")
    elapsed = time.monotonic() - started
    print(f"Verified direct delta count: {len(patches)} in {elapsed:.1f}s", flush=True)
    if elapsed > 120:
        print(f"::warning::Delta preparation exceeded 120s ({elapsed:.1f}s); inspect baseline download and verification timings.", flush=True)
    if len(patches) < LIMIT:
        print(f"::warning::Only {len(patches)} verified deltas; full APK remains available.", flush=True)
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        try:
            with open(summary, "a", encoding="utf-8") as report:
                report.write(f"### Validation delta performance\n- Elapsed: {elapsed:.1f}s (investigate above 120s)\n"
                             f"- Workers: {workers}; verified patches: {len(patches)}/{LIMIT}\n"
                             f"- APK bytes: {current['apkSize']}\n")
        except OSError as e:
            print(f"::warning::Unable to write performance summary: {type(e).__name__}", flush=True)

if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]))

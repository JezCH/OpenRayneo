#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Package the existing Android speech models, with source revision and redistribution notices.
Weights are generated build assets, never committed. Resolve one revision per repository;
verify LFS hashes and sizes before accepting cached or newly downloaded weights.
"""
import hashlib
import json
import os
import tarfile
import tempfile
from pathlib import Path
import shutil
import subprocess
import sys
import urllib.request
import zipfile

MODELS = [
    ("asr/sense-voice-2024-07-17", "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
     ["model.int8.onnx", "tokens.txt"], "FunASR Model Open Source License Agreement v1.1",
     "https://raw.githubusercontent.com/modelscope/FunASR/58830eca4012644aac0c3218c3ccc7d98f003fda/MODEL_LICENSE"),
    ("asr/zipformer-ko-2024-06-16", "k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16",
     ["encoder-epoch-99-avg-1.int8.onnx", "decoder-epoch-99-avg-1.onnx", "joiner-epoch-99-avg-1.int8.onnx", "tokens.txt"],
     "Apache-2.0; original checkpoint johnBamma/icefall-asr-ksponspeech-pruned-transducer-stateless7-streaming-2024-06-12", None),
    ("asr/nemotron-3.5-streaming-560ms-int8", "apbaxel/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-int8",
     ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"],
     "NVIDIA Open Model Development and Weight License 1.1",
     "https://raw.githubusercontent.com/OpenMDW/OpenMDW/main/1.1/LICENSE.OpenMDW-1.1"),
    ("asr/ko-kws-zipformer-tiny", "kairess/ko-kws-zipformer-tiny",
     ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt", "bpe.model"],
     "Apache-2.0", None),
]
ROOT = Path(__file__).resolve().parent.parent
def digest_stream(stream):
    hashed = hashlib.sha256()
    while chunk := stream.read(1024 * 1024):
        hashed.update(chunk)
    return hashed.hexdigest()
def digest(path):
    with path.open("rb") as file:
        return digest_stream(file)
def fetch(url, target, size=None, sha=None):
    target.parent.mkdir(parents=True, exist_ok=True)
    if size and sha and target.is_file() and target.stat().st_size == size and digest(target) == sha:
        return
    part = target.with_name(target.name + ".part")
    command = ["curl", "--fail", "--location", "--silent", "--show-error", "--retry", "3",
               "--connect-timeout", "30", "--max-time", "1800", "--output", str(part), url]
    result = subprocess.run(command, check=False)
    # CI has seen curl 92 (HTTP/2 stream CANCEL) after the pinned model
    # redirect. Retry the identical URL once with HTTP/1.1, not a mirror or
    # unverified cache. The existing size/hash checks below still govern use.
    if result.returncode == 92:
        print("HTTP/2 model transfer failed; retrying via HTTP/1.1", flush=True)
        part.unlink(missing_ok=True)
        subprocess.run([command[0], "--http1.1", *command[1:]], check=True)
    else:
        result.check_returncode()
    assert part.stat().st_size > 0 and (size is None or part.stat().st_size == size), f"Bad model size: {url}"
    assert sha is None or digest(part) == sha, f"Bad model digest: {url}"
    part.replace(target)
def prepare(output):
    for folder, repo, names, license_name, license_url in MODELS:
        url = "https://huggingface.co/" + repo
        with urllib.request.urlopen("https://huggingface.co/api/models/" + repo + "?blobs=true", timeout=60) as response:
            info = json.load(response)
        revision = info["sha"]
        assert len(revision) == 40 and all(c in "0123456789abcdef" for c in revision)
        siblings = {row["rfilename"]: row for row in info["siblings"]}
        dest = output / "bundled-speech" / folder
        entries = {}
        for name in names:
            row = siblings[name]
            lfs = row.get("lfs") or {}
            size = row.get("size", lfs.get("size"))
            assert isinstance(size, int) and size > 0
            if name.endswith(".onnx"):
                assert lfs.get("sha256"), f"Missing upstream LFS hash: {repo}/{name}"
            path = dest / name
            fetch(f"{url}/resolve/{revision}/{name}", path, size, lfs.get("sha256"))
            entries[name] = {"size": size, "sha256": digest(path)}
        # Keep the model's upstream card and notices alongside the unchanged weights.
        for name in siblings:
            if "/" not in name and (name.upper().startswith(("LICENSE", "NOTICE", "COPYING", "OPENMDW")) or name == "README.md"):
                row = siblings[name]
                fetch(f"{url}/resolve/{revision}/{name}", dest / ("upstream-" + name), row.get("size"))
        if license_url:
            fetch(license_url, dest / "MODEL-LICENSE.txt")
        else:
            shutil.copyfile(ROOT / "ThirdParty/SherpaOnnx/LICENSE", dest / "MODEL-LICENSE.txt")
        (dest / "SOURCE.txt").write_text(f"{repo}\nRevision: {revision}\nLicense: {license_name}\n{url}/tree/{revision}\n", encoding="utf-8")
        (dest / "manifest.json").write_text(json.dumps({"revision": revision, "files": entries}, sort_keys=True), encoding="utf-8")
        print("Bundled", repo, revision, sum(row["size"] for row in entries.values()), flush=True)
def verify(apk):
    with zipfile.ZipFile(apk) as package:
        for folder, repo, names, _, _ in MODELS:
            prefix = "assets/bundled-speech/" + folder + "/"
            manifest = json.loads(package.read(prefix + "manifest.json"))
            assert set(manifest["files"]) == set(names)
            assert package.getinfo(prefix + "MODEL-LICENSE.txt").file_size > 0
            assert package.getinfo(prefix + "SOURCE.txt").file_size > 0
            for name, entry in manifest["files"].items():
                info = package.getinfo(prefix + name)
                assert info.file_size == entry["size"], name
                with package.open(info) as file:
                    assert digest_stream(file) == entry["sha256"], name
        print("Verified all 4 speech models in APK:", apk, flush=True)
# Official multilingual (NOT the similarly named English-only) archives.
# Release asset digests and byte sizes from k2-fsa/sherpa-onnx asr-models.
TRIAL_ARCHIVES = {
    "80": (475274007, "fb170128c496db33a1fb9f5f9f823257f42f911224ee218bb429f3c2eaf90a8d"),
    "160": (475273363, "a81909a1780d84cff16d73c15e13e67d9d81d8839faf14870d507d8499f7a61a"),
    "560": (475271763, "c6bf5e0df765f9d5b43bc9e0536d4b4b3e7d40bdf5ecf13e45f134c51c05ae3a"),
}
TRIAL_FOLDER = "bundled-speech/asr/nemotron-3.5-streaming-560ms-int8"
TRIAL_NAMES = ("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")


def require_trial(condition, message):
    if not condition:
        raise RuntimeError(message)


def local_trial():
    require_trial(os.environ.get("OPENRAYNEO_QNN_LOCAL_ONLY") == "1" and not any(
        os.environ.get(k) for k in ("CI", "GITHUB_ACTIONS", "OPENRAYNEO_SIGNING_KEYSTORE")),
        "local ASR trial only; no CI/distribution")


def trial_metadata(encoder, ms):
    # Host verification dependency only (python onnx); no Android runtime added.
    import onnx
    model = onnx.load(str(encoder), load_external_data=False)
    meta = {p.key: p.value for p in model.metadata_props}
    prompts = json.loads(meta["prompt_dictionary"])
    locales = {key.lower().replace("_", "-") for key in prompts}
    require_trial(meta["chunk_size_ms"] == ms and meta["feat_dim"] == "128"
                  and meta["subsampling_factor"] == "8" and meta["model_author"] == "NeMo"
                  and {"auto", "ko-kr", "en-us", "ja-jp"}.issubset(locales)
                  and int(meta["auto_prompt_id"]) == int(prompts["auto"])
                  and "prompt_index" in {inp.name for inp in model.graph.input},
                  "unexpected multilingual Nemotron metadata")
    return {key: meta[key] for key in ("chunk_size_ms", "feat_dim", "subsampling_factor",
            "chunk_shift", "window_size", "prompt_dictionary", "auto_prompt_id", "model_type")}


def prepare_trial(ms, archive):
    local_trial()
    size, sha = TRIAL_ARCHIVES[ms]
    require_trial(archive.stat().st_size == size and digest(archive) == sha,
                  "official Nemotron archive size/digest mismatch")
    name = f"sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-{ms}ms-int8-2026-06-11"
    root = ROOT / ".build/nemotron-trial" / ms
    dest = root / TRIAL_FOLDER
    dest.parent.mkdir(parents=True, exist_ok=True)
    # Never modify the normal generated assets or append a second model.
    with tempfile.TemporaryDirectory(prefix="nemotron-", dir=dest.parent) as tmp:
        prepared = Path(tmp)
        with tarfile.open(archive, "r:bz2") as tar:
            members = tar.getmembers()
            for filename in TRIAL_NAMES:
                matches = [m for m in members if m.name.removeprefix("./") == name + "/" + filename]
                require_trial(len(matches) == 1 and matches[0].isfile() and matches[0].size > 0,
                              "invalid official archive member: " + filename)
                with tar.extractfile(matches[0]) as src, (prepared / filename).open("wb") as dst:
                    shutil.copyfileobj(src, dst)
        metadata = trial_metadata(prepared / TRIAL_NAMES[0], ms)
        entries = {n: {"size": (prepared / n).stat().st_size, "sha256": digest(prepared / n)}
                   for n in TRIAL_NAMES}
        (prepared / "manifest.json").write_text(json.dumps(
            {"revision": "archive-sha256:" + sha, "files": entries, "metadata": metadata},
            sort_keys=True), encoding="utf-8")
        (prepared / "SOURCE.txt").write_text(
            f"{name}\nhttps://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{name}.tar.bz2\n"
            f"Archive SHA256: {sha}\nNVIDIA OpenMDW 1.1; local comparison only\n", encoding="utf-8")
        if dest.exists():
            # A previously prepared immutable overlay can be reused, but never
            # silently replace an existing user directory or another candidate.
            verify_trial(ms, root)
            require_trial(json.loads((dest / "manifest.json").read_text()) ==
                          json.loads((prepared / "manifest.json").read_text()), "existing trial differs")
        else:
            # Directory promotion on the same filesystem; no incomplete overlay.
            prepared.rename(dest)
    verify_trial(ms, root)
    print("Prepared LOCAL Nemotron overlay", root, metadata, flush=True)


def verify_trial(ms, root):
    local_trial()
    _, sha = TRIAL_ARCHIVES[ms]
    dest = root / TRIAL_FOLDER
    manifest = json.loads((dest / "manifest.json").read_text())
    require_trial(manifest["revision"] == "archive-sha256:" + sha and
                  set(manifest["files"]) == set(TRIAL_NAMES) and
                  manifest["metadata"]["chunk_size_ms"] == ms,
                  "wrong trial manifest")
    for name, row in manifest["files"].items():
        path = dest / name
        require_trial(path.stat().st_size == row["size"] and digest(path) == row["sha256"],
                      "trial model changed: " + name)
    require_trial((dest / "SOURCE.txt").stat().st_size > 0, "missing trial provenance")


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] in ("prepare-trial", "verify-trial"):
        (prepare_trial if sys.argv[1] == "prepare-trial" else verify_trial)(sys.argv[2], Path(sys.argv[3]))
    else:
        assert len(sys.argv) == 3 and sys.argv[1] in ("prepare", "verify")
        (prepare if sys.argv[1] == "prepare" else verify)(Path(sys.argv[2]))

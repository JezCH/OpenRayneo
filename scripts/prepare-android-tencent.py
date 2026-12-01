#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prepare exact upstream Hy-MT3 JNI; never bundle model weights."""
import argparse
import fcntl
from pathlib import Path
import subprocess
import sys
import zipfile

REVISION = "f26a09d72324edbcbc0cb4fd2705f638496619fc"
UPSTREAM = "https://github.com/Ngoroth/offline-translator-android.git"
ARTIFACT = "tencent-native-b1b770d9-r2.aar"

def run(*args):
    subprocess.run([str(a) for a in args], check=True)

def prepare(cache, output, abis):
    if not set(abis) <= {"arm64-v8a", "x86_64"}:
        raise RuntimeError("Unsupported direct translation ABI")
    cache.mkdir(parents=True, exist_ok=True)
    with (cache / "openrayneo-build.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        source = cache / ("source-" + REVISION[:12])
        if not (source / ".git").is_dir():
            source.mkdir(exist_ok=True)
            run("git", "init", source)
        current = subprocess.run(["git", "-C", str(source), "rev-parse", "HEAD"], capture_output=True, text=True)
        if current.returncode or current.stdout.strip() != REVISION:
            run("git", "-C", source, "fetch", "--depth=1", UPSTREAM, REVISION)
            run("git", "-C", source, "checkout", "--detach", REVISION)
        if subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip() != REVISION:
            raise RuntimeError("Tencent upstream revision mismatch")
        if subprocess.check_output(["git", "-C", str(source), "status", "--porcelain", "--untracked-files=no"], text=True).strip():
            raise RuntimeError("Pinned upstream checkout has modified tracked files")
        helper = source / "tools/android/prepare-tencent-native.py"
        archive = source / "engine-tencent/libs" / ARTIFACT
        if not archive.is_file() or subprocess.run([sys.executable, str(helper), "--verify-only"]).returncode:
            run(sys.executable, helper)
        run(sys.executable, helper, "--verify-only")
        with zipfile.ZipFile(archive) as packed:
            for abi in abis:
                names = ["tencent_cpu_features", "tencent_jni"]
                if abi == "arm64-v8a":
                    names.append("tencent_jni_simd")
                for name in names:
                    member = f"jni/{abi}/lib{name}.so"
                    target = output / member
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(packed.read(member))
            for member in packed.namelist():
                if member.startswith("assets/tencent-native/") and not member.endswith("/"):
                    relative = Path(member)
                    if relative.is_absolute() or ".." in relative.parts:
                        raise RuntimeError("Unsafe native asset")
                    target = output / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(packed.read(member))
        for name in ("LICENSE", "LICENSES/Tencent-Hy-MT3-Apache-2.0.txt"):
            target = output / "assets/tencent-native" / Path(name).name
            if name == "LICENSE":
                target = target.with_name("UPSTREAM-APP-LICENSE")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((source / name).read_bytes())
        print("Prepared pinned direct MT JNI: " + ", ".join(abis), flush=True)

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--abis", required=True)
    args = parser.parse_args()
    prepare(args.cache, args.output, args.abis.split(","))

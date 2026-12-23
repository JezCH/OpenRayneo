#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build the pinned, already-patched Mozilla Android source from upstream v0.2.0."""
import argparse
import importlib.util
import hashlib
import json
from pathlib import Path
import platform
import shutil
import subprocess
import tarfile
import urllib.request
import urllib.error
import time
import fcntl
import os
import tempfile

SOURCE_URL = "https://github.com/Ngoroth/offline-translator-android/releases/download/v0.2.0/mozilla-native-8eada038-r2.sources.tar.gz"
SOURCE_SHA256 = "befddb1e191089957f4795bdacddc80191b6428ac722ee54986b62b4582f3710"
SOURCE_MIRROR = "https://github.com/JezCH/OpenRayneo/releases/download/validation-v1597/mozilla-native-8eada038-r2.sources.tar.gz"
SOURCE_BYTES = 22653302
SOURCE_NAME = "mozilla-native-8eada038-r2.sources.tar.gz"

def sha256(path):
    hashed = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(1024 * 1024):
            hashed.update(chunk)
    return hashed.hexdigest()


def filter_source_member(member, destination):
    try:
        return tarfile.data_filter(member, destination)
    except tarfile.LinkOutsideDestinationError:
        # This unused SentencePiece test fixture in the verified source archive
        # resolves outside the extraction root. Reject all other unsafe members.
        if (member.issym()
                and member.name == "source/inference/marian-fork/src/3rd_party/sentencepiece/python/test/botchan.txt"
                and member.linkname == "../../data/botchan.txt"):
            print(f"Skipping out-of-tree Mozilla test fixture: {member.name}", flush=True)
            return None
        raise

def source_archive(cache):
    target = cache / SOURCE_NAME
    if not target.is_file():
        partial = target.with_suffix(".partial")
        # Same pinned bytes on the upstream and previously published release.
        # A stale GitHub redirect is not a reason to accept different source.
        for attempt, url in enumerate((SOURCE_URL, SOURCE_URL, SOURCE_MIRROR), 1):
            if attempt > 1:
                url += "?openrayneo_retry=" + str(time.time_ns())
            print(f"Fetching {SOURCE_NAME} (attempt {attempt}/3)", flush=True)
            try:
                with urllib.request.urlopen(url, timeout=90) as response, partial.open("wb") as output:
                    shutil.copyfileobj(response, output)
                if partial.stat().st_size != SOURCE_BYTES or sha256(partial) != SOURCE_SHA256:
                    raise RuntimeError("Mozilla source archive integrity mismatch")
                partial.replace(target)
                break
            except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
                if attempt == 3:
                    raise
                print(f"Mozilla source fetch failed: {type(error).__name__}; retrying", flush=True)
                time.sleep(attempt)
            finally:
                partial.unlink(missing_ok=True)
    if target.stat().st_size != SOURCE_BYTES or sha256(target) != SOURCE_SHA256:
        raise RuntimeError("Cached Mozilla source archive integrity mismatch")
    return target

def restore_compiled_library(cache_dir, abi, recipe, dest, inventory):
    """Only reuse complete, matching files from the trusted main CI cache."""
    binary = cache_dir / (abi + ".so")
    metadata = cache_dir / (abi + ".json")
    try:
        if cache_dir.is_symlink() or binary.is_symlink() or metadata.is_symlink():
            raise ValueError("symlink in native cache")
        if not binary.is_file() or not metadata.is_file():
            return False
        record = json.loads(metadata.read_text())
        expected = {"recipe": recipe, "size": binary.stat().st_size, "sha256": sha256(binary)}
        if record != expected or expected["size"] <= 0:
            raise ValueError("native cache recipe or digest mismatch")
        # Repeat the same ELF/ABI check used for a freshly built library.
        inventory(binary.read_bytes(), abi)
        shutil.copyfile(binary, dest)
        if sha256(dest) != expected["sha256"]:
            raise ValueError("native cache copy mismatch")
        print(f"Mozilla native cache HIT: {abi}", flush=True)
        return True
    except (OSError, ValueError, TypeError, KeyError, RuntimeError, AssertionError) as error:
        dest.unlink(missing_ok=True)
        print(f"Mozilla native cache rejected: {abi}: {type(error).__name__}; rebuilding", flush=True)
        return False


def save_compiled_library(cache_dir, abi, recipe, dest):
    # Cache failures are optimization failures, not build failures.
    # Publish metadata last so an interrupted write cannot become a valid hit.
    try:
        if cache_dir.is_symlink():
            raise ValueError("symlink in native cache root")
        cache_dir.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=cache_dir) as temp:
            binary = Path(temp) / "library.so"
            metadata = Path(temp) / "library.json"
            shutil.copyfile(dest, binary)
            metadata.write_text(json.dumps({
                "recipe": recipe, "size": binary.stat().st_size, "sha256": sha256(binary)
            }, sort_keys=True))
            binary.replace(cache_dir / (abi + ".so"))
            metadata.replace(cache_dir / (abi + ".json"))
    except (OSError, ValueError) as error:
        print(f"Mozilla native cache write skipped: {type(error).__name__}", flush=True)


def prepare(cache, output, abis):
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        raise RuntimeError("Mozilla native build uses the upstream pinned Linux x86_64 toolchain; use Ubuntu/WSL")
    cache.mkdir(parents=True, exist_ok=True)
    with (cache / "openrayneo-build.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        archive = source_archive(cache)
        extracted = cache / ("source-" + SOURCE_SHA256[:16])
        if not (extracted / ".complete").is_file():
            if extracted.exists():
                shutil.rmtree(extracted)
            extracted.mkdir()
            with tarfile.open(archive) as packed:
                packed.extractall(extracted, filter=filter_source_member)
            (extracted / ".complete").write_text(SOURCE_SHA256)
        buildroot = extracted / "build"
        source = extracted / "source"
        pcre = extracted / "pcre2-10.49"
        spec = importlib.util.spec_from_file_location("pinned_mozilla_prepare", buildroot / "tools/android/prepare-mozilla-native.py")
        helper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(helper)
        # Keep the pinned helper's file checks usable on Python 3.10 without
        # changing the process-wide hashlib module or any expected digest.
        helper.sha256 = sha256
        manifest_path = buildroot / "tools/android/mozilla-native-tools.json"
        manifest = json.loads(manifest_path.read_text())
        if manifest["mozilla_commit"] != "8eada038fd45bbf6fa58a412b22f80c79887fabc":
            raise RuntimeError("Mozilla source revision mismatch")
        # The extracted pinned helper fetches CMake/Ninja from GitHub release URLs.
        # Its one-shot downloader can follow a cached, expired signed redirect.
        # Keep the upstream cache filename and SHA-256 verification; only refresh
        # the original download URL after a transport failure.
        original_download = helper.download

        def download_tool(spec, tool_cache):
            try:
                return original_download(spec, tool_cache)
            except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
                if not spec["url"].startswith("https://github.com/"):
                    raise
                print(f"Pinned tool fetch failed: {type(error).__name__}; refreshing release redirect", flush=True)
            target = tool_cache / "archives" / spec["url"].rsplit("/", 1)[1]
            target.parent.mkdir(parents=True, exist_ok=True)
            partial = target.with_suffix(target.suffix + ".partial")
            for attempt in range(1, 3):
                url = spec["url"] + "?openrayneo_retry=" + str(time.time_ns())
                try:
                    request = urllib.request.Request(url, headers={"Cache-Control": "no-cache"})
                    with urllib.request.urlopen(request, timeout=90) as response, partial.open("wb") as output:
                        shutil.copyfileobj(response, output, 1024 * 1024)
                    if sha256(partial) != spec["sha256"] or ("bytes" in spec and partial.stat().st_size != spec["bytes"]):
                        raise RuntimeError("Pinned tool archive integrity mismatch")
                    partial.replace(target)
                    return target
                except (urllib.error.URLError, TimeoutError, ConnectionError):
                    if attempt == 2:
                        raise
                    time.sleep(attempt)
                finally:
                    partial.unlink(missing_ok=True)

        helper.download = download_tool
        ndk, cmake_home, ninja_home = [helper.tool(manifest[k], cache, None) for k in ("ndk", "cmake", "ninja")]
        cmake = cmake_home / "bin/cmake"
        ninja = ninja_home / "ninja"
        if subprocess.check_output([str(cmake), "--version"], text=True).splitlines()[0] != "cmake version 4.2.3":
            raise RuntimeError("Pinned CMake version mismatch")
        if subprocess.check_output([str(ninja), "--version"], text=True).strip() != "1.13.2":
            raise RuntimeError("Pinned Ninja version mismatch")
        if "Pkg.Revision = 29.0.13113456-beta1" not in (ndk / "source.properties").read_text():
            raise RuntimeError("Pinned NDK revision mismatch")
        stage = output.with_name(output.name + ".partial")
        if stage.exists():
            shutil.rmtree(stage)
        stage.mkdir(parents=True)
        for name, content in helper.notices(source, pcre, ndk).items():
            dest = stage / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(content)
        notice = stage / "assets/mozilla-native/THIRD_PARTY.md"
        notice.write_bytes((buildroot / "engine-mozilla/THIRD_PARTY.md").read_bytes())
        (stage / "assets/mozilla-native/OPENRAYNEO_SOURCE.txt").write_text(
            "Mozilla native source: " + SOURCE_URL + "\nSHA-256: " + SOURCE_SHA256 +
            "\nNative source and JNI code reused without changes from upstream v0.2.0."
            "\nMozilla translation models: MPL-2.0, https://github.com/mozilla/translations\n")
        for code in ("en", "zh"):
            dest = stage / f"assets/mozilla/prefixes/{code}.txt"
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source / f"inference/3rd_party/ssplit-cpp/nonbreaking_prefixes/nonbreaking_prefix.{code}", dest)
        compiled = cache / "compiled-v1"
        cache_enabled = os.environ.get("OPENRAYNEO_CI_NATIVE_CACHE") == "1"
        for abi in abis:
            if abi not in manifest["settings"]["abis"]:
                raise RuntimeError("Mozilla native engine supports only arm64-v8a and x86_64")
            dest = stage / f"jni/{abi}/libmozilla_jni.so"
            dest.parent.mkdir(parents=True, exist_ok=True)
            # Source digest covers the pinned upstream recipe, patches, tool manifests
            # and sources; our script digest covers all local flags and behavior.
            recipe = {
                "source": SOURCE_SHA256,
                "script": sha256(Path(__file__)),
                "tools": sha256(manifest_path),
                "host": platform.system() + "/" + platform.machine(),
                "abi": abi,
            }
            if cache_enabled and restore_compiled_library(compiled, abi, recipe, dest, helper.elf_inventory):
                continue
            if cache_enabled:
                print(f"Mozilla native cache MISS: {abi}; building pinned source", flush=True)
            build = cache / f"build-{abi}-{SOURCE_SHA256[:16]}"
            command = [str(cmake), "-S", str(buildroot / "engine-mozilla/src/main/cpp"), "-B", str(build), "-G", "Ninja",
                       f"-DCMAKE_MAKE_PROGRAM={ninja}", "-DCMAKE_BUILD_TYPE=Release", f"-DMOZILLA_SOURCE={source}",
                       f"-DMOZILLA_PCRE_SOURCE={pcre}", f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake",
                       f"-DANDROID_ABI={abi}", "-DANDROID_PLATFORM=android-28", "-DANDROID_STL=c++_static"]
            subprocess.run(command, check=True)
            subprocess.run([str(cmake), "--build", str(build), "--target", "mozilla_jni", "-j", "2"], check=True)
            shutil.copyfile(build / "jni/libmozilla_jni.so", dest)
            subprocess.run([str(ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"), "--strip-unneeded", str(dest)], check=True)
            helper.elf_inventory(dest.read_bytes(), abi)
            if cache_enabled:
                save_compiled_library(compiled, abi, recipe, dest)
        if output.exists():
            shutil.rmtree(output)
        stage.replace(output)
        print(f"Prepared Mozilla native source {SOURCE_SHA256[:16]} for {','.join(abis)}", flush=True)

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--abis", required=True)
    args = parser.parse_args()
    prepare(args.cache.resolve(), args.output.resolve(), args.abis.split(","))

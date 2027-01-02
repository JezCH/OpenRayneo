#!/usr/bin/env python3
"""Build a LOCAL ONLY QNN-capable arm64 Sherpa AAR from the exact CPU release.
Requires Python 3.11+, locally licensed QNN SDK 2.40.0.251030,
Android NDK, CMake and network access for the pinned upstream dependencies.
No SDK redistribution. Use a Sherpa v2.0.1 clone and the official SM8550
10-second binary archive from the asr-models-qnn-binary release.
Usage: OPENRAYNEO_QNN_LOCAL_ONLY=1 python3 scripts/prepare-android-qnn-trial.py --sherpa-source /path/to/sherpa-onnx \
  --stock-aar android/app/libs/sherpa-onnx-2.0.1.aar --model-archive /path/to/SM8550.tar.bz2
Then cd android; OPENRAYNEO_QNN_LOCAL_ONLY=1 ./gradlew :app:assembleValidation \
  -Popenrayneo.qnnTrialAar=/absolute/path/.build/qnn-trial/sherpa-onnx-2.0.1-qnn-trial.aar \
  -Popenrayneo.asrCpuProfile=3,2,8
This does not publish or sign with the distribution key.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tarfile
import tempfile
import zipfile
import xml.etree.ElementTree as ET

REV = "af2d8d81dbfa61c4cea4c568da78f3982edca005"
STOCK_SHA = "a8d09d1d32f3eb8520482c6d3d43fae674681c5b050385967c70a3c2c9bf0ee7"
MODEL_SHA = "070d2c3dd3aa707721b1ccfaf00a9334cf1f9dd7674d8446b0498b130af859cb"
MODEL_NAME = "sherpa-onnx-qnn-SM8550-binary-10-seconds-sense-voice-zh-en-ja-ko-yue-2024-07-17-int8"
SDK = "2.40.0.251030"
HOST = ("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so", "libQnnHtpV73Stub.so")
SKEL = "libQnnHtpV73Skel.so"
CORE = ("libsherpa-onnx-jni.so", "libonnxruntime.so")
ANDROID_NS = "http://schemas.android.com/apk/res/android"
ANDROID_NAME = "{" + ANDROID_NS + "}name"
ANDROID_REQUIRED = "{" + ANDROID_NS + "}required"
VENDOR_RPC = "libcdsprpc.so"


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def qnn_vendor_manifest(xml):
    """Expose the optional DSP RPC vendor library only via the trial AAR.

    Matches the pinned Sherpa Android QNN demo. API 31+ restricts access to
    vendor libraries; absent this declaration deviceCreate can fail (14001).
    Never package the vendor library itself or require it on unsupported phones.
    """
    ET.register_namespace("android", ANDROID_NS)
    root = ET.fromstring(xml)
    require(root.tag == "manifest", "invalid stock AAR manifest")
    applications = root.findall("application")
    require(len(applications) <= 1, "multiple application elements in stock AAR")
    app = applications[0] if applications else ET.SubElement(root, "application")
    matches = [node for node in app.findall("uses-native-library")
               if node.get(ANDROID_NAME) == VENDOR_RPC]
    require(len(matches) <= 1, "duplicate QNN vendor library declaration")
    if matches:
        require(matches[0].get(ANDROID_REQUIRED) == "false",
                "unexpected required QNN vendor library declaration")
    else:
        ET.SubElement(app, "uses-native-library",
                      {ANDROID_NAME: VENDOR_RPC, ANDROID_REQUIRED: "false"})
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def verify_qnn_vendor_manifest(xml):
    root = ET.fromstring(xml)
    matches = [node for node in root.findall("application/uses-native-library")
               if node.get(ANDROID_NAME) == VENDOR_RPC]
    require(len(matches) == 1 and matches[0].get(ANDROID_REQUIRED) == "false",
            "trial AAR missing optional QNN DSP vendor library")


def elf_machine(path, machine):
    with path.open("rb") as f:
        head = f.read(20)
    require(len(head) == 20 and head[:4] == b"\x7fELF" and head[5] == 1
            and struct.unpack("<H", head[18:20])[0] == machine,
            f"ELF architecture mismatch: {path}")
    if machine == 183:
        require(head[4] == 2, f"not ELF64: {path}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sherpa-source", type=Path, required=True)
    parser.add_argument("--stock-aar", type=Path, required=True)
    parser.add_argument("--model-archive", type=Path, required=True)
    args = parser.parse_args()
    require(os.environ.get("OPENRAYNEO_QNN_LOCAL_ONLY") == "1" and not
            any(os.environ.get(k) for k in ("CI", "GITHUB_ACTIONS", "OPENRAYNEO_SIGNING_KEYSTORE")),
            "local authorized SDK experiment only, not CI/distribution")
    sdk = Path(os.environ["QNN_SDK_ROOT"]).resolve(strict=True)
    ndk = Path(os.environ["ANDROID_NDK"]).resolve(strict=True)
    require(sdk.name == SDK and (ndk / "build/cmake/android.toolchain.cmake").is_file(),
            "exact SDK version directory and Android NDK required")
    stock = args.stock_aar.resolve(strict=True)
    archive = args.model_archive.resolve(strict=True)
    require(digest(stock) == STOCK_SHA, "stock release AAR digest mismatch")
    require(digest(archive) == MODEL_SHA, "SM8550 context archive digest mismatch")
    hosts = {name: sdk / "lib/aarch64-android" / name for name in HOST}
    skel = sdk / "lib/hexagon-v73/unsigned" / SKEL
    for path in hosts.values():
        elf_machine(path, 183)
    elf_machine(skel, 164)
    with zipfile.ZipFile(stock) as aar:
        entries = set(aar.namelist())
        require("classes.jar" in entries and "AndroidManifest.xml" in entries
                and all("jni/arm64-v8a/" + n in entries for n in CORE),
                "stock AAR structure mismatch")
        original_jni = aar.read("jni/arm64-v8a/libsherpa-onnx-jni.so")
        print("Stock ARM64 QNN marker presence (not execution proof):",
              {s.decode(): s in original_jni for s in (b"QnnInterface_getProviders", b"QnnSystemInterface_getProviders")})
    out = Path(__file__).resolve().parents[1] / ".build/qnn-trial"
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="build-", dir=out) as tmp:
        work = Path(tmp)
        source = work / "sherpa"
        subprocess.run(["git", "clone", "--no-hardlinks", "--no-checkout",
                        str(args.sherpa_source.resolve(strict=True)), str(source)], check=True)
        subprocess.run(["git", "-C", str(source), "checkout", "--detach", REV], check=True)
        actual = subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip()
        require(actual == REV, "Sherpa source mismatch")
        # Fail closed at the actual feature shape boundary; stock code warns
        # then truncates. Only the trial SenseVoice QNN path is changed.
        native = source / "sherpa-onnx/csrc/qnn/offline-sense-voice-model-qnn.cc"
        code = native.read_text()
        anchor = "    return ApplyLfrForFixedShape(\n        in, /*input_dim=*/80, meta_data_.window_size, meta_data_.window_shift,\n        expected_num_frames_);"
        guard = """    if (!in.empty() && (in.size() % 80 != 0 ||
        expected_num_frames_ <= 0 || meta_data_.window_shift <= 0 ||
        1 + (in.size() / 80 - 1) / meta_data_.window_shift >
            static_cast<size_t>(expected_num_frames_))) {
      SHERPA_ONNX_LOGE("EDITH QNN input exceeds actual model frame capacity");
      SHERPA_ONNX_EXIT(-1);
    }
"""
        require(code.count(anchor) == 1, "native frame guard anchor mismatch")
        native.write_text(code.replace(anchor, guard + anchor))
        env = dict(os.environ, QNN_SDK_ROOT=str(sdk), ANDROID_NDK=str(ndk),
                   BUILD_SHARED_LIBS="ON", SHERPA_ONNX_ENABLE_JNI="ON",
                   SHERPA_ONNX_ENABLE_QNN="ON", SHERPA_ONNX_ENABLE_RKNN="OFF",
                   SHERPA_ONNX_ENABLE_TTS="ON", SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION="ON",
                   SHERPA_ONNX_ENABLE_BINARY="OFF", SHERPA_ONNX_ONNXRUNTIME_VERSION="1.28.2")
        # Do not let a machine-wide ORT override change the pinned ABI.
        for key in ("SHERPA_ONNXRUNTIME_LIB_DIR", "SHERPA_ONNXRUNTIME_INCLUDE_DIR", "SHERPA_ONNX_ONNXRUNTIME_ROOT"):
            env.pop(key, None)
        subprocess.run(["bash", "build-android-arm64-v8a.sh"], cwd=source, env=env, check=True)
        build = source / "build-android-arm64-v8a"
        cache = (build / "CMakeCache.txt").read_text()
        require("SHERPA_ONNX_ENABLE_QNN:BOOL=ON" in cache and "SHERPA_ONNX_ENABLE_JNI:BOOL=ON" in cache,
                "QNN/JNI build flags not effective")
        built = {n: build / "install/lib" / n for n in CORE}
        for path in built.values():
            elf_machine(path, 183)
        assets = {SKEL: skel}
        with tarfile.open(archive, "r:bz2") as tar:
            for name in ("model.bin", "tokens.txt", "LICENSE"):
                matches = [m for m in tar.getmembers()
                           if m.name.removeprefix("./") == MODEL_NAME + "/" + name]
                require(len(matches) == 1, "missing or duplicate model archive member")
                member = matches[0]
                require(member.isfile() and member.size > 0, "invalid model archive member")
                dest = work / name
                with tar.extractfile(member) as src, dest.open("wb") as dst:
                    shutil.copyfileobj(src, dst)
                assets[name] = dest
        info = {"sdk": SDK, "soc": "SM8550", "maxSamples": 160000,
                "sherpaRevision": REV, "stockAarSha256": STOCK_SHA, "modelArchiveSha256": MODEL_SHA,
                "files": {n: {"size": p.stat().st_size, "sha256": digest(p)} for n, p in assets.items()},
                "native": {n: digest(p) for n, p in (built | hosts).items()}}
        target = out / "sherpa-onnx-2.0.1-qnn-trial.aar"
        part = work / target.name
        with zipfile.ZipFile(stock) as original, zipfile.ZipFile(part, "w", zipfile.ZIP_DEFLATED) as trial:
            for entry in original.infolist():
                name = entry.filename
                if name.startswith("jni/"):
                    if not name.startswith("jni/arm64-v8a/") or Path(name).name in (built | hosts):
                        continue
                require(not name.startswith("assets/qnn-trial/"), "unexpected existing QNN assets")
                data = original.read(entry)
                if name == "AndroidManifest.xml":
                    data = qnn_vendor_manifest(data)
                trial.writestr(entry, data)
            for name, path in (built | hosts).items():
                trial.write(path, "jni/arm64-v8a/" + name)
            for name, path in assets.items():
                trial.write(path, "assets/qnn-trial/" + name)
            trial.writestr("assets/qnn-trial/manifest.json", json.dumps(info, sort_keys=True))
        with zipfile.ZipFile(part) as trial:
            require(trial.testzip() is None and len(trial.namelist()) == len(set(trial.namelist())),
                    "AAR CRC/duplicate entry failure")
            verify_qnn_vendor_manifest(trial.read("AndroidManifest.xml"))
        os.replace(part, target)
        print("LOCAL ONLY, do not redistribute:", target, "sha256:", digest(target))


if __name__ == "__main__":
    main()

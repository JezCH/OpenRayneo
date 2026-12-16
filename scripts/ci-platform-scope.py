#!/usr/bin/env python3
"""Conservative build scope for the existing Android and macOS workflows."""
import os
import re
import subprocess
import sys

DOCS = {b"README.md", b"AGENTS.md", b"docs/protocol.md",
        b".agents/skills/wearable-outcome/SKILL.md",
        b".agents/skills/wearable-outcome/references/integration.md",
        b"scripts/pr-batch.mjs"}
ANDROID_ONLY = {
    b"android/app/src/main/AndroidManifest.xml", b"android/app/build.gradle.kts",
    b"android/build.gradle.kts", b"android/settings.gradle.kts", b"android/gradle.properties",
    b"android/gradlew", b"android/gradlew.bat", b"scripts/prepare-android-bundled-speech.py",
    b"scripts/prepare-android-bundled-translation.py", b"scripts/prepare-android-mozilla.py",
    b"scripts/capture-android-ui.py", b".github/workflows/android-apk.yml",
    b"scripts/ui-evidence-scope.py", b"scripts/ui-evidence-plan-test.py",
    b".github/workflows/android-ui-evidence.yml",
}
MAC_ONLY = {
    b"Package.swift", b"Package.resolved", b"Info.plist", b"docs/runbook.md",
    b"scripts/build-app.sh", b"scripts/build-audio-driver.sh", b"scripts/package-audio-driver.sh",
    b"scripts/prepare-mac-voice.sh", b"assets/icons/OpenRayneo.icns", b".github/workflows/build.yml",
}
ANDROID_PREFIXES = (b"android/app/src/main/java/", b"android/app/src/main/res/",
                    b"android/app/src/test/", b"android/app/src/androidTest/",
                    b"android/tests/", b"android/gradle/wrapper/")
MAC_PREFIXES = (b"Sources/", b"Drivers/OpenRayneoAudio/")


def git(*args):
    return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL)


def independent(platform, path):
    # Mac packaging uses Android voice assets and prepare-android-voice.sh.
    # Shared API scripts, voice licenses, plugin code and unknown files run both.
    if platform == "mac":
        return path in DOCS or path in ANDROID_ONLY or path.startswith(ANDROID_PREFIXES)
    return path in DOCS or path in MAC_ONLY or path.startswith(MAC_PREFIXES)


def prove_main_ancestor(before, actual):
    try:
        git("merge-base", "--is-ancestor", before, actual)
        return
    except subprocess.CalledProcessError:
        if git("rev-parse", "--is-shallow-repository").strip() != b"true":
            raise
    # The existing checkout fetches two commits. A multi-commit main push
    # can hide its real baseline and waste an unrelated platform build.
    # Deepen only the pinned checkout, once, with a bounded time and depth.
    # A missing/unreachable baseline or any fetch failure still runs the build.
    subprocess.run(["git", "fetch", "--no-tags", "--deepen=32", "origin", actual],
                   check=True, timeout=30, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL)
    git("merge-base", "--is-ancestor", before, actual)


def changed_paths():
    event = os.environ.get("GITHUB_EVENT_NAME")
    actual = git("rev-parse", "HEAD").decode().strip()
    if actual != os.environ.get("GITHUB_SHA"):
        raise ValueError("checkout identity mismatch")
    if event == "pull_request":
        parents = git("rev-parse", "HEAD^1", "HEAD^2").decode().split()
        if len(parents) != 2 or parents[1] != os.environ.get("PR_HEAD"):
            raise ValueError("PR merge identity mismatch")
        before = parents[0]
    elif event == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main":
        before = os.environ.get("PUSH_BEFORE", "")
        if not re.fullmatch(r"[0-9a-f]{40}", before) or before == "0" * 40:
            raise ValueError("missing push baseline")
        prove_main_ancestor(before, actual)
    else:
        raise ValueError("manual, promotion or unknown event")
    # Include both sides of renames; NUL-safe paths, exact tested tree.
    return [p for p in git("diff", "--no-renames", "--name-only", "-z", before, actual).split(b"\0") if p]


def decide(platform):
    try:
        paths = changed_paths()
        skip = bool(paths) and all(independent(platform, p) for p in paths)
        return skip, "independent build inputs" if skip else "affected or empty change scope", paths
    except (subprocess.SubprocessError, ValueError, OSError) as exc:
        return False, "scope not proved: " + str(exc), []


def main():
    if len(sys.argv) != 2 or sys.argv[1] not in {"android", "mac"}:
        raise SystemExit("usage: ci-platform-scope.py android|mac")
    platform = sys.argv[1]
    skip, reason, paths = decide(platform)
    print(f"{platform}: {'skip build' if skip else 'run build'} ({reason})")
    print("Changed paths:", [os.fsdecode(p) for p in paths])
    with open(os.environ["GITHUB_OUTPUT"], "a") as f:
        f.write("skip=" + str(skip).lower() + "\n")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write(f"{platform}: {'build not applicable' if skip else 'build required'} ({reason})\n")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Decide which Android UI evidence suites a change actually needs.

This file is the single source of truth for the suite names. The capture script
(`capture-android-ui.py`) and the workflow read them from here, so adding a
suite is one edit rather than three copies that drift apart.

The classification fails open: any uncertainty selects every suite, because a
classifier error must never hide a defect. The pure parts are imported by
`ui-evidence-plan-test.py`, which proves the plan offline before an emulator is
started.
"""
import argparse
import json
import os
import re
import subprocess
import sys

# Every evidence suite, in the order the capture script runs them.
ALL = ("task-first", "ai-edit", "settings-ux", "daily-tools", "clock-ux",
       "caption-ux", "optical-controls", "lyrics-ux", "nexus-ux")

# Normal PRs prove navigation and core interaction, not all appearance variants.
SMOKE = ("task-first", "ai-edit")
CASES = ("dark-393dp", "light-393dp", "dark-320dp-large")

PREFIX = "android/app/src/main/java/com/openrayneo/android/"
PIPELINE = {".github/workflows/android-ui-evidence.yml",
            "scripts/capture-android-ui.py",
            "scripts/edith-record-fixture.py",
            "scripts/ui-evidence-scope.py",
            "scripts/ui-evidence-plan-test.py"}
SHARED = {"AppModel", "AppSettings", "CompanionApp", "CompanionTheme",
          "OpticalComponents", "OpticalFrame", "MainActivity", "CompanionRoutePolicy",
          "FeatureStatusPolicy", "ServiceReadiness"}
GROUPS = {
    "task-first": {"AssistantScreen", "ConversationScreen", "CompanionLibraryScreen",
                   "MemoryQuestionDialog", "RecordSearchPolicy", "OrdinaryContextDialog",
                   "UserHomeScreens", "HomeFeatureDashboard", "ExistingFeatureAccessScreens",
                   "KoreanToolsScreens", "OfficialAppConnectionControls", "AboutYouSection", "TopicSection", "FollowUpSection",
                   "OfflineNativeRouteSettings", "EdithPrecisionCore", "EdithPrecisionGeometry", "EdithSpectrum"},
    "ai-edit": {"AssistantScreen", "UserHomeScreens", "AiWorkQueuePolicy", "ModelSelectionScreen"},
    "settings-ux": {"SetupScreens", "ModelSelectionScreen", "VoiceSettingsScreen",
                    "SystemStatusScreen", "SystemStatusPolicy", "AppUpdateScreen", "RecordMigrationScreen",
                    "GlassesSettingsScreen", "GlassesDeviceSettings", "OrdinaryContextDialog"},
    "daily-tools": {"KoreanToolsScreens", "CompanionContentScreen", "PhoneNotificationScreen",
                    "VoiceSettingsScreen", "SetupScreens", "PhoneMediaScreen", "TeleprompterLibrary", "OfficialAppConnectionControls"},
    "clock-ux": {"KoreanToolsScreens", "LocalClockPolicy"},
    "caption-ux": {"MediaCaptionScreen", "MediaCaptionState", "NativeDualCaptionPolicy", "KoreanToolsScreens", "UserHomeScreens"},
    "optical-controls": {"GlassesSettingsScreen", "SystemStatusScreen", "SystemStatusPolicy",
                         "ExternalHudScreen", "ScopedHudKeyControls", "ExistingFeatureAccessScreens", "GlassesPreview"},
    "lyrics-ux": {"PhoneMediaScreen", "TimedLyrics", "TeleprompterLibrary", "KoreanToolsScreens"},
    "nexus-ux": {"SystemStatusScreen", "SystemStatusPolicy", "NexusBoundaries", "NexusCurrentIssues",
                 "NexusFeatureCatalog", "NexusResources", "NexusSelfStatus", "NexusTimeline", "DiagnosticTrace", "DiagnosticClipboard"},
}

SUFFIXES = ("Screen", "Screens", "Dialog", "Panel", "Section", "Theme", "Preview",
            "Previews", "Control", "Controls")


def git(*args):
    return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL)


def git_contains_composable(path, before):
    """Check both revisions, including removed UI and renamed files.

    Missing history or an unreadable blob raises, and the caller fails open.
    """
    found = False
    for revision in (before, "HEAD"):
        if git("ls-tree", "-z", revision, "--", path):
            found = True
            if b"Composable" in git("show", revision + ":" + path):
                return True
    if not found:
        raise ValueError("changed source absent in both revisions")
    return False


def classify(paths, contains_composable, before, suites=ALL):
    """Map changed paths to the suites that can observe them.

    An empty result means the change cannot move a captured screen; the caller
    decides whether that is acceptable for this event.
    """
    selected = set()
    for path in paths:
        if path in PIPELINE or path.startswith("android/app/src/main/res/") or (
                path.startswith("android/") and (path.endswith((".gradle", ".gradle.kts", ".toml", ".properties", "AndroidManifest.xml")))):
            return tuple(suites)
        if path.startswith(PREFIX) and path.endswith(".kt"):
            name = path[len(PREFIX):-3]
            if name in SHARED:
                return tuple(suites)
            matches = {suite for suite, owners in GROUPS.items() if name in owners}
            if matches:
                selected.update(matches)
            elif name.endswith(SUFFIXES) or name.startswith("Optical"):
                return tuple(suites)
            elif contains_composable(path, before):
                return tuple(suites)
        elif path.startswith(("android/app/src/main/java/", "android/app/src/main/kotlin/")) and path.endswith(".kt"):
            if contains_composable(path, before):
                return tuple(suites)
    return tuple(s for s in suites if s in selected)


# Only opaque literal changes inside the two existing Material palette
# declarations are eligible for the short visual profile.
PALETTE_PATH = PREFIX + "CompanionTheme.kt"


def palette_literals_only(before, after):
    def mask(source):
        for name, scheme in ((b"Day", b"lightColorScheme"), (b"Night", b"darkColorScheme")):
            pattern = rb"(?ms)^private val " + name + rb" =\n    " + scheme + rb"\(\n.*?^    \)\n"
            matches = list(re.finditer(pattern, source))
            if len(matches) != 1:
                return None
            match = matches[0]
            block, count = re.subn(
                rb"(?m)^(        [A-Za-z][A-Za-z0-9]* = Color\(0x)FF[0-9A-Fa-f]{6}(\),)$",
                rb"\g<1>FF000000\g<2>", match.group())
            if not count:
                return None
            source = source[:match.start()] + block + source[match.end():]
        return source
    left, right = mask(before), mask(after)
    return before != after and left is not None and left == right


# Preserve the existing populated-archive path contract; use the same proved
# comparison as the UI plan, not a separate shell diff in every emulator.
ARCHIVE_PATH = re.compile(
    r"(^\.github/workflows/android-ui-evidence\.yml$"
    r"|^scripts/(edith-record-fixture|capture-android-ui|ui-evidence-scope|ui-evidence-plan-test)\.py$"
    r"|^android/app/src/main/(res/|AndroidManifest\.xml$)"
    r"|/(Conversation[^/]*|Record[^/]*|AppModel|AppSettings|BridgeService|MainActivity|CompanionApp|CompanionRoutePolicy|CompanionTheme|Optical[^/]*)\.kt$"
    r"|^android/.*\.(gradle|gradle\.kts|toml|properties)$)"
)


def archive_required(event, profile, actual, details):
    if profile == "none":
        return False
    if profile == "full":
        return True
    if "task-first" not in actual:
        return False
    if event != "pull_request" or not details.get("proved"):
        return True
    if details.get("palette_only"):
        return False
    return any(ARCHIVE_PATH.search(path) for path in details["paths"])


def select(event, head, draft, sha, suites=ALL, details=None):
    """Return (capture, suites, reason) for this event.

    Every failure inside the proof selects all suites: an unproved scope is not
    evidence that nothing changed.
    """
    if details is not None:
        details.clear()
    reason = "manual or uncertain scope"
    selected = tuple(suites)
    if event != "pull_request":
        return True, selected, reason
    try:
        actual = git("rev-parse", "HEAD").decode().strip()
        parents = git("rev-parse", "HEAD^1", "HEAD^2").decode().split()
        if actual != sha or len(parents) != 2 or parents[1] != head:
            raise ValueError("PR merge identity mismatch")
        changed = git("diff", "--no-renames", "--name-only", "-z", parents[0], "HEAD")
        paths = [os.fsdecode(p) for p in changed.split(b"\0") if p]
        palette = paths == [PALETTE_PATH] and palette_literals_only(
            git("show", parents[0] + ":" + PALETTE_PATH),
            git("show", "HEAD:" + PALETTE_PATH))
        selected = tuple(s for s in suites if s in SMOKE) if palette else classify(
            paths, git_contains_composable, parents[0], suites)
        reason = ("proved opaque palette literals only" if palette else
                  "UI change scope" if selected else "no identified UI change; manual evidence available")
        if draft == "true" and not PIPELINE.intersection(paths):
            selected = ()
            reason = "draft; UI evidence deferred until ready for review"
        if details is not None:
            details.update(proved=True, paths=paths, palette_only=palette)
    except (subprocess.SubprocessError, ValueError, OSError) as exc:
        selected = tuple(suites)
        reason = "scope not proved: " + type(exc).__name__
    return bool(selected), selected, reason


def pinned_full_request(body, head, head_ref, same_repo):
    """Opt in before the final push; no privileged dispatch or ready transition."""
    markers = [line.strip() for line in body.splitlines()
               if line.strip().startswith("UI-Evidence:")]
    if not markers:
        return False
    if markers != ["UI-Evidence: full"]:
        raise ValueError("invalid or duplicate PR UI-Evidence marker")
    pins = [line.strip() for line in body.splitlines()
            if line.strip().startswith("Candidate:")]
    if not same_repo or not head_ref.startswith("batch/") or len(head) != 40 or pins != ["Candidate: " + head]:
        raise ValueError("full PR evidence requires a same-repository batch and exact Candidate pin")
    return True


def execution_profile(event, capture, affected, requested="", focused="", pr_full=False,
                      palette_only=False, requested_case="auto"):
    """Separate change classification from the amount of UI evidence required."""
    if event == "pull_request":
        if pr_full:
            return "full", ALL, CASES
        if not capture:
            return "none", (), CASES[:1]
        if palette_only:
            return "focused", SMOKE, CASES[:2]
        # Never replace known affected coverage with unrelated smoke checks.
        # Keep the baseline; add the affected suites in one normal appearance.
        actual = tuple(suite for suite in ALL if suite in SMOKE or suite in affected)
        return ("smoke" if actual == SMOKE else "focused"), actual, CASES[:1]
    if event != "workflow_dispatch":
        raise ValueError("unsupported UI evidence event: " + event)
    profile = requested or "full"
    requested_case = requested_case or "auto"
    if requested_case not in ("auto", *CASES):
        raise ValueError("unknown focused screen case")
    if profile == "full":
        if focused.strip() or requested_case != "auto":
            raise ValueError("suite and screen selection are only valid for focused evidence")
        return "full", ALL, CASES
    if profile == "focused":
        chosen = focused.split()
        if not chosen or len(set(chosen)) != len(chosen) or set(chosen) - set(ALL):
            raise ValueError("focused evidence requires unique valid suite names")
        cases = CASES[:1] if requested_case == "auto" else (requested_case,)
        return "focused", tuple(suite for suite in ALL if suite in chosen), cases
    raise ValueError("invalid UI evidence profile: " + profile)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--suites", nargs="+", choices=ALL, default=list(ALL))
    a = p.parse_args()
    suites = tuple(s for s in a.suites)
    details = {}
    try:
        capture, selected, reason = select(os.environ.get("EVENT", ""),
                                           os.environ.get("PR_HEAD", ""),
                                           os.environ.get("PR_DRAFT", ""),
                                           os.environ.get("GITHUB_SHA", ""),
                                           suites, details=details)
    except BaseException as exc:  # never let the plan fail silently
        details.clear()
        capture, selected, reason = True, suites, "scope not proved: " + type(exc).__name__
    event = os.environ.get("EVENT", "")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    pr_full = event == "pull_request" and pinned_full_request(
        os.environ.get("PR_BODY", ""), os.environ.get("PR_HEAD", ""),
        os.environ.get("PR_HEAD_REF", ""),
        bool(repo) and os.environ.get("PR_HEAD_REPO", "") == repo)
    if pr_full and reason.startswith("scope not proved"):
        raise ValueError("cannot bind full evidence to the pinned PR merge tree")
    if pr_full:
        reason = "explicit pinned major candidate; full evidence"
        selected = suites
    # Scope failures retain all potentially affected suites in one normal case.
    profile, actual, cases = execution_profile(
        event, capture, selected,
        os.environ.get("REQUESTED_PROFILE", ""), os.environ.get("REQUESTED_SUITES", ""),
        pr_full=pr_full, palette_only=details.get("palette_only", False),
        requested_case=os.environ.get("REQUESTED_CASE", "auto"))
    capture = bool(actual)
    archive = archive_required(event, profile, actual, details)
    print("UI evidence:", profile, reason, actual, cases, "archive:", archive, flush=True)
    outputs = os.environ.get("GITHUB_OUTPUT")
    if outputs:
        with open(outputs, "a") as f:
            f.write("capture=" + str(capture).lower() + "\n")
            f.write("archive=" + str(archive).lower() + "\n")
            f.write("profile=" + profile + "\n")
            f.write("suites=" + " ".join(actual) + "\n")
            f.write("matrix=" + json.dumps({"case": list(cases)}, separators=(",", ":")) + "\n")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write("UI evidence: " + reason + "\n\n")
            f.write("Profile: " + profile + "\n\n")
            f.write("Affected suites: " + (", ".join(selected) or "none") + "\n\n")
            f.write("Executed suites: " + (", ".join(actual) or "none (not UI acceptance)") + "\n")
            f.write("Cases: " + ", ".join(cases) + "\n" if capture else "")
            f.write("Populated archive: " + ("required in each selected case" if archive else "not selected; not archive acceptance") + "\n")
            if profile != "full":
                f.write("\nNot full UI regression. Major release candidates require full evidence.\n")
    return 0 if actual or not capture else 1


if __name__ == "__main__":
    sys.exit(main())

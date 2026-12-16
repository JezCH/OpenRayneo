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
import subprocess
import sys

# Every evidence suite, in the order the capture script runs them.
ALL = ("task-first", "ai-edit", "settings-ux", "daily-tools", "clock-ux",
       "caption-ux", "optical-controls", "lyrics-ux", "nexus-ux")

# Normal PRs prove navigation and core interaction, not all appearance variants.
SMOKE = ("task-first", "ai-edit")
CASES = ("dark-393dp", "light-393dp", "dark-320dp-large")
# Keep in sync with capture.expected_checks; the offline plan test checks every pair.
FOCUSED_CASE_EXCLUSIONS = {
    "dark-393dp": (),
    "light-393dp": ("settings-ux", "daily-tools", "clock-ux", "caption-ux"),
    "dark-320dp-large": ("settings-ux", "daily-tools"),
}

PREFIX = "android/app/src/main/java/com/openrayneo/android/"
PIPELINE = {".github/workflows/android-ui-evidence.yml",
            "scripts/capture-android-ui.py",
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
    "caption-ux": {"MediaCaptionScreen", "MediaCaptionState", "NativeDualCaptionPolicy", "KoreanToolsScreens"},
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


def select(event, head, draft, sha, suites=ALL):
    """Return (capture, suites, reason) for this event.

    Every failure inside the proof selects all suites: an unproved scope is not
    evidence that nothing changed.
    """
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
        selected = classify(paths, git_contains_composable, parents[0], suites)
        reason = "UI change scope" if selected else "no identified UI change; manual evidence available"
        if draft == "true" and not PIPELINE.intersection(paths):
            selected = ()
            reason = "draft; UI evidence deferred until ready for review"
    except (subprocess.SubprocessError, ValueError, OSError) as exc:
        selected = tuple(suites)
        reason = "scope not proved: " + type(exc).__name__
    return bool(selected), selected, reason


def execution_profile(event, capture, affected, requested="", focused="", focused_case=""):
    """Separate change classification from the amount of UI evidence required."""
    if event == "pull_request":
        if focused_case.strip():
            raise ValueError("case selection is only valid for manual focused evidence")
        return ("smoke", SMOKE, CASES[:1]) if capture else ("none", (), CASES[:1])
    if event != "workflow_dispatch":
        raise ValueError("unsupported UI evidence event: " + event)
    profile = requested or "full"
    if profile == "full":
        if focused.strip() or focused_case.strip():
            raise ValueError("suite and case selection is only valid for focused evidence")
        return "full", ALL, CASES
    if profile == "focused":
        chosen = focused.split()
        if not chosen or len(set(chosen)) != len(chosen) or set(chosen) - set(ALL):
            raise ValueError("focused evidence requires unique valid suite names")
        case = focused_case.strip() or CASES[0]
        if case not in CASES:
            raise ValueError("unknown focused evidence case: " + case)
        if set(chosen).intersection(FOCUSED_CASE_EXCLUSIONS[case]):
            raise ValueError("a requested suite does not execute in focused evidence case: " + case)
        return "focused", tuple(suite for suite in ALL if suite in chosen), (case,)
    raise ValueError("invalid UI evidence profile: " + profile)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--suites", nargs="+", choices=ALL, default=list(ALL))
    a = p.parse_args()
    suites = tuple(s for s in a.suites)
    try:
        capture, selected, reason = select(os.environ.get("EVENT", ""),
                                           os.environ.get("PR_HEAD", ""),
                                           os.environ.get("PR_DRAFT", ""),
                                           os.environ.get("GITHUB_SHA", ""),
                                           suites)
    except BaseException as exc:  # never let the plan fail silently
        capture, selected, reason = True, suites, "scope not proved: " + type(exc).__name__
    # Scope failures still request smoke on a PR, never a silent skip.
    # Invalid manual requests are errors, not an expensive implicit full run.
    profile, actual, cases = execution_profile(
        os.environ.get("EVENT", ""), capture, selected,
        os.environ.get("REQUESTED_PROFILE", ""), os.environ.get("REQUESTED_SUITES", ""),
        os.environ.get("REQUESTED_CASE", ""))
    print("UI evidence:", profile, reason, actual, cases, flush=True)
    outputs = os.environ.get("GITHUB_OUTPUT")
    if outputs:
        with open(outputs, "a") as f:
            f.write("capture=" + str(capture).lower() + "\n")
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
            if profile != "full":
                f.write("\nNot full UI regression. For changed high-risk behavior use focused evidence; major release candidates require full evidence.\n")
    return 0 if actual or not capture else 1


if __name__ == "__main__":
    sys.exit(main())

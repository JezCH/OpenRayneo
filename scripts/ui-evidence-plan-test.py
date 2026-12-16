#!/usr/bin/env python3
"""Prove the UI evidence plan offline, before any emulator starts.

Runs in seconds and fails closed: the suite list, the case shards, the per-case
check counts and the workflow wiring must agree, so a run can never capture less
than it claims. No network, no emulator, no adb.
"""
import importlib.util
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "capture-android-ui.py"
SCOPE = ROOT / "scripts" / "ui-evidence-scope.py"
WORKFLOW = ROOT / ".github" / "workflows" / "android-ui-evidence.yml"

FAILURES = []


def check(ok, message):
    if not ok:
        FAILURES.append(message)
        print("FAIL " + message)
    return ok


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def plan(*args):
    out = subprocess.run([sys.executable, "-u", str(SCRIPT), "--plan", *args],
                         capture_output=True, text=True, check=True).stdout
    line = [l for l in out.splitlines() if l.startswith("UI_PLAN ")][-1]
    return json.loads(line[len("UI_PLAN "):])


def main():
    capture = load("capture_android_ui", SCRIPT)
    scope = load("ui_evidence_scope", SCOPE)
    workflow = WORKFLOW.read_text()

    # 1. One suite list, two readers.
    check(tuple(scope.ALL) == tuple(capture.SUITES),
          "scope suites %r != capture suites %r" % (scope.ALL, capture.SUITES))
    check(len(set(scope.ALL)) == len(scope.ALL), "duplicate suite name")
    for suite in scope.ALL:
        check(suite in scope.GROUPS, "suite without an owning group: " + suite)

    # 2. The selected profiles must use exactly the existing cases.
    check(scope.CASES == capture.CASE_NAMES, "scope/capture cases differ")
    for name in capture.CASE_NAMES:
        appearance, size, density, scale = capture.CASE_BY_NAME[name][1:]
        check(re.fullmatch(r"\d+x\d+", size) is not None, name + ": bad screen size")
        check(appearance in ("dark", "light"), name + ": unknown appearance")
        check(density > 0 and scale > 0, name + ": bad density or font scale")
    check(scope.execution_profile("pull_request", True, scope.ALL)
          == ("smoke", scope.SMOKE, scope.CASES[:1]), "PR must select one smoke case")
    check(scope.execution_profile("pull_request", False, ())
          == ("none", (), scope.CASES[:1]), "non-UI PR must skip capture")
    check(scope.execution_profile("workflow_dispatch", True, scope.ALL)
          == ("full", scope.ALL, scope.CASES), "manual default must remain full")
    check(scope.execution_profile("workflow_dispatch", True, scope.ALL, "focused", "nexus-ux")
          == ("focused", ("nexus-ux",), scope.CASES[:1]), "focused selection incorrect")
    check(scope.execution_profile("workflow_dispatch", True, scope.ALL, "focused", "nexus-ux", "dark-320dp-large")
          == ("focused", ("nexus-ux",), ("dark-320dp-large",)), "focused small-screen case selection incorrect")
    for case in scope.CASES:
        for suite in scope.ALL:
            runs = capture.expected_checks((suite,), case) > capture.expected_checks((), case)
            try:
                result = scope.execution_profile("workflow_dispatch", True, scope.ALL, "focused", suite, case)
            except ValueError:
                check(not runs, "executable focused suite rejected: " + case + "/" + suite)
            else:
                check(runs and result == ("focused", (suite,), (case,)),
                      "nonexecuting or wrong focused suite accepted: " + case + "/" + suite)
    for event, profile, suites, case in (
            ("workflow_dispatch", "full", "", "dark-320dp-large"),
            ("workflow_dispatch", "focused", "nexus-ux", "typo"),
            ("workflow_dispatch", "focused", "nexus-ux settings-ux", "dark-320dp-large"),
            ("pull_request", "", "", "dark-320dp-large"),
            ("workflow_dispatch", "focused", "nexus-ux", "dark-393dp light-393dp")):
        try:
            scope.execution_profile(event, True, scope.ALL, profile, suites, case)
        except ValueError:
            pass
        else:
            check(False, "invalid focused case accepted: " + case)
    for profile, suites in (("focused", ""), ("focused", "typo"), ("focused", "nexus-ux nexus-ux"),
                            ("full", "nexus-ux"), ("unknown", "")):
        try:
            scope.execution_profile("workflow_dispatch", True, scope.ALL, profile, suites)
        except ValueError:
            pass
        else:
            check(False, "invalid manual profile accepted: " + profile + " " + suites)
    smoke = plan("--case", scope.CASES[0], "--suites", *scope.SMOKE)
    check(smoke["checks"] == 5 and smoke["screens"] == 5 and len(smoke["cases"]) == 1,
          "smoke must run 5 checks and capture all 5 tabs in one case")

    # 3. Ensure the workflow uses the dynamic matrix and selected suites.
    for needle in ('matrix: ${{ fromJSON(needs.plan.outputs.matrix) }}',
                   '--case "${{ matrix.case }}"', '--suites $suites', '--deadline-seconds',
                   'needs.plan.outputs.suites', 'needs.plan.outputs.profile',
                   'REQUESTED_CASE: ${{ inputs.case }}',
                   'ui-evidence-apk', 'scripts/ui-evidence-plan-test.py',
                   'pull_request:smoke', 'workflow_dispatch:full', 'workflow_dispatch:focused',
                   'test "$SHARD_RESULT" = success'):
        check(needle in workflow, "workflow is missing " + needle)

    # 4. Classification selects what can see the change, and fails open.
    composable = lambda path, before: path.endswith("CustomThing.kt")
    def suites_for(*paths):
        return scope.classify(paths, composable, "BASE")
    check(suites_for(".github/workflows/android-ui-evidence.yml") == scope.ALL,
          "a pipeline change must identify every affected suite")
    check(suites_for("android/app/src/main/res/values/strings.xml") == scope.ALL,
          "a resource change must run every suite")
    check(suites_for("android/app/build.gradle.kts") == scope.ALL,
          "a build change must run every suite")
    check(suites_for(scope.PREFIX + "AppModel.kt") == scope.ALL,
          "a shared file must run every suite")
    check(suites_for(scope.PREFIX + "AssistantScreen.kt") == ("task-first", "ai-edit"),
          "AssistantScreen must select its two owning suites")
    check(suites_for(scope.PREFIX + "LocalClockPolicy.kt") == ("clock-ux",),
          "LocalClockPolicy must select clock-ux only")
    check(suites_for(scope.PREFIX + "KeyboardPanel.kt") == scope.ALL,
          "an unowned UI suffix must run every suite")
    check(suites_for(scope.PREFIX + "CustomThing.kt") == scope.ALL,
          "an unowned file that draws UI must run every suite")
    check(suites_for(scope.PREFIX + "PlainPolicy.kt") == (),
          "a non-UI file with no owned group must select nothing")
    check(suites_for("docs/protocol.md") == (),
          "a documentation change must not need UI evidence")

    # 5. An unproved scope selects everything, and never silently nothing.
    original = scope.git
    def broken(*args):
        raise ValueError("unproved")
    scope.git = broken
    try:
        proved, selected, reason = scope.select("pull_request", "head", "false", "sha")
    finally:
        scope.git = original
    check(proved and tuple(selected) == scope.ALL, "an unproved scope must identify every affected suite")
    check(reason.startswith("scope not proved"), "an unproved scope must say so: " + reason)
    proved, selected, reason = scope.select("workflow_dispatch", "", "", "")
    check(proved and tuple(selected) == scope.ALL, "a manual run must capture every suite")

    # 6. Per-case check counts match the gates in the capture loop. These numbers
    #    are read off the gates in `main()` and must move with them.
    expected = {"dark-393dp": 17, "light-393dp": 9, "dark-320dp-large": 10}
    total = 0
    for case, count in expected.items():
        got = capture.expected_checks(capture.SUITES, case)
        check(got == count, "%s must run %d checks, plan says %d" % (case, count, got))
        total += count
    check(total == 36, "all cases must run 36 checks, plan says %d" % total)
    whole = plan("--suites", *capture.SUITES)
    check(whole["screens"] == capture.SCREENS_PER_CASE * len(capture.CASE_NAMES),
          "plan must capture %d screens" % (capture.SCREENS_PER_CASE * len(capture.CASE_NAMES)))
    check(whole["checks"] == total, "plan totals must match per-case gates")
    single = plan("--case", "light-393dp", "--suites", *capture.SUITES)
    check(len(single["cases"]) == 1 and single["cases"][0]["screens"] == 5,
          "a shard must capture exactly one case")

    # 7. A reduced suite selection must shrink the plan, not the assertion.
    task_only = plan("--case", "dark-393dp", "--suites", "task-first")
    check(task_only["checks"] == 4, "task-first alone must run 4 checks in one case, plan says %d"
          % task_only["checks"])
    check(task_only["screens"] == 5, "every shard still captures its five tab screens")

    # 8. Unknown suites are refused instead of silently ignored.
    unknown = subprocess.run([sys.executable, str(SCRIPT), "--plan", "--suites", "not-a-suite"],
                             capture_output=True, text=True)
    check(unknown.returncode != 0, "an unknown suite must be refused")

    # 9. The pipeline pass in flight still passes one switch per suite; both
    #    interfaces must select exactly the same work.
    flags = plan("--case", "dark-393dp", "--task-first", "--optical-controls")
    named = plan("--case", "dark-393dp", "--suites", "task-first", "optical-controls")
    check(flags["cases"] == named["cases"],
          "the deprecated switches must select what --suites selects")
    check(plan()["checks"] == 36, "an empty selection must mean every suite")
    check(plan("--case", "dark-393dp", "--suites", "nexus-ux")["checks"] == 3,
          "Nexus-only must count two baseline checks and one Nexus interaction")
    check(plan("--case", "dark-320dp-large", "--suites", "nexus-ux")["checks"] == 3,
          "small-screen Nexus-only must retain its interaction and baseline checks")
    check(suites_for(scope.PREFIX + "NexusCurrentIssues.kt") == ("nexus-ux",),
          "Nexus issue logic must select its evidence suite")

    if FAILURES:
        print("UI_PLAN_TEST_FAILED %d" % len(FAILURES))
        return 1
    print("UI_PLAN_TEST_OK suites=%d cases=%d checks=%d screens=%d"
          % (len(capture.SUITES), len(capture.CASE_NAMES), total, whole["screens"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())

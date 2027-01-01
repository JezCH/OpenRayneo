#!/usr/bin/env python3
"""Native Android UI evidence from the actual app, not a separate demo.
Fresh debug emulator only. No user data, credentials, external AI, recording,
Bluetooth pairing or signed distribution. Offline model weights may be absent.
"""
import argparse
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "com.openrayneo.android"
TABS = ("메인", "EDITH", "기능", "기록", "Nexus")

# Every suite the workflow can request. `ui-evidence-scope.py` owns the same
# list; `ui-evidence-plan-test.py` fails when the two drift apart.
SUITES = ("task-first", "ai-edit", "settings-ux", "daily-tools", "clock-ux",
          "caption-ux", "optical-controls", "lyrics-ux", "nexus-ux")

# The appearance cases the sweep captures. Each case is independent so the
# workflow can run one job per case: one slow suite then cannot spend another
# case's budget, and a shard reports the exact stage it reached when its own
# budget ends instead of being killed by the job timeout.
CASES = (
    ("dark-393dp", "dark", "1080x2340", 440, 1.0),
    ("light-393dp", "light", "1080x2340", 440, 1.0),
    ("dark-320dp-large", "dark", "720x1600", 360, 2.0),
)
CASE_NAMES = tuple(c[0] for c in CASES)
CASE_BY_NAME = {c[0]: c for c in CASES}
SCREENS_PER_CASE = len(TABS)


class BudgetExceeded(BaseException):
    """The shard's own budget ended; this is not an interaction failure.

    Deliberately not an Exception: the per-check handlers below must not turn a
    spent budget into one more recorded failure.
    """


DEADLINE = None             # monotonic deadline, or None when unbounded
CURRENT = {"case": None, "stage": None}
TIMINGS = []


def set_deadline(seconds):
    global DEADLINE
    DEADLINE = time.monotonic() + seconds


def check_budget():
    if DEADLINE is not None and time.monotonic() > DEADLINE:
        raise BudgetExceeded("UI evidence budget exhausted in case=%s stage=%s"
                             % (CURRENT["case"], CURRENT["stage"]))


class Stage:
    """Record how long one case or one check took.

    Every entry is flushed, so CI timestamps show where a slow run spent its
    time instead of the block-buffered burst the previous version produced.
    """

    def __init__(self, case, name):
        self.case = case
        self.name = name

    def __enter__(self):
        check_budget()
        self.start = time.monotonic()
        CURRENT["case"], CURRENT["stage"] = self.case, self.name
        return self

    def __exit__(self, *exc):
        entry = {"case": self.case, "stage": self.name,
                 "ms": int((time.monotonic() - self.start) * 1000)}
        TIMINGS.append(entry)
        print("UI_TIMING " + json.dumps(entry, ensure_ascii=False), flush=True)
        return False


def adb(*args, input_data=None, timeout=60, check=True):
    check_budget()
    return subprocess.run(["adb", *args], input=input_data, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, check=check, timeout=timeout).stdout

def wait_boot():
    for _ in range(120):
        if adb("shell", "getprop", "sys.boot_completed", timeout=10).strip() == b"1":
            if adb("shell", "pm", "path", "android", timeout=10).startswith(b"package:"):
                return
        time.sleep(3)
    raise RuntimeError("emulator boot/package manager did not become ready")

def read_window():
    check_budget()
    adb("shell", "rm", "-f", "/sdcard/optical-evidence.xml")
    subprocess.run(["adb", "shell", "uiautomator", "dump",
                    "/sdcard/optical-evidence.xml"], stdout=subprocess.PIPE,
                   stderr=subprocess.PIPE, check=True, timeout=35)
    raw = adb("exec-out", "cat", "/sdcard/optical-evidence.xml")
    root = ET.fromstring(raw)
    if root.tag != "hierarchy":
        raise ValueError("invalid hierarchy")
    return raw, root


def launcher_anr_close(root):
    # Recover only the exact unrelated launcher ANR observed in the fresh AVD.
    # Never close an EDITH ANR, crash, permission or other system dialog.
    nodes = list(root.iter("node"))
    if not any(n.get("package") == "android" and
               n.get("resource-id") == "android:id/alertTitle" and
               n.get("text") == "Pixel Launcher isn't responding" for n in nodes):
        return None
    buttons = [n for n in nodes if n.get("package") == "android" and
               n.get("resource-id") == "android:id/aerr_close" and
               n.get("enabled") == "true" and n.get("clickable") == "true"]
    return buttons[0] if len(buttons) == 1 else None


def start_checked(*intent):
    output = adb("shell", "am", "start", "-W", *intent, timeout=60).decode(errors="replace")
    print("UI_ACTIVITY_START " + output.strip().replace("\n", " | "), flush=True)
    if not re.search(r"(?m)^Status:\s*ok\s*$", output) or re.search(r"(?im)^Error(?: type \d+)?:", output):
        raise RuntimeError("Activity start failed: " + output[-1000:])


def wait_foreground(package, out, name, recover_launcher):
    # Only a real resumed Activity AND a matching foreground UI count as ready.
    # Recovery is bounded and confined to pre-test startup.
    for attempt in range(8):
        try:
            raw, root = read_window()
        except (subprocess.SubprocessError, ET.ParseError, ValueError) as exc:
            print("UI_STARTUP_WAIT " + str(exc)[:300], flush=True)
            time.sleep(2)
            continue
        button = launcher_anr_close(root)
        if button is not None and recover_launcher[0]:
            # Capture the evidence before dismissing the *launcher* failure.
            # If EDITH has disappeared, fail rather than relaunching a crash.
            if package == PACKAGE and not adb("shell", "pidof", PACKAGE, check=False).strip():
                raise RuntimeError("EDITH process missing behind launcher ANR")
            x1, y1, x2, y2 = bounds(button)
            if not (x2 > x1 and y2 > y1):
                raise RuntimeError("launcher ANR close control has invalid bounds")
            (out / (name + "-launcher-anr.xml")).write_bytes(raw)
            recover_launcher[0] = False
            print("UI_STARTUP_RECOVERY exact Pixel Launcher ANR; close once", flush=True)
            adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))
            # No force-stop/restart of EDITH. The requested Activity must resume.
            time.sleep(2)
            continue
        # All other ANR/crash dialogs are fatal, including a second launcher ANR.
        if any(n.get("package") == "android" and
               n.get("resource-id") in ("android:id/aerr_close", "android:id/aerr_wait")
               for n in root.iter("node")):
            (out / (name + "-blocked.xml")).write_bytes(raw)
            raise RuntimeError("Unexpected or repeated ANR/crash dialog before " + package)
        activity = adb("shell", "dumpsys", "activity", "activities", timeout=15).decode(errors="replace")
        resumed = any(package + "/" in line and
                      ("topResumedActivity" in line or "mResumedActivity" in line)
                      for line in activity.splitlines())
        if resumed and any(n.get("package") == package for n in root.iter("node")):
            print("UI_STARTUP_READY " + package, flush=True)
            return
        (out / (name + "-startup-window.xml")).write_bytes(raw)
        time.sleep(2)
    raise RuntimeError("Foreground Activity/UI not ready: " + package)


def tree():
    # uiautomator can report an idle/window failure with exit code zero.
    # Never reuse a previous dump, and retain the reason for every retry.
    reasons = []
    for attempt in range(7):
        try:
            adb("shell", "rm", "-f", "/sdcard/optical-evidence.xml")
            dump = subprocess.run(["adb", "shell", "uiautomator", "dump",
                                   "/sdcard/optical-evidence.xml"],
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                  check=True, timeout=35)
            raw = adb("exec-out", "cat", "/sdcard/optical-evidence.xml")
            root = ET.fromstring(raw)
            if root.tag != "hierarchy" or not any(n.get("package") == PACKAGE for n in root.iter("node")):
                raise ValueError("hierarchy missing app window")
            return raw, root
        except (subprocess.SubprocessError, ET.ParseError, ValueError) as exc:
            reason = str(exc)
            if isinstance(exc, subprocess.CalledProcessError):
                reason += " " + (exc.stderr or b"").decode(errors="replace")[-300:]
            elif "dump" in locals():
                reason += " " + (dump.stdout + dump.stderr).decode(errors="replace")[-300:]
            reasons.append(reason[:500])
            print("UI_HIERARCHY_RETRY " + json.dumps({"attempt": attempt+1, "reason": reasons[-1]},
                                                   ensure_ascii=False), flush=True)
            time.sleep(min(2 + attempt, 5))
    raise RuntimeError("unable to capture UI hierarchy: " + " | ".join(reasons))

def bounds(node):
    vals = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
    return vals if len(vals) == 4 else [0, 0, 0, 0]

def labels(root):
    return {n.get("text", "") for n in root.iter("node")}

def find_tab(root, tab):
    nodes = [n for n in root.iter("node") if n.get("text") == tab or n.get("content-desc") == tab]
    # Header and tab may share the same label: the navigation is the lowest occurrence.
    if not nodes:
        raise RuntimeError(f"tab not found: {tab}, labels: {sorted(labels(root))[:50]}")
    return max(nodes, key=lambda n: bounds(n)[3])

def enter_tab(tab):
    raw, root = tree()
    x1, y1, x2, y2 = bounds(find_tab(root, tab))
    assert x2 > x1 and y2 > y1, f"invalid tab bounds {tab}"
    adb("shell", "input", "tap", str((x1 + x2)//2), str((y1 + y2)//2))
    time.sleep(1.5)

def enter_system_management():
    _, root = tree()
    gear = [n for n in root.iter("node") if n.get("package") == PACKAGE
            and n.get("content-desc") == "설정"]
    assert gear, "global system management not found"
    tap_node(gear[0])
    return tree()[1]

def matching_nodes(root, token):
    return [n for n in root.iter("node")
            if n.get("package") == PACKAGE
            and (token in n.get("text", "") or token in n.get("content-desc", ""))
            and bounds(n)[2] > bounds(n)[0] and bounds(n)[3] > bounds(n)[1]]

def editable_node(root):
    for n in root.iter("node"):
        if (n.get("package") == PACKAGE and n.get("class", "").endswith("EditText")
                and n.get("enabled") == "true" and bounds(n)[2] > bounds(n)[0]
                and bounds(n)[3] > bounds(n)[1]):
            return n
    return None

def scroll_content(root, size, direction=1):
    width, height = map(int, size.split("x"))
    # Use actual visible scroll container bounds, rather than device fractions
    # that may fall on a fixed bar, clipped item, or outside the content.
    candidates = [bounds(n) for n in root.iter("node")
                  if n.get("package") == PACKAGE and n.get("scrollable") == "true"]
    candidates = [b for b in candidates if b[2]-b[0] > width * .5 and b[3]-b[1] > height * .15]
    x1, y1, x2, y2 = max(candidates, key=lambda b: (b[2]-b[0])*(b[3]-b[1])) if candidates else (0, int(height*.26), width, int(height*.84))
    x = x1 + int((x2-x1)*.32)
    start = y1 + int((y2-y1)*.72)
    end = y1 + int((y2-y1)*.44)
    if direction < 0:
        start, end = end, start
    adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "650")
    time.sleep(.7)
    return [x, start, x, end]

def scroll_signature(root):
    # Compare visible app content, not the raw XML or system clock.
    # Include labels and positions so recycled LazyColumn rows are not
    # mistaken for the same viewport.
    return tuple((n.get("resource-id", ""), n.get("class", ""),
                  n.get("text", ""), n.get("content-desc", ""), tuple(bounds(n)))
                 for n in root.iter("node")
                 if n.get("package") == PACKAGE
                 and bounds(n)[2] > bounds(n)[0]
                 and bounds(n)[3] > bounds(n)[1])


def scan_scroll_content(root, size, direction=1, steps=40):
    """Visit the current viewport and both directions until actual scroll stops.

    Two consecutive stationary gestures avoid reversing on a single missed
    swipe. The cap is a failure guard, not an assumed end of the list.
    Every post-swipe viewport is yielded, including the final one.
    """
    yield None, root, None, direction
    for sign in (direction, -direction):
        unchanged = 0
        for _ in range(steps):
            check_budget()
            before = scroll_signature(root)
            gesture = scroll_content(root, size, sign)
            raw, root = tree()
            unchanged = unchanged + 1 if scroll_signature(root) == before else 0
            yield raw, root, gesture, sign
            if unchanged >= 2:
                break
        else:
            raise RuntimeError(f"scroll boundary not reached within {steps} gestures (direction {sign})")


def seek_entry_action(root, token, size, direction=1):
    # Re-entered root screens may restore a scroll position beyond the action.
    # Keep the existing exact, enabled, visible clickable-action predicate.
    for _, root, _, _ in scan_scroll_content(root, size, direction):
        node = visible_exact_action(root, token, size)
        if node is not None:
            return node, root
    raise RuntimeError(f"exact clickable action not reachable: {token}")


def save_check(out, name, raw):
    (out / f"{name}.xml").write_bytes(raw)
    png = adb("exec-out", "screencap", "-p")
    assert png.startswith(b"\x89PNG\r\n\x1a\n"), "interaction screenshot PNG missing"
    (out / f"{name}.png").write_bytes(png)

def visible_exact_action(root, token, size, safe_scroll=False):
    """Find a fully visible labelled action, including Compose's clickable
    ancestor of a separate text node. Never match arbitrary explanatory prose."""
    width, _ = map(int, size.split("x"))
    parents = {child: parent for parent in root.iter() for child in parent}
    for node in matching_nodes(root, token):
        # Compose may expose the title and subtitle on the same semantics node.
        # Accept a complete first label, not a substring inside status prose.
        fields = (node.get("text", ""), node.get("content-desc", ""))
        if not any(value == token or value.split("\n", 1)[0] == token
                   or value.split(", ", 1)[0] == token for value in fields):
            continue
        current = node
        while current is not None and current.get("clickable") != "true":
            current = parents.get(current)
        if current is None or current.get("package") != PACKAGE or current.get("enabled") != "true":
            continue
        # Require a meaningful visible action area, containing the label itself.
        x1, y1, x2, y2 = bounds(current)
        a, b, c, d = bounds(node)
        if (x2-x1 >= width*.08 and y2-y1 >= width*.06
                and x1 <= a < c <= x2 and y1 <= b < d <= y2):
            if safe_scroll:
                # A clipped LazyColumn row can expose its label while its
                # tappable center is still at the system/scroll edge.
                ancestor = parents.get(current)
                while ancestor is not None and ancestor.get("scrollable") != "true":
                    ancestor = parents.get(ancestor)
                if ancestor is not None:
                    _, top, _, bottom = bounds(ancestor)
                    margin = max(2, int((bottom-top)*.06))
                    if y1 < top+margin or y2 > bottom-margin or y2-y1 < width*.09:
                        continue
            return current
    return None

def check_home(root, size, scale, out, case):
    targets = ("회의 기록", "실시간 힌트", "한국어 호출", "일상 기록",
               "영상 자막", "한영 통역", "주변 대화 자막", "자막 설정·진단", "길 안내", "전체 업무 보기", "할 일", "일정", "날씨")
    def visible_shortcuts(tree_root):
        return {target for target in targets
                if visible_exact_action(tree_root, target, size) is not None}
    seen = visible_shortcuts(root)
    initial = sorted(seen)
    # Both the idle command instrument and the active recovery surface are valid.
    # Keep the original first-viewport shortcut and editable draft requirements.
    if "질문하기" in labels(root):
        assert any(label.startswith("AI · ") for label in labels(root)), "idle command instrument missing actual AI status"
    # Keep the three previously required quick commands and first-viewport
    # editor; Send is intentionally disabled until an actual draft exists.
    initial_ok = scale != 1.0 or (set(targets[:3]) <= seen and editable_node(root) is not None)
    trace = [{"initial": initial, "labels": sorted(labels(root))[:60]}]
    completed = False
    try:
        # Exercise the actual draft from the first viewport, before scrolling through shortcuts.
        # A partially revealed label after reverse scrolling is not proof of a tappable field.
        assert initial_ok, f"initial editor and quick commands not visible: {initial}"
        if case == "dark-393dp":
            _, root = seek_label(root, "질문 입력", size, direction=-1)
            root = type_field(root, size, "질문 입력", "EdithHomeDraft")
            # Test the explicit send on the disconnected/unconfigured evidence app.
            # No external provider or paid call is authorized in this fixture.
            root = action(root, "EDITH에 질문 전송", size, direction=-1)
            _, root = seek_label(root, "EdithHomeDraft", size)
            assert selected_label(root, "EDITH"), "Home submit did not select EDITH"
            assert any("EdithHomeDraft" in n.get("text", "") for n in root.iter("node")
                       if n.get("class", "").endswith("EditText")), "home draft not shared with AI"
            save_check(out, case + "-home-draft-in-ai", tree()[0])
            enter_tab("메인")
            _, root = tree()
            _, root = seek_label(root, "EdithHomeDraft", size, direction=-1)
            assert any("EdithHomeDraft" in n.get("text", "") for n in root.iter("node")
                       if n.get("class", "").endswith("EditText")), "draft lost on return home"
            save_check(out, case + "-home-draft-return", tree()[0])
        for step, (raw, root, gesture, direction) in enumerate(scan_scroll_content(root, size)):
            visible = visible_shortcuts(root)
            seen.update(visible)
            if raw is not None:
                trace.append({"step": step, "gesture": gesture, "direction": direction,
                              "visible": sorted(visible), "labels": sorted(labels(root))[:45]})
                (out / f"{case}-home-scroll-last.xml").write_bytes(raw)
            if len(seen) == len(targets):
                assert initial_ok, f"initial editor and quick commands not visible: {initial}"
                completed = True
                return {"initial": initial, "reachable": sorted(seen), "draft_handoff_checked": case == "dark-393dp"}
        raise RuntimeError(f"missing reachable home shortcuts: {sorted(set(targets) - seen)}")
    finally:
        (out / f"{case}-home-scroll-trace.json").write_text(json.dumps(trace, ensure_ascii=False, indent=2))
        print("HOME_SCROLL_TRACE " + case + " " + json.dumps(trace, ensure_ascii=False))
        if not completed:
            # A secondary capture failure must not replace the first assertion.
            try:
                raw, _ = tree()
                save_check(out, case + "-home-scroll-failure", raw)
            except (RuntimeError, subprocess.SubprocessError, AssertionError) as exc:
                print("HOME_FAILURE_CAPTURE " + str(exc), flush=True)

def check_ai(root, size, scale, out, case):
    setup = bool(matching_nodes(root, "AI 연결 설정"))
    initial = setup
    trace = [{"initial_setup": setup}]
    try:
        for step in range(19):
            if setup and editable_node(root) is not None:
                raw, root = tree()
                assert editable_node(root) is not None
                save_check(out, case + "-ai-input", raw)
                if scale == 1.0:
                    assert initial, "setup action not visible on entry"
                return {"setup_initial": initial, "setup_reachable": True, "editable_input_reachable": True}
            gesture = scroll_content(root, size, 1 if step < 12 else -1)
            raw, root = tree()
            setup = setup or bool(matching_nodes(root, "AI 연결 설정"))
            trace.append({"step": step+1, "gesture": gesture, "setup": setup,
                          "editable": editable_node(root) is not None, "labels": sorted(labels(root))[:45]})
            (out / f"{case}-ai-scroll-last.xml").write_bytes(raw)
        raise RuntimeError(f"AI setup/input not reachable: setup={setup}, input={editable_node(root) is not None}")
    finally:
        (out / f"{case}-ai-scroll-trace.json").write_text(json.dumps(trace, ensure_ascii=False, indent=2))
        print("AI_SCROLL_TRACE " + case + " " + json.dumps(trace, ensure_ascii=False))
        if not setup or editable_node(root) is None:
            raw, _ = tree()
            save_check(out, case + "-ai-scroll-failure", raw)

def tap_node(node):
    x1, y1, x2, y2 = bounds(node)
    assert x2 > x1 and y2 > y1, "invalid action bounds"
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))
    time.sleep(.8)

def seek_label(root, token, size, direction=1, steps=14):
    for _ in range(steps):
        matches = matching_nodes(root, token)
        if matches:
            return matches[0], root
        scroll_content(root, size, direction)
        _, root = tree()
    raise RuntimeError(f"action not reachable: {token}")

def seek_exact_action(root, token, size, direction=1, steps=20, safe_scroll=False):
    # Do not tap prose that happens to contain a category label.
    # Resolve the actual clickable ancestor and require meaningful visible bounds.
    for _ in range(steps):
        current = visible_exact_action(root, token, size, safe_scroll=safe_scroll)
        if current is not None:
            return current, root
        scroll_content(root, size, direction)
        _, root = tree()
    raise RuntimeError(f"exact clickable action not reachable: {token}")

def check_caption_workspace(root, size, scale, out, case):
    # Exercise both real entry surfaces without starting a session, pairing,
    # requesting Android permission or using the microphone. The Functions
    # list owns its own pictograms and route mapping, not the Home tiles.
    modes = (
        ("영상 자막", "수동 예비 경로 · 재생음 전용", "한국어 자막 · 자동 번역", "재생음 한국어 자막 시작"),
        ("한영 통역", "자동 입력", "한영 양방향 번역", "한영 양방향 통역 시작"),
        ("주변 대화 자막", "자동 입력", "한국어 자막 · 자동 번역", "한국어 자막 시작"),
    )
    checked = {"home": [], "functions": []}
    try:
        for surface, tab in (("home", "메인"), ("functions", "기능")):
            enter_tab(tab)
            _, root = tree()
            if surface == "home":
                _, root = seek_label(root, "바로 사용", size, direction=-1, steps=24)
            else:
                # The earlier navigation check can leave its GPX filter active.
                # Clear it before testing the unfiltered list, not app data.
                for _ in range(24):
                    clear = matching_nodes(root, "검색어 지우기")
                    if clear:
                        tap_node(clear[0])
                        _, root = tree()
                        assert not matching_nodes(root, "검색어 지우기"), "Functions search did not clear"
                        break
                    if matching_nodes(root, "기능 찾기"):
                        break
                    scroll_content(root, size, -1)
                    _, root = tree()
                else:
                    raise RuntimeError("Functions search field not reachable")
            for index, (title, expected_input, expected_output, start) in enumerate(modes):
                node, root = seek_entry_action(root, title, size)
                if surface == "functions":
                    save_check(out, case + "-caption-functions-entry-" + str(index), tree()[0])
                tap_node(node)
                _, root = tree()
                # Automatic input is the native default. Its radio controls are
                # intentionally inside the existing collapsed fallback settings.
                # Exercise the disclosure rather than weakening selection checks.
                automatic = expected_input == "자동 입력"
                if automatic:
                    _, root = seek_label(root, "안경 마이크 기본 · 승인된 재생음 자동 전환", size, steps=24)
                    node, root = seek_exact_action(root, "예비 입력 설정", size, steps=24)
                    tap_node(node)
                    _, root = tree()
                _, root = seek_label(root, "예비 입력 설정 접기", size, steps=24)
                expected_selections = (expected_input, expected_output)
                if not automatic:
                    expected_selections += ("화면 공유 없음 · Shizuku (실험)",)
                for expected in expected_selections:
                    _, root = seek_label(root, expected, size, steps=24)
                    parents = {child: parent for parent in root.iter() for child in parent}
                    selected = False
                    for candidate in matching_nodes(root, expected):
                        current = candidate
                        while current is not None and current.get("package") == PACKAGE:
                            if current.get("checked") == "true" or current.get("selected") == "true":
                                selected = True
                                break
                            current = parents.get(current)
                    assert selected, surface + ": caption radio selection not confirmed: " + expected

                _, root = seek_label(root, start, size, steps=24)
                parents = {child: parent for parent in root.iter() for child in parent}
                disabled = False
                for candidate in matching_nodes(root, start):
                    current = candidate
                    while current is not None and current.get("package") == PACKAGE:
                        if current.get("enabled") == "false":
                            disabled = True
                            break
                        current = parents.get(current)
                assert disabled and visible_exact_action(root, start, size) is None, surface + ": disconnected caption start not demonstrably disabled: " + title
                suffix = "-caption-" if surface == "home" else "-caption-functions-"
                save_check(out, case + suffix + str(index), tree()[0])
                checked[surface].append(title)
                adb("shell", "input", "keyevent", "4")
                time.sleep(.7)
                _, root = tree()
        assert all(len(titles) == len(modes) for titles in checked.values()), "caption entry coverage incomplete"
        return {"three_direct_modes": True, "selected_input_output": True,
                "automatic_input_disclosure": True, "manual_shizuku_default": True,
                "disconnected_start_disabled": True, "entry_surfaces": checked}
    finally:
        # Return to tools for later checks. Never start or grant permission.
        back_to_root(out, case, "caption-workspace")
        enter_tab("기능")


def clock_field(root, key):
    tagged = [n for n in root.iter("node") if n.get("package") == PACKAGE
              and n.get("resource-id") == "local-clock-" + key]
    assert len(tagged) <= 1, "duplicate clock field identity: " + key
    if not tagged:
        return None
    fields = [n for n in tagged[0].iter("node") if n.get("package") == PACKAGE
              and n.get("class", "").endswith("EditText") and n.get("enabled") == "true"]
    assert len(fields) <= 1, "ambiguous clock editor: " + key
    return fields[0] if fields else None

def seek_clock_field(root, key, size):
    width, height = map(int, size.split("x"))
    for direction in (1, -1):
        for _ in range(24):
            node = clock_field(root, key)
            if node is not None:
                x1, y1, x2, y2 = bounds(node)
                if 0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height and x2-x1 >= width*.18 and y2-y1 >= width*.08:
                    return node, root
            before = ET.tostring(root)
            scroll_content(root, size, direction)
            _, root = tree()
            if ET.tostring(root) == before:
                break
    raise RuntimeError("clock field not visibly usable: " + key)

def check_clock_task(root, size, scale, out, case):
    # Actual disconnected app: preset, numeric edit and execution guard.
    # No device connection, command send, timer or stopwatch start.
    node, root = seek_label(root, "타이머 · 스톱워치", size, steps=22)
    tap_node(node)
    try:
        _, root = tree()
        node, root = seek_exact_action(root, "3분", size)
        tap_node(node)
        _, root = tree()
        assert selected_label(root, "3분"), "preset selection not observed"
        _, root = seek_label(root, "03:00", size, direction=-1)
        # The formatted duration is the single visual value; do not require the
        # old redundant sentence. Keep the selected preset and numeric value checks.
        assert not matching_nodes(root, "설정할 시간: 3분 0초"), "duplicate duration text"
        save_check(out, case + "-clock-preset", tree()[0])
        # Stacked fields at large font scales need independent viewport searches.
        for key, value in (("minutes", "4"), ("seconds", "45")):
            field, root = seek_clock_field(root, key, size)
            tap_node(field)
            adb("shell", "input", "keyevent", "123")
            adb("shell", "input", "keyevent", "67")
            adb("shell", "input", "text", value)
            time.sleep(.8)
            raw, root = tree()
            field = clock_field(root, key)
            assert field is not None and field.get("focused") == "true" and value in field.get("text", ""), "numeric edit not visible with IME: " + key
            save_check(out, case + "-clock-" + key + "-focused", raw)
            adb("shell", "input", "keyevent", "4")
            time.sleep(.7)
            _, root = tree()
        _, root = seek_label(root, "04:45", size, direction=-1, steps=24)
        assert not matching_nodes(root, "설정할 시간: 4분 45초"), "duplicate duration text"
        save_check(out, case + "-clock-numeric-retained", tree()[0])
        node, root = seek_label(root, "타이머 시작", size)
        parents = {child: parent for parent in root.iter() for child in parent}
        current = node
        disabled = False
        while current is not None:
            if current.get("enabled") == "false":
                disabled = True
                break
            current = parents.get(current)
        assert disabled, "disconnected timer start not disabled"
        _, root = seek_label(root, "스톱워치 초기화", size, steps=22)
        save_check(out, case + "-clock-controls", tree()[0])
        return {"preset_selected": True, "numeric_edit_checked": True,
                "disconnected_start_disabled": True, "stopwatch_controls_reachable": True}
    except (AssertionError, RuntimeError, subprocess.SubprocessError):
        save_check(out, case + "-clock-failure-before-back", tree()[0])
        raise
    finally:
        # If a keyboard is still open the first Back closes it.
        adb("shell", "input", "keyevent", "4")
        time.sleep(.7)
        _, root = tree()
        if matching_nodes(root, "타이머 및 스톱워치"):
            adb("shell", "input", "keyevent", "4")
            time.sleep(.7)

def check_dialogue_components(size, out, case):
    """Exercise populated production display components using only debug-local synthetic data."""
    appearance = "light" if case.startswith("light") else "dark"
    def launch_scene(scene):
        start_checked("-n", f"{PACKAGE}/.DialogueEvidenceActivity",
                      "--es", "scene", scene, "--es", "appearance", appearance)
        wait_foreground(PACKAGE, out, case + "-dialogue-" + scene, [False])
        raw, root = tree()
        assert matching_nodes(root, "합성 검증 전용 · 외부 실행 없음"), "synthetic scene not observed"
        return raw, root

    for scene in ("turn", "approval", "input"):
        try:
            raw, root = launch_scene(scene)
            if scene == "turn":
                _, root = seek_label(root, "휴대폰 · 질문", size)
                _, root = seek_label(root, "합성 질문:", size)
                save_check(out, case + "-dialogue-question", tree()[0])
                _, root = seek_label(root, "AI 답변", size)
                _, root = seek_label(root, "합성 답변:", size)
                save_check(out, case + "-dialogue-answer", tree()[0])
                _, root = seek_label(root, "SYNTHETIC_CODE_ONLY", size)
                save_check(out, case + "-dialogue-code", tree()[0])
            elif scene == "approval":
                _, root = seek_label(root, "승인 대기", size)
                _, root = seek_label(root, "PC 요청 승인", size)
                save_check(out, case + "-dialogue-approval", tree()[0])
                root = action(root, "이번만 허용", size, safe_scroll=True)
                _, root = seek_label(root, "합성 결과: 허용", size)
                save_check(out, case + "-dialogue-accept-local", tree()[0])
                root = action(root, "거부", size, direction=-1, safe_scroll=True)
                _, root = seek_label(root, "합성 결과: 거부", size)
                save_check(out, case + "-dialogue-decline-local", tree()[0])
            else:
                _, root = seek_label(root, "응답 대기", size)
                _, root = seek_label(root, "컴퓨터가 응답을 기다립니다", size)
                save_check(out, case + "-dialogue-input", tree()[0])
                root = action(root, "합성 선택 A", size, safe_scroll=True)
                root = action(root, "응답 제출", size, safe_scroll=True)
                _, root = seek_label(root, "합성 결과: 응답", size)
                save_check(out, case + "-dialogue-response-local", tree()[0])
        except (AssertionError, RuntimeError, subprocess.SubprocessError):
            save_check(out, case + "-dialogue-" + scene + "-failure", tree()[0])
            raise
        finally:
            # Return to the existing main task; no app-data clearing or provider send.
            adb("shell", "input", "keyevent", "4")
            time.sleep(.7)
    return {"populated_dialogue": True, "synthetic_pc_accept_decline_response": True,
            "external_execution": False}


def check_ai_edit(root, size, scale, out, case):
    # Require a usable visible field, not just a clipped accessibility node.
    width, height = map(int, size.split("x"))
    for step in range(18):
        node = editable_node(root)
        if node is not None:
            x1, y1, x2, y2 = bounds(node)
            if x2 - x1 >= width * .25 and y2 - y1 >= width * .09:
                break
        scroll_content(root, size, 1 if step < 12 else -1)
        _, root = tree()
    else:
        raise RuntimeError("AI draft field is not visibly usable")
    tap_node(node)
    adb("shell", "input", "text", "OpticalUXDraft")
    time.sleep(.7)
    raw, root = tree()
    assert any("OpticalUXDraft" in n.get("text", "") and n.get("focused") == "true"
               for n in root.iter("node") if n.get("class", "").endswith("EditText")), "draft typing/focus not observed"
    save_check(out, case + "-ai-draft-focused", raw)
    # No send, model request, credential, or real user data.
    adb("shell", "input", "keyevent", "4")
    time.sleep(.7)
    raw, root = tree()
    for step in range(18):
        if matching_nodes(root, "OpticalUXDraft"):
            break
        scroll_content(root, size, 1 if step < 12 else -1)
        raw, root = tree()
    else:
        raise RuntimeError("draft disappeared after leaving keyboard")
    save_check(out, case + "-ai-draft-preserved", raw)
    # Force-stop between test environments, as before.
    dialogue = check_dialogue_components(size, out, case)
    return {"visible_field": True, "focused_and_typed": True, "draft_preserved_after_ime": True, **dialogue}

def check_memory(root, size, scale, out, case):
    # The disconnected, empty debug library must not open recording setup by default.
    assert not matching_nodes(root, "일상 기록 시작"), "recording setup shown on library entry"
    assert not matching_nodes(root, "인물로 찾기"), "empty library reserves a disabled person filter"
    assert not matching_nodes(root, "나에 대한 정보"), "memory management expanded on library entry"
    initial = bool(matching_nodes(root, "원문, 인물, 기억 검색"))
    if scale == 1.0:
        assert initial, "library search not visible at standard font size"
    _, root = seek_label(root, "원문, 인물, 기억 검색", size)
    node, root = seek_label(root, "새 기록", size, direction=-1)
    tap_node(node)
    _, root = tree()
    _, root = seek_label(root, "일상 기록 시작", size)
    raw, _ = tree()
    save_check(out, case + "-memory-record-setup", raw)
    if case == "dark-393dp":
        # Only open the canonical connection page; never start a scan or release.
        root = action(root, "안경 연결 관리", size)
        _, root = seek_label(root, "공식 앱 / OpenRayneo 전환", size)
        save_check(out, case + "-memory-connection-management", tree()[0])
        adb("shell", "input", "keyevent", "4")
        time.sleep(.7)
        _, root = tree()
        _, root = seek_label(root, "일상 기록 시작", size)
    node, _ = seek_label(root, "설정 닫기", size, direction=-1)
    tap_node(node)
    _, root = tree()
    _, root = seek_label(root, "원문, 인물, 기억 검색", size)
    assert not matching_nodes(root, "일상 기록 시작"), "recording setup did not collapse"
    raw, _ = tree()
    save_check(out, case + "-memory-library", raw)
    if case == "dark-393dp":
        # Secondary filters live behind an explicit disclosure.
        root = action(root, "필터", size, direction=-1, safe_scroll=True)
        root = action(root, "회의 기록", size, safe_scroll=True)
        assert selected_label(root, "회의 기록"), "meeting scope not selected"
        _, root = seek_label(root, "전체 기간 검색", size)
        save_check(out, case + "-memory-meeting-scope", tree()[0])
        root = action(root, "모든 유형", size, direction=-1, safe_scroll=True)
        assert selected_label(root, "모든 유형"), "all record types not restored"
        root = action(root, "기억", size, direction=-1, safe_scroll=True)
        _, root = seek_label(root, "기억 내용·인물 검색", size)
        _, root = seek_label(root, "출처가 있는 기억", size)
        save_check(out, case + "-knowledge-attributed-memory", tree()[0])
        # Library management moved into the knowledge overflow menu.
        root = action(root, "지식 메뉴", size, direction=-1)
        _, root = tree()
        assert matching_nodes(root, "개인화"), "personalization menu action not reachable"
        assert matching_nodes(root, "기억 활용 설정"), "memory settings menu action not reachable"
        save_check(out, case + "-knowledge-menu", tree()[0])
        root = action(root, "개인화", size)
        _, root = seek_label(root, "개인화와 자동 참조", size)
        save_check(out, case + "-memory-personalization", tree()[0])
        # Reach existing profile controls without changing consent or saving user data.
        _, root = seek_label(root, "나에 대한 소개", size)
        _, root = seek_label(root, "관심 주제 및 프로젝트", size)
        _, root = seek_label(root, "답변·업무 방식·교정 기준", size)
        _, root = seek_label(root, "AI 읽기 권한", size)
        _, root = seek_label(root, "개인화 정보 저장", size)
        save_check(out, case + "-memory-personalization-controls", tree()[0])
        adb("shell", "input", "keyevent", "4")
        time.sleep(.7)
        _, root = tree()
        # Re-open the menu from the memories view, then dismiss it outside.
        root = action(root, "지식 메뉴", size, direction=-1)
        _, root = seek_label(root, "기억 활용 설정", size)
        w, h = map(int, size.split("x"))
        adb("shell", "input", "tap", str(w // 12), str(int(h * .62)))
        time.sleep(.5)
        _, root = tree()
        assert not matching_nodes(root, "기억 활용 설정"), "knowledge menu did not dismiss"
        assert matching_nodes(root, "기억 내용·인물 검색"), "memory view changed while checking the menu"
        root = action(root, "기록", size, direction=-1, safe_scroll=True)
        _, root = seek_label(root, "원문, 인물, 기억 검색", size)
        assert not matching_nodes(root, "기억 내용·인물 검색"), "memory view did not return to records"
        assert not matching_nodes(root, "일상 기록 시작"), "record setup reopened"
    return {"search_initial": initial, "search_reachable": True,
            "record_setup_opened_and_closed": True, "mode_and_personalization_checked": case == "dark-393dp",
            "connection_recovery_checked": case == "dark-393dp"}

def check_navigation_task(root, size, out, case):
    # Search an actual provider name through the tool library. No network call,
    # location permission, pairing, route start or API credential is needed.
    _, root = seek_label(root, "기능 찾기", size)
    edit = editable_node(root)
    assert edit is not None, "tool search field not editable"
    tap_node(edit)
    adb("shell", "input", "text", "GPX")
    time.sleep(.6)
    adb("shell", "input", "keyevent", "4")
    time.sleep(.6)
    raw, root = tree()
    node, root = seek_label(root, "길 안내", size)
    assert matching_nodes(root, "검색 결과 1개"), "GPX search did not isolate navigation"
    save_check(out, case + "-tool-search", raw)
    tap_node(node)
    try:
        _, root = tree()
        node, root = seek_label(root, "카카오 도보", size)
        # Select the quick path, not the API operation.
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "카카오 API 설정", size)
        assert not matching_nodes(root, "카카오 REST API 키"), "optional API form expanded by default"
        raw, _ = tree()
        save_check(out, case + "-navigation-kakao", raw)
        return {"gpx_tool_search": True, "navigation_opened": True,
                "kakao_shortcut_reachable": True, "credential_form_collapsed": True}
    finally:
        adb("shell", "input", "keyevent", "4")
        time.sleep(.7)

def check_recovery(root, size, out, case):
    root = enter_system_management()
    _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
    node, _ = seek_exact_action(root, "기기 및 진단", size, steps=30, safe_scroll=True)
    tap_node(node)
    try:
        raw, root = tree()
        assert matching_nodes(root, "현재 연결 상태"), "connection overview not visible"
        _, root = seek_label(root, "다음 조치", size)
        save_check(out, case + "-recovery", raw)
        assert not matching_nodes(root, "시험 A 시작"), "developer trial expanded by default"
        copy, root = seek_exact_action(root, "통합 복사", size, steps=12)
        assert copy is not None, "unified copy unavailable"
        tap_node(copy)
        _, root = tree()
        assert not matching_nodes(root, "로그 복사"), "legacy log copy still exposed"
        node, _ = seek_label(root, "고급 내보내기 및 진단 이력 관리", size)
        tap_node(node)
        _, root = tree()
        preview, root = seek_exact_action(root, "진단 보고서 미리보기", size, steps=12)
        assert preview is not None, "diagnostic preview action unavailable"
        raw, _ = tree()
        save_check(out, case + "-recovery-export", raw)
        # Exercise the real report instead of only checking the disclosure.
        # Never launch the file picker or transmit data.
        # Scroll the action away from the bottom system gesture area before tapping.
        scroll_content(root, size, 1)
        _, root = tree()
        preview, root = seek_exact_action(root, "진단 보고서 미리보기", size, direction=-1, steps=8)
        tap_node(preview)
        # A full report may take longer than the generic tap delay. Observe a
        # real dialog or an actual app error before navigating away; never retap.
        for _ in range(5):
            raw, root = tree()
            if matching_nodes(root, "전송 전 보고서 확인") or matching_nodes(root, "안내") and matching_nodes(root, "확인"):
                break
            time.sleep(1)
        save_check(out, case + "-recovery-report-after-tap", raw)
        assert matching_nodes(root, "전송 전 보고서 확인"), "diagnostic preview did not open; visible labels: " + repr(sorted(labels(root))[:70])
        assert matching_nodes(root, "OpenRayneo unified status v1"), "unified report header missing"
        assert matching_nodes(root, "파일 저장"), "explicit save action missing"
        save_check(out, case + "-recovery-report-preview", raw)
        close, _ = seek_exact_action(root, "닫기", size, steps=3)
        assert close is not None, "diagnostic preview close action unavailable"
        tap_node(close)
        _, root = tree()
        assert not matching_nodes(root, "전송 전 보고서 확인"), "diagnostic preview did not close"
        node, _ = seek_label(root, "고급 내보내기 접기", size, direction=-1)
        tap_node(node)
        _, root = tree()
        assert not matching_nodes(root, "진단 보고서 미리보기"), "report options did not collapse"
        node, _ = seek_label(root, "연결 비교 시험 열기", size, steps=22)
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "시험 A 시작", size)
        raw, _ = tree()
        save_check(out, case + "-recovery-trial", raw)
        assert not matching_nodes(root, "A/B/C/D 연결 진단 전체 복사"), "legacy trial copy still exposed"
        return {"normal_recovery": True, "unified_copy_action": True, "report_disclosure": True, "report_preview_opened_closed": True, "trial_disclosure": True}
    except (AssertionError, RuntimeError, subprocess.SubprocessError):
        save_check(out, case + "-recovery-failure-before-back", tree()[0])
        raise
    finally:
        # A dialog may consume the first Back. Return to the actual root so
        # the independent settings check is not failed by this check's state.
        back_to_root(out, case, "recovery")

def selected_label(root, token):
    parents = {child: parent for parent in root.iter() for child in parent}
    for node in matching_nodes(root, token):
        current = node
        while current is not None:
            if current.get("selected") == "true" or current.get("checked") == "true":
                return True
            current = parents.get(current)
    return False

def assert_disabled_action(root, token, size):
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = matching_nodes(root, token)
    assert matches, "disabled action not visible: " + token
    for node in matches:
        current = node
        while current is not None and current.get("package") == PACKAGE:
            if current.get("enabled") == "false":
                assert visible_exact_action(root, token, size) is None, "disabled action still clickable: " + token
                return
            current = parents.get(current)
    raise AssertionError("action not demonstrably disabled: " + token)

def check_optical_device(root, size, out, case):
    # The fresh emulator has no paired glasses or readback. Never tap a
    # device command, forge a reported value, or infer physical HUD success.
    root = enter_system_management()
    node, _ = seek_exact_action(root, "안경 설정", size, steps=24)
    tap_node(node)
    try:
        _, root = tree()
        _, root = seek_label(root, "현재 안경 설정을 확인할 수 없습니다.", size, steps=24)
        assert not matching_nodes(root, "안경 설정 다시 읽기"), "disconnected read action still visible"
        assert visible_exact_action(root, "안경 설정 다시 읽기", size) is None, "disconnected read action reachable"
        assert not matching_nodes(root, "밝기 적용"), "unreported device adjustment exposed"
        save_check(out, case + "-optical-device-disconnected", tree()[0])
        return {"disconnected_read_hidden": True, "no_unreported_brightness_control_visible": True}
    finally:
        back_to_root(out, case, "optical-device")

STATUS_FILTER_IDS = {"전체": "system-status-filter-all", "작동 중": "system-status-filter-active",
                     "확인 필요": "system-status-filter-attention"}

def status_filter_count(node, title):
    # A composite Compose radio can expose its description on a virtual
    # descendant. The action and checked state still belong to the tagged row.
    for child in node.iter("node"):
        if child.get("package") != PACKAGE:
            continue
        match = re.fullmatch(re.escape(title) + r", (\d+)개", child.get("content-desc", ""))
        if match:
            return int(match.group(1))
    return None

def status_filter_selected(node):
    return node.get("checked") == "true" or node.get("selected") == "true"

def visible_status_filter(root, title, size):
    width, height = map(int, size.split("x"))
    tagged = [n for n in root.iter("node") if n.get("package") == PACKAGE
              and n.get("resource-id") == STATUS_FILTER_IDS[title]]
    assert len(tagged) <= 1, "duplicate status filter identity: " + title
    if not tagged:
        return None
    node = tagged[0]
    # Compose intentionally removes ACTION_CLICK from selected radio/tab
    # entries. Observe checked state independently; require actual clickability
    # for every unselected option before changing the filter.
    assert node.get("enabled") == "true", "status filter is disabled: " + title
    assert node.get("checkable") == "true", "status filter has no checkable state: " + title
    assert status_filter_selected(node) or node.get("clickable") == "true", "unselected status filter is not actionable: " + title
    assert status_filter_count(node, title) is not None, "status filter has no accessible name/count: " + title
    x1, y1, x2, y2 = bounds(node)
    if 0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height and x2-x1 >= width*.08 and y2-y1 >= width*.06:
        return node
    return None

def seek_status_filter(root, title, size, direction):
    # Prefer the current viewport; reverse the search if an offset hides it.
    # Stop at the same hierarchy instead of swiping a stationary endpoint.
    for step_direction in (direction, -direction):
        for _ in range(24):
            node = visible_status_filter(root, title, size)
            if node is not None:
                return node, root
            before = ET.tostring(root)
            scroll_content(root, size, step_direction)
            _, root = tree()
            if ET.tostring(root) == before:
                break
    raise RuntimeError("tagged status filter not reachable: " + title)

def check_optical_system(root, size, out, case):
    enter_tab("EDITH")
    _, root = tree()
    entry = matching_nodes(root, "시스템 현황 열기")
    assert entry, "global status strip missing"
    tap_node(entry[0])
    try:
        _, root = tree()
        _, root = seek_label(root, "현재 시스템 상태", size, steps=24)
        copy, root = seek_exact_action(root, "통합 복사", size, steps=12)
        assert copy is not None, "status unified copy unavailable"
        save_check(out, case + "-optical-status-initial", tree()[0])
        for label, suffix, direction in (("전체", "all", -1), ("작동 중", "active", 1),
                                         ("확인 필요", "attention", 1), ("전체", "restored", -1)):
            node, root = seek_status_filter(root, label, size, direction)
            if suffix == "all":
                assert status_filter_selected(node), "initial all filter not selected"
            else:
                assert not status_filter_selected(node), "expected an actual filter transition: " + label
                assert node.get("clickable") == "true", "target filter has no click action: " + label
                tap_node(node)
                _, root = tree()
            node, root = seek_status_filter(root, label, size, -1)
            assert status_filter_selected(node), "filter selection not observed: " + label
            count = status_filter_count(node, label)
            for other in STATUS_FILTER_IDS:
                if other != label:
                    candidate, root = seek_status_filter(root, other, size, -1)
                    assert not status_filter_selected(candidate), "two filters selected"
            node, root = seek_status_filter(root, label, size, -1)
            assert status_filter_selected(node), "selection changed without input"
            save_check(out, case + "-optical-status-" + suffix, tree()[0])
            print("STATUS_FILTER_OBSERVED " + json.dumps({"case": case, "filter": label, "count": count,
                "class": node.get("class"), "checked": node.get("checked"), "selected": node.get("selected")}, ensure_ascii=False), flush=True)
            if label != "전체" and count == 0:
                _, root = seek_label(root, "해당 상태의 항목이 없습니다.", size, steps=12)
                reset, root = seek_exact_action(root, "전체 상태 보기", size, steps=12)
                assert reset is not None, "empty filter reset unavailable"
                save_check(out, case + "-optical-status-" + suffix + "-empty", tree()[0])
                tap_node(reset)
                _, root = tree()
                all_node, root = seek_status_filter(root, "전체", size, -1)
                assert status_filter_selected(all_node), "empty recovery did not restore all"
                old_node, root = seek_status_filter(root, label, size, -1)
                assert not status_filter_selected(old_node), "empty recovery left old filter selected"
                save_check(out, case + "-optical-status-" + suffix + "-empty-restored", tree()[0])
                # Restore the filter under test so the subsequent transition
                # (including the final All action) remains an actual tap.
                assert old_node.get("clickable") == "true", "empty filter not reselectable"
                tap_node(old_node)
                _, root = tree()
                old_node, root = seek_status_filter(root, label, size, -1)
                assert status_filter_selected(old_node), "empty filter reselect failed"
        return {"filter_selection": True, "all_restored": True, "exclusive_selection": True}
    finally:
        # Keep evidence of the actual failing hierarchy, before returning.
        raw, root = tree()
        print("STATUS_FILTER_NODES " + json.dumps([dict(n.attrib) for n in root.iter("node")
              if n.get("resource-id", "").startswith("system-status-filter-")], ensure_ascii=False), flush=True)
        print("STATUS_FILTER_SUBTREES " + json.dumps([ET.tostring(n, encoding="unicode") for n in root.iter("node")
              if n.get("resource-id", "").startswith("system-status-filter-")], ensure_ascii=False), flush=True)
        save_check(out, case + "-optical-status-before-back", raw)
        back_to_root(out, case, "optical-status")

def nexus_viewport(root, size):
    width, height = map(int, size.split("x"))
    for node in root.iter("node"):
        if (node.get("package") == PACKAGE
                and node.get("resource-id", "").split("/")[-1] == "nexus-status-scroll"):
            x1,y1,x2,y2 = bounds(node)
            if x2-x1 > width*.5 and y2-y1 > height*.15:
                return x1,y1,x2,y2
    return 0,int(height*.18),width,int(height*.92)

def nexus_tag(root, token, size, prefix=False, action=False, viewport=None):
    width, height = map(int, size.split("x"))
    for node in root.iter("node"):
        rid = node.get("resource-id", "").split("/")[-1]
        if node.get("package") != PACKAGE or not (rid.startswith(token) if prefix else rid == token):
            continue
        x1,y1,x2,y2 = bounds(node)
        if not (0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height
                and x2-x1 >= width*.06 and y2-y1 >= width*.035):
            continue
        if action:
            vx1,vy1,vx2,vy2 = viewport or nexus_viewport(root,size)
            # UIAutomator reports clipped bounds. Never click a thin sliver
            # along the toolbar, navigation bar, or scroll viewport edge.
            inset = max(2,int(width*.012))
            v_inset = max(inset,int((vy2-vy1)*.02))
            if (node.get("clickable") != "true" or node.get("enabled") != "true"
                    or y2-y1 < width*.09 or y1 < vy1+v_inset or y2 > vy2-v_inset
                    or (x1+x2)//2 < vx1+inset or (x1+x2)//2 > vx2-inset):
                continue
        return node
    return None

def nexus_seek(root, tokens, size, direction=1, steps=30, action=False):
    """Scroll only the outer Nexus surface using short overlapping movements.
    If a target is clipped, first bring that same target into the viewport."""
    width, height = map(int, size.split("x"))
    def target(root, action):
        for token in tokens:
            node = nexus_tag(root,token.rstrip("*"),size,token.endswith("*"),action=action)
            if node is not None:
                return node
        return None
    partial = target(root,False)
    if action and partial is not None and target(root,True) is None:
        _,vy1,_,vy2 = nexus_viewport(root,size)
        _,y1,_,y2 = bounds(partial)
        if y1 <= vy1+width*.012:
            direction = -1
        elif y2 >= vy2-width*.012:
            direction = 1
    for sign in (direction, -direction):
        unchanged = 0
        for _ in range(steps):
            node = target(root,action)
            if node is not None:
                return node,root
            x1,y1,x2,y2 = nexus_viewport(root,size)
            # Keep the gesture in the outer 16dp padding, never on the nested
            # graph map, whose own scroll would swallow the vertical swipe.
            x = x1 + max(3,int((x2-x1)*.02))
            start = y1 + int((y2-y1)*.67)
            end = y1 + int((y2-y1)*.38)
            if sign < 0:
                start,end = end,start
            before = ET.tostring(root)
            adb("shell","input","swipe",str(x),str(start),str(x),str(end),"650")
            time.sleep(.7)
            _,root = tree()
            unchanged = unchanged+1 if ET.tostring(root) == before else 0
            if unchanged >= 2:
                break
        node = target(root,action)
        if node is not None:
            return node,root
    raise RuntimeError("Nexus control not reachable: " + ", ".join(tokens))

def nexus_text(node):
    return " ".join(v for child in node.iter("node") for v in
                    (child.get("text",""),child.get("content-desc","")) if v)

def nexus_tap(root, token, size, direction=1):
    node,root = nexus_seek(root,[token],size,direction,action=True)
    tap_node(node)
    return tree()[1]

def nexus_slow_seek(root, tokens, size, direction=1, action=False, steps=18, distance=300, accept=None):
    """Small low-velocity outer-panel scroll steps for actions that sit in a
    narrow scroll window (the zoom toolbar between minimap and map) so fling
    momentum cannot skip past them."""
    width, height = map(int, size.split("x"))
    def target(root, action):
        if action and accept is not None:
            return accept(root)
        for token in tokens:
            node = nexus_tag(root, token.rstrip("*"), size, token.endswith("*"), action=action)
            if node is not None:
                return node
        return None
    partial = target(root, False)
    if action and partial is not None and target(root, True) is None:
        _, vy1, _, vy2 = nexus_viewport(root, size)
        _, y1, _, y2 = bounds(partial)
        if y1 <= vy1 + width * .012:
            direction = -1
        elif y2 >= vy2 - width * .012:
            direction = 1
    for sign in (direction, -direction):
        unchanged = 0
        for _ in range(steps):
            node = target(root, action)
            if node is not None:
                return node, root
            x1, y1, x2, y2 = nexus_viewport(root, size)
            # Stay in the outer padding so the nested map cannot consume it.
            x = x1 + max(3, int((x2-x1)*.02))
            mid = (y1 + y2) // 2
            d = min(distance, (y2 - y1) // 3)
            if sign > 0:
                start, end = mid + d // 2, mid - d // 2
            else:
                start, end = mid - d // 2, mid + d // 2
            before = ET.tostring(root)
            adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "1200")
            time.sleep(.6)
            _, root = tree()
            unchanged = unchanged + 1 if ET.tostring(root) == before else 0
            if unchanged >= 2:
                break
        node = target(root, action)
        if node is not None:
            return node, root
    raise RuntimeError("Nexus control not reachable: " + ", ".join(tokens))

def nexus_slow_tap(root, token, size, direction=1):
    node, root = nexus_slow_seek(root, [token], size, direction=direction, action=True)
    tap_node(node)
    return tree()[1]

def nexus_zoom_target(root, token, size, control):
    button = nexus_tag(root, token, size)
    if button is None:
        return None
    disabled = button.get("enabled") == "false"
    if disabled:
        level = nexus_tag(root, "nexus-graph-zoom-level", size)
        if control != "in" or level is None or "150%" not in nexus_text(level):
            return None
    elif button.get("clickable") != "true" or button.get("enabled") != "true":
        return None
    width = int(size.split("x")[0])
    x1, y1, x2, y2 = bounds(button)
    vx1, vy1, vx2, vy2 = nexus_viewport(root, size)
    inset = max(2, int(width*.012))
    v_inset = max(inset, int((vy2-vy1)*.02))
    if not vx1+inset <= (x1+x2)//2 <= vx2-inset:
        return None
    if y2-y1 >= width*.09 and y1 >= vy1+v_inset and y2 <= vy2-v_inset:
        return button
    # Compose may expose a truncated clickable semantics rectangle despite a
    # fully visible 48dp layout child. Use that child only inside this toolbar,
    # with the tagged button's actual click centre still safely inside it.
    row = next((p for p in root.iter("node") if button in p), None)
    if row is None or not row.get("class", "").endswith("HorizontalScrollView"):
        return None
    rx1, ry1, rx2, ry2 = bounds(row)
    for child in button:
        a, b, c, d = bounds(child)
        if (child.get("package") == PACKAGE and a == x1 and c == x2
                and c-a >= width*.09 and abs((d-b)-(c-a)) <= 2
                and rx1 <= a < c <= rx2 and ry1 <= b < d <= ry2
                and vy1+v_inset <= b <= y1 < y2 <= d <= vy2-v_inset):
            return button
    return None


def nexus_zoom_control(root, size, control, direction=1):
    """Seek the actual tagged button, not the zoom text's proxy position."""
    token = {"out": "nexus-graph-zoom-out", "in": "nexus-graph-zoom-in",
             "center": "nexus-graph-center", "large": "nexus-graph-large"}[control]
    button, root = nexus_slow_seek(root, [token], size, direction=direction, action=True,
                                   accept=lambda tree_root: nexus_zoom_target(tree_root, token, size, control))
    tap_node(button)
    return tree()[1]

def nexus_tab_tap(root, token, size):
    """Tap a Nexus mode tab, scrolling its compact single-row selector sideways
    to reach tabs that start beyond the right edge of the screen."""
    width, height = map(int, size.split("x"))
    def selector_row(tree_root):
        rows = [n for n in tree_root.iter("node")
                if n.get("package") == PACKAGE and n.get("scrollable") == "true"
                and n.get("class", "").endswith("HorizontalScrollView")]
        if not rows:
            return None
        row = max(rows, key=lambda n: bounds(n)[2] - bounds(n)[0])
        _, vy1, _, vy2 = nexus_viewport(tree_root, size)
        x1, y1, x2, y2 = bounds(row)
        margin = max(24, int(width * .04))
        # Ignore a row that is only partly visible at the viewport edge.
        return row if y1 >= vy1 + margin and y2 <= vy2 - margin and y2 - y1 >= width * .05 else None
    # Bring the selector back into the vertical viewport first.
    for _ in range(30):
        if nexus_tag(root, token, size, action=True) is not None or selector_row(root) is not None:
            break
        x1, y1, x2, y2 = nexus_viewport(root, size)
        # Stay in the outer padding so the nested graph map cannot consume it.
        x = x1 + max(3, int((x2-x1)*.02))
        before = ET.tostring(root)
        adb("shell", "input", "swipe", str(x), str(y1 + int((y2-y1)*.38)),
            str(x), str(y1 + int((y2-y1)*.67)), "650")
        time.sleep(.7)
        _, root = tree()
        if ET.tostring(root) == before:
            break
    for _ in range(6):
        node = nexus_tag(root, token, size, action=True)
        if node is not None:
            tap_node(node)
            return tree()[1]
        row = selector_row(root)
        if row is None:
            break
        x1, y1, x2, y2 = bounds(row)
        before = ET.tostring(root)
        adb("shell", "input", "swipe", str(x1 + int((x2-x1)*.75)), str((y1+y2)//2),
            str(x1 + int((x2-x1)*.25)), str((y1+y2)//2), "500")
        time.sleep(.8)
        _, root = tree()
        if ET.tostring(root) == before:
            break
    raise RuntimeError("Nexus control not reachable: " + token)

def enter_nexus_observed(root, size, out, case):
    def on_observed(tree_root):
        if (nexus_tag(tree_root,"nexus-evidence-title",size) is not None
                or nexus_tag(tree_root,"nexus-evidence-section-boundary",size) is not None):
            return True
        return (nexus_tag(tree_root,"nexus-to-observed",size,action=False) is None
                and nexus_tag(tree_root,"nexus-boundary-map-LINK",size,action=False) is not None)
    node,root = nexus_seek(root,["nexus-to-observed"],size,1,action=True)
    x1,y1,x2,y2 = bounds(node)
    cx,cy = (x1+x2)//2,(y1+y2)//2
    print(f"NEXUS_OBSERVED_TAP {case} attempt=1 method=tap bounds={[x1,y1,x2,y2]} tap={(cx,cy)}")
    save_check(out,case+"-nexus-before-observed",tree()[0])
    tap_node(node)
    _,root = tree()
    if not on_observed(root) and nexus_tag(root,"nexus-to-observed",size,action=False) is not None:
        node,root = nexus_seek(root,["nexus-to-observed"],size,1,action=True)
        x1,y1,x2,y2 = bounds(node)
        cx,cy = (x1+x2)//2,(y1+y2)//2
        print(f"NEXUS_OBSERVED_TAP {case} attempt=2 method=swipe150 bounds={[x1,y1,x2,y2]} tap={(cx,cy)}")
        adb("shell","input","swipe",str(cx),str(cy),str(cx),str(cy),"150")
        time.sleep(.8)
        _,root = tree()
    if not on_observed(root) and nexus_tag(root,"nexus-to-observed",size,action=False) is not None:
        node,root = nexus_seek(root,["nexus-to-observed"],size,1,action=True)
        x1,y1,x2,y2 = bounds(node)
        lx,cy = min(x2-20, x1+80),(y1+y2)//2
        print(f"NEXUS_OBSERVED_TAP {case} attempt=3 method=left_swipe150 bounds={[x1,y1,x2,y2]} tap={(lx,cy)}")
        adb("shell","input","swipe",str(lx),str(cy),str(lx),str(cy),"150")
        time.sleep(.8)
        _,root = tree()
    save_check(out,case+"-nexus-after-observed",tree()[0])
    if not on_observed(root):
        raise RuntimeError("Nexus observed screen did not open after nexus-to-observed tap")
    return root

def check_nexus(root, size, out, case):
    enter_tab("메인")
    try:
        enter_tab("Nexus")
        _,root = tree()
        # The independent bottom tab opens the actual full-map overview without a second tap or scroll.
        assert nexus_tag(root,"nexus-graph-minimap",size) is not None, "Nexus overview not in the first viewport"
        save_check(out,case+"-nexus-direct-overview",tree()[0])
        # Verify overview is preserved before navigating into issue filters.
        root = nexus_tab_tap(root,"nexus-tab-issues",size)
        counts = {}
        for key in ("all","error","check","gap"):
            chip,root = nexus_seek(root,["nexus-issue-filter-"+key],size,-1,action=True)
            match = re.search(r"(\d+)\s*건",nexus_text(chip))
            assert match is not None, "issue filter must expose its live count: "+key
            counts[key] = int(match.group(1))
            root = nexus_tap(root,"nexus-issue-filter-"+key,size,-1)
            result,root = nexus_seek(root,["nexus-issue-results"],size,1)
            match = re.search(r"(\d+)건 / 전체 (\d+)건",nexus_text(result))
            assert match is not None, "issue results must expose scoped and total counts"
            assert int(match.group(1)) == counts[key] and int(match.group(2)) == counts["all"], "issue filter and results disagree: "+key
            if counts[key] == 0:
                _,root = seek_label(root,"선택한 유형의 표식 없음" if counts["all"] else "등록 상태에서 발견된 문제 없음",size,steps=8)
        assert counts["all"] == counts["error"] + counts["check"] + counts["gap"], "issue categories must partition current marks"
        root = nexus_tap(root,"nexus-issue-filter-all",size,-1)
        save_check(out,case+"-nexus-issue-filters",tree()[0])
        root = nexus_tab_tap(root,"nexus-tab-catalog",size)
        assert nexus_tag(root,"nexus-graph-minimap",size) is not None, "Nexus graph viewport not restored after filters"
        adb("shell","input","keyevent","4")
        time.sleep(.8)
        _,root = tree()
        assert selected_label(root,"메인"), "Nexus system Back did not return to Home"
        enter_tab("Nexus")
        _,root = tree()
        assert nexus_tag(root,"nexus-graph-minimap",size) is not None, "Nexus re-entry did not restore overview"
        _,root = seek_label(root,"기능명·ID·상태 검색",size,steps=12)
        root = type_field(root,size,"기능명·ID·상태 검색","B07")
        root = nexus_tap(root,"nexus-catalog-feature-B07",size)
        node,root = nexus_seek(root,["nexus-graph-selection"],size,1)
        assert "B07" in nexus_text(node), "selected graph feature did not change"
        root = nexus_tap(root,"nexus-coverage-toggle",size,1)
        coverage,root = nexus_seek(root,["nexus-coverage-summary"],size)
        assert "등록 20/51개" in nexus_text(coverage) and "미등록 31개" in nexus_text(coverage), "registry coverage must match design catalog"
        selection,root = nexus_seek(root,["nexus-coverage-selection"],size,-1)
        assert re.search(r"상태 행 [0-6]/6",nexus_text(selection)), "B07 row presence must have six registered IDs"
        save_check(out,case+"-nexus-coverage",tree()[0])
        root = nexus_tap(root,"nexus-coverage-toggle",size)
        root = nexus_tap(root,"nexus-graph-mode-downstream",size)
        summary,root = nexus_seek(root,["nexus-graph-summary"],size)
        assert "선택 범위 37개" in nexus_text(summary), "B07 downstream closure not shown"
        save_check(out,case+"-nexus-downstream",tree()[0])
        zoom_node,root = nexus_slow_seek(root,["nexus-graph-zoom-level"],size,-1)
        assert "100%" in nexus_text(zoom_node), "initial graph zoom not 100%"
        root = nexus_zoom_control(root,size,"in",-1)
        zoom_node,root = nexus_slow_seek(root,["nexus-graph-zoom-level"],size)
        assert "125%" in nexus_text(zoom_node), "zoom action did not increase scale"
        root = nexus_zoom_control(root,size,"in",-1)
        zoom_node,root = nexus_slow_seek(root,["nexus-graph-zoom-level"],size)
        assert "150%" in nexus_text(zoom_node), "upper graph zoom not reached"
        limit = nexus_tag(root, "nexus-graph-zoom-in", size)
        if limit is not None:
            assert limit.get("enabled") == "false", "zoom limit not disabled"
        root = nexus_zoom_control(root,size,"in",-1)
        zoom_node,root = nexus_slow_seek(root,["nexus-graph-zoom-level"],size)
        assert "150%" in nexus_text(zoom_node), "upper zoom guard did not hold"
        root = nexus_zoom_control(root,size,"out",-1)
        zoom_node,root = nexus_slow_seek(root,["nexus-graph-zoom-level"],size)
        assert "125%" in nexus_text(zoom_node), "zoom out did not change scale"
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        def position(node):
            m = re.search(r"X (\d+)% Y (\d+)%",nexus_text(node))
            assert m, "minimap accessible position missing"
            return tuple(map(int,m.groups()))
        def map_height(node):
            m = re.search(r"실제 지도 높이 (\d+)px",nexus_text(node))
            assert m, "measured graph height missing"
            return int(m.group(1))
        normal_height = map_height(mini)
        root = nexus_zoom_control(root,size,"large",1)
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        large_height = map_height(mini)
        assert large_height > normal_height > 0, "expanded graph viewport did not grow"
        root = nexus_zoom_control(root,size,"large",1)
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        assert map_height(mini) == normal_height, "normal graph viewport not restored"
        root = nexus_tap(root,"nexus-trace-toggle",size,1)
        trace,root = nexus_seek(root,["nexus-trace-label"],size)
        assert "B07 → U01" in nexus_text(trace), "first direct design edge not selected"
        summary,root = nexus_seek(root,["nexus-graph-summary"],size,-1)
        assert "표시 설계선 1/" in nexus_text(summary) and "선택 범위 37개" in nexus_text(summary), "trace must isolate one edge without changing scope"
        root = nexus_tap(root,"nexus-trace-next",size)
        trace,root = nexus_seek(root,["nexus-trace-label"],size,-1)
        assert "B07 → U02" in nexus_text(trace), "next trace did not move to the next registered edge"
        root = nexus_tap(root,"nexus-trace-prev",size)
        trace,root = nexus_seek(root,["nexus-trace-label"],size,-1)
        assert "B07 → U01" in nexus_text(trace), "previous trace did not restore the edge"
        root = nexus_tap(root,"nexus-trace-from",size)
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        trace_from = position(mini)
        root = nexus_tap(root,"nexus-trace-to",size,1)
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        trace_to = position(mini)
        assert trace_from != trace_to, "trace endpoint jump did not move viewport"
        save_check(out,case+"-nexus-trace",tree()[0])
        root = nexus_tap(root,"nexus-trace-toggle",size,1)
        summary,root = nexus_seek(root,["nexus-graph-summary"],size,-1)
        assert "표시 설계선 1/" not in nexus_text(summary), "full edge scope did not return"
        root = nexus_tap(root,"nexus-path-picker",size)
        # The popup has its own scroll area. Do not swipe the underlying graph.
        target = None
        for _ in range(18):
            popup = nexus_tag(root,"nexus-path-menu",size)
            assert popup is not None, "path chooser popup not accessible"
            x1,y1,x2,y2 = bounds(popup)
            target = nexus_tag(root,"nexus-path-target-U06",size,action=True,viewport=(x1,y1,x2,y2))
            if target is not None:
                break
            x = (x1+x2)//2
            adb("shell","input","swipe",str(x),str(y1+int((y2-y1)*.68)),
                str(x),str(y1+int((y2-y1)*.38)),"650")
            time.sleep(.5)
            _,root = tree()
        assert target is not None, "U06 path destination not reachable"
        tap_node(target)
        _,root = tree()
        label,root = nexus_seek(root,["nexus-path-label"],size)
        assert "최단 설계 경로" in nexus_text(label) and "2선" in nexus_text(label), "shortest design chain not shown"
        root = nexus_tap(root,"nexus-path-branches",size,-1)
        label,root = nexus_seek(root,["nexus-path-label"],size)
        assert "5개 기능" in nexus_text(label) and "6선" in nexus_text(label), "all registered B07-U06 branches not shown"
        summary,root = nexus_seek(root,["nexus-graph-summary"],size,-1)
        assert "표시 설계선 6/" in nexus_text(summary), "branch graph and label disagree"
        save_check(out,case+"-nexus-path-branches",tree()[0])
        root = nexus_tap(root,"nexus-path-shortest",size)
        label,root = nexus_seek(root,["nexus-path-label"],size)
        assert "최단 설계 경로" in nexus_text(label) and "2선" in nexus_text(label), "shortest mode not restored"
        root = nexus_tap(root,"nexus-path-clear",size,-1)
        summary,root = nexus_seek(root,["nexus-graph-summary"],size,-1)
        assert "표시 설계선 2/" not in nexus_text(summary) and "표시 설계선 6/" not in nexus_text(summary), "path clear did not restore scope"
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        before = position(mini)
        x1,y1,x2,y2 = bounds(mini)
        # Pick the opposite end of the map, relative to its actual viewport.
        x = x1+int((x2-x1)*(.88 if before[0]<50 else .12))
        y = y1+int((y2-y1)*(.88 if before[1]<50 else .12))
        adb("shell","input","tap",str(x),str(y))
        time.sleep(1)
        _,root = tree()
        mini,root = nexus_seek(root,["nexus-graph-minimap"],size,-1)
        after = position(mini)
        assert before != after, "minimap tap did not move actual viewport"
        save_check(out,case+"-nexus-minimap",tree()[0])
        root = enter_nexus_observed(root,size,out,case)
        root = nexus_tap(root,"nexus-boundary-map-LINK",size)
        _,root = nexus_seek(root,["nexus-boundary-detail"],size)
        save_check(out,case+"-nexus-boundary",tree()[0])
        root = nexus_tap(root,"nexus-evidence-section-resource",size,-1)
        root = nexus_tap(root,"nexus-resource-map-VOICE_TRANSPORT",size)
        _,root = nexus_seek(root,["nexus-resource-topology"],size)
        save_check(out,case+"-nexus-resource",tree()[0])
        # Registered sharing must remain discoverable even without an active issue.
        root = nexus_tap(root,"nexus-evidence-section-shared",size,-1)
        root = nexus_tap(root,"nexus-evidence-shared-caption",size)
        _,root = nexus_seek(root,["nexus-shared-topology"],size)
        summary,root = nexus_seek(root,["nexus-shared-summary"],size)
        assert "직접 연결 기능 2개" in nexus_text(summary), "caption status should map to exactly two features"
        _,root = nexus_seek(root,["nexus-shared-feature-U02"],size)
        _,root = nexus_seek(root,["nexus-shared-feature-U03"],size)
        save_check(out,case+"-nexus-shared-caption",tree()[0])
        root = nexus_tap(root,"nexus-shared-feature-U03",size)
        node,root = nexus_seek(root,["nexus-graph-selection"],size)
        assert "U03" in nexus_text(node), "shared membership did not open the selected design feature"
        root = nexus_tap(root,"nexus-feature-shared-caption",size,-1)
        _,root = nexus_seek(root,["nexus-evidence-title"],size,-1)
        summary,root = nexus_seek(root,["nexus-shared-summary"],size)
        assert "직접 연결 기능 2개" in nexus_text(summary), "feature shortcut did not open focused shared topology"
        _,root = nexus_seek(root,["nexus-shared-status-caption"],size,-1)
        save_check(out,case+"-nexus-shared-roundtrip",tree()[0])
        root = nexus_tap(root,"nexus-shared-feature-U03",size)
        root = nexus_tap(root,"nexus-components-open",size,-1)
        title,root = nexus_seek(root,["nexus-components-title"],size)
        assert "U03" in nexus_text(title), "component drill-down lost feature"
        summary,root = nexus_seek(root,["nexus-components-summary"],size)
        assert "구성 상태 2개" in nexus_text(summary), "media caption direct registry count"
        root = nexus_tap(root,"nexus-component-node-caption",size)
        _,root = nexus_seek(root,["nexus-component-detail-caption"],size)
        _,root = nexus_seek(root,["nexus-boundary-detail"],size)
        save_check(out,case+"-nexus-media-components",tree()[0])
        root = nexus_tap(root,"nexus-components-return",size,-1)
        node,root = nexus_seek(root,["nexus-graph-selection"],size)
        assert "U03" in nexus_text(node), "component return lost selection"
        root = nexus_tap(root,"nexus-feature-shared-caption",size,-1)
        _,root = nexus_seek(root,["nexus-evidence-title"],size,-1)
        root = nexus_tap(root,"nexus-shared-feature-U02",size)
        root = nexus_tap(root,"nexus-components-open",size,-1)
        root = nexus_tap(root,"nexus-components-mode-caption",size)
        summary,root = nexus_seek(root,["nexus-components-summary"],size)
        assert "구성 상태 5개" in nexus_text(summary), "caption reference path count"
        root = nexus_tap(root,"nexus-component-node-hud",size)
        _,root = nexus_seek(root,["nexus-component-detail-hud"],size)
        _,root = nexus_seek(root,["nexus-boundary-detail"],size)
        save_check(out,case+"-nexus-caption-components",tree()[0])
        root = nexus_tap(root,"nexus-components-mode-direct",size,-1)
        summary,root = nexus_seek(root,["nexus-components-summary"],size)
        assert "구성 상태 1개" in nexus_text(summary), "direct registry was not restored"
        root = nexus_tab_tap(root,"nexus-tab-timeline",size)
        root = nexus_tap(root,"nexus-timeline-read",size)
        node,root = nexus_seek(root,["nexus-timeline-map-*","nexus-timeline-empty","nexus-timeline-unavailable"],size)
        rid = node.get("resource-id","").split("/")[-1]
        if rid.startswith("nexus-timeline-map-"):
            root = nexus_tap(root,rid,size)
            _,root = nexus_seek(root,["nexus-past-map"],size)
            save_check(out,case+"-nexus-past",tree()[0])
            root = nexus_tap(root,"nexus-past-return",size)
            _,root = nexus_seek(root,["nexus-timeline-read"],size)
            history = "actual-retained-event"
        else:
            history = "empty" if rid.endswith("-empty") else "unavailable"
            save_check(out,case+"-nexus-history-"+history,tree()[0])
        # Closing the dedicated monitor must return to the actual status screen.
        root = nexus_tap(root,"nexus-expand",size,-1)
        assert "시스템 현황" in labels(root), "Nexus return did not open system status"
        # A lazy status row may be composed just outside the visible viewport.
        # Scroll to the actual collapsed action, not its clipped empty tag.
        collapsed,root = seek_exact_action(root, "연결망·문제 상세 보기", size, safe_scroll=True)
        assert (collapsed.get("resource-id", "").split("/")[-1] == "nexus-expand"
                and "연결망·문제 상세 보기" in nexus_text(collapsed)), "Nexus return did not restore status list"
        return {"selected_feature":"B07","downstream_count":37,"dedicated_monitor_return":True,"minimap_before":before,
                "minimap_after":after,"zoom_transition":"100-125-150-125","upper_zoom_guard":True,
                "boundary_detail":True,"resource_map":True,
                "design_edge_trace":True,"trace_from":trace_from,"trace_to":trace_to,
                "design_path_branches":True,
                "shared_status_membership":True,
                "shared_status_roundtrip":True,
                "feature_components":True,
                "graph_height_normal":normal_height,"graph_height_large":large_height,
                "pinch_verified":False,
                "history_path":history,"hardware_verified":False}
    finally:
        back_to_root(out,case,"nexus")

def check_settings_tasks(root, size, out, case):
    gear = [n for n in root.iter("node") if n.get("package") == PACKAGE
            and n.get("content-desc") == "설정"]
    assert gear, "global settings not found"
    tap_node(gear[0])
    _, root = tree()
    node, _ = seek_label(root, "모델 선택", size)
    tap_node(node)
    try:
        _, root = tree()
        _, root = seek_label(root, "현재 선택한 모델", size)
        node, _ = seek_label(root, "API 모델", size)
        tap_node(node)
        _, root = tree()
        node, _ = seek_label(root, "GPT 연결 설정", size)
        tap_node(node)
        raw, root = tree()
        assert matching_nodes(root, "개인 API Key"), "GPT credential editor not reached"
        save_check(out, case + "-model-api-editor", raw)
        node, _ = seek_label(root, "취소", size)
        tap_node(node)
        raw, root = tree()
        _, root = seek_label(root, "기존 연결 방식", size, direction=-1)
        save_check(out, case + "-model-unchanged", tree()[0])
    finally:
        adb("shell", "input", "keyevent", "4")
        time.sleep(.8)
    _, root = tree()
    _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
    root = type_field(root, size, "설정 찾기", "ASR")
    node, root = seek_label(root, "음성 인식 모델", size)
    tap_node(node)
    _, root = tree()
    _, root = seek_label(root, "안경 음성 인식 모델", size)
    assert matching_nodes(root, "안경 음성 인식 모델"), "search did not focus ASR page"
    save_check(out, case + "-settings-search-asr", tree()[0])
    adb("shell", "input", "keyevent", "4")
    time.sleep(.8)
    _, root = tree()
    node, _ = seek_label(root, "검색어 지우기", size, direction=-1)
    tap_node(node)
    _, root = tree()
    root = type_field(root, size, "설정 찾기", "records")
    node, root = seek_label(root, "일상·회의 기록", size)
    tap_node(node)
    _, root = tree()
    _, root = seek_label(root, "원문, 인물, 기억 검색", size)
    save_check(out, case + "-settings-memory-shortcut", tree()[0])
    adb("shell", "input", "keyevent", "4")
    time.sleep(.8)
    _, root = tree()
    _, root = seek_label(root, "설정 찾기", size, direction=-1)
    assert any(n.get("class", "").endswith("EditText") and "records" in n.get("text", "")
               for n in root.iter("node")), "settings search query lost after memory shortcut"
    save_check(out, case + "-settings-memory-return", tree()[0])
    node, _ = seek_label(root, "검색어 지우기", size, direction=-1)
    tap_node(node)
    _, root = tree()
    node, _ = seek_label(root, "언어 및 음성 재생", size)
    tap_node(node)
    try:
        _, root = tree()
        node, root = seek_label(root, "일본어", size)
        tap_node(node)
        _, root = tree()
        assert selected_label(root, "일본어"), "answer language draft selection not observed"
        adb("shell", "input", "keyevent", "4")
        time.sleep(.8)
        _, root = tree()
        _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
        node, _ = seek_label(root, "음성 인식 모델", size)
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "안경 음성 인식 모델", size)
        assert matching_nodes(root, "이 설정 영역의 변경값만 저장"), "ASR page must save only its own settings"
        save_check(out, case + "-voice-asr-category", tree()[0])
        adb("shell", "input", "keyevent", "4")
        time.sleep(.8)
        _, root = tree()
        _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
        node, _ = seek_label(root, "언어 및 음성 재생", size)
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "일본어", size)
        assert selected_label(root, "일본어"), "voice draft lost across separate setting pages"
        save_check(out, case + "-voice-draft-preserved", tree()[0])
        node, _ = seek_label(root, "기본 한국어로 복원", size)
        tap_node(node)
        for title, label, evidence in (
            ("안경 답변 표시", "안경 답변 최대 글자 수", "voice-answer-output"),
            ("기록 요약 모델", "롤링·하루 마감·기록 종료 요약 자동 생성", "voice-auto-summary"),
            ("기본 AI 호출", "음성 깨우기로 깨우면 자동 응답", "voice-native-wake"),
            ("자동화·집중 모드", "OpenRayneo 안경 알림 전송", "voice-focus"),
        ):
            adb("shell", "input", "keyevent", "4")
            time.sleep(.8)
            _, root = tree()
            _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
            node, _ = seek_label(root, title, size, steps=30)
            tap_node(node)
            _, root = tree()
            _, root = seek_label(root, label, size)
            save_check(out, case + "-" + evidence, tree()[0])
        return {"model_browse_without_change": True, "credential_editor_cancelled": True,
                "voice_category_switch": True, "voice_draft_preserved": True,
                "memory_shortcut_search_return": True, "purpose_sections": True}
    except (AssertionError, RuntimeError, subprocess.SubprocessError):
        raw, _ = tree()
        save_check(out, case + "-voice-failure-before-back", raw)
        raise
    finally:
        adb("shell", "input", "keyevent", "4")
        time.sleep(.8)
        adb("shell", "input", "keyevent", "4")
        time.sleep(.8)

def action(root, token, size, direction=1, safe_scroll=False):
    node, _ = seek_exact_action(root, token, size, direction=direction, safe_scroll=safe_scroll)
    tap_node(node)
    return tree()[1]

def open_tool(root, size, name):
    enter_tab("기능")
    _, root = tree()
    # Previous navigation search may be retained. Clear it, not the app data.
    for _ in range(18):
        nodes = matching_nodes(root, "검색어 지우기")
        if nodes:
            tap_node(nodes[0])
            _, root = tree()
            break
        if matching_nodes(root, "기능 찾기"):
            break
        scroll_content(root, size, -1)
        _, root = tree()
    node, _ = seek_label(root, name, size)
    tap_node(node)
    return tree()[1]

def type_field(root, size, label, value, prepend=False):
    # Match the visible editable field itself or its labeled child, not a heading.
    for _ in range(20):
        for node in root.iter("node"):
            if (node.get("class", "").endswith("EditText") and node.get("enabled") == "true"
                and any(label in n.get("text", "") or label in n.get("content-desc", "") for n in node.iter())):
                x1, y1, x2, y2 = bounds(node)
                if x2 > x1 and y2-y1 >= int(size.split("x")[0])*.07:
                    tap_node(node)
                    _, focused = tree()
                    assert any(n.get("class", "").endswith("EditText") and n.get("focused") == "true"
                               and any(label in c.get("text", "") or label in c.get("content-desc", "") for c in n.iter())
                               for n in focused.iter("node")), "target field focus not observed: " + label
                    if prepend:
                        adb("shell", "input", "keyevent", "122")
                    # Quote shell metacharacters in literal input (LRC timestamps).
                    import shlex
                    adb("shell", "input", "text", shlex.quote(value))
                    time.sleep(.6)
                    _, focused = tree()
                    assert any(value in n.get("text", "") and n.get("focused") == "true" for n in focused.iter("node") if n.get("class", "").endswith("EditText")), "field input not observed: " + label
                    adb("shell", "input", "keyevent", "4")
                    time.sleep(.7)
                    return tree()[1]
        scroll_content(root, size)
        _, root = tree()
    raise RuntimeError("editable field not reachable: " + label)

def back_to_root(out, case, check):
    # Save the real final screen before leaving, including on failure.
    raw, _ = tree()
    save_check(out, case + "-" + check + "-last", raw)
    for _ in range(3):
        _, root = tree()
        if all(any(n.get("text") == t or n.get("content-desc") == t for n in root.iter("node")) for t in TABS):
            return
        adb("shell", "input", "keyevent", "4")
        time.sleep(.7)
    raise RuntimeError("failed to return to root tabs")

def check_prompter(root, size, out, case):
    root = open_tool(root, size, "프롬프터")
    try:
        _, root = seek_label(root, "저장된 원고", size)
        # The library search label contains 본문 but is not the body editor.
        assert not any(n.get("text") == "본문" or n.get("content-desc") == "본문"
                       for n in matching_nodes(root, "본문")), "editor unexpectedly visible in library"
        root = action(root, "새 원고 작성", size)
        root = type_field(root, size, "원고 제목", "OpticalScript")
        root = type_field(root, size, "본문", "OpticalBody")
        root = action(root, "재생 방식 선택", size)
        _, root = seek_label(root, "OpticalBody", size)
        save_check(out, case + "-prompter-play-prep", tree()[0])
        root = action(root, "원고함", size, direction=-1)
        _, root = seek_label(root, "미저장 원고", size)
        root = action(root, "편집 중인 원고로 이동", size)
        _, root = seek_label(root, "OpticalScript", size)
        _, root = seek_label(root, "OpticalBody", size)
        return {"script_draft_retained": True, "play_preparation": True}
    finally:
        back_to_root(out, case, "prompter")

def check_lyrics_input(root, size, out, case):
    # Real editor only: no notification grant, media session spoof or HUD write.
    root = open_tool(root, size, "음악 및 미디어 제어")
    try:
        field = "LRC 가사 원고"
        start = "저장·안경 동기화"
        invalid = "NoTimestamp"
        root = type_field(root, size, field, invalid)
        _, root = seek_label(root, "시간표가 없는 LRC 줄", size, steps=24)
        save_check(out, case + "-lyrics-invalid", tree()[0])
        _, root = seek_label(root, start, size, steps=24)
        assert_disabled_action(root, start, size)
        _, root = seek_label(root, "가사 HUD", size, direction=-1, steps=24)
        root = type_field(root, size, field, "[00:01]", prepend=True)
        # IME dismissal can restore the viewport above OR below the editor.
        # Locate the actual labeled EditText in both directions; never accept
        # a substring elsewhere or bypass the exact retained-draft assertion.
        for _, root, _, _ in scan_scroll_content(root, size):
            editor = next((node for node in root.iter("node")
                           if node.get("class", "").endswith("EditText")
                           and node.get("package") == PACKAGE
                           and node.get("enabled") == "true"
                           and any(field in child.get("text", "") or field in child.get("content-desc", "")
                                   for child in node.iter())
                           and bounds(node)[2] > bounds(node)[0]
                           and bounds(node)[3] > bounds(node)[1]), None)
            if editor is not None:
                assert editor.get("text") == "[00:01]NoTimestamp", "corrected LRC draft not retained"
                break
        else:
            raise RuntimeError("corrected LRC editor not reachable after IME dismissal")
        _, root = seek_label(root, "줄마다 시간표 입력", size, steps=24)
        assert not matching_nodes(root, "시간표가 없는 LRC 줄"), "stale field error after correction"
        save_check(out, case + "-lyrics-corrected", tree()[0])
        _, root = seek_label(root, start, size, steps=24)
        assert_disabled_action(root, start, size)
        return {"invalid_format_feedback": True, "draft_retained_and_corrected": True,
                "disconnected_start_disabled": True}
    finally:
        back_to_root(out, case, "lyrics-input")

def check_notifications(root, size, out, case):
    root = enter_system_management()
    node, root = seek_entry_action(root, "휴대폰 알림", size)
    tap_node(node)
    try:
        _, root = tree()
        # Fresh install has neither an enabled master nor selected apps. The
        # screen now prioritizes the actionable empty-selection state over OFF;
        # verify both, never accept the new label as proof that forwarding is off.
        _, root = seek_label(root, "휴대폰 알림 전달", size)
        assert not selected_label(root, "휴대폰 알림 전달"), "notification master unexpectedly on"
        _, root = seek_label(root, "전달 중지 · 앱 선택 유지", size)
        _, root = seek_label(root, "전달할 앱 선택 필요", size)
        save_check(out, case + "-notification-default-audit", tree()[0])
        root = action(root, "전달 조건 및 개인정보 안내", size)
        _, root = seek_label(root, "외부 AI 전송", size)
        root = action(root, "전달 조건 및 개인정보 안내 접기", size, direction=-1)
        _, root = seek_label(root, "선택한 앱 0", size)
        node, root = seek_label(root, "본문 허용 0", size)
        # Distinguish the filter chip from the earlier status count.
        if node.get("text") != "본문 허용 0":
            node, root = seek_exact_action(root, "본문 허용 0", size)
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "본문 미리보기를 허용한 앱이 없습니다.", size)
        save_check(out, case + "-notification-preview-audit", tree()[0])
        root = action(root, "전체 앱 보기", size)
        return {"default_delivery_off": True, "selection_empty": True, "app_selection_required": True,
                "privacy_disclosure": True, "preview_filter_empty": True}
    finally:
        back_to_root(out, case, "notifications")

def check_content_tasks(root, size, out, case):
    enter_tab("메인")
    # Work remains a canonical detail and is reachable from Home.
    _, root = tree()
    root = action(root, "전체 업무 보기", size)
    _, root = tree()
    node, _ = seek_exact_action(root, "할 일", size)
    tap_node(node)
    _, root = tree()
    try:
        _, root = seek_label(root, "할 일 목록", size)
        assert selected_label(root, "할 일"), "direct todo entry did not focus todo"
        assert not matching_nodes(root, "할 일 제목"), "editor unexpectedly visible in list"
        root = action(root, "새 할 일 작성", size)
        root = type_field(root, size, "할 일 제목", "OpticalTodo")
        root = action(root, "편집 접기 · 입력 유지", size)
        root = action(root, "편집 중인 할 일로 이동", size, direction=-1)
        _, root = seek_label(root, "OpticalTodo", size)
        save_check(out, case + "-content-todo-draft", tree()[0])
        root = action(root, "일정", size, direction=-1)
        root = action(root, "새 일정 작성", size)
        root = type_field(root, size, "일정 제목", "OpticalEvent")
        root = action(root, "편집 접기 · 입력 유지", size)
        root = action(root, "편집 중인 일정으로 이동", size, direction=-1)
        _, root = seek_label(root, "OpticalEvent", size)
        save_check(out, case + "-content-schedule-draft", tree()[0])
        back_to_root(out, case, "content-before-direct")
        _, root = tree()
        enter_tab("메인")
        _, root = tree()
        root = action(root, "전체 업무 보기", size)
        _, root = tree()
        node, _ = seek_exact_action(root, "일정", size)
        tap_node(node)
        _, root = tree()
        _, root = seek_label(root, "일정 제목", size)
        _, root = seek_label(root, "OpticalEvent", size)
        assert matching_nodes(root, "OpticalEvent"), "direct schedule entry lost draft"
        save_check(out, case + "-content-schedule-direct", tree()[0])
        back_to_root(out, case, "content-before-weather")
        _, root = tree()
        root = open_tool(root, size, "날씨")
        _, root = seek_label(root, "현재 위치 날씨", size)
        assert selected_label(root, "날씨"), "direct weather entry did not focus weather"
        save_check(out, case + "-content-weather-direct", tree()[0])
        return {"todo_draft_retained": True, "schedule_draft_retained": True, "direct_content_entries": True}
    except Exception:
        # Capture the failing workspace before back navigation can hide it.
        try:
            save_check(out, case + "-content-failure-before-back", tree()[0])
        except Exception as capture_error:
            print("CONTENT_FAILURE_CAPTURE_ERROR " + str(capture_error), flush=True)
        raise
    finally:
        back_to_root(out, case, "content")

def check_wake_tasks(root, size, out, case):
    def on_wake(tree_root):
        return bool(matching_nodes(tree_root, "뒤로")) and bool(matching_nodes(tree_root, "한국어 호출"))

    def tap_wake(root, token, direction=1):
        # Content can extend behind the bottom navigation bar. Only tap a
        # control whose centre lies in the safe content band.
        for _ in range(10):
            node = visible_exact_action(root, token, size)
            if node is not None:
                x1, y1, x2, y2 = bounds(node)
                cy = (y1 + y2) // 2
                if 250 <= cy <= 1650:
                    tap_node(node)
                    after = tree()[1]
                    if not on_wake(after):
                        raise RuntimeError("wake workspace lost after " + token)
                    return after
                scroll_content(root, size, -1 if cy < 250 else 1)
            else:
                scroll_content(root, size, direction)
            _, root = tree()
        raise RuntimeError("exact clickable action not reachable: " + token)

    def attempt(root):
        root = enter_system_management()
        _, root = seek_label(root, "설정 찾기", size, direction=-1, steps=30)
        clear = matching_nodes(root, "검색어 지우기")
        if clear:
            tap_node(clear[0])
            _, root = tree()
        node, _ = seek_exact_action(root, "한국어 호출어", size, steps=30)
        tap_node(node)
        _, root = tree()
        assert not matching_nodes(root, "호출 대기 시작"), "one-shot unexpectedly expanded"
        root = tap_wake(root, "1회 호출 준비")
        _, root = seek_label(root, "호출 대기 시작", size)
        assert not any(n.get("enabled") == "true" and n.get("clickable") == "true" for n in matching_nodes(root, "호출 대기 시작")), "disconnected start enabled"
        root = tap_wake(root, "1회 호출 설정 접기", direction=-1)
        root = tap_wake(root, "기록 호출 준비")
        _, root = seek_label(root, "기록 중 호출어 감지 및 AI 질문 허용", size)
        root = tap_wake(root, "기록 호출 설정 접기", direction=-1)
        root = tap_wake(root, "기본 호출이 안 될 때 · 연결 진단", direction=-1)
        if not matching_nodes(root, "안경 기본 호출 · 연결 진단"):
            _, root = seek_label(root, "안경 기본 호출 · 연결 진단", size)
        save_check(out, case + "-wake-diagnostics", tree()[0])
        return {"one_shot_disclosure": True, "recording_disclosure": True, "diagnostic_jump": True, "no_start": True}

    try:
        for retry in range(2):
            try:
                return attempt(root)
            except (AssertionError, RuntimeError):
                if retry:
                    raise
                _, root = tree()
                for _ in range(4):
                    if all(any(n.get("text") == t or n.get("content-desc") == t for n in root.iter("node")) for t in TABS):
                        break
                    adb("shell", "input", "keyevent", "4")
                    time.sleep(.7)
                    _, root = tree()
    finally:
        back_to_root(out, case, "wake")

def launch(appearance, size, density, scale, out, case):
    # Keep the launcher out of the resize/configuration path. On a fresh AVD,
    # resizing its first layout can leave a launcher ANR covering the app.
    recover_launcher = [True]
    start_checked("-a", "android.settings.SETTINGS")
    wait_foreground("com.android.settings", out, case + "-before-resize", recover_launcher)
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "wm", "size", size)
    adb("shell", "wm", "density", str(density))
    adb("shell", "settings", "put", "system", "font_scale", str(scale))
    wait_foreground("com.android.settings", out, case + "-after-resize", recover_launcher)
    xml = f'<?xml version="1.0" encoding="utf-8"?><map><boolean name="onboardingComplete" value="true"/><string name="appearance">{appearance}</string></map>'.encode()
    adb("shell", f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/companion_ui.xml'", input_data=xml)
    start_checked("-n", f"{PACKAGE}/.MainActivity")
    wait_foreground(PACKAGE, out, case + "-app", recover_launcher)


def expected_checks(suites, case):
    """How many interaction checks this appearance case runs.

    Every gate below must be mirrored here: a gate that runs without being
    counted, or a count without its gate, fails the shard instead of reporting
    partial evidence as complete.
    """
    _, _, _, _, scale = CASE_BY_NAME[case]
    total = 2  # home-shortcuts, ai-setup-input
    if "task-first" in suites:
        total += 1                       # memory-library
        if scale == 1.0:
            total += 1                   # navigation-task
    if "ai-edit" in suites:
        total += 1
    if "clock-ux" in suites and case in ("dark-393dp", "dark-320dp-large"):
        total += 1
    if "caption-ux" in suites and case in ("dark-393dp", "dark-320dp-large"):
        total += 1
    if "settings-ux" in suites and case == "dark-393dp":
        total += 2
    if "lyrics-ux" in suites:
        total += 1
    if "daily-tools" in suites and case == "dark-393dp":
        total += 4
    if "optical-controls" in suites:
        total += 2
    if "nexus-ux" in suites:
        total += 1
    return total


def plan(cases, suites):
    return [{"case": case, "suites": list(suites), "screens": SCREENS_PER_CASE,
             "checks": expected_checks(suites, case)} for case in cases]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--apk", type=Path, help="debug APK built for x86_64")
    p.add_argument("--out", type=Path, help="evidence directory")
    p.add_argument("--case", choices=CASE_NAMES,
                   help="run one appearance case; omit to run all of them")
    p.add_argument("--suites", nargs="+", choices=SUITES,
                   help="evidence suites to run; omit to run every suite")
    p.add_argument("--deadline-seconds", type=int, default=0,
                   help="fail with the current stage instead of being killed by the job timeout")
    p.add_argument("--plan", action="store_true",
                   help="print what this selection would capture and run nothing")
    # Deprecated per-suite switches. The pipeline pass in flight still uses them;
    # `ui-evidence-plan-test.py` proves they select exactly what --suites does.
    for suite in SUITES:
        p.add_argument("--" + suite, dest="suite_flags", action="append_const", const=suite,
                       help="deprecated: same as --suites " + suite)
    a = p.parse_args()
    requested = list(a.suite_flags or []) + list(a.suites or [])
    suites = tuple(s for s in SUITES if s in set(requested))
    cases = (a.case,) if a.case else CASE_NAMES
    if not suites:
        suites = SUITES
    if a.plan:
        print("UI_PLAN " + json.dumps({"cases": plan(cases, suites),
                                       "screens": SCREENS_PER_CASE * len(cases),
                                       "checks": sum(expected_checks(suites, c) for c in cases)},
                                      ensure_ascii=False), flush=True)
        return
    if not a.apk or not a.out:
        raise SystemExit("--apk and --out are required unless --plan is used")
    if a.deadline_seconds > 0:
        set_deadline(a.deadline_seconds)
    a.out.mkdir(parents=True, exist_ok=True)
    evidence = []
    checks = []
    failures = []
    try:
        wait_boot()
        adb("shell", "input", "keyevent", "82")
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            adb("shell", "settings", "put", "global", key, "0")
        with Stage("-", "install"):
            adb("install", "-r", str(a.apk), timeout=180)
        for case, appearance, size, density, scale in CASES:
            if case not in cases:
                continue
            with Stage(case, "launch"):
                launch(appearance, size, density, scale, a.out, case)
            for index, tab in enumerate(TABS):
                with Stage(case, f"tab-{index + 1}-{tab}"):
                    enter_tab(tab)
                    raw, root = tree()
                    name = f"{case}-{index+1:02d}"
                    (a.out / f"{name}.xml").write_bytes(raw)
                    png = adb("exec-out", "screencap", "-p")
                    assert png.startswith(b"\x89PNG\r\n\x1a\n"), "screenshot PNG missing"
                    (a.out / f"{name}.png").write_bytes(png)
                    # The selected semantics, not the always-visible tab labels,
                    # must change. Verify the foreground node belongs to our app.
                    parents = {child: parent for parent in root.iter() for child in parent}
                    current = find_tab(root, tab)
                    assert current.get("package") == PACKAGE, f"{case}/{tab}: wrong foreground app"
                    candidate = current
                    selected = False
                    while candidate is not None:
                        if candidate.get("selected") == "true":
                            selected = True
                            break
                        candidate = parents.get(candidate)
                    if not selected:
                        raise RuntimeError(f"{case}/{tab}: tab selection was not observed")
                    for title in TABS:
                        find_tab(root, title)
                    visible = labels(root)
                    required = {0: ("현재 활동", "질문하기"), 1: ("AI에게 질문", "질문 입력", "AI 연결", "ChatGPT", "일반 대화", "도구 사용", "전송 불가"),
                                2: ("기능 찾기", "대화·언어"), 3: ("기록 보관함", "저장된 기록"),
                                4: ("Nexus", "현재 문제")}[index]
                    if not any(any(expected in label for label in visible) for expected in required):
                        raise RuntimeError(f"{case}/{tab}: expected destination not visible; labels: {sorted(visible)[:50]}")
                    if tab == "Nexus":
                        assert nexus_tag(root,"nexus-graph-minimap",size) is not None, "Nexus did not show the actual overview immediately"
                    evidence.append({"case": case, "tab": tab, "file": name + ".png",
                                     "native": True, "check": "actual app, selected tab, destination content"})
                if index == 0:
                    check = "home-shortcuts"
                    with Stage(case, check):
                        try:
                            result = check_home(root, size, scale, a.out, case)
                            checks.append({"case": case, "check": check, "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                if index == 1:
                    with Stage(case, "ai-setup-input"):
                        try:
                            enter_tab("EDITH")
                            _, root = tree()
                            result = check_ai(root, size, scale, a.out, case)
                            checks.append({"case": case, "check": "ai-setup-input", "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": "ai-setup-input", "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                if "ai-edit" in suites and index == 1:
                    with Stage(case, "ai-edit"):
                        try:
                            _, root = tree()
                            result = check_ai_edit(root, size, scale, a.out, case)
                            checks.append({"case": case, "check": "ai-edit", "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": "ai-edit", "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                            raw, _ = tree()
                            save_check(a.out, case + "-ai-edit-failure", raw)
                if "clock-ux" in suites and index == 2 and case in ("dark-393dp", "dark-320dp-large"):
                    with Stage(case, "clock-task"):
                        try:
                            result = check_clock_task(root, size, scale, a.out, case)
                            checks.append({"case": case, "check": "clock-task", "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": "clock-task", "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                        _, root = tree()
                        # Returning from detail can restore the tool library scroll.
                        # The existing navigation test starts at its search field.
                        if "task-first" in suites and scale == 1.0:
                            _, root = seek_label(root, "기능 찾기", size, direction=-1, steps=22)
                if "task-first" in suites and (index == 3 or index == 2 and scale == 1.0):
                    check = "memory-library" if index == 3 else "navigation-task"
                    with Stage(case, check):
                        try:
                            result = (check_memory(root, size, scale, a.out, case) if index == 3
                                      else check_navigation_task(root, size, a.out, case))
                            checks.append({"case": case, "check": check, "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                            raw, _ = tree()
                            save_check(a.out, case + "-" + check + "-failure", raw)
                if "caption-ux" in suites and index == 2 and case in ("dark-393dp", "dark-320dp-large"):
                    with Stage(case, "caption-workspace"):
                        try:
                            _, root = tree()
                            result = check_caption_workspace(root, size, scale, a.out, case)
                            checks.append({"case": case, "check": "caption-workspace", "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": "caption-workspace", "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                if "settings-ux" in suites and index == 4 and case == "dark-393dp":
                    for check, run_check in (("recovery-disclosure", check_recovery),
                                          ("model-voice-settings", check_settings_tasks)):
                        with Stage(case, check):
                            try:
                                _, root = tree()
                                result = run_check(root, size, a.out, case)
                                checks.append({"case": case, "check": check, "passed": True, **result})
                            except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                                failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                                checks.append(failure)
                                failures.append(failure)
                                print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                                raw, _ = tree()
                                save_check(a.out, case + "-" + check + "-failure", raw)
                if "lyrics-ux" in suites and index == 2:
                    check = "lyrics-input"
                    with Stage(case, check):
                        try:
                            _, root = tree()
                            result = check_lyrics_input(root, size, a.out, case)
                            checks.append({"case": case, "check": check, "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                if "daily-tools" in suites and index == 4 and case == "dark-393dp":
                    for check, run in (("prompter-workspace", check_prompter), ("notification-audit", check_notifications),
                                       ("content-drafts", check_content_tasks), ("wake-disclosure", check_wake_tasks)):
                        with Stage(case, check):
                            try:
                                _, root = tree()
                                result = run(root, size, a.out, case)
                                checks.append({"case": case, "check": check, "passed": True, **result})
                            except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                                failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                                checks.append(failure)
                                failures.append(failure)
                                print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                                raw, _ = tree()
                                save_check(a.out, case + "-" + check + "-failure", raw)
                if "nexus-ux" in suites and index == 4:
                    with Stage(case, "nexus-ux"):
                        try:
                            _, root = tree()
                            result = check_nexus(root, size, a.out, case)
                            checks.append({"case": case, "check": "nexus-ux", "passed": True, **result})
                        except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                            failure = {"case": case, "check": "nexus-ux", "passed": False, "error": str(exc)}
                            checks.append(failure)
                            failures.append(failure)
                            print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                if "optical-controls" in suites and index == 4:
                    for check, run in (("optical-device", check_optical_device), ("optical-status", check_optical_system)):
                        with Stage(case, check):
                            try:
                                _, root = tree()
                                result = run(root, size, a.out, case)
                                checks.append({"case": case, "check": check, "passed": True, **result})
                            except (AssertionError, RuntimeError, subprocess.SubprocessError) as exc:
                                failure = {"case": case, "check": check, "passed": False, "error": str(exc)}
                                checks.append(failure)
                                failures.append(failure)
                                print("INTERACTION_FAILURE " + json.dumps(failure, ensure_ascii=False), flush=True)
                                try:
                                    back_to_root(a.out, case, check + "-failure")
                                except (AssertionError, RuntimeError, subprocess.SubprocessError) as recovery:
                                    print("OPTICAL_RECOVERY_FAILURE " + str(recovery), flush=True)
    finally:
        (a.out / "manifest.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2))
        (a.out / "interaction-checks.json").write_text(json.dumps(checks, ensure_ascii=False, indent=2))
        (a.out / "timings.json").write_text(json.dumps(TIMINGS, ensure_ascii=False, indent=2))
        print("NATIVE_INTERACTION_CHECKS " + json.dumps(checks, ensure_ascii=False), flush=True)
        try:
            (a.out / "android-runtime.log").write_bytes(adb("logcat", "-d", "-s", "AndroidRuntime", check=False))
            (a.out / "android-anr-crash-events.log").write_bytes(adb(
                "logcat", "-b", "events", "-d", "-s", "am_anr", "am_crash", check=False))
            (a.out / "last-window.xml").write_bytes(adb("exec-out", "cat", "/sdcard/optical-evidence.xml", check=False))
        except (OSError, subprocess.SubprocessError):
            pass
    assert len(evidence) == SCREENS_PER_CASE * len(cases), \
        f"captured only {len(evidence)} of {SCREENS_PER_CASE * len(cases)} screens"
    expected = sum(expected_checks(suites, case) for case in cases)
    assert len(checks) == expected, \
        f"completed only {len(checks)} of {expected} interaction checks: " + \
        json.dumps({case: expected_checks(suites, case) for case in cases})
    assert not failures, f"{len(failures)} interaction checks failed: {failures}"


if __name__ == "__main__":
    try:
        main()
    except BudgetExceeded as exc:
        print("::error::" + str(exc), flush=True)
        raise SystemExit(1)

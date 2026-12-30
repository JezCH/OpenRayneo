#!/usr/bin/env python3
"""Synthetic, loopback-only fixture for OpenRayneo debug emulator migration.
No user data, external AI, keys, or production writes. Default runs host self-test.
For a disposable emulator only: --serve; adb reverse tcp:PORT tcp:PORT;
use existing migration UI with printed token, audio OFF, auto-summary OFF.
"""
import argparse
import datetime as dt
import hmac
import json
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request, urlopen
from urllib.error import HTTPError
from zoneinfo import ZoneInfo


def records(month, zone):
    first = dt.date.fromisoformat(month + '-01')
    def ms(day, hour=0, minute=0):
        return int(dt.datetime(first.year, first.month, day, hour, minute, tzinfo=zone).timestamp() * 1000)
    def row(suffix, mode, start, end, segments=(), summaries=(), memories=()):
        return dict(id='dash-fixture-' + suffix, mode=mode, title='DASH TEST ' + suffix,
                    createdAt=start, endedAt=end, revision=1, source='REALTIME',
                    segments=list(segments), summaries=list(summaries), memories=list(memories), transcriptOnly=True,
                    audioSamples=0, audioChannels=1, audioPending=False, processingPending=False)
    def seg(name, begin, end):
        return dict(id='dash-seg-' + name, beginMS=begin, endMS=end, text='DASH TEST ' + name,
                    stable=True, speaker='test')
    def memory(name, text, source_ids):
        return dict(id='dash-memory-' + name, subject='DASH_OWNER_' + name,
                    text=text, sourceIds=source_ids, kind='陈述', updatedAt=ms(10,23,50),
                    speakerId=None, subjectId=None)
    return [row('daily', 'DAILY', ms(10,9), ms(10,9,10), [seg('daily',0,1000)]),
            row('meeting', 'MEETING', ms(10,12), ms(10,12,10), [seg('meeting',0,1000)]),
            row('span', 'DAILY', ms(10,23,50), ms(11,0,10),
                [seg('before-midnight',0,1000),seg('after-midnight',900000,901000)],
                memories=[memory('A','DASH_MEM_ORIGINAL',['dash-seg-after-midnight']),
                          memory('B','DASH_MEM_UNCHANGED',['dash-seg-before-midnight','dash-seg-after-midnight'])]),
            row('summary-only', 'DAILY', ms(12,9), ms(12,9), summaries=[dict(kind='day_end',text='DASH TEST summary only',createdAt=ms(12,23),recordIds=['dash-fixture-summary-only'],day=first.replace(day=12).isoformat())])]


def server(rows, token, port=0):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args): pass
        def respond(self, status, data):
            raw = json.dumps(data).encode()
            self.send_response(status); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(raw))); self.end_headers(); self.wfile.write(raw)
        def do_POST(self):
            if self.path != '/v1/sync/exchange': return self.respond(404, {})
            if not hmac.compare_digest(self.headers.get('Authorization',''), 'Bearer '+token): return self.respond(401,{})
            try:
                length = int(self.headers.get('Content-Length','0'))
                if not 0 < length <= 4096: raise ValueError()
                q = json.loads(self.rfile.read(length))
                cursor, limit = q['cursor'], q['limit']
                if q['protocolVersion'] != 1 or type(cursor) is not int or type(limit) is not int or not 0 <= cursor <= len(rows) or not 1 <= limit <= 10: raise ValueError()
            except (ValueError, KeyError, TypeError): return self.respond(400,{})
            page = rows[cursor:cursor+limit]; next_cursor = cursor + len(page)
            return self.respond(200,dict(protocolVersion=1,records=page,people=[],cursor=next_cursor,hasMore=next_cursor<len(rows)))
    return ThreadingHTTPServer(('127.0.0.1',port),Handler)


def self_test(month, zone):
    rows=records(month,zone); token=secrets.token_hex(24)
    with server(rows,token) as s:
        t=threading.Thread(target=s.serve_forever,daemon=True); t.start()
        try:
            base=f'http://127.0.0.1:{s.server_port}'
            def call(cursor=0,limit=10,key=token,version=1,path='/v1/sync/exchange'):
                req=Request(base+path,data=json.dumps(dict(protocolVersion=version,cursor=cursor,limit=limit)).encode(),headers={'Authorization':'Bearer '+key,'Content-Type':'application/json'})
                try:
                    with urlopen(req,timeout=3) as r: return r.status,json.load(r)
                except HTTPError as e: return e.code,None
            assert call(key='wrong')[0]==401
            assert call(version=2)[0]==400
            assert call(cursor=-1)[0]==400
            assert call(limit=11)[0]==400
            assert call(path='/other')[0]==404
            status,page=call(limit=2); assert status==200 and page['cursor']==2 and page['hasMore']
            status,last=call(cursor=2,limit=2); assert status==200 and last['cursor']==4 and not last['hasMore']
            assert page['records']+last['records']==rows and page['people']==last['people']==[]
            counts={}
            for r in rows:
                if r['endedAt']<=r['createdAt']: continue
                start=dt.datetime.fromtimestamp(r['createdAt']/1000,zone).date()
                end=dt.datetime.fromtimestamp((r['endedAt']-1)/1000,zone).date()
                while start<=end:
                    counts.setdefault(start.day,set()).add(r['id']); start+=dt.timedelta(days=1)
            assert {k:len(v) for k,v in counts.items()}=={10:3,11:1}
            assert len(set().union(*counts.values()))==3
            assert rows[-1]['summaries'][0]['day'].endswith('-12') and 12 not in counts
            span=next(r for r in rows if r['id']=='dash-fixture-span')
            assert [m['text'] for m in span['memories']]==['DASH_MEM_ORIGINAL','DASH_MEM_UNCHANGED']
            source_ids={s['id'] for s in span['segments']}
            assert [len(m['sourceIds']) for m in span['memories']]==[1,2]
            assert all(set(m['sourceIds']) <= source_ids for m in span['memories'])
            assert len({m['id'] for m in span['memories']}) == 2
            print('PASS: auth, protocol, bounds, routing, paging, exact payload; day10=3 day11=1 unique=3 day12=summary-only; memory fixture 2/2')
        finally: s.shutdown(); t.join(3)


def fixture_record_title_target(cap, root, token, size):
    """Identify an exact visible title inside an enabled clickable record row.
    A bottom-clipped final LazyColumn row cannot become fully inset by scrolling;
    the title can still be safely tapped if it is fully inside the viewport.
    This exception is fixture-only and never applies to general actions.
    """
    width, height = map(int, size.split("x"))
    parents = {child: parent for parent in root.iter() for child in parent}
    labels = [n for n in cap.matching_nodes(root, token)
              if n.get("text") == token and n.get("enabled") == "true"]
    if len(labels) != 1:
        return None
    label = labels[0]
    row = label
    while row is not None and row.get("clickable") != "true":
        row = parents.get(row)
    if row is None or row.get("package") != cap.PACKAGE or row.get("enabled") != "true":
        return None
    # Only a separate title of a record card qualifies for this fallback,
    # not a different nested button or a general clickable text action.
    if row is label:
        return None
    scroll = parents.get(row)
    while scroll is not None and scroll.get("scrollable") != "true":
        scroll = parents.get(scroll)
    if scroll is None or scroll.get("package") != cap.PACKAGE:
        return None
    a,b,c,d = cap.bounds(label)
    x1,y1,x2,y2 = cap.bounds(row)
    left,top,right,bottom = cap.bounds(scroll)
    margin = max(2, int((bottom-top)*.06))
    if (x2-x1 >= width*.08 and y2-y1 >= width*.09 and
            x1 <= a < c <= x2 and y1 <= b < d <= y2 and
            max(0,left) <= a < c <= min(width,right) and
            max(0,top+margin) <= b < d <= min(height,bottom-margin)):
        return label
    return None


def test_fixture_record_title_target(cap):
    # Captured #859's failed scroll geometry, using only synthetic test labels.
    import xml.etree.ElementTree as ET
    def sample(label_bounds="[77,1321][455,1393]", enabled="true", duplicate=False,
               text="DASH TEST span", scrollable="true"):
        root = ET.Element("hierarchy")
        scroll = ET.SubElement(root, "node", {"package":cap.PACKAGE,
            "scrollable":scrollable, "bounds":"[0,223][1080,1675]"})
        row = ET.SubElement(scroll, "node", {"package":cap.PACKAGE,
            "enabled":enabled,"clickable":"true","bounds":"[44,1288][1036,1678]"})
        label = ET.SubElement(row, "node", {"package":cap.PACKAGE,"enabled":"true",
            "clickable":"false","class":"android.widget.TextView","text":text,
            "bounds":label_bounds})
        if duplicate:
            ET.SubElement(row,"node",dict(label.attrib))
        return root, label
    root, label = sample()
    size, token = "1080x1920", "DASH TEST span"
    assert cap.visible_exact_action(root, token, size, safe_scroll=True) is None
    assert fixture_record_title_target(cap,root,token,size) is label
    for kwargs in ({"label_bounds":"[77,1580][455,1675]"}, {"enabled":"false"},
                   {"duplicate":True}, {"text":"prefix DASH TEST span"},
                   {"scrollable":"false"}, {"label_bounds":"[0,1321][455,1393]"}):
        root,_ = sample(**kwargs)
        assert fixture_record_title_target(cap,root,token,size) is None, kwargs
    print("PASS: clipped record title accepted; six unsafe targets rejected")


def fixture_day_target(cap, root, tag, size, day, expected):
    """Classify only the exact tagged date control; never accept a clipped count."""
    width, height = map(int, size.split("x"))
    parents = {child: parent for parent in root.iter() for child in parent}
    matches = [n for n in root.iter("node") if n.get("package") == cap.PACKAGE
               and n.get("resource-id", "").split("/")[-1] == tag]
    if not matches:
        return "missing", None, []
    if len(matches) != 1:
        return "invalid", None, ["duplicate date control"]
    node = matches[0]
    if node.get("clickable") != "true" or node.get("enabled") != "true":
        return "invalid", node, ["date control is not actionable"]
    scroll = parents.get(node)
    while scroll is not None and scroll.get("scrollable") != "true":
        scroll = parents.get(scroll)
    if scroll is None or scroll.get("package") != cap.PACKAGE:
        return "invalid", node, ["scroll container not observed"]
    x1, y1, x2, y2 = cap.bounds(node)
    left, top, right, bottom = cap.bounds(scroll)
    margin = max(2, int((bottom-top)*.03))
    labels = [v for child in node.iter("node") for v in
              (child.get("text", ""), child.get("content-desc", "")) if v]
    if not (max(0,left) <= x1 < x2 <= min(width,right) and
            max(0,top+margin) <= y1 < y2 <= min(height,bottom-margin) and
            y2-y1 >= width*.09):
        return "clipped", node, labels
    if f"{day}일" not in labels or expected not in labels:
        return "mismatch", node, labels
    # Do not accept a second contradictory count or an offscreen text child.
    counts = [v for v in labels if v == "요약만" or (v.endswith("개 기록") and v[:-4].isdigit())]
    if counts != [expected]:
        return "mismatch", node, labels
    for label in (f"{day}일", expected):
        visible = [child for child in node.iter("node") if label in
                   (child.get("text", ""), child.get("content-desc", "")) and
                   child.get("package") == cap.PACKAGE]
        if not any(x1 <= a < c <= x2 and y1 <= b < d <= y2 for a,b,c,d in
                   (cap.bounds(child) for child in visible)):
            return "clipped", node, labels
    return "ready", node, labels


def test_fixture_day_target(cap):
    # Geometry from the actual #867 dark-320dp-large day-10 XML.
    import xml.etree.ElementTree as ET
    def sample():
        root = ET.Element("hierarchy")
        scroll = ET.SubElement(root, "node", {"package":cap.PACKAGE,
            "scrollable":"true", "bounds":"[0,168][720,1302]"})
        node = ET.SubElement(scroll, "node", {"package":cap.PACKAGE,
            "resource-id":"archive-month-day-2026-12-10", "enabled":"true",
            "clickable":"true", "bounds":"[36,718][266,934]"})
        ET.SubElement(node, "node", {"package":cap.PACKAGE,
            "text":"10일", "bounds":"[54,732][173,816]"})
        count = ET.SubElement(node, "node", {"package":cap.PACKAGE,
            "text":"3개 기록", "bounds":"[54,823][248,904]"})
        return root, scroll, node, count
    def result(root, expected="3개 기록"):
        return fixture_day_target(cap, root, "archive-month-day-2026-12-10",
                                  "720x1600", 10, expected)[0]
    root,scroll,node,count = sample()
    assert result(root) == "ready"
    assert result(root, "1개 기록") == "mismatch"
    count.set("text","13개 기록")
    assert result(root) == "mismatch"
    root,scroll,node,count = sample()
    node.set("bounds","[36,1240][266,1302]")
    assert result(root) == "clipped"
    root,scroll,node,count = sample()
    count.set("bounds","[54,823][248,823]")
    assert result(root) == "clipped"
    count.set("text","")
    assert result(root) == "mismatch"
    root,scroll,node,count = sample()
    node.set("enabled","false")
    assert result(root) == "invalid"
    node.set("enabled","true")
    scroll.append(ET.fromstring(ET.tostring(node)))
    assert result(root) == "invalid"
    scroll.remove(node)
    scroll[0].set("resource-id","other")
    assert result(root) == "missing"
    print("PASS: archive date target visibility and exact count contract")


def fixture_memory_field(cap, root, size, expected, focused=False):
    """Select only the actual memory editor's exact field and a safe tap area."""
    width, height = map(int, size.split("x"))
    if not any(n.get("package") == cap.PACKAGE and n.get("text") == "기억 귀속 수정"
               for n in root.iter("node")):
        return "wrong-dialog", None
    fields = [n for n in root.iter("node") if n.get("package") == cap.PACKAGE
              and n.get("class", "").endswith("EditText") and n.get("text") == expected]
    if not fields:
        return "missing", None
    if len(fields) != 1:
        return "invalid", None
    node = fields[0]
    if node.get("enabled") != "true" or node.get("clickable") != "true":
        return "invalid", node
    x1, y1, x2, y2 = cap.bounds(node)
    if focused:
        # Once focused, the IME may resize/clip the editor. Verify actual focus
        # and exact draft text, not the pre-IME geometry.
        if node.get("focused") != "true":
            return "unfocused", node
        focused_fields = [n for n in root.iter("node") if n.get("package") == cap.PACKAGE
                          and n.get("class", "").endswith("EditText") and n.get("focused") == "true"]
        return ("ready" if focused_fields == [node] else "invalid"), node
    parents = {child: parent for parent in root.iter() for child in parent}
    scroll = parents.get(node)
    while scroll is not None and scroll.get("scrollable") != "true":
        scroll = parents.get(scroll)
    left, top, right, bottom = cap.bounds(scroll) if scroll is not None else (0,0,width,height)
    margin = max(2, int((bottom-top)*.03))
    if not (max(0,left) <= x1 < x2 <= min(width,right) and
            max(0,top+margin) <= y1 < y2 <= min(height,bottom-margin) and
            x2-x1 >= width*.25 and y2-y1 >= width*.09):
        return "clipped", node
    return "ready", node


def fixture_memory_identity(cap, root, size, expected):
    state, node = fixture_memory_field(cap, root, size, expected, focused=True)
    if state != "ready":
        return state
    fields = [n for n in root.iter("node") if n.get("package") == cap.PACKAGE
              and n.get("class", "").endswith("EditText")]
    def has_label(field, label):
        return any(child is not field and child.get("package") == cap.PACKAGE
                   and label in (child.get("text", ""), child.get("content-desc", ""))
                   for child in field.iter("node"))
    memory = [f for f in fields if has_label(f, "기억 내용")]
    subjects = [f for f in fields if has_label(f, "이 일은 누구에 대한 것인가")]
    if len(memory) != 1 or memory[0] is not node or len(subjects) != 1:
        return "wrong-field"
    if subjects[0].get("text") != "DASH_OWNER_A" or subjects[0].get("focused") == "true":
        return "subject-changed"
    return "ready"


def replace_fixture_memory_draft(cap, size, out, name, original, suffix):
    # Synthetic debug fixture only. The actual 393dp failure screenshot
    # showed the complete original still selected after CTRL+A then DEL.
    # Replace the selection with the complete draft directly; never infer
    # the caret, send an independent delete, or accept a partial match.
    assert original == "DASH_MEM_ORIGINAL" and suffix in ("_CANCEL", "_CORRECTED")
    def require(expected, stage):
        raw, root = cap.tree()
        state = fixture_memory_identity(cap, root, size, expected)
        if state != "ready":
            cap.save_check(out, name + "-" + stage + "-failure", raw)
            raise AssertionError("memory draft " + stage + ": " + state)
        return raw, root
    require(original, "replace-focus")
    try:
        cap.adb("shell", "input", "keycombination", "KEYCODE_CTRL_LEFT", "KEYCODE_A")
    except Exception:
        cap.save_check(out, name + "-selection-command-failure", cap.tree()[0])
        raise
    raw, _ = require(original, "selection")
    # XML does not expose selection extent. This is evidence of identity
    # and focus only; the final exact draft is the acceptance test.
    cap.save_check(out, name + "-selection-observed", raw)
    require(original, "pre-input")
    try:
        cap.adb("shell", "input", "text", original + suffix)
    except Exception:
        cap.save_check(out, name + "-input-command-failure", cap.tree()[0])
        raise
    return require(original + suffix, "draft")


def test_fixture_memory_replacement(cap):
    import xml.etree.ElementTree as ET
    original = "DASH_MEM_ORIGINAL"
    def make(value, owner="DASH_OWNER_A", focus="memory"):
        root = ET.Element("hierarchy")
        dialog = ET.SubElement(root, "node", {"package": cap.PACKAGE})
        ET.SubElement(dialog, "node", {"package":cap.PACKAGE,"text":"기억 귀속 수정"})
        for key,label,content in (("subject","이 일은 누구에 대한 것인가",owner),
                                  ("memory","기억 내용",value)):
            field = ET.SubElement(dialog, "node", {"package":cap.PACKAGE,
                "class":"android.widget.EditText","text":content,"enabled":"true",
                "clickable":"true","focused":str(focus==key).lower(),
                "bounds":"[166,476][914,652]"})
            ET.SubElement(field,"node",{"package":cap.PACKAGE,"text":label})
        return root
    class Fake:
        PACKAGE = cap.PACKAGE
        bounds = staticmethod(cap.bounds)
        def __init__(self, snapshots):
            self.snapshots = iter(snapshots)
            self.commands = []
            self.captures = []
        def tree(self):
            root = next(self.snapshots)
            return ET.tostring(root), root
        def adb(self, *args):
            self.commands.append(args)
        def save_check(self, out, name, raw):
            self.captures.append(name)
    select = ("shell","input","keycombination","KEYCODE_CTRL_LEFT","KEYCODE_A")
    for suffix in ("_CANCEL","_CORRECTED"):
        expected = original + suffix
        fake = Fake([make(original),make(original),make(original),make(expected)])
        _,root = replace_fixture_memory_draft(fake,"1080x1920",None,"probe",original,suffix)
        assert fixture_memory_identity(fake,root,"1080x1920",expected) == "ready"
        assert fake.commands == [select,("shell","input","text",expected)]
        for stage, snapshots, commands in (
            ("replace-focus", [make(original,focus="subject")], []),
            ("selection", [make(original),make(original,owner="")], [select]),
            ("pre-input", [make(original),make(original),make(original,focus="subject")], [select]),
            ("draft", [make(original),make(original),make(original),make(original+expected)],
             [select,("shell","input","text",expected)]),
            ("draft", [make(original),make(original),make(original),make(expected,owner="CHANGED")],
             [select,("shell","input","text",expected)]),
        ):
            fake = Fake(snapshots)
            try:
                replace_fixture_memory_draft(fake,"1080x1920",None,"probe",original,suffix)
            except AssertionError:
                assert fake.commands == commands
                assert fake.captures[-1] == "probe-" + stage + "-failure"
            else:
                raise AssertionError("unsafe or incorrect memory replacement accepted")
    print("PASS: direct memory draft replacement, no delete, identity and exact result")


def test_fixture_memory_field(cap):
    # Synthetic dialog geometry: not evidence of the failed emulator field.
    import xml.etree.ElementTree as ET
    root = ET.Element("hierarchy")
    dialog = ET.SubElement(root, "node", {"package":cap.PACKAGE})
    title = ET.SubElement(dialog, "node", {"package":cap.PACKAGE,"text":"기억 귀속 수정"})
    scroll = ET.SubElement(dialog, "node", {"package":cap.PACKAGE,
        "scrollable":"true","bounds":"[72,300][648,1120]"})
    field = ET.SubElement(scroll, "node", {"package":cap.PACKAGE,
        "class":"android.widget.EditText","text":"DASH_MEM_ORIGINAL",
        "enabled":"true","clickable":"true","focused":"false","bounds":"[96,650][624,870]"})
    def state(expected="DASH_MEM_ORIGINAL", focused=False):
        return fixture_memory_field(cap, root, "720x1600", expected, focused)[0]
    assert state() == "ready"
    assert state(focused=True) == "unfocused"
    field.set("focused","true")
    assert state(focused=True) == "ready"
    field.set("bounds","[96,1080][624,1120]")
    assert state() == "clipped"
    assert state(focused=True) == "ready"
    field.set("text","DASH_MEM_ORIGINAL_CANCEL")
    assert state(focused=True) == "missing"
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "ready"
    assert state("DASH_MEM_ORIGINAL_CORRECTED", True) == "missing"
    field.set("enabled","false")
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "invalid"
    field.set("enabled","true")
    duplicate = ET.fromstring(ET.tostring(field))
    scroll.append(duplicate)
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "invalid"
    scroll.remove(duplicate)
    field.set("text","")
    assert state("", True) == "ready"
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "missing"
    field.set("focused","false")
    assert state("", True) == "unfocused"
    field.set("focused","true")
    other = ET.SubElement(scroll, "node", {"package":cap.PACKAGE,"class":"android.widget.EditText",
        "text":"DASH_OWNER_A","enabled":"true","clickable":"true","focused":"true"})
    assert state("", True) == "invalid"
    scroll.remove(other)
    field.set("text","DASH_MEM_ORIGINA_CANCELL")
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "missing"
    field.set("text","DASH_MEM_ORIGINAL_CANCEL")
    title.set("text","다른 화면")
    assert state("DASH_MEM_ORIGINAL_CANCEL", True) == "wrong-dialog"
    print("PASS: memory editor exact field, visibility and focus contract")


def android_ui(case, out):
    """Actual debug APK only, AFTER the existing empty-library checks."""
    import importlib.util
    from pathlib import Path
    import re
    import time
    from zoneinfo import ZoneInfo
    spec = importlib.util.spec_from_file_location(
        "capture_android_ui", Path(__file__).with_name("capture-android-ui.py"))
    cap = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(cap)
    _, _, size, _, _ = cap.CASE_BY_NAME[case]
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    cap.set_deadline(900)

    def seek(token, direction=1):
        for sign in (direction, -direction):
            try:
                return cap.seek_label(cap.tree()[1], token, size, direction=sign, steps=20)[1]
            except RuntimeError as exc:
                if not str(exc).startswith("action not reachable:"):
                    raise
        raise AssertionError("archive label not observed: " + token)

    def wait_status(token, scroll_to_top=True):
        for _ in range(16):
            root = cap.tree()[1]
            if cap.matching_nodes(root, token):
                return root
            if scroll_to_top:
                cap.scroll_content(root, size, -1)
            time.sleep(.8)
        raise AssertionError("migration result not observed: " + token)

    def tap_label(token, direction=1):
        for sign in (direction, -direction):
            try:
                node, _ = cap.seek_exact_action(cap.tree()[1], token, size,
                                                direction=sign, steps=18, safe_scroll=True)
                break
            except RuntimeError as exc:
                if not str(exc).startswith("exact clickable action not reachable:"):
                    raise
        else:
            cap.save_check(out, case + "-archive-action-failure", cap.tree()[0])
            raise AssertionError("archive action not reachable: " + token)
        cap.tap_node(node)
        return cap.tree()[1]

    def tap_fixture_record(token):
        # Preserve the strict selector first. The last archive row can be
        # clipped by a few pixels even at the bottom of the LazyColumn. Tap
        # only its exact, fully visible title within its clickable ancestor.
        for _, root, _, _ in cap.scan_scroll_content(cap.tree()[1], size, direction=1, steps=18):
            node = cap.visible_exact_action(root, token, size, safe_scroll=True)
            if node is None:
                node = fixture_record_title_target(cap, root, token, size)
            if node is not None:
                cap.save_check(out, case + "-memory-record-target", cap.tree()[0])
                cap.tap_node(node)
                return cap.tree()[1]
        cap.save_check(out, case + "-memory-record-target-failure", cap.tree()[0])
        raise AssertionError("fixture record title not reachable: " + token)

    def day_button(day, expected, click=False):
        tag = "archive-month-day-" + month + "-" + str(day).zfill(2)
        suffix = case + "-archive-day-" + str(day) + "-" + expected.split("개")[0]
        raw, root = cap.tree()
        saved_clipped = False
        for direction in (-1, 1):
            for _ in range(24):
                state, node, labels = fixture_day_target(cap, root, tag, size, day, expected)
                if state == "ready":
                    if click:
                        cap.tap_node(node)
                    return
                if state in ("mismatch", "invalid"):
                    cap.save_check(out, suffix + "-failure", raw)
                    print("ARCHIVE_DAY_OBSERVED " + json.dumps(
                        {"tag":tag, "expected":expected, "observed":labels, "state":state,
                         "bounds":cap.bounds(node) if node is not None else None},
                        ensure_ascii=False), flush=True)
                    raise AssertionError("day count/target mismatch: " + tag)
                if state == "clipped" and not saved_clipped:
                    cap.save_check(out, suffix + "-clipped", raw)
                    saved_clipped = True
                cap.scroll_content(root, size, direction)
                raw, root = cap.tree()
        cap.save_check(out, suffix + "-unreachable", raw)
        raise AssertionError("date control not fully reachable: " + tag)

    # Do not seed an installed app with existing records, real phone or release build.
    assert cap.adb("shell", "getprop", "ro.kernel.qemu").strip() == b"1", "emulator required"
    assert cap.adb("shell", "run-as", cap.PACKAGE, "id").startswith(b"uid="), "debug APK required"
    assert "tcp:8767" not in cap.adb("reverse", "--list").decode().split(), "existing port mapping"
    month = cap.adb("shell", "date", "+%Y-%m").decode().strip()
    zone_name = cap.adb("shell", "getprop", "persist.sys.timezone").decode().strip()
    zone = ZoneInfo(zone_name)
    token = secrets.token_hex(24)
    cap.back_to_root(out, case, "archive-before-fixture")
    cap.enter_tab("기록")
    seek("저장된 기록 0개", -1)
    with server(records(month, zone), token) as s:
        thread = threading.Thread(target=s.serve_forever, daemon=True)
        thread.start()
        mapped = False
        try:
            cap.adb("reverse", "tcp:8767", "tcp:" + str(s.server_port))
            mapped = True
            root = cap.enter_system_management()
            _, root = cap.seek_label(root, "설정 찾기", size, direction=-1, steps=30)
            clear = cap.matching_nodes(root, "검색어 지우기")
            if clear:
                cap.tap_node(clear[0])
                root = cap.tree()[1]
            root = tap_label("기존 기록 가져오기")
            _, root = cap.seek_label(root, "기록 동기화 전용 토큰 또는 복사한 정보", size, steps=30)
            # A password field intentionally does not expose its entered value.
            # Verify focus and subsequent authenticated preview instead of logging the token.
            fields = [n for n in root.iter("node")
                      if n.get("class", "").endswith("EditText") and
                      n.get("enabled") == "true" and
                      any("기록 동기화 전용 토큰" in (v.get("text", "") + v.get("content-desc", ""))
                          for v in n.iter())]
            assert len(fields) == 1, "migration credential field not found"
            cap.tap_node(fields[0])
            root = cap.tree()[1]
            assert any(n.get("class", "").endswith("EditText") and n.get("focused") == "true"
                       for n in root.iter("node")), "credential focus not observed"
            cap.adb("shell", "input", "text", token)
            cap.adb("shell", "input", "keyevent", "4")
            time.sleep(.7)
            tap_label("이전 가능 항목 확인")
            wait_status("이전할 항목을 확인한 후 시작하세요")
            # Find the actual consent checkbox and only change it if checked.
            root = seek("원본 음성도 함께 가져오기")
            toggle = cap.visible_exact_action(root, "원본 음성도 함께 가져오기", size)
            if toggle is None:
                toggle, root = cap.seek_exact_action(root, "원본 음성도 함께 가져오기",
                                                     size, steps=10)
            assert toggle.get("checkable") == "true", "audio consent semantics missing"
            if toggle.get("checked") == "true":
                cap.tap_node(toggle)
            root = seek("선택 범위 가져오기")
            # Existing transfer gate disables the button if auto-summary is on.
            # Turn it off only in the isolated fixture, never enable any AI.
            for node in cap.matching_nodes(root, "자동 요약 끄기"):
                if node.get("enabled") == "true":
                    tap_label("자동 요약 끄기", -1)
                    break
            tap_label("선택 범위 가져오기")
            root = wait_status("기존 기록을 가져올까요?", scroll_to_top=False)
            assert cap.matching_nodes(root, "원본 음성을 제외하고"), "audio import not disabled"
            tap_label("가져오기")
            wait_status("선택 가능한 기록 이전 완료")
            seek("실패 0개")
            cap.save_check(out, case + "-archive-fixture-import", cap.tree()[0])
        finally:
            try:
                if mapped:
                    # Cleanup must run even after an assertion or evidence deadline.
                    subprocess = __import__("subprocess")
                    subprocess.run(["adb", "reverse", "--remove", "tcp:8767"], check=True, timeout=10)
            finally:
                s.shutdown()
                thread.join(3)
    cap.back_to_root(out, case, "archive-import")
    cap.enter_tab("기록")
    seek("저장된 기록 4개", -1)
    tap_label("오늘")
    tap_label("월별 보기")
    seek("기록 3개")
    tap_label("날짜별 기록 분포")
    cap.save_check(out, case + "-archive-distribution-open", cap.tree()[0])
    day_button(10, "3개 기록")
    day_button(11, "1개 기록")
    day_button(12, "요약만")
    cap.save_check(out, case + "-archive-month-distribution", cap.tree()[0])
    day_button(11, "1개 기록", click=True)
    seek("기록 1개")
    seek("DASH TEST span")
    cap.save_check(out, case + "-archive-day-drilldown", cap.tree()[0])
    # Exercise the existing #857 UI, not merely a memory library card. No AI,
    # summary generation, microphone, fresh permission, or real records.
    owner = "DASH_OWNER_A · 사실 진술"
    original = "DASH_MEM_ORIGINAL"
    corrected = original + "_CORRECTED"

    def enter_memory_edit():
        tap_label(owner)
        root = wait_status("기억 귀속 수정", scroll_to_top=False)
        assert cap.matching_nodes(root, "기억 내용"), "memory editor not visible"
        return root

    def append_text(root, suffix):
        name = case + "-memory-edit-" + suffix.lstrip("_").lower()
        raw, root = cap.tree()
        for direction in (1, -1):
            for _ in range(12):
                state, field = fixture_memory_field(cap, root, size, original)
                if state == "ready":
                    break
                if state not in ("missing", "clipped"):
                    cap.save_check(out, name + "-target-failure", raw)
                    raise AssertionError("memory field target: " + state)
                cap.scroll_content(root, size, direction)
                raw, root = cap.tree()
            else:
                continue
            break
        else:
            cap.save_check(out, name + "-target-unreachable", raw)
            raise AssertionError("memory edit field not fully reachable")
        cap.save_check(out, name + "-before-focus", raw)
        cap.tap_node(field)
        raw, root = cap.tree()
        state, _ = fixture_memory_field(cap, root, size, original, focused=True)
        if state != "ready":
            cap.save_check(out, name + "-focus-failure", raw)
            raise AssertionError("memory edit field focus not observed: " + state)
        raw, root = replace_fixture_memory_draft(cap, size, out, name, original, suffix)
        cap.save_check(out, name + "-draft-observed", raw)
        cap.adb("shell", "input", "keyevent", "4")
        try:
            wait_status("기억 귀속 수정", scroll_to_top=False)
        except AssertionError:
            cap.save_check(out, name + "-after-ime-failure", cap.tree()[0])
            raise

    tap_fixture_record("DASH TEST span")
    root = enter_memory_edit()
    append_text(root, "_CANCEL")
    tap_label("취소")
    seek(original)
    root = enter_memory_edit()
    assert any(n.get("class", "").endswith("EditText") and n.get("text", "") == original
               for n in root.iter("node")), "cancelled draft was not discarded"
    append_text(root, "_CORRECTED")
    tap_label("수정 저장")
    seek("기억 수정 저장 완료")
    seek(corrected)
    seek("DASH_MEM_UNCHANGED")
    tap_label("연결 원문 1개")
    seek("원문: DASH TEST after-midnight")
    cap.save_check(out, case + "-memory-correction-saved", cap.tree()[0])
    # Return to the day drilldown and reopen; one committed edit survives UI reentry.
    cap.adb("shell", "input", "keyevent", "4")
    tap_fixture_record("DASH TEST span")
    seek(corrected)
    seek("DASH_MEM_UNCHANGED")
    cap.save_check(out, case + "-memory-correction-reopened", cap.tree()[0])
    cap.adb("shell", "input", "keyevent", "4")
    print("MEMORY_CORRECTION_UI_PASS " + case, flush=True)
    # Search scope is deliberately selected after the mode filter, because the
    # existing record library defaults filtered search to all dates.
    root = cap.tree()[1]
    _, root = cap.seek_label(root, "원문, 인물, 기억 검색", size, direction=-1, steps=30)
    if not cap.matching_nodes(root, "필터 닫기"):
        tap_label("필터", 1)
    tap_label("회의 기록")
    tap_label("선택한 기간")
    tap_label("월별 보기")
    seek("검색 결과 1개")
    # The existing disclosure retains its expanded state. Reopen only if closed.
    root = cap.tree()[1]
    for _ in range(20):
        if cap.matching_nodes(root, "날짜별 기록 분포 닫기"):
            break
        if cap.visible_exact_action(root, "날짜별 기록 분포", size):
            cap.tap_node(cap.visible_exact_action(root, "날짜별 기록 분포", size))
            break
        cap.scroll_content(root, size, 1)
        root = cap.tree()[1]
    day_button(10, "1개 기록")
    cap.save_check(out, case + "-archive-filtered-month", cap.tree()[0])
    (out / "archive-distribution-result.json").write_text(json.dumps(
        {"case": case, "imported_records": 4, "unique_visible_records": 3,
         "day10": 3, "day11": 1, "day12": "summary-only", "meeting_day10": 1,
         "actual_ui": True, "memory_edit_cancel_save_reopen": True,
         "memory_unrelated_preserved": True, "memory_source_preserved": True}, ensure_ascii=False, indent=2))
    print("ARCHIVE_DISTRIBUTION_UI_PASS " + case, flush=True)


if __name__=='__main__':
    p=argparse.ArgumentParser(); p.add_argument('--month',default=dt.date.today().strftime('%Y-%m')); p.add_argument('--zone',default='Asia/Seoul'); p.add_argument('--serve',action='store_true'); p.add_argument('--port',type=int,default=18767)
    p.add_argument('--android-case', choices=('dark-393dp','light-393dp','dark-320dp-large'))
    p.add_argument('--out')
    a=p.parse_args(); zone=ZoneInfo(a.zone)
    if a.android_case:
        if a.serve or not a.out: p.error('--android-case requires --out and cannot serve')
        android_ui(a.android_case, a.out)
    elif not a.serve:
        self_test(a.month,zone)
        import importlib.util
        from pathlib import Path
        spec=importlib.util.spec_from_file_location("capture_android_ui", Path(__file__).with_name("capture-android-ui.py"))
        cap=importlib.util.module_from_spec(spec); spec.loader.exec_module(cap)
        test_fixture_record_title_target(cap)
        test_fixture_day_target(cap)
        test_fixture_memory_field(cap)
        test_fixture_memory_replacement(cap)
    else:
        if not 1024<=a.port<=65535: p.error('port 1024..65535 required')
        token=secrets.token_hex(24)
        with server(records(a.month,zone),token,a.port) as s:
            print(f'ISOLATED DEBUG EMULATOR ONLY | port={a.port} token={token} month={a.month} zone={a.zone}',flush=True)
            print('Use adb reverse on the disposable emulator only; do not use on a real phone. Ctrl+C to stop.',flush=True)
            try: s.serve_forever()
            except KeyboardInterrupt: pass
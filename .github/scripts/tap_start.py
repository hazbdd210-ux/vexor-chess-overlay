#!/usr/bin/env python3
"""Verify the app's main screen, find the Start button in a real uiautomator dump,
tap its actual centre, and report what was found.

Exit codes:
  0  UI verified and tap sent
  3  UI is up but the Start button could not be found
  4  expected text missing from the dump
  2  dump missing or unparsable
"""
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ADB_SERIAL = os.environ.get("ADB_SERIAL", "emulator-5554")
REQUIRED_TEXT = ["Vexor Chess", "Start"]
START_LABEL_HINTS = ("start", "btnstart")


def adb(*args, **kwargs):
    kwargs.setdefault("check", True)
    return subprocess.run(["adb", "-s", ADB_SERIAL, *args], **kwargs)


def dump_texts(root):
    out = []
    for node in root.iter("node"):
        text = (node.attrib.get("text") or "").strip()
        rid = node.attrib.get("resource-id") or ""
        if text or rid:
            out.append((text, rid, node.attrib.get("bounds", "")))
    return out


def centre(bounds):
    nums = [int(n) for n in re.findall(r"-?\d+", bounds or "")]
    if len(nums) != 4:
        return None
    x1, y1, x2, y2 = nums
    return (x1 + x2) // 2, (y1 + y2) // 2


def main():
    xml_path = sys.argv[1] if len(sys.argv) > 1 else "artifacts/ui-main.xml"
    if not os.path.exists(xml_path) or os.path.getsize(xml_path) == 0:
        print("NO_UI_DUMP at %s" % xml_path)
        return 2
    raw = open(xml_path, encoding="utf-8", errors="replace").read()
    match = re.search(r"<hierarchy.*</hierarchy>", raw, re.S)
    if not match:
        print("NO_UI_DUMP: hierarchy element not found in %s" % xml_path)
        return 2
    try:
        root = ET.fromstring(match.group(0))
    except ET.ParseError as exc:
        print("NO_UI_DUMP: %s" % exc)
        return 2

    nodes = dump_texts(root)
    print("--- visible text and ids in %s ---" % xml_path)
    for text, rid, bounds in nodes:
        if text or rid:
            print("  text=%r id=%r bounds=%s" % (text, rid, bounds))

    haystack = " ".join("%s %s" % (t, r) for t, r, _ in nodes).lower()
    missing = [want for want in REQUIRED_TEXT if want.lower() not in haystack]
    if missing:
        print("MISSING_EXPECTED_UI: %s" % missing)
        return 4
    print("UI_TEXT_OK: %s present" % REQUIRED_TEXT)

    target = None
    label = ""
    for text, rid, bounds in nodes:
        low = text.lower()
        rid_low = rid.lower()
        if "start" in low and ("show" in low or "overlay" in low):
            target = centre(bounds)
            label = text
            break
    if target is None:
        for text, rid, bounds in nodes:
            low = text.lower()
            rid_low = rid.lower()
            if low.startswith("start") or any(rid_low.endswith(h) for h in START_LABEL_HINTS):
                target = centre(bounds)
                label = text or rid
                break
    if target is None:
        print("NO_START_BUTTON: no node matched a Start label or the btnStart id")
        return 3

    x, y = target
    print("TAP_START label=%r centre=(%d,%d)" % (label, x, y))
    adb("shell", "input", "tap", str(x), str(y))
    print("TAP_SENT")
    return 0


if __name__ == "__main__":
    sys.exit(main())

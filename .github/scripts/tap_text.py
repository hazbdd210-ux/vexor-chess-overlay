#!/usr/bin/env python3
"""Tap the first node whose text or content-desc contains a substring, by real bounds."""
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ADB_SERIAL = os.environ.get("ADB_SERIAL", "emulator-5554")


def main():
    if len(sys.argv) < 3:
        print("usage: tap_text.py <ui.xml> <substring>")
        return 2
    xml_path, needle = sys.argv[1], sys.argv[2].lower()
    raw = open(xml_path, encoding="utf-8", errors="replace").read()
    m = re.search(r"<hierarchy.*</hierarchy>", raw, re.S)
    if not m:
        print("NO_UI_DUMP")
        return 2
    root = ET.fromstring(m.group(0))
    for node in root.iter("node"):
        label = (node.attrib.get("text") or "") + " " + (node.attrib.get("content-desc") or "")
        if needle in label.lower():
            nums = [int(n) for n in re.findall(r"-?\d+", node.attrib.get("bounds", ""))]
            if len(nums) != 4:
                continue
            x, y = (nums[0] + nums[2]) // 2, (nums[1] + nums[3]) // 2
            print("TAP_TEXT %r centre=(%d,%d)" % (label.strip()[:60], x, y))
            subprocess.run(["adb", "-s", ADB_SERIAL, "shell", "input", "tap", str(x), str(y)], check=True)
            return 0
    print("NO_MATCH for %r" % needle)
    return 3


if __name__ == "__main__":
    sys.exit(main())

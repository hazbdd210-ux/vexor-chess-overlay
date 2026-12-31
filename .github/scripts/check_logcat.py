#!/usr/bin/env python3
"""Fail when the app's own process logged a fatal exception.

Scoped on purpose: the emulator's system apps log their own crashes during boot and
those must not be attributed to this app.
"""
import os
import sys

PACKAGE = os.environ.get("APP_ID", "com.vexor.chessoverlay")
paths = sys.argv[1:]
found = []

for path in paths:
    if not os.path.exists(path):
        continue
    lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
    for i, line in enumerate(lines):
        if "FATAL EXCEPTION" not in line and "Fatal signal" not in line:
            continue
        block = lines[i:i + 12]
        if any(PACKAGE in entry for entry in block) or PACKAGE in line:
            found.append((path, line, block))

if not found:
    print("NO_APP_CRASH: no fatal exception from %s in %s" % (PACKAGE, ", ".join(paths) or "no files"))
    sys.exit(0)

for path, line, block in found:
    print("APP_CRASH in %s: %s" % (path, line))
    for entry in block:
        print("    %s" % entry)
sys.exit(1)

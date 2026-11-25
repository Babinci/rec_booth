"""Tiny adb UI driver used for the emulator end-to-end checks.

usage: ui.py [-s SERIAL] dump | tap <text> | tapnear <text> <anchor> | has <text> | wait <text> [seconds] | shot <file.png>
Matches against visible text or content description (case-insensitive substring; prefix with '=' for exact).
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

serial = []
args = sys.argv[1:]
if args and args[0] == "-s":
    serial = ["-s", args[1]]
    args = args[2:]


def adb(*a, binary=False):
    r = subprocess.run(["adb", *serial, *a], capture_output=True)
    return r.stdout if binary else r.stdout.decode(errors="replace")


def nodes():
    for _ in range(4):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        xml = adb("shell", "cat", "/sdcard/ui.xml")
        if xml.strip().startswith("<?xml"):
            break
        time.sleep(0.7)
    out = []
    for n in ET.fromstring(xml).iter("node"):
        label = n.get("text") or n.get("content-desc") or ""
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if label and m:
            x0, y0, x1, y1 = map(int, m.groups())
            out.append((label, (x0 + x1) // 2, (y0 + y1) // 2, n.get("class", "").split(".")[-1]))
    return out


def find(query):
    exact = query.startswith("=")
    q = query[1:].lower() if exact else query.lower()
    for label, x, y, cls in nodes():
        l = label.lower()
        if (l == q) if exact else (q in l):
            return label, x, y
    return None


cmd = args[0]
if cmd == "dump":
    for label, x, y, cls in nodes():
        print(f"{x:5d} {y:5d}  {cls:14s} {label!r}")
elif cmd == "tap":
    hit = find(args[1])
    if not hit:
        print(f"NOT FOUND: {args[1]}")
        sys.exit(1)
    adb("shell", "input", "tap", str(hit[1]), str(hit[2]))
    print(f"tapped {hit[0]!r} at {hit[1]},{hit[2]}")
elif cmd == "tapnear":
    # tap the <text> node closest (vertically) to the <anchor> node, e.g. a notification's own Expand button
    anchor = find(args[2])
    exact = args[1].startswith("=")
    q = args[1][1:].lower() if exact else args[1].lower()
    cands = [n for n in nodes() if (n[0].lower() == q if exact else q in n[0].lower())]
    if not anchor or not cands:
        print(f"NOT FOUND: {args[1]} near {args[2]}")
        sys.exit(1)
    label, x, y, _ = min(cands, key=lambda n: abs(n[2] - anchor[2]))
    adb("shell", "input", "tap", str(x), str(y))
    print(f"tapped {label!r} at {x},{y}")
elif cmd == "has":
    hit = find(args[1])
    print("yes: " + hit[0] if hit else "no")
    sys.exit(0 if hit else 1)
elif cmd == "wait":
    deadline = time.time() + float(args[2] if len(args) > 2 else 15)
    while time.time() < deadline:
        hit = find(args[1])
        if hit:
            print("found: " + hit[0])
            sys.exit(0)
        time.sleep(0.5)
    print(f"TIMEOUT waiting for {args[1]}")
    sys.exit(1)
elif cmd == "shot":
    png = adb("exec-out", "screencap", "-p", binary=True)
    open(args[1], "wb").write(png)
    print(f"saved {args[1]} ({len(png)} bytes)")

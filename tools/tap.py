"""Taps the on-screen element whose text starts with the given words."""
import re
import subprocess
import sys
import time


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True, check=True).stdout


for _ in range(5):
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb("shell", "cat", "/sdcard/ui.xml")
    found = re.search(r'text="%s[^"]*"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(sys.argv[1]), xml)
    if found:
        x1, y1, x2, y2 = map(int, found.groups())
        adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        break
    time.sleep(2)
else:
    sys.exit("not on screen: " + sys.argv[1])

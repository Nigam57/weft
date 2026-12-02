"""Prints how many tests ran per module and target, from Gradle's XML results."""
import collections
import glob
import os
import xml.etree.ElementTree as ET

totals = collections.OrderedDict()
for path in sorted(glob.glob(os.path.join("*", "build", "test-results", "*", "*.xml"))):
    parts = path.split(os.sep)
    root = ET.parse(path).getroot()
    entry = totals.setdefault(f"{parts[0]} / {parts[3]}", [0, 0, 0])
    entry[0] += int(root.get("tests"))
    entry[1] += int(root.get("failures")) + int(root.get("errors"))
    entry[2] += int(root.get("skipped") or 0)

for name, (tests, failed, skipped) in totals.items():
    print(f"{name:44} tests={tests:3} failed={failed} skipped={skipped}")
print("TOTAL test executions:", sum(v[0] for v in totals.values()), " failed:", sum(v[1] for v in totals.values()))

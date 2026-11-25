"""Print a short summary of Gradle unit / instrumented test results."""
import glob
import sys
import xml.etree.ElementTree as ET

patterns = sys.argv[1:] or [
    "app/build/test-results/testDebugUnitTest/*.xml",
    "app/build/outputs/androidTest-results/connected/**/*.xml",
]
for pat in patterns:
    for f in glob.glob(pat, recursive=True):
        r = ET.parse(f).getroot()
        print(f"{r.get('name')}: {r.get('tests')} tests, {r.get('failures')} failures, {r.get('errors', '0')} errors")
        for tc in r.iter("testcase"):
            bad = tc.findall("failure") + tc.findall("error")
            print(("  FAIL " if bad else "  ok   ") + tc.get("name") + f"  ({tc.get('time')}s)")
            for fl in bad:
                print("       " + (fl.get("message") or fl.text or "")[:1500])

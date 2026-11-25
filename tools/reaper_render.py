"""Render an exported .rpp with the real REAPER, headless, to check exports against the app's own mix.

usage: reaper_render.py project.rpp out.wav [--display :97]
Needs REAPER ($REAPER_BIN, default /opt/REAPER/reaper) and an X display (e.g. Xvfb). Uses a throwaway REAPER config
so the user's own REAPER settings are never touched. Afterwards: tools/null_test.py out.wav app-mix.wav
"""
import os
import shutil
import subprocess
import sys
import tempfile

rpp, out = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
display = sys.argv[sys.argv.index("--display") + 1] if "--display" in sys.argv else os.environ.get("DISPLAY", ":97")
text = open(rpp).read().rstrip()
assert text.endswith(">"), "not an .rpp"
work = tempfile.mkdtemp(prefix="reaper-render-")
render = f'''  RENDER_FILE "{os.path.join(work, "render.wav")}"
  RENDER_PATTERN ""
  RENDER_FMT 0 2 48000
  RENDER_1X 0
  RENDER_RANGE 1 0 0 18 1000
  RENDER_RESAMPLE 3 0 1
  RENDER_ADDTOPROJ 0
  RENDER_STEMS 0
  RENDER_DITHER 0
  <RENDER_CFG
    ZXZhdxgAAA==
  >
'''
i = text.index("  <TRACK")
# saved next to the original so relative audio paths still resolve
tmp_rpp = os.path.join(os.path.dirname(rpp), "_render_" + os.path.basename(rpp))
open(tmp_rpp, "w").write(text[:i] + render + text[i:] + "\n")
env = dict(os.environ, HOME=os.path.join(work, "home"), DISPLAY=display)
os.makedirs(env["HOME"])
try:
    subprocess.run([os.environ.get("REAPER_BIN", "/opt/REAPER/reaper"), "-nosplash", "-ignoreerrors", "-renderproject", tmp_rpp], env=env,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=120)
    found = [os.path.join(d, f) for d, _, fs in os.walk(work) for f in fs if f.endswith(".wav")]
    if not found:
        sys.exit("REAPER produced no render")
    shutil.copy(found[0], out)
    print(f"rendered {out}")
finally:
    os.remove(tmp_rpp)
    shutil.rmtree(work, ignore_errors=True)

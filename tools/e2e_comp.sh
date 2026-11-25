#!/usr/bin/env bash
# Comping on an emulator started with QEMU_AUDIO_DRV=wav (speaker → qemu.wav in the emulator's directory).
#   1. plant a 1.5 project (format 3): Vocal 1 holds Take 1 (220 Hz, 0–8 s) under Take 2 (660 Hz, 0–8 s)
#   2. track sheet → Edit comp → swipe along Take 1's lane (a real finger-like swipe) → Done
#   3. project.json now holds one choice: Take 1 over some range [a, b); Play from 0:00 over the whole song
#   4. the speaker must play 660 Hz for a, then 220 Hz for b − a, then 660 Hz to 8 s: the comp, nothing doubled
# usage: tools/e2e_comp.sh SERIAL app.apk EMU_DIR OUTDIR
set -euo pipefail
serial="$1"; apk="$2"; emu="$3"; out="$4"
here="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $serial"; UI="/usr/bin/python3 -I $here/ui.py -s $serial"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
s="$out/sample/c0a1b000"; rm -rf "$out/sample"; mkdir -p "$s/audio"
ffmpeg -loglevel error -y -f lavfi -i "sine=frequency=220:sample_rate=48000:duration=8" -af volume=0.5 -c:a pcm_s24le "$s/audio/Vocal 1 take 1.wav"
ffmpeg -loglevel error -y -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=8" -af volume=0.5 -c:a pcm_s24le "$s/audio/Vocal 1 take 2.wav"
cat > "$s/project.json" <<'JSON'
{"id": "c0a1b000", "name": "Comp check", "createdAt": 0, "modifiedAt": 0, "bpm": 120.0,
 "tracks": [{"id": "voc00001", "name": "Vocal 1", "kind": "VOCAL", "color": 1, "clips": [
   {"id": "t1", "file": "Vocal 1 take 1.wav", "name": "Take 1", "start": 0, "offset": 0, "length": 384000, "sourceFrames": 384000, "channels": 1},
   {"id": "t2", "file": "Vocal 1 take 2.wav", "name": "Take 2", "start": 0, "offset": 0, "length": 384000, "sourceFrames": 384000, "channels": 1}]}],
 "armedTrackId": "voc00001", "takeCounter": 2, "crossfadeMs": 10, "formatVersion": 3}
JSON
$A root >/dev/null; sleep 2; $A wait-for-device
$A install -r "$apk" >/dev/null 2>&1 || { $A uninstall app.booth >/dev/null 2>&1 || true; $A install "$apk" >/dev/null; }
echo "installed: $($A shell dumpsys package app.booth | grep -m1 versionName | tr -d ' \r')"
$A shell pm grant app.booth android.permission.RECORD_AUDIO
$A shell pm grant app.booth android.permission.POST_NOTIFICATIONS || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2; $A shell am force-stop app.booth
P=/sdcard/Android/data/app.booth/files/projects
$A shell rm -rf "$P/c0a1b000"; $A push "$s" "$P/" >/dev/null
u=$($A shell stat -c %u /sdcard/Android/data/app.booth/files | tr -d '\r'); $A shell chown -R "$u:$u" "$P/c0a1b000"
$A shell settings put system sound_effects_enabled 0
$A shell cmd media_session volume --stream 3 --set 12 >/dev/null 2>&1 || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null
$UI wait "Comp check" 15 >/dev/null && $UI tap "Comp check" >/dev/null; sleep 3
$UI tap "=Vocal 1" >/dev/null; sleep 2
$UI tap "Edit comp (choose phrase by phrase)" >/dev/null; sleep 2
$UI shot "$out/1-editor.png" >/dev/null
W=$($A shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1 | cut -dx -f1)
Y=$($UI dump | grep "Take 1, 0:00" | awk '{print $2}' | head -1)
echo "lane Take 1 at y=$Y; swiping $((W * 30 / 100)) → $((W * 52 / 100))"
$A shell input swipe $((W * 30 / 100)) "$Y" $((W * 52 / 100)) "$Y" 600; sleep 2
$UI shot "$out/2-swiped.png" >/dev/null
$UI tap "=Done" >/dev/null; sleep 2
$UI shot "$out/3-studio.png" >/dev/null
$A pull "$P/c0a1b000/project.json" "$out/after.json" >/dev/null
read -r CA CB < <(/usr/bin/python3 -I - "$out/after.json" <<'PY'
import json, sys
p = json.load(open(sys.argv[1])); comp = p["tracks"][0].get("comp", [])
import sys as _s
print(f"-- format {p['formatVersion']}, comp {comp}", file=_s.stderr)
r = comp[0] if len(comp) == 1 and comp[0]["clipId"] == "t1" else {"start": -1, "endExclusive": -1}
print(r["start"] / 48000, r["endExclusive"] / 48000)
PY
)
echo "chosen: Take 1 from $CA s to $CB s"
$UI tap "=Go to start" >/dev/null; sleep 1
mark=$(stat -c %s "$emu/qemu.wav")
$UI tap "=Play" >/dev/null; sleep 10
$UI tap "=Stop" >/dev/null; sleep 1
end=$(stat -c %s "$emu/qemu.wav")
dd if="$emu/qemu.wav" of="$out/speaker.raw" bs=4 skip=$((mark / 4)) count=$(((end - mark) / 4)) status=none
/usr/bin/python3 -I - "$out/speaker.raw" "$CA" "$CB" <<'PY'
import array, math, sys
RATE = 44100
x = array.array("h"); x.frombytes(open(sys.argv[1], "rb").read()); x = x[0::2]
a, b = float(sys.argv[2]), float(sys.argv[3])
def power(seg, f):
    w = 2 * math.cos(2 * math.pi * f / RATE); p = q = 0.0
    for v in seg: p, q = v + w * p - q, p
    return p * p + q * q - w * p * q
W = RATE // 50  # 20 ms
labels = []
for i in range(0, len(x) - W, W):
    seg = x[i:i + W]
    labels.append("-" if max(abs(v) for v in seg) < 20 else str(max((220, 660), key=lambda f: power(seg, f))))
runs = []
for l in labels:
    if runs and runs[-1][0] == l: runs[-1][1] += 1
    else: runs.append([l, 1])
runs = [r for r in runs if not (r[0] != "-" and r[1] == 1 and runs)]  # one 20 ms window at a crossfade can go either way
merged = []
for l, n in runs:
    if merged and merged[-1][0] == l: merged[-1][1] += n
    else: merged.append([l, n])
print("speaker, in 20 ms windows:", " ".join(f"{l}x{n}" for l, n in merged))
snd = [r for r in merged if r[0] != "-"]
ok = a >= 0 and [r[0] for r in snd] == ["660", "220", "660"]
if ok:
    got = snd[1][1] * 0.02; want = b - a
    tail = snd[2][1] * 0.02; want_tail = 8 - b
    print(f"Take 1 heard {got:.2f} s (chosen {want:.2f} s); Take 2 after it {tail:.2f} s (expected {want_tail:.2f} s)")
    ok = abs(got - want) <= 0.06 and abs(tail - want_tail) <= 0.06
print("COMP AUDIO OK" if ok else "COMP AUDIO FAILED")
PY

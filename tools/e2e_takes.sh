#!/usr/bin/env bash
# The take list on an emulator started with QEMU_AUDIO_DRV=wav (speaker → qemu.wav in the emulator's directory).
#   1. plant a project: Vocal 1 holds Take 1 (220 Hz, 0–8 s) with Take 2 (660 Hz, 0–4 s) recorded over it
#   2. track sheet → Takes at playhead → Listen to Take 1, then Take 2, Use Take 1, Done
#   3. the speaker must play 220 Hz, then 660 Hz, then nothing (Done goes back to stopped); Take 1 ends up on top
# usage: tools/e2e_takes.sh SERIAL app.apk EMU_DIR OUTDIR
set -euo pipefail
serial="$1"; apk="$2"; emu="$3"; out="$4"
here="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $serial"; UI="/usr/bin/python3 -I $here/ui.py -s $serial"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
s="$out/sample/7a4e5000"; rm -rf "$out/sample"; mkdir -p "$s/audio"
ffmpeg -loglevel error -y -f lavfi -i "sine=frequency=220:sample_rate=48000:duration=8" -af volume=0.5 -c:a pcm_s24le "$s/audio/Vocal 1 take 1.wav"
ffmpeg -loglevel error -y -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=4" -af volume=0.5 -c:a pcm_s24le "$s/audio/Vocal 1 take 2.wav"
cat > "$s/project.json" <<'JSON'
{"id": "7a4e5000", "name": "Takes check", "createdAt": 0, "modifiedAt": 0, "bpm": 120.0,
 "tracks": [{"id": "voc00001", "name": "Vocal 1", "kind": "VOCAL", "color": 1, "clips": [
   {"id": "t1", "file": "Vocal 1 take 1.wav", "name": "Take 1", "start": 0, "offset": 0, "length": 384000, "sourceFrames": 384000, "channels": 1},
   {"id": "t2", "file": "Vocal 1 take 2.wav", "name": "Take 2", "start": 0, "offset": 0, "length": 192000, "sourceFrames": 192000, "channels": 1}]}],
 "armedTrackId": "voc00001", "takeCounter": 2, "crossfadeMs": 10, "formatVersion": 2}
JSON
$A root >/dev/null; sleep 2; $A wait-for-device
$A install -r "$apk" >/dev/null 2>&1 || { $A uninstall app.booth >/dev/null 2>&1 || true; $A install "$apk" >/dev/null; }
echo "installed: $($A shell dumpsys package app.booth | grep -m1 versionName | tr -d ' \r')"
$A shell pm grant app.booth android.permission.RECORD_AUDIO
$A shell pm grant app.booth android.permission.POST_NOTIFICATIONS || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2; $A shell am force-stop app.booth
P=/sdcard/Android/data/app.booth/files/projects
$A shell rm -rf "$P/7a4e5000"; $A push "$s" "$P/" >/dev/null
u=$($A shell stat -c %u /sdcard/Android/data/app.booth/files | tr -d '\r'); $A shell chown -R "$u:$u" "$P/7a4e5000"
$A shell settings put system sound_effects_enabled 0
$A shell cmd media_session volume --stream 3 --set 12 >/dev/null 2>&1 || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null
$UI wait "Takes check" 15 >/dev/null && $UI tap "Takes check" >/dev/null; sleep 3
$UI tap "=Vocal 1" >/dev/null; sleep 2
$UI tap "Takes at playhead (2)" >/dev/null; sleep 2
$UI shot "$out/1-takes.png" >/dev/null
mark=$(stat -c %s "$emu/qemu.wav")
$UI tapnear "=Listen" "Take 1" >/dev/null; sleep 6
$UI shot "$out/2-listening.png" >/dev/null
$UI tapnear "=Listen" "Take 2" >/dev/null; sleep 6
$UI tap "=Use" >/dev/null; sleep 1
$UI shot "$out/3-used.png" >/dev/null
$UI tap "=Done" >/dev/null; sleep 4
end=$(stat -c %s "$emu/qemu.wav")
$UI shot "$out/4-done.png" >/dev/null
$UI dump | grep -o "'Ready'" | head -1 | sed "s/^/after Done: /"
dd if="$emu/qemu.wav" of="$out/speaker.raw" bs=4 skip=$((mark / 4)) count=$(((end - mark) / 4)) status=none
/usr/bin/python3 -I - "$out/speaker.raw" <<'PY'
import array, math, sys
RATE = 44100  # QEMU's wav driver: 44.1 kHz, 16-bit stereo
x = array.array("h"); x.frombytes(open(sys.argv[1], "rb").read()); x = x[0::2]
def power(seg, f):  # Goertzel
    w = 2 * math.cos(2 * math.pi * f / RATE); a = b = 0.0
    for v in seg: a, b = v + w * a - b, a
    return a * a + b * b - w * a * b
labels = []
W = RATE // 4
for i in range(0, len(x) - W, W):
    seg = x[i:i + W]
    labels.append("-" if max(abs(v) for v in seg) < 20 else str(max((220, 660), key=lambda f: power(seg, f))))
runs = []
for l in labels:
    if runs and runs[-1][0] == l: runs[-1][1] += 1
    else: runs.append([l, 1])
print("speaker, in quarter seconds:", " ".join(f"{l}x{n}" for l, n in runs))
sounding = [r for r in runs if r[0] != "-"]
ok = [r[0] for r in sounding] == ["220", "660"] and all(r[1] >= 16 for r in sounding) and runs[-1][0] == "-"
print("TAKES AUDIO OK (Take 1, then Take 2, silent after Done)" if ok else "TAKES AUDIO FAILED")
PY
$A pull "$P/7a4e5000/project.json" "$out/after.json" >/dev/null
/usr/bin/python3 -I - "$out/after.json" <<'PY'
import json, sys
p = json.load(open(sys.argv[1]))
names = [c["name"] for c in p["tracks"][0]["clips"]]
print("clips bottom to top:", names, "| format", p.get("formatVersion"))
print("USE OK" if names == ["Take 2", "Take 1"] else "USE FAILED")
PY

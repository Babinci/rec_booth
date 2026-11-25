#!/usr/bin/env bash
# Loop playback on an emulator started with QEMU_AUDIO_DRV=wav (speaker → qemu.wav in the emulator's directory).
#   1. plant a format-2 project: a make_test_beat.py beat (irregular noise bursts) with a loop around 8 of them
#   2. Play, leave for another app, lock the screen, wait, wake, Stop from the notification
#   3. find the bursts in what the speaker played: every pass must repeat the loop's bursts with the same gaps,
#      and the gap across the seam must be exactly (B - last burst) + (first burst - A)
#   4. Record with the loop on (stopped, and from a looping Play): the take is straight, the loop is kept
# usage: tools/e2e_loop.sh SERIAL app.apk BEAT.wav(+.json) EMU_DIR OUTDIR
set -euo pipefail
serial="$1"; apk="$2"; beat="$3"; emu="$4"; out="$5"
here="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $serial"; UI="/usr/bin/python3 -I $here/ui.py -s $serial"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
A_SEC=6.6; B_SEC=11.3
s="$out/sample/1009f00d"; rm -rf "$out/sample"; mkdir -p "$s/audio"
ffmpeg -loglevel error -y -i "$beat" -ac 2 -c:a pcm_s24le "$s/audio/beat.wav"
frames=$(ffprobe -v error -show_entries stream=duration_ts -of csv=p=0 "$s/audio/beat.wav")
/usr/bin/python3 -I - "$s/project.json" "$frames" "$A_SEC" "$B_SEC" <<'PY'
import json, sys
path, n, a, b = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4])
p = {"id": "1009f00d", "name": "Loop check", "createdAt": 0, "modifiedAt": 0, "bpm": 120.0,
     "tracks": [{"id": "beat0001", "name": "Beat", "kind": "BEAT", "clips": [{"id": "b1", "file": "beat.wav", "name": "beat",
                 "start": 0, "offset": 0, "length": n, "sourceFrames": n, "channels": 2}], "color": 0},
                {"id": "voc00001", "name": "Vocal 1", "kind": "VOCAL", "clips": [], "color": 1}],
     "armedTrackId": "voc00001", "takeCounter": 0, "crossfadeMs": 10, "formatVersion": 2,
     "loopRegion": {"start": round(a * 48000), "endExclusive": round(b * 48000)}, "loopEnabled": True, "loopSnap": "FREE"}
json.dump(p, open(path, "w"), indent=2)
PY
$A root >/dev/null; sleep 2; $A wait-for-device
$A install -r "$apk" >/dev/null 2>&1 || { $A uninstall app.booth >/dev/null 2>&1 || true; $A install "$apk" >/dev/null; }
echo "installed: $($A shell dumpsys package app.booth | grep -m1 versionName | tr -d ' \r')"
$A shell pm grant app.booth android.permission.RECORD_AUDIO
$A shell pm grant app.booth android.permission.POST_NOTIFICATIONS || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2; $A shell am force-stop app.booth
P=/sdcard/Android/data/app.booth/files/projects
$A shell rm -rf "$P/1009f00d"; $A push "$s" "$P/" >/dev/null
u=$($A shell stat -c %u /sdcard/Android/data/app.booth/files | tr -d '\r'); $A shell chown -R "$u:$u" "$P/1009f00d"
$A shell settings put system screen_off_timeout 600000
$A shell settings put system sound_effects_enabled 0
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null
$UI wait "Loop check" 15 >/dev/null && $UI tap "Loop check" >/dev/null; sleep 3
$UI shot "$out/1-open.png" >/dev/null
$UI dump | grep -q "'Loop'" && echo "Loop switch shown"

mark=$(stat -c %s "$emu/qemu.wav")
$UI tap "=Play" >/dev/null; sleep 3
$UI dump | grep -o "Playing[^']*loop" | head -1
$UI shot "$out/2-playing.png" >/dev/null
$A shell input keyevent HOME; $A shell am start -a android.settings.SETTINGS >/dev/null; sleep 4
echo "while in Settings: $($A shell dumpsys activity services app.booth | grep -m1 -o 'isForeground=[a-z]*')"
$A shell input keyevent SLEEP; sleep 14
echo "screen: $($A shell dumpsys power | grep -m1 -o 'mWakefulness=[A-Za-z]*')"
$A shell input keyevent WAKEUP; sleep 1; $A shell wm dismiss-keyguard; sleep 2
$A shell cmd statusbar expand-notifications; sleep 2
$UI tapnear "=Expand" "Playing · loop" >/dev/null || true; sleep 1
$UI shot "$out/3-notification.png" >/dev/null
$UI dump | grep -o "Playing · loop" | head -1 | sed 's/^/notification: /'
$UI tap "=Stop" >/dev/null; sleep 2; $A shell cmd statusbar collapse
end=$(stat -c %s "$emu/qemu.wav")
echo "stopped from the notification; speaker captured $(( (end - mark) / 4 / 44100 )) s"
dd if="$emu/qemu.wav" of="$out/speaker.raw" bs=4 skip=$((mark / 4)) count=$(((end - mark) / 4)) status=none
/usr/bin/python3 -I - "$out/speaker.raw" "$beat.json" "$A_SEC" "$B_SEC" <<'PY'
import array, json, sys
raw, ref, a, b = sys.argv[1], sys.argv[2], float(sys.argv[3]), float(sys.argv[4])
RATE = 44100  # QEMU's wav driver: 44.1 kHz, 16-bit stereo
x = array.array("h"); x.frombytes(open(raw, "rb").read()); x = x[0::2]
B = 22
env = [max(abs(v) for v in x[i:i + B]) for i in range(0, len(x) - B, B)]
thr = max(env) * 0.3; on = []; quiet = 10**9
for i, e in enumerate(env):
    if e >= thr:
        if quiet >= 150: on.append(i * B / RATE)
        quiet = 0
    else: quiet += 1
bursts = [t for t in json.load(open(ref))["bursts"] if a <= t < b]
L = b - a
TOL = 0.002
# every burst of every pass has a predicted time t0 + k*L + (p - a); try anchoring on each early onset
def score(t0):
    hit, extra = 0, []
    for t in on:
        k = round((t - t0 - (bursts[0] - a)) / L)
        best = min(abs(t - (t0 + kk * L + (p - a))) for kk in (k - 1, k, k + 1) for p in bursts)
        if best < TOL: hit += 1
        else: extra.append(t)
    return hit, extra
cands = [t - (p - a) for t in on for p in bursts]  # every onset: a wobble near the start must not pick the anchor
t0 = max(cands, key=lambda c: score(c)[0])
while t0 > on[0] - (bursts[0] - a): t0 -= L  # count laps from the first one heard
hit, extra = score(t0)
# ideal (timeline) time of each matched burst, then a straight-line fit: the slope is the emulator's clock
# rate against 48 kHz, the residual is what playback itself added (a dropped or repeated block would be >= 5 ms)
pairs = []
for t in on:
    if t in extra: continue
    k, p = min(((kk, p) for kk in range(-1, int(len(x) / RATE / L) + 2) for p in bursts), key=lambda kp: abs(t - (t0 + kp[0] * L + (kp[1] - a))))
    pairs.append((k * L + (p - a), t))
n = len(pairs); mx = sum(u for u, _ in pairs) / n; my = sum(v for _, v in pairs) / n
slope = sum((u - mx) * (v - my) for u, v in pairs) / sum((u - mx) ** 2 for u, _ in pairs)
first, last = min(v for _, v in pairs), max(v for _, v in pairs)
# the emulator's audio needs a moment after a stream starts; judge timing from one second in
start = [p for p in pairs if p[1] < first + 1.0]
if start: print("start-up bursts (not judged):", ", ".join(f"{v:.3f} s" for _, v in start))
pairs = [p for p in pairs if p[1] >= first + 1.0]
n = len(pairs); mx = sum(u for u, _ in pairs) / n; my = sum(v for _, v in pairs) / n
slope = sum((u - mx) * (v - my) for u, v in pairs) / sum((u - mx) ** 2 for u, _ in pairs)
res = [v - (my + slope * (u - mx)) for u, v in pairs]
expected = sum(1 for kk in range(-1, int(len(x) / RATE / L) + 2) for p in bursts if first - TOL <= t0 + kk * L + (p - a) <= last + TOL)
passes = (last - first) / L
print(f"bursts heard: {len(on)}, per pass: {len(bursts)}, loop {a:.3f}-{b:.3f} s ({L:.3f} s)")
print(f"on the loop grid: {hit} of {expected} expected between the first and last, over {passes:.1f} passes")
print(f"clock rate vs 48 kHz: {(slope - 1) * 1e6:+.0f} ppm; residual after the fit: max {max(abs(r) for r in res) * 1000:.2f} ms, "
      f"sd {(sum(r * r for r in res) / n) ** 0.5 * 1000:.2f} ms")
# Play starts at A (the loop is on), so every burst heard is a loop burst: after the start-up second, anything off
# the grid is a jump in the audio. Say where and by how much.
def off(t):
    k = round((t - t0) / L)
    return min((t - (t0 + kk * L + (p - a)) for kk in (k - 1, k, k + 1) for p in bursts), key=abs)
jumps = [t for t in extra if t >= on[0] + 1.0]
if jumps: print("OFF THE GRID:", ", ".join(f"{t:.3f} s ({off(t) * 1000:+.1f} ms)" for t in jumps))
bad = hit != expected or passes < 3 or max(abs(r) for r in res) > 0.002 or bool(jumps)
print("LOOP OK" if not bad else "LOOP FAILED")
PY

# recording while the loop is on: from stopped, and from a looping Play
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2
$UI tap "=Record" >/dev/null; sleep 4; $UI tap "=Stop recording" >/dev/null; sleep 2
$UI tap "=Play" >/dev/null; sleep 6
$UI tap "=Record" >/dev/null; sleep 2
$UI dump | grep -o "loop paused" | head -1
$UI shot "$out/4-recording-from-loop.png" >/dev/null
sleep 5; $UI tap "=Stop recording" >/dev/null; sleep 3
$UI shot "$out/5-after.png" >/dev/null
$A shell input keyevent BACK; sleep 2; $A shell am force-stop app.booth
rm -rf "$out/after"; $A pull "$P/1009f00d" "$out/after" >/dev/null
/usr/bin/python3 -I - "$out/after/project.json" "$A_SEC" "$B_SEC" <<'PY'
import json, sys
p = json.load(open(sys.argv[1])); a, b = round(float(sys.argv[2]) * 48000), round(float(sys.argv[3]) * 48000)
r = p["loopRegion"]; takes = p["tracks"][1]["clips"]
print("loop kept:", r == {"start": a, "endExclusive": b}, "on:", p["loopEnabled"], "format:", p["formatVersion"])
for c in takes: print(f"  {c['name']}: starts {c['start'] / 48000:.3f} s, {c['length'] / 48000:.3f} s long")
ok = len(takes) == 2 and all(c["length"] > 3 * 48000 for c in takes) and r == {"start": a, "endExclusive": b}
second = takes[1] if len(takes) == 2 else None
straight = second is not None and second["start"] + second["length"] > b
print("RECORD OK (straight takes, the second runs past the loop end)" if ok and straight else "RECORD CHECK FAILED")
PY

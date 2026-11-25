#!/usr/bin/env bash
# Record passes on an emulator started with QEMU_AUDIO_DRV=wav (speaker → qemu.wav, mic ← qemu_in.wav, a
# make_test_beat.py signal with its .json next to it).
#   1. plant a format-2 (1.3/1.4) project: the beat with a loop of 4.7 s, an empty armed Vocal 1
#   2. Edit loop → Record passes; go Home for a while (notification shown); back in the app, Stop
#   3. the speaker repeated the loop the whole time; the one session file is continuous against the mic feed;
#      it is cut into laps that tile the file exactly, the newest full lap on top, the partial just below it
#   4. Review takes lists every lap
# usage: tools/e2e_passes.sh SERIAL app.apk BEAT.wav(+.json) EMU_DIR OUTDIR
set -euo pipefail
serial="$1"; apk="$2"; beat="$3"; emu="$4"; out="$5"
here="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $serial"; UI="/usr/bin/python3 -I $here/ui.py -s $serial"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
A_SEC=6.6; B_SEC=11.3
s="$out/sample/9a55e500"; rm -rf "$out/sample"; mkdir -p "$s/audio"
ffmpeg -loglevel error -y -i "$beat" -ac 2 -c:a pcm_s24le "$s/audio/beat.wav"
frames=$(ffprobe -v error -show_entries stream=duration_ts -of csv=p=0 "$s/audio/beat.wav")
/usr/bin/python3 -I - "$s/project.json" "$frames" "$A_SEC" "$B_SEC" <<'PY'
import json, sys
path, n, a, b = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4])
p = {"id": "9a55e500", "name": "Passes check", "createdAt": 0, "modifiedAt": 0, "bpm": 120.0,
     "tracks": [{"id": "beat0001", "name": "Beat", "kind": "BEAT", "clips": [{"id": "b1", "file": "beat.wav", "name": "beat",
                 "start": 0, "offset": 0, "length": n, "sourceFrames": n, "channels": 2}], "color": 0},
                {"id": "voc00001", "name": "Vocal 1", "kind": "VOCAL", "clips": [], "color": 1}],
     "armedTrackId": "voc00001", "takeCounter": 0, "crossfadeMs": 10, "formatVersion": 2,
     "loopRegion": {"start": round(a * 48000), "endExclusive": round(b * 48000)}, "loopEnabled": True, "loopSnap": "FREE"}
json.dump(p, open(path, "w"), indent=2)
PY
$A root >/dev/null; sleep 2; $A wait-for-device
$A emu avd hostmicon >/dev/null 2>&1 || true # newer emulators ignore host audio input until this
$A install -r "$apk" >/dev/null 2>&1 || { $A uninstall app.booth >/dev/null 2>&1 || true; $A install "$apk" >/dev/null; }
echo "installed: $($A shell dumpsys package app.booth | grep -m1 versionName | tr -d ' \r')"
$A shell pm grant app.booth android.permission.RECORD_AUDIO
$A shell pm grant app.booth android.permission.POST_NOTIFICATIONS || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2; $A shell am force-stop app.booth
P=/sdcard/Android/data/app.booth/files/projects
$A shell rm -rf "$P/9a55e500"; $A push "$s" "$P/" >/dev/null
u=$($A shell stat -c %u /sdcard/Android/data/app.booth/files | tr -d '\r'); $A shell chown -R "$u:$u" "$P/9a55e500"
$A shell settings put system screen_off_timeout 600000
$A shell settings put system sound_effects_enabled 0
$A shell cmd media_session volume --stream 3 --set 12 >/dev/null 2>&1 || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null
$UI wait "Passes check" 15 >/dev/null && $UI tap "Passes check" >/dev/null; sleep 3
$UI tap "=More" >/dev/null; sleep 1; $UI tap "Edit loop" >/dev/null; sleep 2
$UI shot "$out/1-loop-sheet.png" >/dev/null
mark=$(stat -c %s "$emu/qemu.wav")
$UI tap "=Record passes" >/dev/null; sleep 4
$UI shot "$out/2-recording.png" >/dev/null
$UI dump | grep -o "Pass [0-9]* · [0-9:.]*" | head -1 | sed 's/^/header: /' || true
$UI dump | grep -o "Recording[^']*passes" | head -1 | sed 's/^/status: /' || true
$A shell input keyevent HOME; sleep 9
$A shell cmd statusbar expand-notifications; sleep 2
# (uiautomator can't read the shade while the recording notification's chronometer ticks: screenshot only)
$UI shot "$out/3-notification.png" >/dev/null
$A shell cmd statusbar collapse; sleep 1
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2
$UI tap "=Stop recording" >/dev/null; sleep 2
end=$(stat -c %s "$emu/qemu.wav")
$UI shot "$out/4-after.png" >/dev/null
if $UI tap "=Review takes" >/dev/null 2>&1; then sleep 2; $UI shot "$out/5-review.png" >/dev/null
  echo "review lists: $($UI dump | grep -o "Take 1\.[0-9]*\( partial\)\?" | sort -u | tr '\n' ' ')"
  $UI tap "=Done" >/dev/null || true
else echo "review: the Review takes button had gone (it shows for 10 s)"; fi
dd if="$emu/qemu.wav" of="$out/speaker.raw" bs=4 skip=$((mark / 4)) count=$(((end - mark) / 4)) status=none
sed -n '/^\/usr\/bin\/python3 -I - "$out\/speaker.raw"/,/^PY$/p' "$here/e2e_loop.sh" | sed '1d;$d' > "$out/loopgrid.py"
echo "-- the beat while recording passes (speaker):"
/usr/bin/python3 -I "$out/loopgrid.py" "$out/speaker.raw" "$beat.json" "$A_SEC" "$B_SEC" | grep -v "^start-up"
$A pull "$P/9a55e500" "$out/after" >/dev/null
echo "-- kept 1.4 file: $(ls "$out/after/" | grep -c 'project.v2.json') (project.v2.json)"
wav="$(ls "$out/after/audio/"*take*.wav | head -1)"
echo "-- the session recording against the mic feed:"
/usr/bin/python3 -I "$here/match_bursts.py" "$wav" "$emu/qemu_in.wav.json" | tail -4 || echo "MIC MATCH FAILED"
/usr/bin/python3 -I - "$out/after/project.json" "$wav" "$A_SEC" "$B_SEC" <<'PY'
import json, os, sys, wave
p = json.load(open(sys.argv[1])); n = wave.open(sys.argv[2]).getnframes()
a, b = round(float(sys.argv[3]) * 48000), round(float(sys.argv[4]) * 48000); L = b - a
clips = p["tracks"][1]["clips"]
print("-- format", p["formatVersion"], "| pending", p.get("pendingTake"), "| take counter", p["takeCounter"])
for c in clips: print(f'   {c["name"]:18} start {c["start"] / 48000:7.3f}  len {c["length"] / 48000:6.3f}  window {c.get("windowFrom")}-{c.get("windowUntil")}')
laps = sorted(clips, key=lambda c: c["passIndex"])
tiles = laps[0]["windowFrom"] == 0 and laps[-1]["windowUntil"] == n and all(x["windowUntil"] == y["windowFrom"] for x, y in zip(laps, laps[1:]))
one_file = len({c["file"] for c in clips}) == 1 and os.path.basename(sys.argv[2]) == clips[0]["file"]
full = [c for c in laps if c["length"] == L]; part = [c for c in laps if c["length"] != L]
order = clips[-1] is full[-1] and (not part or part[-1]["passIndex"] > full[-1]["passIndex"] and clips[-2] is part[-1])
starts = all(c["start"] == a for c in laps if c["passIndex"] > 1)
ok = p["formatVersion"] >= 3 and p.get("pendingTake") is None and tiles and one_file and order and starts and len(full) >= 2
print(f"laps: {len(full)} full, {len(part)} partial; windows tile the {n}-frame file: {tiles}; one file: {one_file}; newest full on top, partial below: {order}")
print("PASSES OK" if ok else "PASSES FAILED")
PY

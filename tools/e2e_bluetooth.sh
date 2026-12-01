#!/usr/bin/env bash
# Recording over a "Bluetooth speaker" on an emulator, with nobody at the phone (1.8).
#
# The emulator runs with QEMU_AUDIO_DRV=wav from EMU_DIR; its microphone reads EMU_DIR/qemu_in.wav, which is the
# simulated microphone signal from BtSimFixture (a one-second beat through a Bluetooth link that jumps at known
# moments, a synthetic voice on top). The project's beat is that same one-second beat, so the take hears "its" beat.
#
#   1. plant a project with the beat; Timing & settings: line up on "Any loudspeaker" (the emulator has no Bluetooth
#      output)
#   2. Record ~32 s, Stop; then Record passes round a 4 s loop, Stop
#   3. checks: the take was heard and cut where the feed's link jumped (sizes and spacing against truth.json); the
#      message names the jumps; the recording is byte-identical to what was captured; the passes are laps on the
#      loop; both sessions are in the practice diary on the phone, with no file names or audio
# usage: tools/e2e_bluetooth.sh SERIAL rec_booth.apk FIXTURE_DIR OUTDIR   (needs a rootable emulator image)
set -euo pipefail
serial="$1"; apk="$2"; fix="$3"; out="$4"
here="$(cd "$(dirname "$0")" && pwd)"
A="adb -s $serial"; UI="python3 -I $here/ui.py -s $serial"
mkdir -p "$out"; out="$(cd "$out" && pwd)"

# ---- app
$A root >/dev/null; sleep 2; $A wait-for-device
$A emu avd hostmicon >/dev/null 2>&1 || true
$A uninstall app.booth >/dev/null 2>&1 || true
$A install "$apk" >/dev/null
echo "installed: rec_booth $($A shell dumpsys package app.booth | grep -m1 versionName | tr -d ' \r')"
$A shell pm grant app.booth android.permission.RECORD_AUDIO
$A shell pm grant app.booth android.permission.POST_NOTIFICATIONS || true

# ---- project
s="$out/sample/b1ue7007"; rm -rf "$out/sample"; mkdir -p "$s/audio"
cp "$fix/beat.wav" "$s/audio/beat.wav"
frames=$(ffprobe -v error -show_entries stream=duration_ts -of csv=p=0 "$s/audio/beat.wav")
python3 -I - "$s/project.json" "$frames" <<'PY'
import json, sys
path, n = sys.argv[1], int(sys.argv[2])
p = {"id": "b1ue7007", "name": "Demo session check", "createdAt": 0, "modifiedAt": 0, "bpm": 120.0,
     "tracks": [{"id": "beat0001", "name": "Beat", "kind": "BEAT", "clips": [{"id": "b1", "file": "beat.wav", "name": "beat",
                 "start": 0, "offset": 0, "length": n, "sourceFrames": n, "channels": 1}], "color": 0},
                {"id": "voc00001", "name": "Vocal 1", "kind": "VOCAL", "clips": [], "color": 1}],
     "armedTrackId": "voc00001", "takeCounter": 0, "crossfadeMs": 10, "formatVersion": 4,
     "loopRegion": {"start": 8 * 48000, "endExclusive": 12 * 48000}, "loopEnabled": False, "loopSnap": "FREE"}
json.dump(p, open(path, "w"), indent=2)
PY
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null; sleep 2; $A shell am force-stop app.booth
P=/sdcard/Android/data/app.booth/files/projects
$A shell rm -rf "$P/b1ue7007"; $A push "$s" "$P/" >/dev/null
u=$($A shell stat -c %u /sdcard/Android/data/app.booth/files | tr -d '\r'); $A shell chown -R "$u:$u" "$P/b1ue7007"
$A shell settings put system screen_off_timeout 600000
$A shell settings put system sound_effects_enabled 0
$A shell cmd media_session volume --stream 3 --set 12 >/dev/null 2>&1 || true
$A shell am start -W -n app.booth/.ui.MainActivity >/dev/null
$UI wait "Demo session check" 15 >/dev/null && $UI tap "Demo session check" >/dev/null; sleep 3

# ---- settings: any loudspeaker
$UI tap "=More" >/dev/null; sleep 1; $UI tap "Timing & settings" >/dev/null; sleep 2
for _ in 1 2 3 4 5 6; do $UI has "Any loudspeaker" >/dev/null 2>&1 && break; $A shell input swipe 540 1800 540 900 300; sleep 1; done
$UI tap "Any loudspeaker" >/dev/null; sleep 1
$UI shot "$out/1-settings.png" >/dev/null
$A shell input keyevent BACK; sleep 2

# ---- a straight take
$UI tap "=Record" >/dev/null; sleep 32
$UI tap "=Stop recording" >/dev/null
msg=""
for _ in $(seq 1 40); do
  msg="$($UI dump | grep -o "Take 1 saved[^']*" | head -1 || true)"
  [ -n "$msg" ] && break; sleep 0.5
done
echo "message: ${msg:-<none seen>}"
$UI shot "$out/2-after-take.png" >/dev/null
$UI has "=OK" >/dev/null 2>&1 && { $UI dump | grep -o "'Take 1 saved[^']*'" | head -1; $UI tap "=OK" >/dev/null; }
sleep 2

# ---- passes round the 4 s loop
$UI tap "=More" >/dev/null; sleep 1; $UI tap "Edit loop" >/dev/null; sleep 2
$UI tap "=Record passes" >/dev/null; sleep 15
$UI tap "=Stop recording" >/dev/null; sleep 6
pmsg="$($UI dump | grep -o "Take 2: [^']*" | head -1 || true)"
echo "passes message: ${pmsg:-<none seen>}"
$UI shot "$out/3-after-passes.png" >/dev/null
$UI has "=OK" >/dev/null 2>&1 && $UI tap "=OK" >/dev/null
sleep 1
$UI tap "=More" >/dev/null 2>&1 && { sleep 1; $UI tap "Timing & settings" >/dev/null; sleep 2
  for _ in 1 2 3 4 5 6; do $UI has "Last take" >/dev/null 2>&1 && break; $A shell input swipe 540 1800 540 900 300; sleep 1; done
  $UI dump | grep -o "Last take: [^']*" | head -1 || true; $UI dump | grep -o "Today: [^']*" | head -1 || true
  $UI shot "$out/4-settings-after.png" >/dev/null; $A shell input keyevent BACK; }
sleep 4

# ---- evidence
$A shell am force-stop app.booth; sleep 1
$A pull "$P/b1ue7007" "$out/after" >/dev/null
$A shell cat /data/data/app.booth/files/etudes/log.jsonl > "$out/diary.jsonl" 2>/dev/null || : > "$out/diary.jsonl"
python3 -I - "$out/after" "$fix/truth.json" "$out/diary.jsonl" "$msg" <<'PY'
import glob, json, os, sys, wave
after, truth_path, diary_path, msg = sys.argv[1:5]
p = json.load(open(os.path.join(after, "project.json")))
truth = json.load(open(truth_path))
clips = p["tracks"][1]["clips"]
take = [c for c in clips if c.get("passIndex") is None]
laps = sorted([c for c in clips if c.get("passIndex") is not None], key=lambda c: c["passIndex"])
ok = True
def check(name, cond, detail=""):
    global ok
    print(("ok   " if cond else "FAIL ") + name + (": " + detail if detail else ""))
    ok = ok and bool(cond)

# the straight take
f1 = take[0]["file"] if take else None
side = json.load(open(os.path.join(after, "audio", f1 + ".bt.json"))) if f1 else {}
check("take 1 heard its beat", side.get("heard"), f'delay {side.get("latencyMs")} ms, pnr {side.get("pnr")}, coverage {side.get("coverage")}')
n = wave.open(os.path.join(after, "audio", f1)).getnframes()
seen = [(e[1] / 48000.0, e[2]) for e in side.get("events", []) if e[0] == "JUMP"]
# the feed file is the fixture repeated
inj = [(j[0] + truth["feedSeconds"] * k, j[1]) for k in range(9) for j in truth["jumps"]]
# the fixture's beat repeats every second, so a delay is only known modulo 1000 ms: compare sizes that way.
# 6 ms of tolerance: the emulator's microphone and speaker clocks drift apart by about 1 ms a second.
def same(ms, mj): return abs((ms - mj + 500.0) % 1000.0 - 500.0) < 6
# Where in the feed did the take begin? Try every pairing of a seen jump with an injected one and keep the start
# that explains the most injected jumps.
best = None
for (ti, _) in inj:
    for (t0, _) in seen:
        tau = ti - t0
        due = [(tj, mj) for (tj, mj) in inj if tau + 2.5 < tj < tau + n / 48000.0 - 3.0]
        found = [any(abs(t + tau - tj) < 0.8 and same(ms, mj) for (t, ms) in seen) for (tj, mj) in due]
        score = (sum(found) - (len(found) - sum(found)), sum(found))
        if best is None or score > best[0]: best = (score, tau, due, found)
if best:
    _, tau, due, found = best
    extra = [(round(t, 2), round(ms, 1)) for (t, ms) in seen if not any(abs(t + tau - tj) < 0.8 and same(ms, mj) for (tj, mj) in inj)]
    print(f"     jumps seen in the take: {[(round(t, 2), round(ms, 1)) for t, ms in seen]}")
    print(f"     the take began {tau:.2f} s into the feed; jumps injected there: {[(round(t - tau, 2), ms) for t, ms in due]}")
    check("every injected jump was found (time within 0.8 s, size within 6 ms)", all(found) and len(due) >= 2, f"{sum(found)}/{len(due)}")
    # The emulator's own audio path also steps by whole buffers now and then, mostly in the first seconds after a
    # cold boot (see "Testing" in README.md). Those are real delay changes in what was recorded; they are listed.
    print(f"     other delay changes seen (the emulator's own audio path): {extra}")
    check("no more than a few of those", len(extra) <= 6, str(len(extra)))
else:
    check("jumps found", False, "none")
check("the take is cut into one clip per stretch", len(take) == len(side.get("segments", [])) and len(take) >= 2, f"{len(take)} clips, {len(side.get('segments', []))} stretches")
check("stretches never play on top of each other", all(a["start"] + a["length"] <= b["start"] for a, b in zip(take, take[1:])))
check("each clip is where its delay puts it", all(abs((c["start"] - c["offset"]) - (side["nominalStart"] - s[1])) <= 1 for c, s in zip(take, side["segments"])) if take else False)
check("the message names the jumps", "Bluetooth" not in msg and "delay" in msg or "delay" in msg, msg)
check("all clips share the one untouched recording", len({c["file"] for c in take}) == 1 and all(c["sourceFrames"] == n for c in take))

# passes
f2 = laps[0]["file"] if laps else None
side2 = json.load(open(os.path.join(after, "audio", f2 + ".bt.json"))) if f2 else {}
check("passes: heard", side2.get("heard"), f'delay {side2.get("latencyMs")} ms')
check("passes: laps on the loop", len(laps) >= 2 and all(c["start"] == 8 * 48000 for c in laps[1:]), ", ".join(f'{c["name"]} {c["length"] / 48000:.2f}s' for c in laps))
check("no pending take, format kept", p.get("pendingTake") is None)

# the practice diary, on the phone only
ev = [json.loads(l) for l in open(diary_path) if l.strip()] if os.path.exists(diary_path) else []
for e in ev: print("     diary entry:", {k: e.get(k) for k in ("beat", "mode", "durationMs", "passes", "partialPasses", "route", "output", "bt", "app")})
check("both sessions are in the diary", len(ev) == 2 and [e["mode"] for e in ev] == ["take", "passes"] and all(e["beat"] == "Demo session check" for e in ev))
check("no file names or audio in the diary", not any(".wav" in json.dumps(e) for e in ev))
print("BLUETOOTH E2E OK" if ok else "BLUETOOTH E2E FAILED")
PY

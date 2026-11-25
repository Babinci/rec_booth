#!/usr/bin/env bash
# End-to-end check on an emulator started with QEMU_AUDIO_DRV=wav (see "Testing" in README.md):
# record a take, leave the app for another app, come back, rotate twice, stop.
# Expects the studio screen of a project with a beat to be open and the transport stopped.
set -u
cd "$(dirname "$0")/.."
OUT=${1:-build/e2e/run}
mkdir -p "$OUT"
U="uv run python tools/ui.py"
log() { echo "[$(date +%H:%M:%S.%N | cut -c1-12)] $*"; }

adb logcat -c
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 0
$U tap "=Go to start" >/dev/null
sleep 1
log "press Record"
$U tap "=Record"
sleep 4
$U shot "$OUT/a-recording.png" >/dev/null
log "leave the app: HOME, then open Settings (another full-screen app)"
adb shell input keyevent KEYCODE_HOME
adb shell am start -a android.settings.SETTINGS >/dev/null
sleep 3
log "foreground activity: $(adb shell dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity' | sed 's/^ *//')"
log "service: $(adb shell dumpsys activity services app.booth | grep -m1 -o 'isForeground=[a-z]* foregroundId=[0-9]* types=[0-9a-f]*')"
log "active recorders: $(adb shell dumpsys audio | grep -c 'pack:app.booth' ) record config line(s) for app.booth"
adb shell dumpsys audio | grep -E "pack:app.booth|piid.*app.booth|u/pid.*state:started" | head -6 | sed 's/^/      /'
adb shell cmd statusbar expand-notifications
sleep 2
$U shot "$OUT/b-notification.png" >/dev/null
$U dump | grep -i -E "recording|stop & save|booth" | sed 's/^/      /'
adb shell cmd statusbar collapse
sleep 4
log "return to Booth"
adb shell am start -n app.booth/.ui.MainActivity >/dev/null
sleep 2
$U dump | grep -E "RECORDING|Vocal . ·" | sed 's/^/      /'
log "rotate to landscape while recording"
adb shell settings put system user_rotation 1
sleep 3
$U shot "$OUT/c-landscape-recording.png" >/dev/null
$U dump | grep -E "RECORDING|Vocal . ·" | sed 's/^/      /'
log "rotate back to portrait"
adb shell settings put system user_rotation 0
sleep 3
log "press Stop"
$U tap "Stop recording"
sleep 3
$U shot "$OUT/d-after.png" >/dev/null
adb logcat -d -s BoothEngine BoothStudio BoothService AndroidRuntime:E | grep -v "^-----" | tail -15
PROJ=$(adb shell ls -t /sdcard/Android/data/app.booth/files/projects/ | head -1 | tr -d '\r')
rm -rf "$OUT/project"
adb pull "/sdcard/Android/data/app.booth/files/projects/$PROJ" "$OUT/project" >/dev/null
log "pulled project $PROJ -> $OUT/project"
ls -la "$OUT/project/audio" | sed 's/^/      /'

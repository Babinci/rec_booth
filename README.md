# rec_booth

An Android app for recording rap and vocals over a beat. It does one thing that most phone DAWs get wrong:
**the beat keeps playing and the take keeps recording when you switch to another app to read your lyrics.**

Native Kotlin and Jetpack Compose, Android 10+ (targets Android 14). No account, no ads, no analytics, and
**no network permission at all**. Your recordings stay on your phone until you export or share them.

**Status (1.16).** Recording over a beat on the phone's loudspeaker or wired headphones, takes, loops, comping and
exports are the settled part. **In testing:** recording to a beat played on a Bluetooth speaker or headphones (the
app measures the delay through the take and places it for you), and **Mic + Phone** (recording what another app
plays as its own track, with a click test for the output's delay). Both are checked against simulated links and on
an Android 14 emulator, not yet across real phones, headsets and players. Yours may differ: please send a device
report (see "Reporting your device").

## Features

- **Record over a beat in the background.** A foreground service keeps playback and the microphone running with
  the screen off or another app in front. A notification shows the timer and a **Stop & save take** button.
- **Import a beat** as WAV, MP3, M4A, FLAC or OGG, through the system file picker (cloud drives included).
- **Multitrack editing.** Move, trim, split, nudge (±10 ms), move takes between tracks, merge tracks, and undo/redo
  everything. Projects save automatically after every change.
- **Loop a part to rehearse it**, snapped to beat or bar if you like.
- **Record passes**: sing the looped part again and again; every lap becomes its own take.
- **Take list**: compare overlapping takes by ear on the same phrase, then pick one.
- **Comp**: swipe across a take's lane to use that phrase from it, phrase by phrase, with crossfaded joins.
- **Latency handling**: takes are placed using the audio hardware's own timestamps; there is also a 6-second
  automatic measurement and a manual offset, remembered per microphone and output pair.
- **Bluetooth (in testing)**: with the beat on a Bluetooth speaker or headphones, each take is lined up by the beat
  it heard, or by the delay the headphones report plus a short headphone click test. Every such take gets a small
  `.bt.json` file next to it that says how it was placed.
- **Mic + Phone (in testing)**: under **What do you record?** on the main screen, choose Voice, Voice + music or
  Music. "Voice + music" records what the phone plays as its own track next to the microphone (Android's playback
  capture, audio only). Some players do not allow capture; the app then shows a short hint.
- **Practice diary**: each session (project name, length, passes, output) is noted on the phone, never audio.
- **USB microphones** (class-compliant), with an input strip that shows the device Android actually picked.
- **Exports** to a REAPER project, [DAWproject](https://github.com/bitwig/dawproject), stems, or a WAV/M4A mix.

## Build

You need JDK 17 and the Android SDK (platform 34, build-tools 34).

```bash
git clone https://github.com/Babinci/rec_booth.git && cd rec_booth
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk     # or put sdk.dir=... in local.properties

./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # JVM tests: audio/edit/export core, plus the UI driven by touch (Robolectric)
./gradlew assembleRelease        # minified; see "Signing" below
```

The Bluetooth time map (`audio/DelayMap.kt`) and the path search in `BleedAlign` also have Lean 4 proofs in
`formal/`, with property tests that mirror them and a Kotlin-against-Lean cross-check; see `formal/README.md`.

Install on a phone with USB debugging on:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On first Record, Android asks for the microphone, then for notifications. Allow both: the notification is what lets
you see and stop a recording from any app.

### Signing

The release build is signed with the debug key so it builds out of the box. Before you distribute an APK, add
your own `signingConfig` in `app/build.gradle.kts`. `tools/release_check.sh` checks a release APK: its signer
(optional, via `EXPECTED_SIGNER`), alignment, package and version, and that it has no `INTERNET` permission.

## Using it

1. **New project**, then **Import a beat**.
2. Plug in a USB microphone if you have one. The strip at the top names the input in use and shows its level. Tap
   it to choose an input or switch headphone monitoring on.
3. Tap the vocal track to arm it (its red dot lights up), tap where the take should start, and press Record.
   Switch to your lyrics.
4. Come back, or use **Stop & save take** in the notification. Tap a clip to select it; drag to move it (also onto
   another track), drag the edge grips to trim, **Split** at the playhead, **±10 ms** to nudge.
5. **Export** (top right), then **Save to…** or **Share…**.

### Loop and record passes

Tap **Loop** under the clock (or ⋮ → *Edit loop…*), then **Mark on ruler** and drag across the ruler. You can also
use a selected clip's edges, set start and end at the playhead, or type exact times (`0:14.250`). Play goes round
the loop until you stop. A 2 ms fade at the seam stops clicks; it is only in playback, never in recordings or exports.

In the loop editor, **Record passes** records round the loop. Each lap becomes *Take 3.1, 3.2, …*; the newest
complete lap is the one you hear, and a lap you stopped part-way is kept as a partial take.

### Choosing and comping takes

Where clips overlap on a track, **the newest one is what you hear**. Older audio is never cut. It stays
underneath, marked by a thin bar, and crossfades with the newer take (3–50 ms, set per project).

- **Takes (n)** in the clip toolbar lists every take at that moment. **Listen** loops the phrase with that take on
  top; **Use** makes it the one you hear.
- **Edit comp** shows the takes as lanes. Swipe along a lane across the phrase you want, and that phrase is heard
  from that take. Each swipe is one undo step. Choices follow the audio when you trim, split or move takes.

## What the exports contain

| Export | Contents |
|---|---|
| REAPER `.zip` | `.rpp` and `audio/` with relative paths: tracks, names, colours, clip positions, trims and splits, volume, mute, solo, tempo. Overlapping takes are laid out as you hear them, with the other takes available as REAPER item takes. Comps become one item per phrase. |
| `.dawproject` | The same content in the open DAWproject format; every overlapping take also gets its own muted track. |
| Stems `.zip` | One 24-bit WAV per track, all starting at 0:00 and equally long, with edits applied. |
| Mix `.wav` / `.m4a` | Stereo, what you hear, turned down just enough if it would clip. |

rec_booth has no effects, pan or automation, so nothing of that kind is lost. Vocals are exported as recorded:
48 kHz, 24-bit, mono.

## Limits

- **Monitoring latency is not zero.** Software monitoring goes through Android (tens of ms, far more on
  Bluetooth). If your microphone has a headphone jack with direct monitoring, use that.
- **USB microphones must be class-compliant.** Android decides the routing; the input strip shows the result.
- The app asks for Android's unprocessed audio source and falls back to the next cleanest one. It adds no
  processing of its own.
- A call, an alarm or unplugging the mic stops the take and saves it up to that point. If the app is killed
  mid-take, the audio is recovered on next open, with a note that its position is approximate.
- All projects are 48 kHz; beats are converted on import. One mono input at a time. No MIDI, effects or pan.
- Uninstalling the app deletes its projects. Export what you want to keep.

## Testing

`./gradlew testDebugUnitTest` runs the JVM suite: WAV I/O and crash recovery, resampler, edits and undo, mixer,
overlapping takes and crossfades, loops, record passes, comps, all exports, latency measurement, project-format
migration, and the real UI driven by touch under Robolectric.

GitHub Actions (`.github/workflows/ci.yml`) runs the same suite and builds the release APK on every push and pull
request. It fails if the APK asks for network access, and it keeps the APK as a download.

`tools/` has the end-to-end scripts used on an Android 14 emulator started with `QEMU_AUDIO_DRV=wav`:
`e2e_background.sh` (record, switch apps, rotate, return), `e2e_loop.sh`, `e2e_takes.sh`, `e2e_passes.sh`,
`e2e_comp.sh` and `e2e_bluetooth.sh` (a simulated Bluetooth link with known delay jumps, fed in as the emulator's
microphone; the fixture comes from `BtSimFixture` in the unit tests). There are also helpers to make a test beat (`make_test_beat.py`), check that a captured take has
no gaps (`null_test.py`, `match_bursts.py`), and render a REAPER export to compare against the app's mix
(`reaper_render.py`). Run them with `uv run python tools/<script>.py`. Source `tools/env.sh` first.

Verified so far: background recording with no lost samples on the emulator; REAPER 7 renders of the export match
the app's mix to below −75 dB; DAWproject files validate against the official XSDs; summed stems match the mix.
**Not yet verified on many real phones:** beat/vocal sync on real hardware, USB microphones, Bluetooth, and long
sessions with the screen locked. Reports and PRs welcome.

## Layout

```
app/src/main/java/app/booth/
  audio/    engine (AudioTrack/AudioRecord), mixer, WAV I/O, resampler, peaks, beat import, latency measurement
  model/    project data and pure edit operations (undoable)
  data/     project storage (atomic saves), settings
  export/   REAPER, DAWproject, stems, mix, M4A
  ui/       Compose screens, timeline canvas and gestures
  Studio.kt             app-scoped session shared by UI and service
  TransportService.kt   foreground service + notification
tools/      emulator end-to-end scripts and audio check helpers
```

## Phone and computer: what runs where

rec_booth does the part that has to happen on the phone: playing the beat, recording the take, putting it in the
right place, and exporting a project. It does no AI processing and sends nothing anywhere. Cleaning up a phone
vocal (beat bleed from a speaker, room echo, noise) needs far more compute than a phone has, so that runs on a
computer, on the exported REAPER project, with the companion tool
[vocal-prep](https://github.com/Babinci/vocal-prep).

## Reporting your device

Latency differs a lot between phones and between wired, Bluetooth and USB audio. If takes land early or late on
your setup, please open an issue with your phone, the output (wired, Bluetooth, USB), the offset that sounded right,
and for Bluetooth the `.bt.json` file written next to the take. No code needed.

## Open source, contributions welcome

Apache-2.0. The easiest way to help is a device report (above). Code is welcome too: the issues marked
`good first issue` are a good start, and the unit tests run with `./gradlew testDebugUnitTest`.

## License

Apache License 2.0, see [LICENSE](LICENSE). Dependencies are AndroidX, Jetpack Compose and Kotlin libraries (Apache 2.0);
tests use JUnit 4 (EPL 1.0) and Robolectric (MIT). No third-party audio, samples or model weights are included.

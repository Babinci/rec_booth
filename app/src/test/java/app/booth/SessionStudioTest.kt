package app.booth

import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import app.booth.audio.CaptureWatch
import app.booth.audio.OutputStatus
import app.booth.audio.SampleFormat
import app.booth.model.formatTime
import app.booth.audio.PlaybackCapture
import app.booth.audio.ReportedDelay
import app.booth.audio.SourceCache
import app.booth.audio.StopReason
import app.booth.audio.TakeAligner
import app.booth.audio.TakeResult
import app.booth.audio.TimingQuality
import app.booth.audio.Wav
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.export.Exporters
import app.booth.audio.Calibration
import app.booth.export.dirSink
import app.booth.model.Edits
import app.booth.model.PendingTake
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * 1.13, a session in the real Studio (Robolectric): the microphone recorded next to what the phone played. The two
 * files are written by the simulator the way the two recorders would have left them, and the session is finished the
 * way the engine finishes one. Android's capture itself is checked on the emulator (tools/e2e_capture.sh).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionStudioTest {
    private val app get() = ApplicationProvider.getApplicationContext<BoothApp>()
    private val studio get() = app.studio
    private val speaker = OutputStatus("Phone speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, isSpeaker = true)
    private val wired = OutputStatus("Wired headphones", AudioDeviceInfo.TYPE_WIRED_HEADPHONES, isSpeaker = false)
    private lateinit var audio: File
    private lateinit var store: ProjectStore

    private fun open(name: String = "Practice") {
        store = ProjectStore(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects"))
        val p = store.create(name)
        audio = store.audioDir(p.id)
        assertTrue(studio.openProject(p.id))
        studio.alert.value = null
    }

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    /**
     * One session: [phone] is what the phone played (null: the capture stayed at exact zero), [mic] the microphone's
     * recording, which began [nominal] frames after the capture did.
     */
    private fun session(mode: Sources, phone: FloatArray?, phoneFrames: Int, mic: FloatArray, nominal: Long, out: OutputStatus, blockedMs: Long = 0, reason: StopReason = StopReason.USER) {
        studio.setSources(mode)
        val (s, err) = studio.prepareSession()
        assertNull(err)
        s!!
        val stereo = FloatArray(phoneFrames * 2) { if (phone == null) 0f else phone[it / 2] * 0.8f }
        WavWriter(s.phoneFile, SAMPLE_RATE, 2, 16).use { it.write(stereo, 0, stereo.size) }
        WavWriter(s.micFile, SAMPLE_RATE, 1, 24).use { it.write(mic, 0, mic.size) }
        s.capResult = PlaybackCapture.Result(s.phoneFile, phoneFrames.toLong(), 2, if (phone == null) 0 else phoneFrames.toLong(), if (phone == null) -1 else 0, hardwareClock = false, paddedFrames = 0, revoked = false, error = null)
        if (blockedMs > 0) { s.watch.update(0, Long.MAX_VALUE, true, false); s.watch.update(2500, Long.MAX_VALUE, true, false); s.watch.update(2500 + blockedMs, Long.MAX_VALUE, true, false) }
        studio.session = s
        // the clock readings the engine makes through a session: steady here
        val readings = (0 until mic.size / (SAMPLE_RATE / 5)).map { ReportedDelay.Sample(it * (SAMPLE_RATE / 5L), (s.origin + nominal).toDouble()) }
        studio.onTakeFinished(TakeResult(s.micFile, mic.size.toLong(), s.origin + nominal, TimingQuality.ESTIMATED, 0.2, 0.0, 0, reason, null, out, false, readings))
        val until = System.currentTimeMillis() + 60_000
        while (studio.project.value?.pendingTake != null && System.currentTimeMillis() < until) { idle(); Thread.sleep(20) }
        idle()
        assertNull("session placed", studio.project.value?.pendingTake)
    }

    private fun track(name: String) = studio.project.value!!.tracks.first { it.name == name }
    private fun vocal() = studio.project.value!!.tracks.first { it.kind == TrackKind.VOCAL }

    @Test
    fun voiceAndPhoneAudioLandOnTwoTracksLinedUpByTheMusicTheMicrophoneHeardAndExportThatWay() {
        open()
        val seconds = 40
        val music = BtSim.beat(seconds.toDouble())
        val nominal = 3600L // the microphone began 75 ms after the capture
        val link = BtSim.Link(baseMs = 170.0, jumps = listOf(BtSim.Jump(21.7, 45.0)))
        val micFrames = seconds * SAMPLE_RATE - nominal.toInt()
        val mic = BtSim.record(micFrames, { f -> val t = nominal + f; if (t in music.indices) 0.8f * music[t.toInt()] else 0f }, BtSim.voice(micFrames.toDouble() / SAMPLE_RATE), link)
        session(Sources.BOTH, music, music.size, mic, nominal, speaker)

        val p = studio.project.value!!
        assertEquals("the phone track above the voice", listOf(PHONE_TRACK, "Vocal 1"), p.tracks.map { it.name })
        val phone = track(PHONE_TRACK).clips.single()
        assertEquals(0L, phone.start); assertEquals(music.size.toLong(), phone.length); assertEquals(2, phone.channels)
        assertEquals(SampleFormat.PCM16, Wav.readInfo(File(audio, phone.file)).format)
        val clips = vocal().clips
        assertEquals(2, clips.size)
        for (c in clips) {
            val mid = c.offset + c.length / 2
            val truth = nominal + mid - link.delayMs(mid.toDouble() / SAMPLE_RATE) * SAMPLE_RATE / 1000.0
            val placed = c.start + (mid - c.offset)
            assertTrue("placed ${(placed - truth) * 1000.0 / SAMPLE_RATE} ms off", abs(placed - truth) * 1000.0 / SAMPLE_RATE < 2.0)
        }
        assertEquals("Take 1 saved · ${formatTime(clips.sumOf { it.length })} · voice and phone audio on two tracks.\n\nthe music reaches the microphone 170 ms after the phone plays it, 1 jump of 45 ms, corrected.", studio.alert.value)
        studio.alert.value = null
        // one undo step takes both tracks' audio away again; the files stay
        studio.undo()
        assertTrue(track(PHONE_TRACK).clips.isEmpty() && vocal().clips.isEmpty())
        studio.redo()
        assertEquals(2, vocal().clips.size)
        // evidence next to the take, and the export says how the two were lined up
        val side = TakeAligner.sidecar(File(audio, clips[0].file)).readText()
        assertTrue(side, side.contains("\"method\":\"session-bleed\"") && side.contains("\"phoneFile\":\"Phone 1.wav\"") && side.contains("\"captureClock\":\"arrival\""))
        val out = File(audio.parentFile, "export").also { it.mkdirs() }
        SourceCache(audio).use { src -> Exporters.reaperFolder(studio.project.value!!, src, dirSink(out), TakeAligner.exportEvidence(studio.project.value!!, audio, "1.13")) { true } }
        val rpp = out.walkTopDown().first { it.extension == "rpp" }.readText()
        assertTrue(rpp.contains("NAME \"Phone\"") || rpp.contains("NAME Phone"))
        assertTrue(rpp.contains("Phone 1.wav") && rpp.contains(clips[0].file))
        val readme = out.walkTopDown().first { it.name.startsWith("README") }.readText()
        assertTrue(readme, readme.contains("Lined up with it by the music the microphone heard: the music reached the microphone 170 ms after the phone played it, 1 jump(s) up to 45 ms"))
        assertTrue(out.walkTopDown().any { it.name == clips[0].file + ".bt.json" })
        // a second session goes after the first, two seconds on
        val music2 = BtSim.beat(8.0, seed = 31)
        val mic2 = BtSim.record(music2.size, { f -> if (f in music2.indices) 0.8f * music2[f.toInt()] else 0f }, null, BtSim.Link(baseMs = 120.0))
        val before = studio.project.value!!.length
        session(Sources.BOTH, music2, music2.size, mic2, 0, speaker)
        val second = track(PHONE_TRACK).clips.maxBy { it.start }
        assertEquals(before + SESSION_GAP, second.start)
        val v2 = vocal().clips.maxBy { it.start }
        assertEquals("120 ms earlier than recorded (cut at the head)", second.start.toDouble(), (v2.start - (v2.offset - 0.120 * SAMPLE_RATE)), 96.0)
    }

    @Test
    fun withHeadphonesTheVoiceIsPlacedByTheClocksAndTheUsualDelayAndThatIsSaid() {
        open()
        val music = BtSim.beat(20.0)
        val nominal = 2400L
        val mic = BtSim.record(20 * SAMPLE_RATE - 2400, { 0f }, BtSim.voice(20.0), BtSim.Link())
        session(Sources.BOTH, music, music.size, mic, nominal, wired)
        val c = vocal().clips.single()
        // 65 ms earlier than the clocks say: frame 0 of the take would sit at 2400 − 3120 < 0, so its head is left out
        assertEquals(0L, c.start)
        assertEquals(3120L - 2400L, c.offset)
        assertEquals(1, track(PHONE_TRACK).clips.size)
        val msg = studio.alert.value!!
        assertTrue(msg, msg.contains("could not be heard in the microphone") && msg.contains("65 ms, not measured on this device") && msg.contains("±25 ms"))
        val side = TakeAligner.sidecar(File(audio, c.file)).readText()
        assertTrue(side, side.contains("\"method\":\"session-clocks\"") && side.contains("\"lagMs\":\"65\"") && side.contains("\"lagSource\":\"assumed\""))
        val readme = TakeAligner.exportEvidence(studio.project.value!!, audio, "1.13").lines.joinToString("\n")
        assertTrue(readme, readme.contains("could NOT be heard in the microphone (headphones)") && readme.contains("ASSUMED output delay of 65 ms"))
    }

    @Test
    fun afterTheClickTestHeadphoneSessionsUseTheMeasuredDelayAndSaySo() {
        open()
        val route = studio.routeKey(wired)
        // the click test's two recordings, as the two recorders leave them: clicks 0.7 s into the capture, the
        // microphone began 50 ms after the capture and hears each click 83 ms after the capture holds it
        val dir = File(app.cacheDir, "capcal-test").also { it.mkdirs() }
        val t = Calibration.template()
        val at = 33_600; val micStart = 2400; val lag = 3984
        val cap = FloatArray((at + Calibration.TOTAL.toInt() + 24_000) * 2)
        val mic = FloatArray(at + Calibration.TOTAL.toInt() + 24_000) { ((it * 7919) % 101 - 50) / 50f * 0.003f }
        for (k in 0 until Calibration.CLICKS) for (i in t.indices) {
            val f = at + Calibration.clickPosition(k).toInt() + i
            cap[f * 2] = t[i]; cap[f * 2 + 1] = t[i]
            mic[f + lag - micStart] += t[i] * 0.1f
        }
        val phoneFile = File(dir, "phone.wav"); val micFile = File(dir, "mic.wav")
        WavWriter(phoneFile, SAMPLE_RATE, 2, 16).use { it.write(cap, 0, cap.size) }
        WavWriter(micFile, SAMPLE_RATE, 1, 24).use { it.write(mic, 0, mic.size) }
        val r = studio.measureCaptureLag(phoneFile, micFile, micStart.toLong(), 0, revoked = false)
        assertTrue(r.message, r.ok)
        assertEquals(83.0, r.lagMs, 0.1)
        assertEquals(Calibration.CLICKS, r.detected)
        assertFalse(studio.measureCaptureLag(phoneFile, micFile, micStart.toLong(), 0, revoked = true).ok)

        // before: assumed
        assertEquals("65 ms, assumed: not measured on this phone", studio.captureLagLine(route))
        studio.settings.setCaptureLag(route, r.lagMs.toFloat(), "click", System.currentTimeMillis())
        assertEquals("83 ms, measured by the click test today", studio.captureLagLine(route))
        // a headphone session now sits 83 ms earlier than the clocks say, not 65
        val music = BtSim.beat(20.0)
        val nominal = 9600L
        val take = BtSim.record(20 * SAMPLE_RATE - 9600, { 0f }, BtSim.voice(20.0), BtSim.Link())
        session(Sources.BOTH, music, music.size, take, nominal, wired)
        val c = vocal().clips.single()
        assertEquals(9600L - 3984L, c.start); assertEquals(0L, c.offset)
        val msg = studio.alert.value!!
        assertTrue(msg, msg.contains("the delay of this output measured by the click test today (83 ms)") && !msg.contains("not measured"))
        val side = TakeAligner.sidecar(File(audio, c.file)).readText()
        assertTrue(side, side.contains("\"lagMs\":\"83\"") && side.contains("\"lagSource\":\"click\"") && side.contains("\"lagAgeDays\":\"0\""))
        val readme = TakeAligner.exportEvidence(studio.project.value!!, audio, "1.14").lines.joinToString("\n")
        assertTrue(readme, readme.contains("the delay of this output MEASURED by the click test the same day: 83 ms") && !readme.contains("ASSUMED"))
        // forgetting it brings the assumption back
        studio.settings.clearCaptureLag(route)
        assertEquals("65 ms, assumed: not measured on this phone", studio.captureLagLine(route))
    }

    @Test
    fun aSessionThatHeardItsMusicTeachesTheDelayOfThatOutputForOneThatDoesNot() {
        open()
        val bt = OutputStatus("Kitchen speaker", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, isSpeaker = false, isBluetooth = true)
        val route = studio.routeKey(bt)
        assertEquals("assumed", studio.settings.captureLag(route).source)
        val music = BtSim.beat(30.0)
        val heard = BtSim.record(music.size, { f -> if (f in music.indices) 0.8f * music[f.toInt()] else 0f }, BtSim.voice(30.0), BtSim.Link(baseMs = 243.0))
        session(Sources.BOTH, music, music.size, heard, 0, bt)
        val learned = studio.settings.captureLag(route)
        assertEquals("take", learned.source); assertEquals(243f, learned.ms, 1.5f)
        studio.alert.value = null
        // the next session on that output, too quiet to be heard: placed by what was measured, and said
        val quiet = BtSim.record(music.size, { 0f }, BtSim.voice(30.0), BtSim.Link())
        session(Sources.BOTH, music, music.size, quiet, 0, bt)
        val msg = studio.alert.value!!
        assertTrue(msg, msg.contains("measured in a session today where the music was heard (243 ms)"))
        // a click test for the output is not overwritten by what a later session hears
        studio.settings.setCaptureLag(route, 200f, "click", System.currentTimeMillis())
        session(Sources.BOTH, music, music.size, heard, 0, bt)
        assertEquals("click", studio.settings.captureLag(route).source)
        studio.settings.clearCaptureLag(route)
    }

    @Test
    fun aPlayerThatForbidsCaptureLosesNothingSilently() {
        open()
        // loudspeaker: the capture stayed at exact zero while a player played; the microphone has voice and music together
        val music = BtSim.beat(12.0)
        val mic = BtSim.record(music.size, { f -> if (f in music.indices) music[f.toInt()] else 0f }, BtSim.voice(12.0), BtSim.Link())
        session(Sources.BOTH, null, music.size, mic, 0, speaker, blockedMs = 9000)
        assertTrue("no empty phone clip", track(PHONE_TRACK).clips.isEmpty())
        assertFalse("the all-zero file is not kept", File(audio, "Phone 1.wav").exists())
        val c = vocal().clips.single()
        assertEquals(0L, c.start); assertEquals(music.size.toLong(), c.length)
        var msg = studio.alert.value!!
        assertTrue(msg, msg.contains("No phone audio was recorded") && msg.contains("does not let other apps record it") && msg.contains("holds voice and music together") && msg.contains("Playlist"))
        val readme = TakeAligner.exportEvidence(studio.project.value!!, audio, "1.13").lines.joinToString("\n")
        assertTrue(readme, readme.contains("NO phone audio was recorded") && readme.contains("does not allow recording"))
        // headphones: said plainly that the beat is in neither recording
        studio.alert.value = null
        session(Sources.BOTH, null, music.size, mic, 0, wired, blockedMs = 9000)
        msg = studio.alert.value!!
        assertTrue(msg, msg.contains("With headphones the beat is not in the microphone recording either"))
        // while it records, the warning names the situation
        val st = PhoneStatus(CaptureWatch.State.BLOCKED, 0f, headphones = true, bluetooth = false, mic = true)
        assertTrue(studio.blockedText(st, short = false).startsWith("The beat is NOT being recorded"))
        assertTrue(studio.blockedText(st.copy(headphones = false), short = false).contains("still recording voice and music together"))
    }

    @Test
    fun phoneOnlyKeepsThePhoneAudioAndNotTheMicrophone() {
        open()
        val music = BtSim.beat(6.0)
        session(Sources.PHONE, music, music.size, FloatArray(music.size), 0, speaker)
        val p = studio.project.value!!
        assertEquals(listOf(PHONE_TRACK), p.tracks.map { it.name })
        assertEquals(music.size.toLong(), track(PHONE_TRACK).clips.single().length)
        assertEquals("only the phone file is left", listOf("Phone 1.wav"), audio.listFiles()!!.filter { it.extension == "wav" }.map { it.name })
        // nothing played at all: nothing is added, and it is said
        session(Sources.PHONE, null, music.size, FloatArray(music.size), 0, speaker)
        assertEquals(1, track(PHONE_TRACK).clips.size)
        assertTrue(studio.alert.value!!.contains("No phone audio was recorded. Nothing was playing"))
        studio.setSources(Sources.MIC)
    }

    @Test
    fun aSessionCutShortByACrashIsRecoveredOnBothTracks() {
        open("Crash")
        studio.setSources(Sources.BOTH)
        val (s, _) = studio.prepareSession()
        s!!
        val id = studio.project.value!!.id
        val saved = store.load(id)!!
        assertEquals("the intent to record both files is on disk before anything is recorded", s.phoneFile.name, saved.pendingTake?.playbackFile)
        val n = 3 * SAMPLE_RATE
        WavWriter(s.phoneFile, SAMPLE_RATE, 2, 16).use { it.write(FloatArray(n * 2) { 0.1f }, 0, n * 2) }
        WavWriter(s.micFile, SAMPLE_RATE, 1, 24).use { it.write(FloatArray(n) { 0.1f }, 0, n) }
        // both writers died between checkpoints: the headers say nothing was written
        for (f in listOf(s.phoneFile, s.micFile)) RandomAccessFile(f, "rw").use { r -> r.seek(40); r.write(byteArrayOf(0, 0, 0, 0)) }
        val (rec, msg) = store.recoverPendingTake(saved)!!
        assertNull(rec.pendingTake)
        assertTrue(msg, msg.contains("Recovered an interrupted session") && msg.contains("not lined up"))
        val phone = rec.tracks.first { it.name == PHONE_TRACK }.clips.single()
        assertEquals(n.toLong(), phone.length); assertEquals(2, phone.channels)
        assertEquals(n.toLong(), rec.tracks.first { it.kind == TrackKind.VOCAL }.clips.single().length)
        assertNull(store.recoverPendingTake(store.load(id)!!))
        // phone only: the one pending file is the stereo one
        val p2 = store.create("Crash 2")
        val (q, t) = Edits.addTrack(p2, PHONE_TRACK, TrackKind.BEAT, false)
        val f = File(store.audioDir(p2.id), "Phone 1.wav")
        WavWriter(f, SAMPLE_RATE, 2, 16).use { it.write(FloatArray(n * 2) { 0.1f }, 0, n * 2) }
        val (rec2, _) = store.recoverPendingTake(q.copy(pendingTake = PendingTake("Phone 1.wav", t.id, "Phone 1", 0)))!!
        assertEquals(2, rec2.tracks[0].clips.single().channels)
        studio.session = null
        studio.setSources(Sources.MIC)
    }

    @Test
    fun aCaptureEndedByAndroidStillSavesWhatWasRecorded() {
        open()
        val music = BtSim.beat(10.0)
        val mic = BtSim.record(music.size, { f -> if (f in music.indices) 0.8f * music[f.toInt()] else 0f }, null, BtSim.Link(baseMs = 140.0))
        studio.setSources(Sources.BOTH)
        val (s, _) = studio.prepareSession()
        s!!.revoked = true
        studio.session = null
        // same path as session(), with the revoked flag set beforehand
        val stereo = FloatArray(music.size * 2) { music[it / 2] * 0.8f }
        WavWriter(s.phoneFile, SAMPLE_RATE, 2, 16).use { it.write(stereo, 0, stereo.size) }
        WavWriter(s.micFile, SAMPLE_RATE, 1, 24).use { it.write(mic, 0, mic.size) }
        s.capResult = PlaybackCapture.Result(s.phoneFile, music.size.toLong(), 2, music.size.toLong(), 0, false, 0, revoked = true, error = null)
        studio.session = s
        studio.onTakeFinished(TakeResult(s.micFile, mic.size.toLong(), 0, TimingQuality.ESTIMATED, 0.2, 0.0, 0, StopReason.USER, null, speaker, false))
        val until = System.currentTimeMillis() + 60_000
        while (studio.project.value?.pendingTake != null && System.currentTimeMillis() < until) { idle(); Thread.sleep(20) }
        idle()
        assertEquals(1, track(PHONE_TRACK).clips.size)
        assertEquals(1, vocal().clips.size)
        assertNotNull(studio.alert.value)
        assertTrue(studio.alert.value!!, studio.alert.value!!.contains("Android ended the capture of phone audio"))
        studio.setSources(Sources.MIC)
    }
}

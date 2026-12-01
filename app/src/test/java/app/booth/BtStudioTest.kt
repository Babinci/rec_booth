package app.booth

import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import app.booth.audio.BleedAlign
import app.booth.audio.OutputStatus
import app.booth.audio.StopReason
import app.booth.audio.TakeAligner
import app.booth.audio.ReportedDelay
import app.booth.audio.SourceCache
import app.booth.export.Exporters
import app.booth.export.dirSink
import app.booth.audio.TakeResult
import app.booth.audio.TimingQuality
import app.booth.audio.Wav
import app.booth.audio.WavWriter
import app.booth.data.EtudeLog
import app.booth.data.Etude
import app.booth.data.EtudeBt
import app.booth.data.ProjectStore
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.LoopRegion
import app.booth.model.PassSession
import app.booth.model.PendingTake
import app.booth.model.Project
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
import kotlin.math.abs

/**
 * 1.8, the whole path in the real Studio (Robolectric): a take "recorded" by the simulated Bluetooth speaker is
 * finished the way the engine finishes one, and must land on the beat and be noted in the practice diary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BtStudioTest {
    private val app get() = ApplicationProvider.getApplicationContext<BoothApp>()
    private val studio get() = app.studio
    private val bt = OutputStatus("JBL Flip 5 (Bluetooth)", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, isSpeaker = false, isBluetooth = true)
    private val wired = OutputStatus("Wired headphones", AudioDeviceInfo.TYPE_WIRED_HEADPHONES, isSpeaker = false)

    private lateinit var beat: FloatArray
    private lateinit var audio: File

    /** A project called "Demo session" with a 40 s beat and an armed, empty vocal track, open in the studio. */
    private fun open(): Project {
        val store = ProjectStore(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects"))
        var p = store.create("Demo session")
        audio = store.audioDir(p.id)
        beat = BtSim.beat(40.0)
        WavWriter(File(audio, "beat.wav"), SAMPLE_RATE, 1, 24).use { it.write(beat, 0, beat.size) }
        val (a, bt) = Edits.addTrack(p, "Beat", TrackKind.BEAT, arm = false)
        val (b, _) = Edits.addTrack(a, "Vocal 1", TrackKind.VOCAL, arm = true)
        p = Edits.addClip(b, bt.id, Clip("beat", "beat.wav", "beat", 0, 0, beat.size.toLong(), beat.size.toLong(), 1))
        store.save(p)
        assertTrue(studio.openProject(p.id))
        return studio.project.value!!
    }

    /** What the engine hands over when a take ends: the file is the simulated microphone signal. */
    private fun finish(name: String, mic: FloatArray, nominalStart: Long, out: OutputStatus, passes: PassSession? = null, reported: List<ReportedDelay.Sample> = emptyList()) {
        val p = studio.project.value!!
        val file = File(audio, "$name.wav")
        WavWriter(file, SAMPLE_RATE, 1, 24).use { it.write(mic, 0, mic.size) }
        val vocal = p.tracks.first { it.kind == TrackKind.VOCAL }
        studio.project.value = p.copy(takeCounter = p.takeCounter + 1, pendingTake = PendingTake(file.name, vocal.id, name, nominalStart, passes))
        studio.onTakeFinished(TakeResult(file, mic.size.toLong(), nominalStart, TimingQuality.MEASURED, 0.2, 0.0, 0, StopReason.USER, null, out, false, reported))
        val until = System.currentTimeMillis() + 60_000
        while (studio.project.value?.pendingTake != null && System.currentTimeMillis() < until) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20) }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull("take placed", studio.project.value?.pendingTake)
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!cond() && System.currentTimeMillis() < until) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20) }
        assertTrue(what, cond())
    }

    private fun vocalClips() = studio.project.value!!.tracks.first { it.kind == TrackKind.VOCAL }.clips

    @Test
    fun aTakeOverABluetoothSpeakerLandsOnTheBeatAndIsNotedAsAnEtude() {
        open()
        // recording starts 5 s into the beat (the engine says so); the link: 190 ms, +40 ms at 12.4 s into the take
        val nominal = 5L * SAMPLE_RATE
        val frames = 30 * SAMPLE_RATE
        val link = BtSim.Link(baseMs = 190.0, jumps = listOf(BtSim.Jump(12.4, 40.0)))
        val mic = BtSim.record(frames, { f -> val t = nominal + f; if (t in beat.indices) beat[t.toInt()] else 0f }, BtSim.voice(30.0), link)
        // a manual offset for this route must not be added on top of a measured delay
        studio.settings.setOffsetMs(studio.routeKey(), 77f)
        finish("Take 1", mic, nominal, bt)

        val clips = vocalClips()
        assertEquals(2, clips.size)
        // take frame f belongs at nominal + f − delay(f): check both stretches against the simulator's truth
        for (c in clips) {
            val mid = c.offset + c.length / 2
            val truth = nominal + mid - link.delayMs(mid.toDouble() / SAMPLE_RATE) * SAMPLE_RATE / 1000.0
            val placed = c.start + (mid - c.offset)
            assertTrue("placed ${(placed - truth) * 1000.0 / SAMPLE_RATE} ms off", abs(placed - truth) * 1000.0 / SAMPLE_RATE < 2.0)
            assertEquals(mic.size.toLong(), c.sourceFrames)
        }
        // the stretches follow each other without playing on top of one another; the cut is near the jump
        assertTrue(clips[0].end <= clips[1].start)
        assertEquals(12.4, clips[1].offset.toDouble() / SAMPLE_RATE, 0.6)
        // one undo step for the whole take
        studio.undo()
        assertEquals(0, vocalClips().size)
        studio.redo()
        assertEquals(2, vocalClips().size)
        // told simply, and kept next to the take
        // the link jumped: said in a dialog, so it is not missed
        assertEquals("Take 1 saved (0:29.9).\n\nBluetooth delay 190 ms, 1 jump of 40 ms, corrected.", studio.alert.value)
        studio.alert.value = null
        assertEquals("Bluetooth delay 190 ms, 1 jump of 40 ms, corrected", studio.lastBluetooth.value)
        val side = TakeAligner.sidecar(File(audio, "Take 1.wav")).readText()
        assertTrue(side, side.contains("\"heard\":true") && side.contains("\"jumps\":1") && side.contains("JUMP"))
        // the recording itself is untouched
        assertEquals(mic.size.toLong(), Wav.readInfo(File(audio, "Take 1.wav")).frames)

        // the REAPER export carries the delay map: one item per stretch, each at its own place, and says what was measured
        val out = File(audio.parentFile, "export").also { it.mkdirs() }
        val now = studio.project.value!!
        SourceCache(audio).use { sc ->
            Exporters.reaperFolder(now, sc, dirSink(out), TakeAligner.exportEvidence(now, audio, "1.10")) { true }
        }
        val rpp = File(out, "Demo session.rpp").readText()
        val vocalPart = rpp.substring(rpp.indexOf("NAME \"Vocal 1\""))
        val positions = Regex("POSITION ([0-9.]+)").findAll(vocalPart).map { it.groupValues[1].toDouble() }.toList()
        val soffs = Regex("SOFFS ([0-9.]+)").findAll(vocalPart).map { it.groupValues[1].toDouble() }.toList()
        assertEquals(2, positions.size)
        for ((i, c) in clips.withIndex()) {
            assertEquals(c.start.toDouble() / SAMPLE_RATE, positions[i], 1e-6)
            assertEquals(c.offset.toDouble() / SAMPLE_RATE, soffs[i], 1e-6)
        }
        // the two items sit 40 ms further apart on the timeline than in the file: the jump, in the export
        assertEquals(0.040, (soffs[1] - soffs[0]) - (positions[1] - positions[0]), 0.004)
        val readme = File(out, "README.txt").readText()
        assertTrue(readme, readme.contains("rec_booth 1.10") && readme.contains("Vocal 1 / Take 1.wav: output") && readme.contains("lined up by the beat heard in it: delay 190 ms") && readme.contains("1 jump(s) up to 40 ms") && readme.contains("2 item(s)"))
        assertTrue(File(out, "Media/Take 1.wav.bt.json").readText().contains("\"app\":"))

        // the etude is in the diary on the phone
        waitFor("etude noted") { studio.etudes.all().size == 1 }
        val e = studio.etudes.all().single()
        assertEquals("Demo session", e.beat); assertEquals("take", e.mode); assertEquals("bt", e.route)
        assertEquals(30_000L, e.durationMs); assertEquals(0, e.passes)
        assertEquals(true, e.bt?.aligned); assertEquals(1, e.bt?.jumps); assertEquals(190.0, e.bt!!.latencyMs!!, 2.0)
        studio.closeProject()
    }

    @Test
    fun passesOverBluetoothAreCutWhereTheBeatReallyWrapped() {
        val p0 = open()
        val a = 4L * SAMPLE_RATE; val b = 9L * SAMPLE_RATE; val l = b - a
        studio.project.value = p0.copy(loopRegion = LoopRegion(a, b), loopEnabled = true)
        val session = PassSession("sess", a, b)
        // the session starts at A (the engine's clock says the first sample was captured 10 ms before A) and runs 3.4 laps
        val nominal = a - 480
        val frames = (3.4 * l).toInt()
        val link = BtSim.Link(baseMs = 240.0, jumps = listOf(BtSim.Jump(7.5, 50.0)))
        val sent = { f: Long -> val u = nominal + f; if (u < a) 0f else beat[(a + Math.floorMod(u - a, l)).toInt()] }
        val mic = BtSim.record(frames, sent, BtSim.voice(frames.toDouble() / SAMPLE_RATE), link)
        finish("Take 1", mic, nominal, bt, session)

        val laps = vocalClips().sortedBy { it.passIndex }
        assertEquals(listOf(1, 2, 3, 4), laps.map { it.passIndex })
        // every lap starts in the file where its beat started in the microphone: lap k began at A + k·L on the beat's
        // clock, which the mic heard delay(t) later. The jump (7.5 s) falls early in lap 2, so that lap is lined up
        // by its larger part, the one after the jump.
        for (c in laps.drop(1)) {
            val k = c.passIndex!! - 1
            val sentAt = (a + k * l - nominal).toDouble() // file frame at which the engine sent the lap's first frame
            val heardAt = sentAt + link.delayMs(sentAt / SAMPLE_RATE + 2.6) * SAMPLE_RATE / 1000.0
            assertEquals(a, c.start)
            assertTrue("lap ${c.passIndex} cut ${(c.offset - heardAt) * 1000.0 / SAMPLE_RATE} ms off", abs(c.offset - heardAt) * 1000.0 / SAMPLE_RATE < 3.0)
        }
        assertEquals(3, laps.count { it.length == l })
        assertTrue(studio.toast.value!!.text, studio.toast.value!!.text.startsWith("Take 1: 3 full passes · 1 partial · Bluetooth delay 240 ms, 1 jump of 50 ms"))
        // a jump inside a pass is worth a dialog: it says how that pass was treated
        assertTrue(studio.alert.value!!, studio.alert.value!!.contains("lined up by the larger part"))
        studio.alert.value = null
        waitFor("etude noted") { studio.etudes.all().any { it.mode == "passes" } }
        val e = studio.etudes.all().last { it.mode == "passes" }
        assertEquals(3, e.passes); assertEquals(1, e.partialPasses); assertEquals("bt", e.route)
        studio.closeProject()
    }

    /** What the engine reads off the hardware clocks five times a second: the output delay grows by [jumps] (s → ms). */
    private fun readings(nominal: Long, seconds: Double, jumps: List<Pair<Double, Double>>): List<ReportedDelay.Sample> {
        val rnd = java.util.Random(5)
        return (1..(seconds * 5).toInt()).map { k ->
            val t = k / 5.0
            val late = jumps.filter { it.first <= t }.sumOf { it.second }
            ReportedDelay.Sample((t * SAMPLE_RATE).toLong(), nominal - late * SAMPLE_RATE / 1000 + rnd.nextGaussian() * 24)
        }
    }

    @Test
    fun bluetoothHeadphonesArePlacedByTheReportedDelayAndTheHeadphoneTest() {
        open()
        val voice = BtSim.voice(30.0) // no beat in the microphone at all: headphones
        val nominal = 3L * SAMPLE_RATE
        // not measured yet: the reported delay is still followed (a 40 ms jump at 12.4 s), and the message says what to do
        finish("Take 1", voice, nominal, bt, reported = readings(nominal, 30.0, listOf(12.4 to 40.0)))
        var clips = vocalClips()
        assertEquals(2, clips.size)
        assertEquals(nominal, clips[0].start); assertEquals(0L, clips[0].offset)
        assertEquals(12.4, clips[1].offset.toDouble() / SAMPLE_RATE, 0.25)
        // the second stretch sits 40 ms earlier on the timeline than a straight continuation would
        assertEquals(40.0, ((clips[0].start + clips[1].offset) - clips[1].start) * 1000.0 / SAMPLE_RATE, 2.0)
        var said = studio.alert.value!!
        assertTrue(said, said.contains("could not be heard in the take") && said.contains("treated as headphones") && said.contains("1 jump of 40 ms") && said.contains("has not been measured yet"))
        studio.alert.value = null
        val side = TakeAligner.sidecar(File(audio, "Take 1.wav")).readText()
        assertTrue(side, side.contains("\"method\":\"reported\"") && side.contains("\"reportedJumps\":1") && !side.contains("calMs"))
        assertTrue(TakeAligner.exportEvidence(studio.project.value!!, audio, "1.11").lines.any { it.contains("placed by the Bluetooth delay the phone reported, 1 jump(s) up to 40 ms followed") && it.contains("NOT measured") })

        // measured with the click test (clicks 180 ms late → offset −180 ms), a steady link: placed 180 ms earlier, one piece, a passing message
        studio.undo()
        studio.settings.setOffsetMs(studio.routeKey(), -180f)
        studio.settings.setCalibratedAt(studio.routeKey(), System.currentTimeMillis())
        finish("Take 2", voice, nominal, bt, reported = readings(nominal, 30.0, emptyList()))
        clips = vocalClips()
        assertEquals(1, clips.size)
        assertEquals((nominal - 180 * 48).toDouble(), clips[0].start.toDouble(), 30.0)
        assertNull(studio.alert.value)
        assertTrue(studio.toast.value!!.text, studio.toast.value!!.text.contains("Bluetooth headphones, reported delay steady, headphone test -180 ms"))
        assertTrue(TakeAligner.sidecar(File(audio, "Take 2.wav")).readText().contains("\"calMs\":\"-180\""))

        // the test is nine days old: said, in a dialog
        studio.undo()
        studio.settings.setCalibratedAt(studio.routeKey(), System.currentTimeMillis() - 9 * 86_400_000L)
        finish("Take 3", voice, nominal, bt, reported = readings(nominal, 30.0, emptyList()))
        said = studio.alert.value!!
        assertTrue(said, said.contains("9 days ago") && said.contains("over a week old"))
        studio.alert.value = null
        studio.closeProject()
    }

    @Test
    fun headphonesAndAnUnheardSpeakerKeepTheOldPlacement() {
        open()
        val voice = BtSim.voice(10.0)
        val nominal = 2L * SAMPLE_RATE
        val before = studio.etudes.all().size
        // wired headphones: not analysed at all; the engine's estimate plus the route's manual offset, as in 1.7
        studio.settings.setOffsetMs(studio.routeKey(), -12f)
        finish("Take 1", voice, nominal, wired)
        var c = vocalClips().single()
        assertEquals(nominal - 12 * 48, c.start); assertEquals(0L, c.offset); assertEquals(voice.size.toLong(), c.length)
        assertEquals("Take 1 saved · 0:10.0", studio.toast.value?.text)
        assertFalse(TakeAligner.sidecar(File(audio, "Take 1.wav")).exists())
        // Bluetooth, but the speaker cannot be heard in the take: same placement, and the message says so
        studio.undo()
        finish("Take 2", voice, nominal, bt)
        c = vocalClips().single()
        assertEquals(nominal - 12 * 48, c.start); assertEquals(voice.size.toLong(), c.length)
        assertTrue(studio.alert.value!!, studio.alert.value!!.contains("could not be heard in the take"))
        studio.alert.value = null
        assertTrue(TakeAligner.sidecar(File(audio, "Take 2.wav")).readText().contains("\"heard\":false"))
        // switched off: a Bluetooth take is not analysed either
        studio.undo()
        studio.settings.alignMode = "off"
        finish("Take 3", voice, nominal, bt)
        // …and the note next to it says why (1.10), so an export of it can say so too
        assertTrue(TakeAligner.sidecar(File(audio, "Take 3.wav")).readText().contains("switched off"))
        assertTrue(TakeAligner.exportEvidence(studio.project.value!!, audio, "1.10").lines.any { it.contains("Take 3.wav") && it.contains("NOT lined up (lining up is switched off") })
        studio.settings.alignMode = "bt"
        waitFor("three etudes") { studio.etudes.all().size == before + 3 }
        assertEquals(listOf("wired", "bt", "bt"), studio.etudes.all().takeLast(3).map { it.route })
        assertEquals(listOf(null, false, null), studio.etudes.all().takeLast(3).map { it.bt?.aligned }.let { listOf(it[0], it[1], null) })
        studio.closeProject()
    }
}

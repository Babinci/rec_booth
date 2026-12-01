package app.booth

import app.booth.audio.WavWriter
import app.booth.model.SAMPLE_RATE
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Writes the audio for tools/e2e_bluetooth.sh: `./gradlew testDebugUnitTest --tests app.booth.BtSimFixture
 * -Dbooth.btsim=DIR`. Skipped without the property.
 *
 * The emulator's microphone is fed from a file that starts at an unknown moment, so the beat is one second long and
 * repeats: wherever the take begins in the feed, the beat is there, at some delay inside the aligner's range. The
 * feed is what a microphone would record of that beat from a Bluetooth speaker that jumps at known moments, with a
 * synthetic voice on top. `truth.json` lists the jumps.
 */
class BtSimFixture {
    @Test
    fun writeEmulatorFixture() {
        val dir = System.getProperty("booth.btsim")?.let { File(it) }
        assumeTrue("set -Dbooth.btsim=DIR to write the fixture", dir != null)
        dir!!.mkdirs()
        val tile = BtSim.beat(1.0, bpm = 120.0, variation = false).copyOf(SAMPLE_RATE)
        val beat = FloatArray(90 * SAMPLE_RATE) { tile[it % SAMPLE_RATE] }
        WavWriter(File(dir, "beat.wav"), SAMPLE_RATE, 1, 24).use { it.write(beat, 0, beat.size) }

        val seconds = 342 // six rounds of the 57 s jump pattern: looped, the pattern carries on without a break
        val gaps = doubleArrayOf(7.0, 9.0, 11.0, 8.0, 10.0, 12.0)
        val sizes = doubleArrayOf(40.0, -25.0, 60.0, -35.0, 45.0, -85.0)
        val jumps = ArrayList<BtSim.Jump>()
        var t = 5.0; var i = 0
        // whole rounds of six jumps (they add up to zero), so the feed ends at the delay it began with and can be looped
        while (i < 36) { jumps += BtSim.Jump(t, sizes[i % sizes.size]); t += gaps[i % gaps.size]; i++ }
        val link = BtSim.Link(baseMs = 190.0, jumps = jumps)
        val frames = seconds * SAMPLE_RATE
        val mic = BtSim.record(frames, { f -> tile[Math.floorMod(f, SAMPLE_RATE.toLong()).toInt()] }, BtSim.voice(seconds.toDouble()), link, BtSim.Room(beatLevel = 0.4f, voiceLevel = 0.5f))
        WavWriter(File(dir, "mic.wav"), SAMPLE_RATE, 1, 16).use { it.write(mic, 0, frames) }
        File(dir, "truth.json").writeText(
            "{\"period\":1.0,\"feedSeconds\":$seconds,\"baseMs\":190.0,\"jumps\":[" + jumps.joinToString(",") { "[${it.atSec},${it.ms}]" } + "]}",
        )
    }

    /**
     * 1.15, a second fixture for tools/e2e_bluetooth.sh (`-Dbooth.btsim.figure=DIR`): the same link and voice, but
     * the beat is [BtSim.figureBeat], built the way loop-based beats are: a half-second figure four times to the
     * bar with differences between them, the two-second bar repeating exactly. The search range is two seconds
     * wide, so wherever the take begins in the feed the true delay is inside it once; the half-second and
     * one-second look-alikes are there to be told apart, and a jump near either end of the range takes the delay
     * out of it.
     */
    @Test
    fun writeEmulatorFigureFixture() {
        val dir = System.getProperty("booth.btsim.figure")?.let { File(it) }
        assumeTrue("set -Dbooth.btsim.figure=DIR to write the fixture", dir != null)
        dir!!.mkdirs()
        val beat = BtSim.figureBeat(90.0)
        WavWriter(File(dir, "beat.wav"), SAMPLE_RATE, 1, 24).use { it.write(beat, 0, beat.size) }
        val seconds = 342
        val gaps = doubleArrayOf(7.0, 9.0, 11.0, 8.0, 10.0, 12.0)
        val sizes = doubleArrayOf(40.0, -25.0, 60.0, -35.0, 45.0, -85.0)
        val jumps = ArrayList<BtSim.Jump>()
        var t = 5.0; var i = 0
        while (i < 36) { jumps += BtSim.Jump(t, sizes[i % sizes.size]); t += gaps[i % gaps.size]; i++ }
        val link = BtSim.Link(baseMs = 190.0, jumps = jumps)
        val frames = seconds * SAMPLE_RATE
        val loop = (BtSim.FIGURE_LOOP_SEC * SAMPLE_RATE).toLong()
        val mic = BtSim.record(frames, { f -> beat[Math.floorMod(f, loop).toInt()] }, BtSim.voice(seconds.toDouble()), link, BtSim.Room(beatLevel = 0.4f, voiceLevel = 0.5f))
        WavWriter(File(dir, "mic.wav"), SAMPLE_RATE, 1, 16).use { it.write(mic, 0, frames) }
        File(dir, "truth.json").writeText(
            "{\"period\":${BtSim.FIGURE_LOOP_SEC},\"feedSeconds\":$seconds,\"baseMs\":190.0,\"jumps\":[" + jumps.joinToString(",") { "[${it.atSec},${it.ms}]" } + "]}",
        )
    }

    /**
     * The microphone feed for tools/e2e_capcal.sh (`-Dbooth.capcal=DIR`): the click test's pattern folded into 1.5 s
     * and repeated. The emulator's microphone cannot hear its loudspeaker; with this feed the test always finds its
     * twelve clicks at exactly one delay inside its 1.5 s window (CalibrationTest shows that for any phase). The
     * number means nothing on an emulator; that it is measured, stored and then used is what the run checks.
     */
    @Test
    fun writeClickTestFeed() {
        val dir = System.getProperty("booth.capcal")?.let { File(it) }
        assumeTrue("set -Dbooth.capcal=DIR to write the feed", dir != null)
        dir!!.mkdirs()
        val period = SAMPLE_RATE * 3 / 2
        val t = app.booth.audio.Calibration.template()
        val tile = FloatArray(period)
        for (k in 0 until app.booth.audio.Calibration.CLICKS) for (i in t.indices) tile[((app.booth.audio.Calibration.clickPosition(k) + i) % period).toInt()] += t[i] * 0.35f
        val rnd = java.util.Random(9)
        val feed = FloatArray(342 * SAMPLE_RATE) { tile[it % period] + (rnd.nextFloat() * 2f - 1f) * 0.002f }
        WavWriter(File(dir, "capcal_mic.wav"), SAMPLE_RATE, 1, 16).use { it.write(feed, 0, feed.size) }
    }
}

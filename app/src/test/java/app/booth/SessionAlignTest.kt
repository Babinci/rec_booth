package app.booth

import app.booth.audio.BleedAlign
import app.booth.audio.CaptureClock
import app.booth.audio.CaptureWatch
import app.booth.audio.CaptureWatch.State
import app.booth.audio.DelayMap
import app.booth.audio.SessionAlign
import app.booth.audio.TakeAligner
import app.booth.audio.WavWriter
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs

/**
 * 1.13, the pure parts of a session (microphone next to what the phone plays): the watchdog that says whether the
 * phone track is receiving sound, the capture's clock, the joining of a long recording's pieces, and the alignment
 * of a simulated session in pieces: several songs, a pause, a jump inside a song, one in the pause, slow drift.
 */
class SessionAlignTest {
    @get:Rule val tmp = TemporaryFolder()
    private val never = Long.MAX_VALUE

    // ------------------------------------------------------------------ watchdog

    @Test
    fun aPlayerThatPlaysWhileNothingArrivesIsCalledBlockedAfterTwoAndAHalfSeconds() {
        val w = CaptureWatch()
        assertEquals(State.WAITING, w.update(0, never, otherPlaying = false, revoked = false))
        assertEquals(State.WAITING, w.update(500, never, true, false))
        assertEquals("2 s of it is not enough", State.WAITING, w.update(2500, never, true, false))
        assertFalse(w.justBlocked)
        assertEquals(State.BLOCKED, w.update(3000, never, true, false))
        assertTrue("said once", w.justBlocked)
        assertEquals(State.BLOCKED, w.update(3500, never, true, false))
        assertFalse(w.justBlocked)
        // sound arrives after all (another player, another track): cleared at once
        assertEquals(State.RECEIVING, w.update(4000, 100, true, false))
        assertEquals(1000, w.blockedMs)
        // silence between two songs while the player still counts as playing: not blocked before 2.5 s of it
        assertEquals(State.RECEIVING, w.update(5500, 1600, true, false))
        assertEquals(State.WAITING, w.update(6500, 2600, true, false))
        assertEquals(State.BLOCKED, w.update(9000, 5100, true, false))
        assertTrue(w.justBlocked)
    }

    @Test
    fun aPausedPlayerIsNeverCalledBlockedAndARevokedCaptureStaysRevoked() {
        val w = CaptureWatch()
        for (t in 0..60_000L step 500) assertEquals(State.WAITING, w.update(t, never, otherPlaying = false, revoked = false))
        assertEquals(0, w.blockedMs)
        assertEquals(State.REVOKED, w.update(61_000, 10, true, true))
        assertEquals(State.REVOKED, w.update(61_500, 10, true, false))
    }

    // ------------------------------------------------------------------ the capture's clock

    @Test
    fun withoutAndroidsTimestampsTheClockIsTheEarliestRecentArrivalAndFollowsDrift() {
        val c = CaptureClock(windowNs = 3_000_000_000L)
        assertTrue(c.t0().isNaN())
        // blocks every 20 ms, each read between 0 and 15 ms late (never early); true t0 = 1 000 000 ns
        var now = 0L
        val rnd = java.util.Random(4)
        for (i in 1..500) {
            now = i * 20_000_000L
            val late = if (i % 7 == 0) 0L else (rnd.nextInt(15) * 1_000_000L)
            c.arrival(1_000_000.0 + late, now + late)
        }
        assertEquals(1_000_000.0, c.t0(), 1.0)
        assertFalse(c.hardware)
        // the capture runs slow by 50 ppm: after a minute its t0 has moved 3 ms, and the estimate follows within the window
        for (i in 501..3500) {
            now = i * 20_000_000L
            c.arrival(1_000_000.0 + (i - 500) * 20_000_000L * 50e-6, now)
        }
        assertEquals(1_000_000.0 + 3000 * 20_000_000L * 50e-6, c.t0(), 200_000.0)
        // Android's own timestamps win once there are any: the median of the last five
        for (v in doubleArrayOf(5e6, 5.1e6, 4.9e6, 9e6, 5e6)) c.hardware(v)
        assertTrue(c.hardware)
        assertEquals(5e6, c.t0(), 1.0)
    }

    // ------------------------------------------------------------------ joining the pieces

    private fun piece(from: Long, frames: Long, vararg segs: Pair<Long, Int>, heard: Boolean = true) =
        SessionAlign.Piece(from, frames, if (!heard) BleedAlign.Result.NOT_HEARD else BleedAlign.Result(true, segs.map { DelayMap.Segment(it.first, it.second) }, emptyList(), segs[0].second * 1000.0 / SAMPLE_RATE, 0.9, 12.0, listOf(1.0 to 0.0)))

    @Test
    fun piecesOfARecordingCoverItExactlyAndAShortTailJoinsThePieceBeforeIt() {
        val m = 60L * SAMPLE_RATE
        assertEquals(listOf(0L to 5 * m), SessionAlign.pieces(5 * m))
        assertEquals(listOf(0L to 10 * m, 10 * m to 10 * m, 20 * m to 5 * m), SessionAlign.pieces(25 * m))
        assertEquals("20 s over: no 20 s piece", listOf(0L to 10 * m, 10 * m to 10 * m + 20L * SAMPLE_RATE), SessionAlign.pieces(20 * m + 20L * SAMPLE_RATE))
        for (n in longArrayOf(1, m, 10 * m - 1, 10 * m, 10 * m + 1, 37 * m + 12345)) {
            val ps = SessionAlign.pieces(n)
            assertEquals(n, ps.sumOf { it.second })
            var at = 0L
            for ((f, len) in ps) { assertEquals(at, f); at += len; assertTrue(len <= SessionAlign.CHUNK + SessionAlign.MIN_TAIL) }
        }
    }

    @Test
    fun joinedPiecesKeepOneDelayAcrossASeamUnlessItReallyChanged() {
        val n = 1000L * SAMPLE_RATE
        // the same delay within 2 ms in every piece: one stretch
        var r = SessionAlign.stitch(listOf(piece(0, n, 0L to 9000), piece(n, n, 0L to 9050), piece(2 * n, n, 0L to 9090)))
        assertEquals(listOf(DelayMap.Segment(0, 9000)), r.segments)
        // drift that adds up past 2 ms shows as a new stretch at a seam; a jump inside a piece keeps its place
        r = SessionAlign.stitch(listOf(piece(0, n, 0L to 9000), piece(n, n, 0L to 9080, 500L to 11000), piece(2 * n, n, 0L to 11200)))
        assertEquals(listOf(DelayMap.Segment(0, 9000), DelayMap.Segment(n + 500, 11000), DelayMap.Segment(2 * n, 11200)), r.segments)
        assertTrue(DelayMap.wellFormed(r.segments, 3 * n))
        assertEquals(1, r.events.size)
        assertEquals(BleedAlign.EventKind.DRIFT, r.events[0].kind)
        // a piece where the music was not found (a pause) changes nothing; a silent first piece takes the next one's delay
        r = SessionAlign.stitch(listOf(piece(0, n, heard = false), piece(n, n, 0L to 9000), piece(2 * n, n, heard = false), piece(3 * n, n, 0L to 9010)))
        assertEquals(listOf(DelayMap.Segment(0, 9000)), r.segments)
        assertTrue(r.heard)
        assertEquals(0.45, r.coverage, 0.001)
        assertFalse(SessionAlign.stitch(listOf(piece(0, n, heard = false), piece(n, n, heard = false))).heard)
    }

    // ------------------------------------------------------------------ a simulated session, lined up in pieces

    /** Stereo "phone audio": song A, 6 s of silence, song B; the microphone file is what a room recording would hold. */
    private class Sim(val dir: File, val seconds: Int, link: BtSim.Link, val nominal: Long, voice: Boolean = true, room: BtSim.Room = BtSim.Room(beatLevel = 0.4f, voiceLevel = 0.5f)) {
        val frames = seconds * SAMPLE_RATE
        val phone = FloatArray(frames)
        val played: Project
        val mic: File
        init {
            val a = BtSim.beat(seconds * 0.45, bpm = 92.5, seed = 11)
            val b = BtSim.beat(seconds * 0.45, bpm = 104.0, seed = 23)
            a.copyInto(phone, 0)
            b.copyInto(phone, (seconds * 0.45 * SAMPLE_RATE).toInt() + 6 * SAMPLE_RATE, 0, minOf(b.size, frames - (seconds * 0.45 * SAMPLE_RATE).toInt() - 6 * SAMPLE_RATE))
            val stereo = FloatArray(frames * 2) { phone[it / 2] * if (it % 2 == 0) 0.9f else 0.7f }
            WavWriter(File(dir, "Phone 1.wav"), SAMPLE_RATE, 2, 16).use { it.write(stereo, 0, stereo.size) }
            val clip = Clip("ph", "Phone 1.wav", "Phone 1", 0, 0, frames.toLong(), frames.toLong(), 2)
            played = Project("s", "s", 0, tracks = listOf(Track("phone", PHONE_TRACK, TrackKind.BEAT, clips = listOf(clip))))
            // the microphone started `nominal` frames after the capture; mic frame f hears the phone's frame nominal + f − delay
            val micFrames = frames - nominal.toInt()
            val m = BtSim.record(micFrames, { f -> val t = nominal + f; if (t in 0 until frames) 0.8f * phone[t.toInt()] else 0f }, if (voice) BtSim.voice(micFrames.toDouble() / SAMPLE_RATE) else null, link, room)
            mic = File(dir, "mic.wav")
            WavWriter(mic, SAMPLE_RATE, 1, 24).use { it.write(m, 0, m.size) }
        }
    }

    @Test
    fun aSessionOfTwoSongsWithAPauseIsLinedUpInPiecesIncludingAJumpInsideASongAndOneInThePause() {
        val seconds = 200
        // 190 ms; +40 ms at 31.3 s (inside song A); −30 ms at 93 s (in the silence between the songs)
        val link = BtSim.Link(baseMs = 190.0, jumps = listOf(BtSim.Jump(31.3, 40.0), BtSim.Jump(93.0, -30.0)))
        val sim = Sim(tmp.newFolder(), seconds, link, nominal = 4800)
        // 45 s pieces instead of ten minutes: the same code path, a recording five pieces long
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, sim.nominal, chunk = 45L * SAMPLE_RATE)
        assertTrue("heard", r.heard)
        assertTrue(r.segments.toString(), DelayMap.wellFormed(r.segments, sim.frames - sim.nominal))
        // every second of music: the lag in force is the simulator's, within 3 ms (not right at a jump, not in the pause)
        var checked = 0
        for (sec in 3 until seconds - 3) {
            if (abs(sec - 31.3) < 2.5 || sec in 88..98) continue
            val lagMs = r.lagAt(sec.toLong() * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE
            assertEquals("at $sec s", link.delayMs(sec.toDouble()), lagMs, 3.0)
            checked++
        }
        assertTrue(checked > 150)
        assertEquals("two changes of the delay: ${r.segments}", 3, r.segments.size)
        assertEquals(31.3, r.segments[1].fromFrame.toDouble() / SAMPLE_RATE, 1.0)
        // the change that happened in the silence is cut somewhere in or right next to it
        assertTrue("${r.segments[2].fromFrame / SAMPLE_RATE}", r.segments[2].fromFrame / SAMPLE_RATE in 85..100)
        // the stretches never play on top of each other
        val placed = DelayMap.place(r.segments, sim.nominal, sim.frames - sim.nominal)
        for (i in 1 until placed.size) assertTrue(placed[i - 1].end <= placed[i].start)
    }

    @Test
    fun slowDriftBetweenTheTwoRecordingsIsFollowedAcrossThePieces() {
        // the two recordings drift apart by 100 ppm: 20 ms over 200 s
        val link = BtSim.Link(baseMs = 150.0, driftPpm = 100.0)
        val sim = Sim(tmp.newFolder(), 200, link, nominal = 0)
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, 0, chunk = 45L * SAMPLE_RATE)
        assertTrue(r.heard)
        for (sec in 5 until 195) {
            if (sec in 88..98) continue
            assertEquals("at $sec s", link.delayMs(sec.toDouble()), r.lagAt(sec.toLong() * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE, 6.0)
        }
    }

    /** Largest error of the delay map against the simulator, over every second of the recording but those right at a jump. */
    private fun worstMs(r: BleedAlign.Result, link: BtSim.Link, seconds: Int, skip: (Int) -> Boolean = { false }): Double {
        var worst = 0.0
        for (sec in 3 until seconds - 3) {
            if (skip(sec)) continue
            worst = maxOf(worst, abs(link.delayMs(sec.toDouble()) - r.lagAt(sec.toLong() * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE))
        }
        return worst
    }

    @Test
    fun aSteadyDriftIsEstimatedFromTheTakeAndFollowedInTwoMillisecondStepsAlsoThroughThePause() {
        for (ppm in listOf(100.0, 300.0, -300.0)) {
            // 200 s: 20 ms at 100 ppm, 60 ms at 300 ppm; a 40 ms jump inside the first song on top of it
            val link = BtSim.Link(baseMs = 150.0, driftPpm = ppm, jumps = listOf(BtSim.Jump(31.3, 40.0)))
            val sim = Sim(tmp.newFolder(), 200, link, nominal = 0)
            val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, 0, chunk = 45L * SAMPLE_RATE)
            assertTrue(r.heard)
            assertEquals("rate at $ppm ppm", ppm, r.driftPpm, 10.0)
            assertEquals("drift over the take", ppm * 200 / 1000.0, r.driftMs, 2.0)
            // everywhere, the six seconds between the songs included, the voice is within 1.6 ms of where it belongs
            val worst = worstMs(r, link, 200) { abs(it - 31.3) < 2.5 }
            assertTrue("worst error at $ppm ppm: $worst ms", worst <= 1.6)
            // the jump is still one jump, and its size is no longer mixed with the drift around it
            assertEquals(1, r.jumps)
            assertEquals(40.0, r.maxJumpMs, 1.5)
            assertTrue(DelayMap.wellFormed(r.segments, sim.frames.toLong()))
            val placed = DelayMap.place(r.segments, 0, sim.frames.toLong())
            for (i in 1 until placed.size) assertTrue(placed[i - 1].end <= placed[i].start)
            // steps of 2 ms: about one per 2 ms of drift, not one per measurement
            assertTrue("${r.segments.size} stretches", r.segments.size <= (abs(ppm) * 200 / 1000.0 / 2.0).toInt() + 4)
        }
    }

    @Test
    fun aDelayThatDoesNotMoveInAStraightLineIsLeftToTheStaircase() {
        // the link wanders by ±8 ms round a period of 23 s: no single rate describes it, so nothing is replaced
        val link = BtSim.Link(baseMs = 180.0, wanderMs = 8.0)
        val sim = Sim(tmp.newFolder(), 200, link, nominal = 0)
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, 0, chunk = 45L * SAMPLE_RATE)
        assertTrue(r.heard)
        assertEquals(0.0, r.driftPpm, 0.0)
        val worst = worstMs(r, link, 200) { it in 85..100 }
        assertTrue("still followed by the staircase as before: worst $worst ms", worst <= 9.0)
    }

    @Test
    fun halfAnHourAtThreeHundredPpmStaysWithinTwoMilliseconds() {
        // 30 minutes, 300 ppm: the recordings are 540 ms apart at the end; ten-minute pieces as on the phone
        val seconds = 30 * 60
        val link = BtSim.Link(baseMs = 120.0, driftPpm = 300.0)
        val sim = Sim(tmp.newFolder(), seconds, link, nominal = 4800, voice = false)
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, sim.nominal)
        assertTrue(r.heard)
        assertEquals(300.0, r.driftPpm, 3.0)
        val worst = worstMs(r, link, seconds - 1)
        assertTrue("worst error over half an hour: $worst ms", worst <= 2.5)
        assertTrue("${r.segments.size} stretches", r.segments.size <= SessionAlign.MAX_DRIFT_STEPS + 2)
    }

    @Test
    fun withHeadphonesNothingIsFoundAndNothingIsInvented() {
        // the microphone holds the voice alone: no music in it at all
        val sim = Sim(tmp.newFolder(), 100, BtSim.Link(baseMs = 190.0), nominal = 2400, room = BtSim.Room(beatLevel = 0f, voiceLevel = 0.5f))
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, sim.nominal, chunk = 45L * SAMPLE_RATE)
        assertFalse("nothing heard", r.heard)
    }

    @Test
    fun aRecordingLongerThanTheOldTwentyMinuteLimitIsLinedUpWithTheRealPieceLength() {
        // 21 minutes of a one-second pattern would be ambiguous; real music is not: 21 min of varied beat, one jump late on
        val seconds = 21 * 60
        val link = BtSim.Link(baseMs = 210.0, jumps = listOf(BtSim.Jump(15.5 * 60, 35.0)))
        val sim = Sim(tmp.newFolder(), seconds, link, nominal = 9600, voice = false)
        val r = TakeAligner.alignLong(sim.mic, sim.played, sim.dir, sim.nominal)
        assertTrue(r.heard)
        for (min in listOf(1, 5, 9, 11, 14, 17, 20)) {
            assertEquals("at minute $min", link.delayMs(min * 60.0), r.lagAt(min * 60L * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE, 3.0)
        }
        assertEquals(2, r.segments.size)
    }

    // ------------------------------------------------------------------ playlist

    @Test
    fun aPlaylistIsOneBeatTrackWithTheFilesInARowTwoSecondsApart() {
        var p = Project("p", "p", 0)
        p = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true).first
        val q = Edits.addPlaylist(p, listOf(Edits.PlaylistItem("a.wav", "a", 480_000, 2), Edits.PlaylistItem("b.wav", "b", 96_000, 1), Edits.PlaylistItem("c.wav", "c", 48_000, 2)), PLAYLIST_GAP)
        assertEquals(listOf(TrackKind.BEAT, TrackKind.VOCAL), q.tracks.map { it.kind })
        val t = q.tracks[0]
        assertEquals("Playlist", t.name)
        assertEquals(listOf("a", "b", "c"), t.clips.map { it.name })
        assertEquals(listOf(0L, 480_000L + 96_000, 480_000L + 96_000 + 96_000 + 96_000), t.clips.map { it.start })
        assertEquals(listOf(2, 1, 2), t.clips.map { it.channels })
        assertEquals("the armed vocal track stays armed", p.armedTrackId, q.armedTrackId)
        assertEquals("a second playlist gets its own name", "Playlist 2", Edits.addPlaylist(q, listOf(Edits.PlaylistItem("d.wav", "d", 10, 1)), PLAYLIST_GAP).tracks.first { it.name.startsWith("Playlist") && it.id != t.id }.name)
        assertEquals(p, Edits.addPlaylist(p, emptyList(), PLAYLIST_GAP))
    }
}

package app.booth

import app.booth.audio.Mixer
import app.booth.audio.Peaks
import app.booth.audio.Resampler
import app.booth.audio.SourceCache
import app.booth.audio.Wav
import app.booth.audio.WavSource
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.export.DawProjectXml
import app.booth.export.Exporters
import app.booth.export.Rpp
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.History
import app.booth.model.PendingTake
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class CoreTest {
    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = File(System.getProperty("java.io.tmpdir"), "booth-test-${System.nanoTime()}").also { it.mkdirs() }
    }

    private fun sine(freq: Double, frames: Int, amp: Float = 0.5f, rate: Int = SAMPLE_RATE) =
        FloatArray(frames) { (amp * sin(2 * PI * freq * it / rate)).toFloat() }

    private fun writeWav(file: File, mono: FloatArray, bits: Int = 24, rate: Int = SAMPLE_RATE) {
        WavWriter(file, rate, 1, bits).use { it.write(mono, 0, mono.size) }
    }

    private fun readMono(file: File): FloatArray = WavSource(file).use { s ->
        val l = FloatArray(s.frames.toInt()); val r = FloatArray(s.frames.toInt())
        s.read(0, s.frames.toInt(), l, r, 0); l
    }

    private fun clip(file: String, start: Long, frames: Long, offset: Long = 0, len: Long = frames - offset) =
        Clip(app.booth.model.newId(), file, file, start, offset, len, frames, 1)

    // ---------------------------------------------------------------- WAV

    @Test
    fun wav24RoundTripIsAccurate() {
        val x = sine(440.0, 48000)
        val f = File(tmp, "a.wav")
        writeWav(f, x)
        val info = Wav.readInfo(f)
        assertEquals(48000, info.sampleRate); assertEquals(1, info.channels); assertEquals(48000L, info.frames)
        val y = readMono(f)
        for (i in x.indices) assertEquals(x[i], y[i], 1.0f / 8388607f)
    }

    @Test
    fun interruptedRecordingIsRecoverable() {
        // Simulate a crash: audio is on disk but the header was never finalised.
        val f = File(tmp, "crash.wav")
        val x = sine(220.0, 24000)
        val w = WavWriter(f, SAMPLE_RATE, 1, 24)
        w.write(x, 0, 12000); w.checkpoint()
        w.write(x, 12000, 12000)
        // flush the raw bytes without updating the header, then "die"
        val flush = WavWriter::class.java.getDeclaredMethod("flushBuffer").apply { isAccessible = true }
        flush.invoke(w)
        assertEquals("header still describes only the checkpoint", 12000L * 3, headerDataBytes(f))
        assertEquals("a stale header is still a valid, shorter WAV", 12000L, Wav.readInfo(f).frames)
        assertEquals(24000L, Wav.repairHeader(f))
        assertEquals(24000L * 3, headerDataBytes(f))
        val y = readMono(f)
        assertEquals(x[23999], y[23999], 1e-6f)
    }

    private fun headerDataBytes(f: File): Long {
        val b = f.readBytes()
        return java.nio.ByteBuffer.wrap(b, 40, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong()
    }

    @Test
    fun reads16BitStereoAndFloat() {
        val f = File(tmp, "st.wav")
        WavWriter(f, 44100, 2, 16).use { w ->
            val inter = FloatArray(200) { if (it % 2 == 0) 0.25f else -0.5f }
            w.write(inter, 0, 200)
        }
        WavSource(f).use { s ->
            assertEquals(2, s.channels); assertEquals(100L, s.frames); assertEquals(44100, s.info.sampleRate)
            val l = FloatArray(100); val r = FloatArray(100)
            s.read(0, 100, l, r, 0)
            assertEquals(0.25f, l[50], 1e-4f); assertEquals(-0.5f, r[50], 1e-4f)
        }
        // float32 file written by hand
        val ff = File(tmp, "fl.wav")
        val bb = java.nio.ByteBuffer.allocate(44 + 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put(Wav.header(48000, 1, 32, 8, float = true)); bb.putFloat(0.123f); bb.putFloat(-0.9f)
        ff.writeBytes(bb.array())
        WavSource(ff).use { s ->
            val l = FloatArray(2); val r = FloatArray(2)
            s.read(0, 2, l, r, 0)
            assertEquals(0.123f, l[0], 1e-7f); assertEquals(-0.9f, r[1], 1e-7f)
        }
    }

    // ---------------------------------------------------------------- resampler

    @Test
    fun resamplerPreservesToneLevelLengthAndAlignment() {
        val inRate = 44100
        val n = inRate * 2
        val x = sine(1000.0, n, 0.5f, inRate)
        // put a marker click exactly at 1.0 s to check alignment
        x[inRate] += 0.45f
        val out = ArrayList<Float>()
        val r = Resampler(inRate, SAMPLE_RATE)
        var i = 0
        while (i < n) { val c = minOf(1000, n - i); r.process(x, i, c) { out.add(it) }; i += c }
        r.finish(n.toLong()) { out.add(it) }
        assertEquals(SAMPLE_RATE * 2, out.size)
        // RMS of a 0.5 sine is 0.3536
        var acc = 0.0
        for (k in 10000 until 40000) acc += out[k] * out[k]
        assertEquals(0.3536, sqrt(acc / 30000), 0.003)
        // the click must land at output frame 48000 (±1)
        var best = 0; var bestV = 0f
        for (k in 47000 until 49000) {
            val expected = (0.5f * sin(2 * PI * 1000.0 * k / SAMPLE_RATE)).toFloat()
            val d = abs(out[k] - expected)
            if (d > bestV) { bestV = d; best = k }
        }
        assertTrue("click at $best", abs(best - 48000) <= 1)
    }

    @Test
    fun resamplerRejectsAliasingWhenDownsampling() {
        // 30 kHz tone at 96 kHz cannot exist at 48 kHz; it must be filtered out, not folded down to 18 kHz.
        val n = 96000
        val x = sine(30000.0, n, 0.5f, 96000)
        val out = ArrayList<Float>()
        val r = Resampler(96000, SAMPLE_RATE)
        r.process(x, 0, n) { out.add(it) }
        r.finish(n.toLong()) { out.add(it) }
        var acc = 0.0
        for (k in 5000 until 40000) acc += out[k] * out[k]
        assertTrue("alias rms ${sqrt(acc / 35000)}", sqrt(acc / 35000) < 0.002)
    }

    // ---------------------------------------------------------------- edits

    private fun baseProject(): Project {
        var p = Project(id = "p1", name = "Test", createdAt = 1)
        p = Edits.addTrack(p, "Beat", TrackKind.BEAT, false).first
        p = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true).first
        return p
    }

    @Test
    fun splitTrimMoveDeleteAndUndo() {
        var p = baseProject()
        val vocal = p.tracks[1].id
        val c = clip("v.wav", 48000, 96000)
        val h = History()
        fun apply(np: Project) { h.push(p); p = np }

        apply(Edits.addClip(p, vocal, c))
        val (sp, rightId) = Edits.split(p, c.id, 48000 + 30000)
        apply(sp)
        assertNotNull(rightId)
        val left = p.findClip(c.id)!!.second
        val right = p.findClip(rightId)!!.second
        assertEquals(30000L, left.length); assertEquals(0L, left.offset)
        assertEquals(78000L, right.start); assertEquals(30000L, right.offset); assertEquals(66000L, right.length)
        // together they still cover exactly the original audio
        assertEquals(c.end, right.end)

        apply(Edits.trimStart(p, rightId!!, 80000))
        val r2 = p.findClip(rightId)!!.second
        assertEquals(80000L, r2.start); assertEquals(32000L, r2.offset); assertEquals(64000L, r2.length)
        // trimming the start must not shift the audio on the timeline
        assertEquals(right.start - right.offset, r2.start - r2.offset)

        apply(Edits.trimEnd(p, rightId, 100000))
        assertEquals(20000L, p.findClip(rightId)!!.second.length)
        // cannot extend past the end of the source
        assertEquals(c.end, Edits.trimEnd(p, rightId, 10_000_000).findClip(rightId)!!.second.end)
        // cannot extend before the start of the source
        assertEquals(48000L, Edits.trimStart(p, c.id, -500).findClip(c.id)!!.second.start)

        apply(Edits.moveClip(p, rightId, 200000))
        assertEquals(200000L, p.findClip(rightId)!!.second.start)
        assertEquals(0L, Edits.moveClip(p, rightId, -99).findClip(rightId)!!.second.start)

        apply(Edits.deleteClip(p, c.id))
        assertNull(p.findClip(c.id))
        assertEquals(1, p.tracks[1].clips.size)

        // undo everything, redo one
        var steps = 0
        while (h.canUndo) { p = h.undo(p)!!; steps++ }
        assertEquals(6, steps)
        assertTrue(p.tracks[1].clips.isEmpty())
        p = h.redo(p)!!
        assertEquals(1, p.tracks[1].clips.size)
        assertEquals(c, p.tracks[1].clips[0])
    }

    @Test
    fun splitOutsideClipIsRejected() {
        var p = baseProject()
        val c = clip("v.wav", 1000, 48000)
        p = Edits.addClip(p, p.tracks[1].id, c)
        assertNull(Edits.split(p, c.id, 500).second)
        assertNull(Edits.split(p, c.id, 1000).second)
        assertNull(Edits.split(p, c.id, 49000).second)
    }

    @Test
    fun trackOperations() {
        var p = baseProject()
        assertEquals("Vocal 2", Edits.nextVocalName(p))
        val (p2, t) = Edits.addTrack(p, "Vocal 2", TrackKind.VOCAL, true)
        p = p2
        assertEquals(t.id, p.armedTrackId)
        p = Edits.setSolo(p, t.id, true)
        assertTrue(p.isAudible(p.track(t.id)!!)); assertFalse(p.isAudible(p.tracks[0]))
        p = Edits.setSolo(p, t.id, false)
        p = Edits.setMuted(p, p.tracks[0].id, true)
        assertFalse(p.isAudible(p.tracks[0]))
        p = Edits.renameTrack(p, t.id, "  Adlibs ")
        assertEquals("Adlibs", p.track(t.id)!!.name)
        p = Edits.deleteTrack(p, t.id)
        assertEquals(2, p.tracks.size)
        assertEquals(p.tracks[1].id, p.armedTrackId)
    }

    // ---------------------------------------------------------------- mixer

    @Test
    fun mixerPlacesClipsSampleAccurately() {
        val audio = File(tmp, "audio").also { it.mkdirs() }
        val x = FloatArray(4800) { 0.5f } // DC so positions are easy to see
        writeWav(File(audio, "dc.wav"), x)
        var p = baseProject()
        val vocal = p.tracks[1].id
        p = Edits.addClip(p, vocal, clip("dc.wav", 1000, 4800, offset = 100, len = 2000))
        p = Edits.setGain(p, vocal, -6.0206f)
        SourceCache(audio).use { sc ->
            val out = FloatArray(8000 * 2)
            Mixer(sc).render(p, 0, 8000, out)
            assertEquals(0f, out[999 * 2], 0f)
            assertTrue(out[1000 * 2] > 0f)
            // past the 3 ms fade the level is exactly 0.5 * -6.02 dB = 0.25
            assertEquals(0.25f, out[(1000 + 500) * 2], 1e-3f)
            assertEquals(0.25f, out[(1000 + 500) * 2 + 1], 1e-3f)
            assertTrue(out[2999 * 2] > 0f)
            assertEquals(0f, out[3000 * 2], 0f)
            // rendering in odd-sized pieces gives identical output
            val pieces = FloatArray(8000 * 2)
            val m = Mixer(sc); val b = FloatArray(700 * 2)
            var pos = 0
            while (pos < 8000) { val n = minOf(700, 8000 - pos); m.render(p, pos.toLong(), n, b); System.arraycopy(b, 0, pieces, pos * 2, n * 2); pos += n }
            for (i in out.indices) assertEquals(out[i], pieces[i], 0f)
            // muted track is silent, solo elsewhere silences it too
            val muted = FloatArray(8000 * 2)
            Mixer(sc).render(Edits.setMuted(p, vocal, true), 0, 8000, muted)
            assertTrue(muted.all { it == 0f })
            Mixer(sc).render(Edits.setSolo(p, p.tracks[0].id, true), 0, 8000, muted)
            assertTrue(muted.all { it == 0f })
        }
    }

    @Test
    fun splitWithoutMovingIsInaudible() {
        val audio = File(tmp, "audio").also { it.mkdirs() }
        writeWav(File(audio, "s.wav"), sine(300.0, 48000))
        var p = baseProject()
        val c = clip("s.wav", 0, 48000)
        p = Edits.addClip(p, p.tracks[1].id, c)
        val split = Edits.split(p, c.id, 20000).first
        SourceCache(audio).use { sc ->
            val a = FloatArray(48000 * 2); val b = FloatArray(48000 * 2)
            Mixer(sc).render(p, 0, 48000, a)
            Mixer(sc).render(split, 0, 48000, b)
            for (i in a.indices) assertEquals(a[i], b[i], 0f)
        }
    }

    // ---------------------------------------------------------------- peaks

    @Test
    fun peaksFollowTheAudio() {
        val f = File(tmp, "pk.wav")
        val x = FloatArray(48000)
        for (i in 24000 until 24100) x[i] = 0.8f
        writeWav(f, x)
        WavSource(f).use { s ->
            val p = Peaks.compute(s)
            assertEquals(375, p.count)
            assertEquals(0f, p.peak(0, 20000), 0f)
            assertEquals(0.8f, p.peak(23000, 25000), 0.01f)
            assertEquals(0.8f, p.peak(0, 48000), 0.01f)
            val pk = File(tmp, "pk.wav.pk")
            p.save(pk)
            assertEquals(0.8f, Peaks.load(pk)!!.peak(24000, 24128), 0.01f)
        }
    }

    // ---------------------------------------------------------------- storage

    @Test
    fun saveReloadAndCrashRecovery() {
        val store = ProjectStore(File(tmp, "projects"))
        var p = store.create("My Song")
        p = Edits.addTrack(p, "Beat", TrackKind.BEAT, false).first
        val (p2, v) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = Edits.addClip(p2, v.id, clip("take.wav", 123456, 99999, 11, 500)).copy(bpm = 93.5)
        store.save(p)
        val back = store.load(p.id)!!
        assertEquals(p.copy(modifiedAt = back.modifiedAt, formatVersion = app.booth.data.ProjectStore.FORMAT), back)
        assertEquals(1, store.list().size)

        // corrupt the main file -> falls back to the backup
        store.save(p)
        File(store.dir(p.id), "project.json").writeText("{ broken")
        assertEquals(p.tracks, store.load(p.id)!!.tracks)

        // a take was being written when the process died
        val wav = File(store.audioDir(p.id), "Vocal 1 take 7.wav")
        val w = WavWriter(wav, SAMPLE_RATE, 1, 24)
        w.write(sine(200.0, 30000), 0, 30000); w.checkpoint()
        val pending = p.copy(pendingTake = PendingTake(wav.name, v.id, "Take 7", 48000))
        store.save(pending)
        val (rec, msg) = store.recoverPendingTake(store.load(p.id)!!)!!
        assertTrue(msg.contains("Recovered"))
        assertNull(rec.pendingTake)
        val recClip = rec.track(v.id)!!.clips.last()
        assertEquals(30000L, recClip.length); assertEquals(48000L, recClip.start)
        assertNull(store.load(p.id)!!.pendingTake)
        assertTrue(store.unusedAudio(rec).isEmpty())
    }

    // ---------------------------------------------------------------- exports

    private fun exportProject(audio: File): Project {
        writeWav(File(audio, "beat.wav"), sine(110.0, 96000, 0.4f))
        writeWav(File(audio, "Vocal 1 take 1.wav"), sine(880.0, 48000, 0.3f))
        var p = Project(id = "px", name = "Night \"Shift\" & co", createdAt = 1, bpm = 92.0)
        val (a, beat) = Edits.addTrack(p, "Beat", TrackKind.BEAT, false)
        val (b, vox) = Edits.addTrack(a, "Lead <vox>", TrackKind.VOCAL, true)
        p = Edits.addClip(b, beat.id, clip("beat.wav", 0, 96000).copy(channels = 1))
        p = Edits.addClip(p, vox.id, clip("Vocal 1 take 1.wav", 24000, 48000, offset = 4800, len = 24000))
        p = Edits.setGain(p, vox.id, -3f)
        return p
    }

    @Test
    fun reaperProjectContent() {
        val audio = File(tmp, "audio").also { it.mkdirs() }
        val p = exportProject(audio)
        val rpp = Rpp.build(p)
        assertTrue(rpp.startsWith("<REAPER_PROJECT"))
        assertTrue(rpp.contains("TEMPO 92 4 4"))
        assertTrue(rpp.contains("SAMPLERATE 48000 1 0"))
        assertTrue(rpp.contains("NAME \"Lead <vox>\""))
        assertTrue(rpp.contains("POSITION 0.5\n"))
        assertTrue(rpp.contains("LENGTH 0.5\n"))
        assertTrue(rpp.contains("SOFFS 0.1\n"))
        assertTrue(rpp.contains("FILE \"audio/Vocal 1 take 1.wav\""))
        assertTrue(rpp, Regex("VOLPAN 0\\.70794\\d+ 0 -1 -1 1").containsMatchIn(rpp))
        // balanced chunks
        assertEquals(rpp.lines().count { it.trim().startsWith("<") }, rpp.lines().count { it.trim() == ">" })
        assertEquals("'say \"hi\"'", Rpp.quote("say \"hi\""))

        val zip = File(tmp, "out.zip")
        SourceCache(audio).use { Exporters.reaperZip(p, it, zip) { true } }
        ZipFile(zip).use { z ->
            val names = z.entries().toList().map { it.name }
            val folder = "Night _Shift_ & co"
            assertTrue(names.toString(), names.contains("$folder/$folder.rpp"))
            assertTrue(names.contains("$folder/audio/beat.wav"))
            assertTrue(names.contains("$folder/audio/Vocal 1 take 1.wav"))
            assertEquals(File(audio, "beat.wav").length(), z.getEntry("$folder/audio/beat.wav").size)
        }
    }

    @Test
    fun dawProjectIsWellFormedAndComplete() {
        val audio = File(tmp, "audio").also { it.mkdirs() }
        val p = exportProject(audio)
        val out = File(tmp, "x.dawproject")
        SourceCache(audio).use { Exporters.dawProject(p, it, out) { true } }
        ZipFile(out).use { z ->
            assertNotNull(z.getEntry("project.xml")); assertNotNull(z.getEntry("metadata.xml"))
            assertNotNull(z.getEntry("audio/beat.wav"))
            val xml = z.getInputStream(z.getEntry("project.xml")).readBytes()
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.inputStream())
            assertEquals("Project", doc.documentElement.tagName)
            val clips = doc.getElementsByTagName("Clip")
            assertEquals(2, clips.length)
            val vc = clips.item(1).attributes
            assertEquals("0.5", vc.getNamedItem("time").nodeValue)
            assertEquals("0.5", vc.getNamedItem("duration").nodeValue)
            assertEquals("0.1", vc.getNamedItem("playStart").nodeValue)
            assertEquals("92", doc.getElementsByTagName("Tempo").item(0).attributes.getNamedItem("value").nodeValue)
            assertEquals(3, doc.getElementsByTagName("Track").length) // 2 + master
        }
        // keep a copy for schema validation outside the JVM test
        System.getProperty("booth.keep")?.let { out.copyTo(File(it, "sample.dawproject"), true) }
    }

    @Test
    fun stemsAreAlignedAndMixMatchesMixer() {
        val audio = File(tmp, "audio").also { it.mkdirs() }
        val p = exportProject(audio)
        val zip = File(tmp, "stems.zip")
        SourceCache(audio).use { sc ->
            Exporters.stemsZip(p, sc, zip, tmp) { true }
            ZipFile(zip).use { z ->
                val wavs = z.entries().toList().filter { it.name.endsWith(".wav") }
                assertEquals(2, wavs.size)
                val v = File(tmp, "v.wav")
                z.getInputStream(wavs.first { it.name.contains("Lead") }).use { i -> v.outputStream().use { i.copyTo(it) } }
                val y = readMono(v)
                assertEquals("every stem spans the whole project", p.length.toInt(), y.size)
                assertEquals(0f, y[23999], 0f)
                // unity gain: -3 dB track volume is NOT baked into stems; source frame 4800+1000 sits at 24000+1000
                val expect = (0.3f * sin(2 * PI * 880.0 * 5800 / SAMPLE_RATE)).toFloat()
                assertEquals(expect, y[25000], 2e-4f)
                assertEquals(0f, y[48000], 0f)
            }
            val mix = File(tmp, "mix.wav")
            val res = Exporters.mixWav(p, sc, mix) { true }
            assertEquals(1f, res.gainApplied, 0f)
            WavSource(mix).use { s ->
                assertEquals(2, s.channels); assertEquals(p.length, s.frames)
                val l = FloatArray(96000); val r = FloatArray(96000)
                s.read(0, 96000, l, r, 0)
                val ref = FloatArray(96000 * 2)
                Mixer(sc).render(p, 0, 96000, ref)
                for (i in 0 until 96000) assertEquals(ref[i * 2], l[i], 2e-7f)
            }
            // a mix that would clip is turned down to -0.3 dBFS instead of distorting
            val hot = Edits.setGain(Edits.setGain(p, p.tracks[0].id, 12f), p.tracks[1].id, 12f)
            val res2 = Exporters.mixWav(hot, sc, mix) { true }
            assertTrue(res2.peak > 1f && res2.gainApplied < 1f)
            val y = readMono(mix)
            assertEquals(0.966f, y.maxOf { abs(it) }, 0.002f)
        }
    }
}

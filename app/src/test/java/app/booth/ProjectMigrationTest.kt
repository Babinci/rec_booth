package app.booth

import app.booth.audio.Mixer
import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.model.Edits
import app.booth.model.LoopRegion
import app.booth.model.LoopSnap
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin

/** Opening projects saved by older (and newer) versions, without losing or changing anything. */
class ProjectMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()
    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /** A 1.1 project with three overlapping takes, with its audio. */
    private fun install11(root: File): Pair<ProjectStore, File> {
        val dir = File(root, "c0ffee11/audio").also { it.mkdirs() }
        File(root, "c0ffee11/project.json").writeText(fixture("v1_1_overlaps.json"))
        for ((name, frames, freq) in listOf(Triple("beat.wav", 480000, 82.0), Triple("Vocal 1 take 1.wav", 288000, 220.0), Triple("Vocal 1 take 2.wav", 120000, 330.0), Triple("Vocal 1 take 3.wav", 96000, 262.0))) {
            val x = FloatArray(frames) { (0.4 * sin(2 * PI * freq * it / SAMPLE_RATE)).toFloat() }
            WavWriter(File(dir, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, frames) }
        }
        return ProjectStore(root) to dir
    }

    private fun mix(p: Project, audio: File): ByteArray {
        val out = FloatArray(p.length.toInt() * 2)
        SourceCache(audio).use { Mixer(it).render(p, 0, p.length.toInt(), out) }
        val md = MessageDigest.getInstance("SHA-256")
        for (v in out) { val b = java.lang.Float.floatToIntBits(v); md.update(byteArrayOf((b shr 24).toByte(), (b shr 16).toByte(), (b shr 8).toByte(), b.toByte())) }
        return md.digest()
    }

    @Test fun a11ProjectOpensUnchangedAndSoundsTheSame() {
        val root = tmp.newFolder("projects")
        val (store, audio) = install11(root)
        val hashes = audio.listFiles()!!.associate { it.name to sha(it) }
        val p = store.load("c0ffee11")!!
        assertEquals(listOf("t1", "t2", "t3"), p.tracks[1].clips.map { it.id })
        assertEquals("voc00001", p.armedTrackId)
        assertEquals(25, p.crossfadeMs)
        assertEquals(4800L, p.tracks[1].clips[1].offset)
        assertTrue(p.tracks[2].muted)
        val before = mix(p, audio)
        store.save(p)
        val again = store.load("c0ffee11")!!
        assertEquals(p.copy(modifiedAt = 0, formatVersion = ProjectStore.FORMAT), again.copy(modifiedAt = 0))
        assertArrayEquals(before, mix(again, audio))
        assertEquals("audio files untouched", hashes, audio.listFiles()!!.filter { it.name.endsWith(".wav") }.associate { it.name to sha(it) })
    }

    @Test fun opening11WritesNothingAndTheFirstSaveKeepsTheOriginalFile() {
        val root = tmp.newFolder("projects")
        val (store, _) = install11(root)
        val pj = File(root, "c0ffee11/project.json")
        val original = pj.readBytes()
        val p = store.load("c0ffee11")!!
        // defaults for the new fields, and opening alone does not rewrite the file
        assertNull(p.loopRegion); assertEquals(false, p.loopEnabled); assertEquals(LoopSnap.FREE, p.loopSnap)
        store.list()
        assertArrayEquals(original, pj.readBytes())
        assertEquals(false, store.formatBackup("c0ffee11", 1).exists())

        // the first save in format 2 keeps the 1.1 file byte for byte, and never replaces that copy later
        val looped = Edits.setLoop(p, 96_000, 192_000, enable = true).copy(loopSnap = LoopSnap.BAR)
        store.save(looped)
        assertArrayEquals(original, store.formatBackup("c0ffee11", 1).readBytes())
        assertEquals(ProjectStore.FORMAT, Regex("\"formatVersion\": (\\d+)").find(pj.readText())!!.groupValues[1].toInt())
        store.save(looped.copy(name = "Later"))
        assertArrayEquals(original, store.formatBackup("c0ffee11", 1).readBytes())

        val back = store.load("c0ffee11")!!
        assertEquals(LoopRegion(96_000, 192_000), back.loopRegion)
        assertTrue(back.loopEnabled)
        assertEquals(LoopSnap.BAR, back.loopSnap)
        // everything 1.1 had is still there, ids and order included
        assertEquals(p.tracks, back.tracks)
        assertEquals(p.armedTrackId, back.armedTrackId)
        assertEquals(p.crossfadeMs, back.crossfadeMs)
        // the kept 1.1 file still opens as it was
        val oldRoot = tmp.newFolder("restored")
        File(oldRoot, "c0ffee11").mkdirs()
        store.formatBackup("c0ffee11", 1).copyTo(File(oldRoot, "c0ffee11/project.json"))
        assertEquals(p, ProjectStore(oldRoot).load("c0ffee11"))
    }

    /** A project saved by 1.3 / 1.4 (format 2, with a loop) opens in 1.5 unchanged; its first save keeps the 1.4 file. */
    @Test fun a13ProjectWithALoopOpensAndKeepsItsFile() {
        val root = tmp.newFolder("projects")
        val (store, audio) = install11(root)
        val pj = File(root, "c0ffee11/project.json")
        val v2 = fixture("v1_1_overlaps.json").replace("\"formatVersion\": 1", "\"formatVersion\": 2")
            .replace("\"crossfadeMs\": 25,", "\"crossfadeMs\": 25, \"loopRegion\": {\"start\": 96000, \"endExclusive\": 192000}, \"loopEnabled\": true, \"loopSnap\": \"BAR\",")
        pj.writeText(v2)
        val p = store.load("c0ffee11")!!
        assertEquals(LoopRegion(96_000, 192_000), p.loopRegion); assertTrue(p.loopEnabled); assertEquals(LoopSnap.BAR, p.loopSnap)
        // the new take fields are absent: every clip shows its whole file, as before
        assertTrue(p.tracks.flatMap { it.clips }.all { it.passSession == null && it.windowFrom == null && it.sourceUntil == it.sourceFrames })
        val sound = mix(p, audio)
        store.save(p.copy(name = "Saved by 1.5"))
        assertEquals(v2, store.formatBackup("c0ffee11", 2).readText())
        val back = store.load("c0ffee11")!!
        assertEquals(p.tracks, back.tracks); assertEquals(p.loopRegion, back.loopRegion)
        assertArrayEquals(sound, mix(back, audio))
        // the kept 1.4 file still opens as it was
        val oldRoot = tmp.newFolder("restored")
        File(oldRoot, "c0ffee11").mkdirs()
        store.formatBackup("c0ffee11", 2).copyTo(File(oldRoot, "c0ffee11/project.json"))
        assertEquals(p, ProjectStore(oldRoot).load("c0ffee11"))
    }

    /** A 1.5 project (format 3, laps of a passes session) opens in 1.6 with no comp; its first save keeps the 1.5 file. */
    @Test fun a15ProjectWithPassesOpensAndKeepsItsFile() {
        val root = tmp.newFolder("projects")
        val (store, audio) = install11(root)
        val pj = File(root, "c0ffee11/project.json")
        val p11 = store.load("c0ffee11")!!
        val vocal = p11.tracks.first { it.clips.isNotEmpty() && it.kind == app.booth.model.TrackKind.VOCAL }
        val src = vocal.clips.first()
        // two laps of one file, as 1.5 writes them (window fields, pass session), saved by "1.5"
        val laps = listOf(
            src.copy(id = "s1-p1", name = "Take 9.1", passSession = "s1", passIndex = 1, windowFrom = 0, windowUntil = src.sourceFrames / 2, length = src.sourceFrames / 2 - src.offset),
            src.copy(id = "s1-p2", name = "Take 9.2", passSession = "s1", passIndex = 2, offset = src.sourceFrames / 2, windowFrom = src.sourceFrames / 2, windowUntil = src.sourceFrames, length = src.sourceFrames / 2),
        )
        val v3 = p11.copy(tracks = p11.tracks.map { if (it.id == vocal.id) it.copy(clips = it.clips + laps) else it })
        val text = Json { prettyPrint = true; encodeDefaults = true }.encodeToString(Project.serializer(), v3.copy(formatVersion = 3))
            .replace(Regex(",\\s*\"comp\": \\[\\]"), "") // 1.5 knew no comp
        pj.writeText(text)
        val p = store.load("c0ffee11")!!
        assertTrue(p.tracks.all { it.comp.isEmpty() })
        assertEquals(v3.tracks, p.tracks)
        assertNull(store.repairComp(p))
        val sound = mix(p, audio)
        store.save(p.copy(name = "Saved by 1.6"))
        assertEquals(text, store.formatBackup("c0ffee11", 3).readText())
        assertEquals(4, Regex("\"formatVersion\": (\\d+)").find(pj.readText())!!.groupValues[1].toInt())
        val back = store.load("c0ffee11")!!
        assertEquals(p.tracks, back.tracks)
        assertArrayEquals(sound, mix(back, audio))
    }

    @Test fun aFailedSaveLeavesTheLastGoodFile() {
        val root = tmp.newFolder("projects")
        val (store, _) = install11(root)
        val pj = File(root, "c0ffee11/project.json")
        val p = store.load("c0ffee11")!!
        store.save(p)
        val good = pj.readBytes()
        // the temporary file cannot be written (as when storage is full): the save fails, nothing is replaced
        val tmpFile = File(root, "c0ffee11/project.json.tmp")
        tmpFile.mkdirs()
        try { store.save(p.copy(name = "Lost")); fail("save should fail") } catch (_: java.io.IOException) {}
        assertArrayEquals(good, pj.readBytes())
        assertEquals("Verse takes (1.1)", store.load("c0ffee11")!!.name)
        tmpFile.delete()
        // a stale temporary file from an interrupted save is simply overwritten next time
        tmpFile.writeText("{ half a proj")
        store.save(p.copy(name = "Kept"))
        assertEquals("Kept", store.load("c0ffee11")!!.name)
        // a damaged primary file falls back to the backup of the previous save
        pj.writeText("{ broken")
        assertEquals("Verse takes (1.1)", store.load("c0ffee11")!!.name)
    }

    @Test fun aProjectFromANewerVersionIsListedButNeverOpenedOrOverwritten() {
        val root = tmp.newFolder("projects")
        val (store, _) = install11(root)
        val pj = File(root, "c0ffee11/project.json")
        // an older, valid backup must not be used instead
        File(root, "c0ffee11/project.json.bak").writeText(fixture("v1_1_overlaps.json"))
        val future = fixture("v1_1_overlaps.json").replace("\"formatVersion\": 1", "\"formatVersion\": ${ProjectStore.FORMAT + 1}")
            .replace("\"crossfadeMs\": 25,", "\"crossfadeMs\": 25, \"somethingNew\": {\"x\": 1},")
        pj.writeText(future)
        val summary = store.list().single()
        assertTrue(summary.newerApp)
        assertEquals("Verse takes (1.1)", summary.name)
        assertNull(store.load("c0ffee11"))
        try {
            store.save(Project(id = "c0ffee11", name = "x", createdAt = 0)); fail("saved over a newer project")
        } catch (_: java.io.IOException) {}
        store.rename("c0ffee11", "renamed")
        assertEquals(future, pj.readText())
    }
}

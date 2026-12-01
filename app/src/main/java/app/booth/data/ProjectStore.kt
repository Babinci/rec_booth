package app.booth.data

import app.booth.audio.Wav
import app.booth.export.safeName
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.LoopPasses
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.newId
import app.booth.model.withValidComp
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream

data class ProjectSummary(
    val id: String,
    val name: String,
    val modifiedAt: Long,
    val lengthFrames: Long,
    val trackCount: Int,
    val bytes: Long,
    /** Saved by a newer rec_booth: shown, but not opened or saved until the app is updated. */
    val newerApp: Boolean = false,
)

/**
 * One folder per project:  `<root>/<id>/project.json`  +  `<root>/<id>/audio/` (WAV files).
 * project.json is replaced atomically (write temp, fsync, rename) and the previous version is kept as a backup.
 */
class ProjectStore(private val root: File) {
    companion object {
        /**
         * Newest project.json layout this version reads and writes.
         * 1: 1.0–1.2. 2 (1.3): adds the loop (loopRegion, loopEnabled, loopSnap); older files read with those unset.
         */
        const val FORMAT = 4
    }
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /** formatVersion as written in the file (missing = 1), read before decoding; null if unreadable. */
    private fun rawFormat(f: File): Int? = runCatching {
        json.parseToJsonElement(f.readText(Charsets.UTF_8)).jsonObject["formatVersion"]?.jsonPrimitive?.intOrNull ?: 1
    }.getOrNull()

    /** True when the project was saved by a newer rec_booth (checked before falling back to an older backup). */
    fun isFromNewerApp(id: String): Boolean = rawFormat(file(id))?.let { it > FORMAT } == true

    init { root.mkdirs() }

    fun dir(id: String) = File(root, id)
    fun audioDir(id: String) = File(dir(id), "audio").also { it.mkdirs() }
    private fun file(id: String) = File(dir(id), "project.json")
    private fun backup(id: String) = File(dir(id), "project.json.bak")

    fun create(name: String): Project {
        val now = System.currentTimeMillis()
        val p = Project(id = newId(), name = name.trim().ifEmpty { "Untitled" }, createdAt = now)
        audioDir(p.id)
        save(p)
        return p
    }

    /** The file as an older format left it, kept once when this version first saves it in a newer one. */
    fun formatBackup(id: String, version: Int) = File(dir(id), "project.v$version.json")

    @Synchronized
    fun save(p: Project) {
        if (isFromNewerApp(p.id)) throw java.io.IOException("This project was saved by a newer rec_booth. Update rec_booth to edit it.")
        val d = dir(p.id); d.mkdirs()
        val tmp = File(d, "project.json.tmp")
        // a comp choice is never written pointing at a missing clip or outside its clip (edits keep them valid already)
        val saved = p.copy(modifiedAt = System.currentTimeMillis(), formatVersion = FORMAT, tracks = p.tracks.map { it.withValidComp() })
        val text = json.encodeToString(saved)
        // the new text must read back as the same project before it replaces anything
        if (json.decodeFromString<Project>(text) != saved) throw java.io.IOException("Could not save project (it did not read back the same)")
        FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        val target = file(p.id)
        if (target.exists()) {
            // first save in a newer format: keep the older file as it was, for good
            val old = rawFormat(target)
            if (old != null && old < FORMAT) {
                val keep = formatBackup(p.id, old)
                if (!keep.exists()) {
                    val part = File(d, keep.name + ".tmp")
                    FileOutputStream(part).use { fos -> fos.write(target.readBytes()); fos.fd.sync() }
                    if (!part.renameTo(keep)) throw java.io.IOException("Could not keep a copy of the older project file")
                }
            }
            val bak = backup(p.id)
            bak.delete()
            target.copyTo(bak, overwrite = true)
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException("Could not save project")
        }
        // read the replaced file back; if it is not what was meant, the backup still holds the previous version
        val back = runCatching { json.decodeFromString<Project>(target.readText(Charsets.UTF_8)) }.getOrNull()
        if (back != saved) throw java.io.IOException("Could not save project (the saved file did not read back)")
    }

    fun load(id: String): Project? {
        if (isFromNewerApp(id)) return null
        for (f in listOf(file(id), backup(id))) {
            if (!f.exists()) continue
            try {
                return json.decodeFromString<Project>(f.readText(Charsets.UTF_8))
            } catch (_: Exception) {
                // fall through to the backup
            }
        }
        return null
    }

    fun list(): List<ProjectSummary> =
        (root.listFiles() ?: emptyArray()).filter { it.isDirectory }.mapNotNull { d ->
            val bytes = File(d, "audio").listFiles()?.sumOf { it.length() } ?: 0L
            if (isFromNewerApp(d.name)) {
                val o = runCatching { json.parseToJsonElement(file(d.name).readText(Charsets.UTF_8)).jsonObject }.getOrNull()
                val name = o?.get("name")?.jsonPrimitive?.contentOrNull ?: d.name
                val modified = o?.get("modifiedAt")?.jsonPrimitive?.longOrNull ?: d.lastModified()
                return@mapNotNull ProjectSummary(d.name, name, modified, 0, 0, bytes, newerApp = true)
            }
            val p = load(d.name) ?: return@mapNotNull null
            ProjectSummary(p.id, p.name, p.modifiedAt, p.length, p.tracks.size, bytes)
        }.sortedByDescending { it.modifiedAt }

    fun delete(id: String) { dir(id).deleteRecursively() }

    fun rename(id: String, name: String) { load(id)?.let { save(it.copy(name = name.trim().ifEmpty { it.name })) } }

    /** A filename in the project's audio folder that is not taken yet. */
    fun uniqueAudioName(id: String, base: String): String {
        val dir = audioDir(id)
        val b = safeName(base, "audio")
        var name = "$b.wav"
        var i = 2
        while (File(dir, name).exists()) name = "$b ($i).wav".also { i++ }
        return name
    }

    /**
     * If the app died mid-recording, the WAV on disk is intact up to the last flush. Repair its header and put it
     * on the timeline at its approximate position. Returns the repaired project and a message, or null if nothing to do.
     */
    fun recoverPendingTake(p: Project): Pair<Project, String>? {
        val pt = p.pendingTake ?: return null
        val f = File(audioDir(p.id), pt.file)
        var np = p.copy(pendingTake = null)
        var msg = "A recording was interrupted, but nothing usable had been saved yet."
        if (f.exists() && f.length() > Wav.HEADER_BYTES) {
            val read = runCatching { Wav.repairHeader(f) }
            val frames = read.getOrDefault(0L)
            val passes = pt.passes
            if (read.isFailure) {
                // never turn a read failure into a deletion: the file stays in the project folder
                msg = "A recording was interrupted and its file could not be read. It is kept in the project folder (${pt.file})."
            } else if (passes != null && frames > 0) {
                val trackId = np.track(pt.trackId)?.id ?: np.tracks.lastOrNull()?.id
                if (trackId != null) {
                    // the same cut as a finished session, from the start estimate saved before recording began
                    val clips = LoopPasses.split(passes, pt.file, pt.name, pt.approxStart, frames)
                    for (c in clips) np = Edits.addClip(np, trackId, c)
                    val (full, part) = LoopPasses.counts(clips, passes)
                    msg = "Recovered an interrupted passes recording: $full full ${if (full == 1) "pass" else "passes"}" +
                        (if (part > 0) " and $part partial" else "") + ". Timing is estimated — check it against the beat."
                }
            } else if (frames > SAMPLE_RATE / 10) {
                val trackId = np.track(pt.trackId)?.id ?: np.tracks.lastOrNull()?.id
                if (trackId != null) {
                    val clip = Clip(newId(), pt.file, pt.name, pt.approxStart.coerceAtLeast(0), 0, frames, frames, runCatching { Wav.readInfo(f).channels }.getOrDefault(1))
                    np = Edits.addClip(np, trackId, clip)
                    msg = "Recovered an interrupted recording (${app.booth.model.formatTime(frames)}). " +
                        "Its position is approximate — check the timing against the beat."
                }
            } else f.delete()
        }
        // a session: what the phone played was being recorded beside the microphone
        val pf = pt.playbackFile?.let { File(audioDir(p.id), it) }
        if (pf != null && pf.exists() && pf.length() > Wav.HEADER_BYTES) {
            val frames = runCatching { Wav.repairHeader(pf) }.getOrDefault(0L)
            val trackId = np.track(pt.playbackTrackId)?.id
            if (frames > SAMPLE_RATE / 10 && trackId != null) {
                val channels = runCatching { Wav.readInfo(pf).channels }.getOrDefault(2)
                np = Edits.addClip(np, trackId, Clip(newId(), pt.playbackFile, "Phone (recovered)", pt.approxStart.coerceAtLeast(0), 0, frames, frames, channels))
                msg = "Recovered an interrupted session: the phone audio (${app.booth.model.formatTime(frames)})" +
                    (if (f.exists()) " and the microphone" else "") + ". The two are not lined up with each other — check the timing."
            }
        }
        save(np)
        return np to msg
    }

    /** Where the file as it was on disk is kept when its comp choices had to be repaired on open. */
    fun compRepairCopy(id: String) = File(dir(id), "project.before-comp-repair.json")

    /**
     * Comp choices that don't fit their clips (a hand-edited or damaged file): drop just those, so the stacking order
     * decides there, keep the file as it was beside the project, and say so. Null when every choice is valid.
     */
    fun repairComp(p: Project): Pair<Project, String>? {
        val fixed = p.copy(tracks = p.tracks.map { it.withValidComp() })
        if (fixed == p) return null
        val bad = p.tracks.filter { it.withValidComp() != it }.map { it.name }
        val copy = compRepairCopy(p.id)
        runCatching { if (!copy.exists()) file(p.id).copyTo(copy) }
        return fixed to "Some take choices on ${bad.joinToString()} did not match their takes and were left out; there the newest " +
            "take plays. The file as it was is kept as ${copy.name} in the project folder."
    }

    /** Audio files in the project folder that no clip uses any more. */
    fun unusedAudio(p: Project, alsoKeep: Set<String> = emptySet()): List<File> {
        val used = p.referencedFiles() + alsoKeep
        return (audioDir(p.id).listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".wav") && it.name !in used }
    }
}

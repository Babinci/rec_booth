package app.booth.export

import app.booth.audio.Mixer
import app.booth.audio.SampleFormat
import app.booth.audio.SourceCache
import app.booth.audio.Wav
import app.booth.audio.WavWriter
import app.booth.model.Clip
import app.booth.model.CompRange
import app.booth.model.Layers
import app.booth.model.Piece
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.dbToGain
import app.booth.model.framesToSeconds
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max

class ExportCancelled : RuntimeException("Export cancelled")

/** Reports 0..1 and lets the caller cancel by returning false. */
typealias Progress = (Float) -> Boolean

/**
 * Where a multi-file export goes: one new stream per relative path ("Media/beat.wav"), which the exporter closes
 * before opening the next. Backed by a ZIP, a plain directory, or (on the phone) a folder the musician picked.
 */
fun interface FileSink { fun open(path: String): OutputStream }

/** A [FileSink] writing into [dir] on the file system, creating subfolders as needed. */
fun dirSink(dir: File) = FileSink { path -> File(dir, path).also { it.parentFile?.mkdirs() }.outputStream().buffered(1 shl 16) }

fun safeName(name: String, fallback: String = "Untitled"): String {
    val s = name.map { if (it.code < 32 || it in "/\\:*?\"<>|") '_' else it }.joinToString("").trim().trim('.')
    return s.ifEmpty { fallback }.take(80)
}

private fun sec(frames: Long): String = String.format(Locale.US, "%.10f", framesToSeconds(frames)).trimEnd('0').trimEnd('.').ifEmpty { "0" }
private fun num(v: Double): String = String.format(Locale.US, "%.10f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }

/** Track colours as RGB, shared with the UI palette. */
val TRACK_COLORS_RGB = intArrayOf(0x7C8CFF, 0xFF7A59, 0x3DD6B0, 0xFFC857, 0xE56BD6, 0x5BC0EB)

// ------------------------------------------------------------------ takes in exports

/**
 * How the takes of one track (clips that overlap, only the newest heard) travel to a DAW, so the alternatives stay
 * editable there. What plays first is always exactly what the phone plays: the same pieces, fades and crossfades.
 */
object TakeLayout {
    /** One REAPER item: the heard [piece], with every clip covering all of it as a take, in track order; [active] is heard. */
    class Item(val piece: Piece, val takes: List<Clip>, val active: Int)

    /** Clips that overlap at least one other clip of the track: the ones with alternatives. */
    fun overlapping(clips: List<Clip>): List<Clip> = clips.filterIndexed { i, c ->
        c.length > 0 && clips.withIndex().any { (j, o) -> j != i && o.length > 0 && o.start < c.end && o.end > c.start }
    }

    /**
     * The track as REAPER multi-take items, or null when that would not be faithful: an item can only hold takes that
     * cover all of it, so a clip that covers just part of a heard piece (a short punch-in under a longer take, say)
     * makes the whole track fall back to plain items plus muted "originals" tracks.
     * Overlaps that only fall inside a crossfade (where a neighbouring piece runs on a few ms) are not alternatives.
     */
    fun native(clips: List<Clip>, crossfade: Long, comp: List<CompRange> = emptyList()): List<Item>? {
        val spans = Layers.visible(clips, comp)
        val pieces = Layers.pieces(clips, crossfade, comp)
        return spans.indices.map { i ->
            val s = spans[i]; val pc = pieces[i]
            val takes = ArrayList<Clip>()
            var active = 0
            clips.forEachIndexed { k, c ->
                if (k == s.index) { active = takes.size; takes.add(c); return@forEachIndexed }
                if (c.length <= 0 || c.start >= s.end || c.end <= s.start) return@forEachIndexed
                if (c.start > pc.start || c.end < pc.end) return null
                takes.add(c)
            }
            Item(pc, takes, active)
        }
    }

    /** Overlapping clips packed into as few rows as possible, none overlapping within a row (for "originals" tracks). */
    fun lanes(clips: List<Clip>): List<List<Clip>> {
        val rows = ArrayList<MutableList<Clip>>()
        for (c in overlapping(clips).sortedWith(compareBy({ it.start }, { it.end }))) {
            val row = rows.firstOrNull { it.last().end <= c.start }
            if (row != null) row.add(c) else rows.add(mutableListOf(c))
        }
        return rows
    }
}

// ------------------------------------------------------------------ REAPER

object Rpp {
    /** REAPER's string quoting: pick a quote character the text does not contain. */
    fun quote(s: String): String {
        val clean = s.replace('\n', ' ').replace('\r', ' ')
        return when {
            clean.isEmpty() -> "\"\""
            !clean.contains('"') -> "\"$clean\""
            !clean.contains('\'') -> "'$clean'"
            !clean.contains('`') -> "`$clean`"
            else -> "\"" + clean.replace('"', '\'') + "\""
        }
    }

    /**
     * Build a REAPER project. Audio is referenced as `audio/<file>` relative to the .rpp,
     * so the folder can be moved or unzipped anywhere.
     */
    fun build(p: Project, audioFolder: String = "audio"): String {
        val sb = StringBuilder()
        sb.append("<REAPER_PROJECT 0.1 \"7.0/rec_booth\" ").append(System.currentTimeMillis() / 1000).append('\n')
        sb.append("  RIPPLE 0\n")
        sb.append("  AUTOXFADE 0\n")
        sb.append("  TEMPO ").append(num(p.bpm)).append(" 4 4\n")
        sb.append("  SAMPLERATE ").append(SAMPLE_RATE).append(" 1 0\n")
        sb.append("  <NOTES 0 2\n")
        sb.append("    |Recorded with rec_booth on Android. Project: ").append(p.name.replace('\n', ' ')).append('\n')
        sb.append("  >\n")
        for (t in p.tracks) {
            val rgb = TRACK_COLORS_RGB[t.color.mod(TRACK_COLORS_RGB.size)]
            val bgr = ((rgb and 0xFF) shl 16) or (rgb and 0xFF00) or ((rgb shr 16) and 0xFF)
            sb.append("  <TRACK\n")
            sb.append("    NAME ").append(quote(t.name)).append('\n')
            sb.append("    PEAKCOL ").append(bgr or 0x1000000).append('\n')
            sb.append("    VOLPAN ").append(num(dbToGain(t.gainDb).toDouble())).append(" 0 -1 -1 1\n")
            sb.append("    MUTESOLO ").append(if (t.muted) 1 else 0).append(' ').append(if (t.solo) 2 else 0).append(" 0\n")
            sb.append("    NCHAN 2\n")
            // what is heard: where clips overlap only the top one plays, so each item is a heard piece; the clips
            // underneath come along as the item's other takes (switch takes in REAPER), or, where an item can't hold
            // them faithfully, as muted "originals" tracks below
            val native = TakeLayout.native(t.clips, p.crossfadeFrames, t.comp)
            if (native != null) {
                for (it in native) {
                    val pc = it.piece
                    item(sb, pc.start, pc.length, pc.fadeIn, pc.fadeOut, it.takes.map { c -> c to c.offset + (pc.start - c.start) }, it.active, audioFolder)
                }
            } else {
                for (pc in Layers.pieces(t, p.crossfadeFrames)) item(sb, pc.start, pc.length, pc.fadeIn, pc.fadeOut, listOf(pc.clip to pc.offset), 0, audioFolder)
            }
            sb.append("  >\n")
            if (native == null) {
                val lanes = TakeLayout.lanes(t.clips)
                lanes.forEachIndexed { n, lane ->
                    sb.append("  <TRACK\n")
                    sb.append("    NAME ").append(quote(originalsName(t.name, n, lanes.size))).append('\n')
                    sb.append("    PEAKCOL ").append(bgr or 0x1000000).append('\n')
                    sb.append("    VOLPAN ").append(num(dbToGain(t.gainDb).toDouble())).append(" 0 -1 -1 1\n")
                    sb.append("    MUTESOLO 1 0 0\n")
                    sb.append("    NCHAN 2\n")
                    for (c in lane) {
                        val f = minOf(Layers.EDGE_FADE, c.length / 2)
                        item(sb, c.start, c.length, f, f, listOf(c to c.offset), 0, audioFolder)
                    }
                    sb.append("  >\n")
                }
            }
        }
        sb.append(">\n")
        return sb.toString()
    }

    fun originalsName(track: String, n: Int, of: Int) = if (of == 1) "$track — originals" else "$track — originals ${n + 1}"

    /** One item; [takes] are (clip, source offset at the item start), [active] the one that plays. */
    private fun item(sb: StringBuilder, pos: Long, len: Long, fadeIn: Long, fadeOut: Long, takes: List<Pair<Clip, Long>>, active: Int, audioFolder: String) {
        sb.append("    <ITEM\n")
        sb.append("      POSITION ").append(sec(pos)).append('\n')
        sb.append("      SNAPOFFS 0\n")
        sb.append("      LENGTH ").append(sec(len)).append('\n')
        sb.append("      LOOP 0\n")
        sb.append("      ALLTAKES 0\n")
        sb.append("      FADEIN 0 ").append(sec(fadeIn)).append(" 0 0 0 0 0\n")
        sb.append("      FADEOUT 0 ").append(sec(fadeOut)).append(" 0 0 0 0 0\n")
        sb.append("      MUTE 0 0\n")
        takes.forEachIndexed { k, (c, offset) ->
            if (k > 0) sb.append(if (k == active) "      TAKE SEL\n" else "      TAKE\n")
            sb.append("      NAME ").append(quote(c.name)).append('\n')
            sb.append("      VOLPAN 1 0 1 -1\n")
            sb.append("      SOFFS ").append(sec(offset)).append('\n')
            sb.append("      PLAYRATE 1 1 0 -1 0 0.0025\n")
            sb.append("      CHANMODE 0\n")
            sb.append("      <SOURCE WAVE\n")
            sb.append("        FILE ").append(quote("$audioFolder/${c.file}")).append('\n')
            sb.append("      >\n")
        }
        sb.append("    >\n")
    }
}

// ------------------------------------------------------------------ DAWproject

object DawProjectXml {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        .filter { it.code >= 32 || it == '\t' }

    fun metadata(p: Project): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
        append("<MetaData>\n")
        append("    <Title>").append(esc(p.name)).append("</Title>\n")
        append("    <Comment>Recorded with rec_booth on Android").append(
            if (p.tracks.any { TakeLayout.overlapping(it.clips).isNotEmpty() }) ". Each track plays the takes chosen on the phone; every take " +
                "that overlaps another also has its own muted track (track — take). To hear one, mute the track above it and unmute the take." else "",
        ).append("</Comment>\n")
        append("</MetaData>\n")
    }

    /**
     * DAWproject 1.0 project.xml. The arrangement is expressed in seconds (the app has no tempo map and
     * recordings are not tempo-locked), with each clip pointing straight at its audio file.
     */
    fun project(p: Project, audioFolder: String = "audio"): String = buildString {
        var nextId = 0
        fun id() = "id${nextId++}"
        val masterChannel = id()
        val trackIds = p.tracks.associate { it.id to id() }
        // every take that overlaps another also gets its own muted track, whole, at its real time: unmute one (and mute
        // the track above) to hear it; DAWproject 1.0 has no portable way to say "these are takes of one track"
        class Alt(val track: Track, val clip: Clip, val id: String)
        val alts = p.tracks.associate { t -> t.id to TakeLayout.overlapping(t.clips).map { Alt(t, it, id()) } }

        append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
        append("<Project version=\"1.0\">\n")
        append("    <Application name=\"rec_booth\" version=\"1.0\"/>\n")
        append("    <Transport>\n")
        append("        <Tempo unit=\"bpm\" value=\"").append(num(p.bpm)).append("\" min=\"20\" max=\"999\" id=\"").append(id()).append("\" name=\"Tempo\"/>\n")
        append("        <TimeSignature numerator=\"4\" denominator=\"4\" id=\"").append(id()).append("\"/>\n")
        append("    </Transport>\n")
        append("    <Structure>\n")
        for (t in p.tracks) {
            val rgb = TRACK_COLORS_RGB[t.color.mod(TRACK_COLORS_RGB.size)]
            val color = String.format("#%06x", rgb)
            append("        <Track contentType=\"audio\" loaded=\"true\" id=\"").append(trackIds[t.id]).append("\" name=\"")
                .append(esc(t.name)).append("\" color=\"").append(color).append("\">\n")
            append("            <Channel audioChannels=\"2\" destination=\"").append(masterChannel).append("\" role=\"regular\" solo=\"")
                .append(t.solo).append("\" id=\"").append(id()).append("\">\n")
            append("                <Mute value=\"").append(t.muted).append("\" id=\"").append(id()).append("\" name=\"Mute\"/>\n")
            append("                <Pan max=\"1\" min=\"0\" unit=\"normalized\" value=\"0.5\" id=\"").append(id()).append("\" name=\"Pan\"/>\n")
            append("                <Volume max=\"4\" min=\"0\" unit=\"linear\" value=\"").append(num(dbToGain(t.gainDb).toDouble()))
                .append("\" id=\"").append(id()).append("\" name=\"Volume\"/>\n")
            append("            </Channel>\n")
            append("        </Track>\n")
            for (a in alts[t.id].orEmpty()) {
                append("        <Track contentType=\"audio\" loaded=\"true\" id=\"").append(a.id).append("\" name=\"")
                    .append(esc("${t.name} — ${a.clip.name}")).append("\" color=\"").append(color).append("\">\n")
                append("            <Channel audioChannels=\"2\" destination=\"").append(masterChannel).append("\" role=\"regular\" solo=\"false\" id=\"").append(id()).append("\">\n")
                append("                <Mute value=\"true\" id=\"").append(id()).append("\" name=\"Mute\"/>\n")
                append("                <Pan max=\"1\" min=\"0\" unit=\"normalized\" value=\"0.5\" id=\"").append(id()).append("\" name=\"Pan\"/>\n")
                append("                <Volume max=\"4\" min=\"0\" unit=\"linear\" value=\"").append(num(dbToGain(t.gainDb).toDouble()))
                    .append("\" id=\"").append(id()).append("\" name=\"Volume\"/>\n")
                append("            </Channel>\n")
                append("        </Track>\n")
            }
        }
        append("        <Track contentType=\"audio notes\" loaded=\"true\" id=\"").append(id()).append("\" name=\"Master\">\n")
        append("            <Channel audioChannels=\"2\" role=\"master\" solo=\"false\" id=\"").append(masterChannel).append("\">\n")
        append("                <Mute value=\"false\" id=\"").append(id()).append("\" name=\"Mute\"/>\n")
        append("                <Pan max=\"1\" min=\"0\" unit=\"normalized\" value=\"0.5\" id=\"").append(id()).append("\" name=\"Pan\"/>\n")
        append("                <Volume max=\"4\" min=\"0\" unit=\"linear\" value=\"1\" id=\"").append(id()).append("\" name=\"Volume\"/>\n")
        append("            </Channel>\n")
        append("        </Track>\n")
        append("    </Structure>\n")
        append("    <Arrangement id=\"").append(id()).append("\">\n")
        append("        <Lanes timeUnit=\"seconds\" id=\"").append(id()).append("\">\n")
        for (t in p.tracks) {
            append("            <Lanes track=\"").append(trackIds[t.id]).append("\" id=\"").append(id()).append("\">\n")
            append("                <Clips id=\"").append(id()).append("\">\n")
            for (pc in Layers.pieces(t, p.crossfadeFrames)) clip(pc.clip, pc.start, pc.length, pc.offset, pc.fadeIn, pc.fadeOut, audioFolder, ::id)
            append("                </Clips>\n")
            append("            </Lanes>\n")
            for (a in alts[t.id].orEmpty()) {
                val c = a.clip
                val f = minOf(Layers.EDGE_FADE, c.length / 2)
                append("            <Lanes track=\"").append(a.id).append("\" id=\"").append(id()).append("\">\n")
                append("                <Clips id=\"").append(id()).append("\">\n")
                clip(c, c.start, c.length, c.offset, f, f, audioFolder, ::id)
                append("                </Clips>\n")
                append("            </Lanes>\n")
            }
        }
        append("        </Lanes>\n")
        append("    </Arrangement>\n")
        append("</Project>\n")
    }

    private fun StringBuilder.clip(c: Clip, start: Long, length: Long, offset: Long, fadeIn: Long, fadeOut: Long, audioFolder: String, id: () -> String) {
        append("                    <Clip time=\"").append(sec(start)).append("\" duration=\"").append(sec(length))
            .append("\" contentTimeUnit=\"seconds\" playStart=\"").append(sec(offset))
            .append("\" fadeTimeUnit=\"seconds\" fadeInTime=\"").append(sec(fadeIn)).append("\" fadeOutTime=\"").append(sec(fadeOut))
            .append("\" name=\"").append(esc(c.name)).append("\">\n")
        append("                        <Audio channels=\"").append(c.channels).append("\" duration=\"").append(sec(c.sourceFrames))
            .append("\" sampleRate=\"").append(SAMPLE_RATE).append("\" id=\"").append(id()).append("\">\n")
        append("                            <File path=\"").append(esc("$audioFolder/${c.file}")).append("\"/>\n")
        append("                        </Audio>\n")
        append("                    </Clip>\n")
    }
}

// ------------------------------------------------------------------ writers

object Exporters {
    private const val BLOCK = 8192

    private fun zip(out: File): ZipOutputStream =
        ZipOutputStream(out.outputStream().buffered(1 shl 16)).apply { setLevel(Deflater.BEST_SPEED) }

    private fun ZipOutputStream.text(name: String, content: String) {
        putNextEntry(ZipEntry(name)); write(content.toByteArray(Charsets.UTF_8)); closeEntry()
    }

    /** Each opened path is one entry; closing the stream closes the entry, not the ZIP. */
    private fun ZipOutputStream.sink(prefix: String) = FileSink { path ->
        putNextEntry(ZipEntry(prefix + path))
        val z = this
        object : OutputStream() {
            override fun write(b: Int) = z.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = z.write(b, off, len)
            override fun close() = z.closeEntry()
        }
    }

    private fun FileSink.text(path: String, content: String) = open(path).use { it.write(content.toByteArray(Charsets.UTF_8)) }

    /** A window [from, until) of [source]'s frames, exported as a file of its own. */
    data class Slice(val source: String, val from: Long, val until: Long)

    /**
     * The project as DAW exports see it: each take of a Record passes session gets its own file holding exactly its
     * window of the session recording (the PCM bytes copied unchanged), so trimming a take in the DAW can never reveal
     * the next lap. Every other clip keeps pointing at its file. Returns the view and the files to cut.
     */
    fun passFiles(p: Project): Pair<Project, Map<String, Slice>> {
        val byWindow = HashMap<Slice, String>()
        val slices = LinkedHashMap<String, Slice>()
        val used = p.tracks.flatMap { t -> t.clips.map { it.file } }.toMutableSet()
        val view = p.copy(tracks = p.tracks.map { t ->
            t.copy(clips = t.clips.map { c ->
                if (c.windowFrom == null && c.windowUntil == null) c else {
                    val sl = Slice(c.file, c.sourceFrom, c.sourceUntil)
                    val name = byWindow.getOrPut(sl) {
                        val stem = c.file.removeSuffix(".wav") + " pass ${c.passIndex ?: 1}"
                        var n = "$stem.wav"; var k = 2
                        while (n in used || n in slices) n = "$stem ($k).wav".also { k++ }
                        slices[n] = sl; n
                    }
                    c.copy(file = name, offset = c.offset - sl.from, sourceFrames = sl.until - sl.from, windowFrom = null, windowUntil = null)
                }
            })
        })
        return view to slices
    }

    private fun copyFiles(p: Project, slices: Map<String, Slice>, sources: SourceCache, sink: FileSink, prefix: String, progress: Progress) {
        val files = p.tracks.flatMap { t -> t.clips.map { it.file } }.distinct()
        fun real(f: String) = slices[f]?.source ?: f
        // every take goes along, the ones not heard too, so a missing file is an error even if only a hidden take uses it
        for (t in p.tracks) for (c in t.clips) {
            if (!sources.file(real(c.file)).isFile) throw java.io.IOException("the audio of “${c.name}” on ${t.name} is missing (${real(c.file)})")
        }
        val infos = slices.values.map { it.source }.distinct().associateWith { Wav.readInfo(sources.file(it)) }
        val total = files.sumOf { f -> slices[f]?.let { (it.until - it.from) * infos[it.source]!!.frameBytes } ?: sources.file(f).length() }.coerceAtLeast(1)
        var done = 0L
        val buf = ByteArray(1 shl 16)
        for (f in files) sink.open(prefix + f).use { z ->
            val sl = slices[f]
            if (sl == null) {
                sources.file(f).inputStream().use { ins ->
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        z.write(buf, 0, n)
                        done += n
                        if (!progress(done.toFloat() / total)) throw ExportCancelled()
                    }
                }
            } else {
                val info = infos[sl.source]!!
                val from = sl.from.coerceIn(0, info.frames); val until = sl.until.coerceIn(from, info.frames)
                var left = (until - from) * info.frameBytes
                val float = info.format == SampleFormat.FLOAT32 || info.format == SampleFormat.FLOAT64
                z.write(Wav.header(info.sampleRate, info.channels, info.format.bytes * 8, left, float))
                java.io.RandomAccessFile(sources.file(sl.source), "r").use { raf ->
                    raf.seek(info.dataOffset + from * info.frameBytes)
                    while (left > 0) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        z.write(buf, 0, n)
                        left -= n; done += n
                        if (!progress(done.toFloat() / total)) throw ExportCancelled()
                    }
                }
            }
        }
    }

    /** ZIP with `<name>/<name>.rpp` and `<name>/audio/…`. Unzip anywhere and open the .rpp. */
    /** Timing evidence that travels with an export: README lines, and small files to put next to the audio. */
    class Extra(val lines: List<String> = emptyList(), val files: Map<String, ByteArray> = emptyMap())

    fun reaperZip(project: Project, sources: SourceCache, out: File, extra: Extra = Extra(), progress: Progress) {
        val (p, slices) = passFiles(project)
        val name = safeName(p.name)
        zip(out).use { z ->
            z.text("$name/$name.rpp", Rpp.build(p))
            z.text("$name/README.txt", readme(p, "REAPER project", extra.lines))
            for ((n, bytes) in extra.files) { z.putNextEntry(java.util.zip.ZipEntry("$name/audio/$n")); z.write(bytes); z.closeEntry() }
            copyFiles(p, slices, sources, z.sink(""), "$name/audio/", progress)
        }
    }

    /** Audio subfolder of a folder export; REAPER's own default name for a project's media folder. */
    const val MEDIA = "Media"

    /**
     * The REAPER project as plain files, written into the (already created, empty) project folder behind [sink]:
     * `Media/…` first, then `README.txt`, then `<name>.rpp`, every item pointing at its file by a path relative to
     * the .rpp. The .rpp comes last, so a folder holding one is complete.
     */
    fun reaperFolder(project: Project, sources: SourceCache, sink: FileSink, extra: Extra = Extra(), progress: Progress) {
        val (p, slices) = passFiles(project)
        val name = safeName(p.name)
        copyFiles(p, slices, sources, sink, "$MEDIA/", progress)
        for ((n, bytes) in extra.files) sink.open("$MEDIA/$n").use { it.write(bytes) }
        sink.text("README.txt", readme(p, "REAPER project folder", extra.lines))
        sink.text("$name.rpp", Rpp.build(p, MEDIA))
    }

    /** `.dawproject` container: project.xml + metadata.xml + audio/…  */
    fun dawProject(project: Project, sources: SourceCache, out: File, progress: Progress) {
        val (p, slices) = passFiles(project)
        zip(out).use { z ->
            z.text("project.xml", DawProjectXml.project(p))
            z.text("metadata.xml", DawProjectXml.metadata(p))
            copyFiles(p, slices, sources, z.sink(""), "audio/", progress)
        }
    }

    fun trackIsStereo(t: Track) = t.clips.any { it.channels >= 2 }

    /**
     * One WAV per track, every file starting at 0:00 and running the full project length, so dropping them
     * all at the start of any DAW session lines them up. Edits are baked in; volume, mute and solo are not.
     */
    fun stemsZip(p: Project, sources: SourceCache, out: File, workDir: File, progress: Progress) {
        val name = safeName(p.name)
        val length = p.length
        val tracks = p.tracks.filter { it.clips.isNotEmpty() }
        zip(out).use { z ->
            z.text("$name stems/README.txt", readme(p, "Track stems"))
            val used = HashSet<String>()
            tracks.forEachIndexed { ti, t ->
                var fn = "%02d %s.wav".format(ti + 1, safeName(t.name, "Track"))
                while (!used.add(fn.lowercase())) fn = fn.removeSuffix(".wav") + "_.wav"
                val tmp = File(workDir, "stem-$ti.wav")
                try {
                    renderToWav(p, sources, tmp, length, onlyTrack = t.id, stereo = trackIsStereo(t), gain = 1f, applyGain = false) { f ->
                        progress((ti + f) / tracks.size)
                    }
                    z.putNextEntry(ZipEntry("$name stems/$fn"))
                    tmp.inputStream().use { it.copyTo(z, 1 shl 16) }
                    z.closeEntry()
                } finally {
                    tmp.delete()
                }
            }
        }
    }

    data class MixResult(val peak: Float, val gainApplied: Float)

    /**
     * Stereo mix of what you hear (volume, mute and solo applied). If the summed mix would clip, the whole
     * file is turned down just enough to peak at -0.3 dBFS — no limiter or other processing is applied.
     */
    fun mixWav(p: Project, sources: SourceCache, out: File, bits: Int = 24, progress: Progress): MixResult {
        val length = p.length
        val mixer = Mixer(sources)
        val buf = FloatArray(BLOCK * 2)
        var peak = 0f
        var pos = 0L
        while (pos < length) {
            val n = minOf(BLOCK.toLong(), length - pos).toInt()
            mixer.render(p, pos, n, buf)
            for (i in 0 until n * 2) peak = max(peak, abs(buf[i]))
            pos += n
            if (!progress(0.4f * pos / length.coerceAtLeast(1))) throw ExportCancelled()
        }
        val ceiling = 0.966f // -0.3 dBFS
        val gain = if (peak > ceiling) ceiling / peak else 1f
        renderToWav(p, sources, out, length, onlyTrack = null, stereo = true, gain = gain, applyGain = true, bits = bits) { f ->
            progress(0.4f + 0.6f * f)
        }
        return MixResult(peak, gain)
    }

    private fun renderToWav(
        p: Project, sources: SourceCache, out: File, length: Long, onlyTrack: String?, stereo: Boolean,
        gain: Float, applyGain: Boolean, bits: Int = 24, progress: Progress,
    ) {
        val mixer = Mixer(sources)
        val buf = FloatArray(BLOCK * 2)
        val mono = FloatArray(BLOCK)
        WavWriter(out, SAMPLE_RATE, if (stereo) 2 else 1, bits).use { w ->
            var pos = 0L
            while (pos < length) {
                val n = minOf(BLOCK.toLong(), length - pos).toInt()
                mixer.render(p, pos, n, buf, onlyTrack, applyGain)
                if (stereo) {
                    if (gain != 1f) for (i in 0 until n * 2) buf[i] *= gain
                    w.write(buf, 0, n * 2)
                } else {
                    for (i in 0 until n) mono[i] = buf[i * 2] * gain
                    w.write(mono, 0, n)
                }
                pos += n
                if (!progress(pos.toFloat() / length.coerceAtLeast(1))) throw ExportCancelled()
            }
        }
    }

    fun readme(p: Project, kind: String, timing: List<String> = emptyList()): String = buildString {
        append("$kind exported from rec_booth (Android)\r\n")
        append("Project: ${p.name}\r\n")
        append("Sample rate: $SAMPLE_RATE Hz, tempo: ${num(p.bpm)} BPM (4/4)\r\n\r\n")
        if (kind.startsWith("REAPER")) {
            if (kind.endsWith("folder")) {
                append("Open the .rpp in REAPER. Audio is referenced by relative path ($MEDIA/...), so when you copy\r\n")
                append("or move it, take the whole folder, keeping the $MEDIA folder next to the .rpp.\r\n\r\n")
            } else {
                append("Unzip the whole folder, then open the .rpp in REAPER. Audio is referenced by relative path\r\n")
                append("(audio/...), so keep the audio folder next to the .rpp.\r\n\r\n")
            }
            append("Transferred: track names and order, clip positions, trims and splits, clip edge fades,\r\n")
            append("track volume, mute and solo, tempo.\r\n")
            append("Takes: where takes overlap, the one you chose on the phone plays; the others are the item's\r\n")
            append("other takes (switch takes in REAPER). If a track's takes can't be laid out as item takes, it\r\n")
            append("gets muted \"<track> — originals\" tracks below it with every overlapping take whole.\r\n")

            append("Not transferred (the app has none): effects, pan, automation, markers.\r\n")
        } else {
            append("Every file starts at 0:00 and has the same length. Import them all at the same position.\r\n")
            append("Clip edits are baked in. Track volume, mute and solo are NOT applied.\r\n")
        }
        append("\r\nTracks:\r\n")
        for (t in p.tracks) append("  - ${t.name}: ${t.clips.size} clip(s), volume ${"%.1f".format(Locale.US, t.gainDb)} dB${if (t.muted) ", muted" else ""}\r\n")
        if (timing.isNotEmpty()) {
            append("\r\nTiming (how each recording was placed; the .bt.json files next to the audio hold the detail):\r\n")
            for (l in timing) append("  - $l\r\n")
        }
    }

    /** Stream helper for saving an exported file to a user-picked destination. */
    fun copy(from: File, to: OutputStream, progress: Progress) {
        val total = from.length().coerceAtLeast(1)
        var done = 0L
        val buf = ByteArray(1 shl 16)
        from.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                to.write(buf, 0, n)
                done += n
                if (!progress(done.toFloat() / total)) throw ExportCancelled()
            }
        }
        to.flush()
    }
}

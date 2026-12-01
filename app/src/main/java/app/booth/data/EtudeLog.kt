package app.booth.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** What the Bluetooth link did during an etude (only when playback was over Bluetooth). */
@Serializable
data class EtudeBt(
    val aligned: Boolean,
    val latencyMs: Double? = null,
    val jumps: Int? = null,
    val maxJumpMs: Double? = null,
    val dropouts: Int? = null,
    val driftMs: Double? = null,
)

/**
 * One recording session ("etude"): which beat, when, how long, how many laps, and over what. No audio, no file names.
 */
@Serializable
data class Etude(
    val id: String,
    val beat: String,
    /** ISO-8601, UTC. */
    val startedAt: String,
    val durationMs: Long,
    /** "take" or "passes". */
    val mode: String,
    val passes: Int,
    val partialPasses: Int = 0,
    /** "bt", "wired", "usb" or "speaker". */
    val route: String,
    val output: String = "",
    val bt: EtudeBt? = null,
    val app: String,
)

/** The practice diary. Every session is appended to `log.jsonl` on the phone; it never leaves the phone. */
class EtudeLog(private val dir: File) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    }

    private val log get() = File(dir, "log.jsonl")

    @Synchronized
    fun add(e: Etude) {
        dir.mkdirs()
        log.appendText(json.encodeToString(e) + "\n")
    }

    @Synchronized fun all(): List<Etude> = read(log)

    /** Sessions and total time of the local day [day] (yyyy-MM-dd, as [startedAt] begins in local time [zone]). */
    fun day(day: java.time.LocalDate, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Pair<Int, Long> {
        val of = all().filter { runCatching { java.time.Instant.parse(it.startedAt).atZone(zone).toLocalDate() == day }.getOrDefault(false) }
        return of.size to of.sumOf { it.durationMs }
    }

    private fun read(f: File): List<Etude> =
        if (!f.exists()) emptyList() else f.readLines().mapNotNull { line -> runCatching { json.decodeFromString<Etude>(line) }.getOrNull() }

}

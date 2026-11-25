package app.booth.audio

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Waveform overview: absolute peak per [BUCKET] frames (mono fold-down), with coarser levels for zoomed-out drawing.
 * Values are 0..255.
 */
class Peaks(val base: ByteArray, val count: Int) {
    companion object {
        const val BUCKET = 128
        private const val FACTOR = 4
        private const val MAGIC = 0x424B5031 // "BKP1"

        fun compute(src: WavSource, onProgress: ((Float) -> Unit)? = null): Peaks {
            val n = ((src.frames + BUCKET - 1) / BUCKET).toInt()
            val out = ByteArray(n)
            val block = BUCKET * 64
            val l = FloatArray(block)
            val r = FloatArray(block)
            var frame = 0L
            var b = 0
            while (frame < src.frames) {
                val c = minOf(block.toLong(), src.frames - frame).toInt()
                src.read(frame, c, l, r, 0)
                var i = 0
                while (i < c) {
                    val e = minOf(i + BUCKET, c)
                    var pk = 0f
                    for (k in i until e) pk = max(pk, max(abs(l[k]), abs(r[k])))
                    out[b++] = toByte(pk)
                    i = e
                }
                frame += c
                onProgress?.invoke(frame.toFloat() / src.frames)
            }
            return Peaks(out, n)
        }

        fun toByte(peak: Float): Byte = (peak.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()

        fun load(file: File): Peaks? = try {
            DataInputStream(file.inputStream().buffered()).use { d ->
                if (d.readInt() != MAGIC) return null
                val n = d.readInt()
                val arr = ByteArray(n)
                d.readFully(arr)
                Peaks(arr, n)
            }
        } catch (e: Exception) { null }

        fun loadOrCompute(wav: File, src: WavSource): Peaks {
            val pk = File(wav.parentFile, wav.name + ".pk")
            if (pk.exists() && pk.lastModified() >= wav.lastModified()) {
                load(pk)?.let { if (it.count == ((src.frames + BUCKET - 1) / BUCKET).toInt()) return it }
            }
            val p = compute(src)
            runCatching { p.save(pk) }
            return p
        }
    }

    /** levels[0] = base; each next level is the max over FACTOR entries of the previous. */
    private val levels: List<ByteArray>
    private val counts: IntArray

    init {
        val ls = ArrayList<ByteArray>()
        val cs = ArrayList<Int>()
        ls.add(base); cs.add(count)
        var cur = base
        var n = count
        while (n > 64) {
            val nn = (n + FACTOR - 1) / FACTOR
            val next = ByteArray(nn)
            for (i in 0 until nn) {
                var m = 0
                val e = minOf((i + 1) * FACTOR, n)
                for (k in i * FACTOR until e) m = max(m, cur[k].toInt() and 0xFF)
                next[i] = m.toByte()
            }
            ls.add(next); cs.add(nn)
            cur = next; n = nn
        }
        levels = ls
        counts = cs.toIntArray()
    }

    fun save(file: File) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { d ->
            d.writeInt(MAGIC); d.writeInt(count); d.write(base, 0, count)
        }
        tmp.renameTo(file)
    }

    /** Peak (0..1) over source frames [from, to). */
    fun peak(from: Long, to: Long): Float {
        if (count == 0 || to <= from) return 0f
        var size = BUCKET.toLong()
        var level = 0
        // choose the coarsest level that still has at least ~1 entry per query
        while (level + 1 < levels.size && size * FACTOR <= (to - from)) { size *= FACTOR; level++ }
        val arr = levels[level]
        val n = counts[level]
        var a = (from / size).toInt().coerceIn(0, n - 1)
        val b = ((to - 1) / size).toInt().coerceIn(a, n - 1)
        var m = 0
        while (a <= b) { m = max(m, arr[a].toInt() and 0xFF); a++ }
        return m / 255f
    }
}

/** Grows while a take is being recorded so the timeline can draw the waveform live. */
class LivePeaks {
    @Volatile var data = ByteArray(4096); private set
    @Volatile var count = 0; private set
    private var acc = 0f
    private var accN = 0

    fun reset() { count = 0; acc = 0f; accN = 0 }

    fun add(samples: FloatArray, offset: Int, n: Int) {
        for (i in offset until offset + n) {
            val a = abs(samples[i])
            if (a > acc) acc = a
            if (++accN == Peaks.BUCKET) {
                if (count == data.size) data = data.copyOf(data.size * 2)
                data[count] = Peaks.toByte(acc)
                count++
                acc = 0f; accN = 0
            }
        }
    }

    fun peak(from: Long, to: Long): Float {
        val d = data
        val n = minOf(count, d.size)
        if (n == 0) return 0f
        var a = (from / Peaks.BUCKET).toInt()
        val b = minOf(((to - 1) / Peaks.BUCKET).toInt(), n - 1)
        if (a > b) return 0f
        if (a < 0) a = 0
        var m = 0
        val stepBy = maxOf(1, (b - a) / 32)
        while (a <= b) { m = max(m, d[a].toInt() and 0xFF); a += stepBy }
        return m / 255f
    }
}

package app.booth.audio

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class WavFormatException(msg: String) : IOException(msg)

enum class SampleFormat(val bytes: Int) { PCM8(1), PCM16(2), PCM24(3), PCM32(4), FLOAT32(4), FLOAT64(8) }

data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val format: SampleFormat,
    val dataOffset: Long,
    val frames: Long,
) {
    val frameBytes: Int get() = channels * format.bytes
}

object Wav {
    const val HEADER_BYTES = 44

    /**
     * Parse a RIFF/WAVE header. Tolerates a stale or zero data size (an interrupted recording):
     * the data chunk is then taken to run to the end of the file.
     */
    fun readInfo(file: File): WavInfo = RandomAccessFile(file, "r").use { raf ->
        val fileLen = raf.length()
        if (fileLen < 12) throw WavFormatException("Not a WAV file (too short)")
        val head = ByteArray(12)
        raf.readFully(head)
        val hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(head, 0, 4, Charsets.US_ASCII)
        val wave = String(head, 8, 4, Charsets.US_ASCII)
        if ((riff != "RIFF" && riff != "RF64") || wave != "WAVE") throw WavFormatException("Not a WAV file")
        hb.position(4)

        var sampleRate = 0
        var channels = 0
        var format: SampleFormat? = null
        var pos = 12L
        val chunkHead = ByteArray(8)
        while (pos + 8 <= fileLen) {
            raf.seek(pos)
            raf.readFully(chunkHead)
            val id = String(chunkHead, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(chunkHead, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    if (size < 16) throw WavFormatException("Bad fmt chunk")
                    val fmt = ByteArray(minOf(size, 40L).toInt())
                    raf.readFully(fmt)
                    val fb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    var tag = fb.short.toInt() and 0xFFFF
                    channels = fb.short.toInt() and 0xFFFF
                    sampleRate = fb.int
                    fb.int // byte rate
                    fb.short // block align
                    val bits = fb.short.toInt() and 0xFFFF
                    if (tag == 0xFFFE && fmt.size >= 26) {
                        // WAVE_FORMAT_EXTENSIBLE: the real tag is the first two bytes of the sub-format GUID
                        tag = ByteBuffer.wrap(fmt, 24, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    }
                    format = when {
                        tag == 1 && bits == 8 -> SampleFormat.PCM8
                        tag == 1 && bits == 16 -> SampleFormat.PCM16
                        tag == 1 && bits == 24 -> SampleFormat.PCM24
                        tag == 1 && bits == 32 -> SampleFormat.PCM32
                        tag == 3 && bits == 32 -> SampleFormat.FLOAT32
                        tag == 3 && bits == 64 -> SampleFormat.FLOAT64
                        else -> throw WavFormatException("Unsupported WAV encoding (format $tag, $bits-bit)")
                    }
                }
                "data" -> {
                    val f = format ?: throw WavFormatException("WAV data before format")
                    if (channels < 1 || sampleRate < 1) throw WavFormatException("Bad WAV format")
                    val available = fileLen - body
                    val dataLen = if (size == 0L || size == 0xFFFFFFFFL || size > available) available else size
                    val frameBytes = channels * f.bytes
                    return@use WavInfo(sampleRate, channels, f, body, dataLen / frameBytes)
                }
            }
            pos = body + size + (size and 1)
        }
        throw WavFormatException("WAV has no audio data")
    }

    fun header(sampleRate: Int, channels: Int, bits: Int, dataBytes: Long, float: Boolean = false): ByteArray {
        val b = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val blockAlign = channels * bits / 8
        val d = minOf(dataBytes, 0xFFFFFFFFL - 36).toInt()
        b.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + d)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        b.putShort((if (float) 3 else 1).toShort()).putShort(channels.toShort())
        b.putInt(sampleRate).putInt(sampleRate * blockAlign)
        b.putShort(blockAlign.toShort()).putShort(bits.toShort())
        b.put("data".toByteArray(Charsets.US_ASCII)).putInt(d)
        return b.array()
    }

    /**
     * Rewrite the size fields of one of our own recordings (canonical 44-byte header, data runs to end of file)
     * from its real file length. Returns the number of frames.
     */
    fun repairHeader(file: File): Long {
        RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            if (len < HEADER_BYTES) return 0
            val info = readInfo(file)
            if (info.dataOffset != HEADER_BYTES.toLong()) return info.frames
            val frames = (len - HEADER_BYTES) / info.frameBytes
            val dataBytes = frames * info.frameBytes
            raf.seek(4); raf.write(le32((36 + dataBytes).toInt()))
            raf.seek(40); raf.write(le32(dataBytes.toInt()))
            return frames
        }
    }

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
}

/**
 * Streaming PCM WAV writer (16 or 24-bit). The header is refreshed on [checkpoint], so a file cut short by a crash
 * or power loss is still a valid WAV up to the last checkpoint (and recoverable past it from the file length).
 */
class WavWriter(val file: File, val sampleRate: Int, val channels: Int, val bits: Int = 24) : Closeable {
    private val raf = RandomAccessFile(file, "rw")
    private val bytesPerSample = bits / 8
    private val buf = ByteArray(64 * 1024)
    private var bufLen = 0
    private var dataBytes = 0L
    private var closed = false

    val frames: Long get() = dataBytes / (bytesPerSample * channels)

    init {
        require(bits == 16 || bits == 24)
        raf.setLength(0)
        raf.write(Wav.header(sampleRate, channels, bits, 0))
    }

    /** Write [count] interleaved samples from [src] starting at [offset]. */
    fun write(src: FloatArray, offset: Int, count: Int) {
        var i = offset
        val end = offset + count
        while (i < end) {
            if (bufLen + bytesPerSample > buf.size) flushBuffer()
            val x = src[i++]
            val c = if (x > 1f) 1f else if (x < -1f) -1f else x
            if (bits == 24) {
                val v = Math.round(c * 8388607f)
                buf[bufLen++] = v.toByte()
                buf[bufLen++] = (v shr 8).toByte()
                buf[bufLen++] = (v shr 16).toByte()
            } else {
                val v = Math.round(c * 32767f)
                buf[bufLen++] = v.toByte()
                buf[bufLen++] = (v shr 8).toByte()
            }
        }
    }

    /** Write [count] bytes that are already little-endian PCM in this file's format (whole frames). */
    fun writeRaw(src: ByteArray, count: Int) {
        flushBuffer()
        raf.write(src, 0, count)
        dataBytes += count
    }

    private fun flushBuffer() {
        if (bufLen > 0) {
            raf.write(buf, 0, bufLen)
            dataBytes += bufLen
            bufLen = 0
        }
    }

    /** Flush buffered audio and make the header describe everything written so far. */
    fun checkpoint() {
        flushBuffer()
        val end = raf.filePointer
        raf.seek(0)
        raf.write(Wav.header(sampleRate, channels, bits, dataBytes))
        raf.seek(end)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            checkpoint()
            raf.fd.sync()
        } finally {
            raf.close()
        }
    }
}

/** Random-access, memory-mapped WAV reader used by the mixer, exporters and waveform builder. */
class WavSource(val file: File) : Closeable {
    val info: WavInfo = Wav.readInfo(file)
    private val raf = RandomAccessFile(file, "r")
    private val map: ByteBuffer

    val frames: Long get() = info.frames
    val channels: Int get() = info.channels

    init {
        val bytes = info.frames * info.frameBytes
        if (bytes > Int.MAX_VALUE) throw WavFormatException("Audio file too large (over 2 GB)")
        map = raf.channel.map(FileChannel.MapMode.READ_ONLY, info.dataOffset, bytes).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun sample(pos: Int): Float = when (info.format) {
        SampleFormat.PCM16 -> map.getShort(pos) * (1f / 32768f)
        SampleFormat.PCM24 -> {
            val v = (map.get(pos).toInt() and 0xFF) or ((map.get(pos + 1).toInt() and 0xFF) shl 8) or (map.get(pos + 2).toInt() shl 16)
            v * (1f / 8388608f)
        }
        SampleFormat.FLOAT32 -> map.getFloat(pos)
        SampleFormat.PCM32 -> map.getInt(pos) * (1f / 2147483648f)
        SampleFormat.PCM8 -> ((map.get(pos).toInt() and 0xFF) - 128) * (1f / 128f)
        SampleFormat.FLOAT64 -> map.getDouble(pos).toFloat()
    }

    /**
     * Read [count] frames starting at source frame [frame] into [left]/[right] at [outOffset] (overwrites).
     * Mono sources are copied to both sides; channels beyond the first two are ignored.
     * Frames outside the file read as silence.
     */
    fun read(frame: Long, count: Int, left: FloatArray, right: FloatArray, outOffset: Int) {
        val fb = info.frameBytes
        val sb = info.format.bytes
        val stereo = info.channels >= 2
        for (i in 0 until count) {
            val f = frame + i
            if (f < 0 || f >= info.frames) {
                left[outOffset + i] = 0f; right[outOffset + i] = 0f
            } else {
                val p = (f * fb).toInt()
                val l = sample(p)
                left[outOffset + i] = l
                right[outOffset + i] = if (stereo) sample(p + sb) else l
            }
        }
    }

    override fun close() { raf.close() }
}

/** Opens project audio files on demand and keeps them mapped. Safe to use from the audio thread and the UI. */
class SourceCache(private val audioDir: File) : Closeable {
    private val open = java.util.concurrent.ConcurrentHashMap<String, WavSource>()
    private val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun get(name: String): WavSource? {
        open[name]?.let { return it }
        if (name in failed) return null
        return try {
            val s = WavSource(File(audioDir, name))
            open.putIfAbsent(name, s)?.also { s.close() } ?: s
        } catch (e: Exception) {
            failed.add(name); null
        }
    }

    fun file(name: String) = File(audioDir, name)
    fun forget(name: String) { failed.remove(name); open.remove(name)?.close() }
    override fun close() { open.values.forEach { runCatching { it.close() } }; open.clear() }
}

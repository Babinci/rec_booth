package app.booth.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import app.booth.model.SAMPLE_RATE
import java.io.File
import java.nio.ByteOrder

class ImportException(message: String) : Exception(message)

data class ImportedAudio(val frames: Long, val channels: Int, val sourceRate: Int, val resampled: Boolean)

/**
 * Turns any audio the phone can decode (WAV, MP3, M4A/AAC, FLAC, OGG…) into a 24-bit WAV at the project rate
 * inside the project folder. Importing a copy means the project never depends on the original file or on Drive.
 */
object BeatImporter {
    fun displayName(context: Context, uri: Uri): String {
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        }
        return (name ?: uri.lastPathSegment ?: "Beat").substringAfterLast('/')
    }

    /** @param progress 0..1; return false to cancel. */
    fun import(context: Context, uri: Uri, out: File, progress: (Float) -> Boolean): ImportedAudio {
        // 1) Plain WAV: read it ourselves so 24-bit / float files keep their full resolution.
        val tmp = File(out.parentFile, out.name + ".src")
        try {
            val head = ByteArray(12)
            val n = context.contentResolver.openInputStream(uri)?.use { it.read(head) } ?: throw ImportException("Could not open the file")
            val isWav = n == 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
            if (isWav) {
                context.contentResolver.openInputStream(uri)!!.use { ins -> tmp.outputStream().use { ins.copyTo(it, 1 shl 16) } }
                val viaWav = runCatching { importWav(tmp, out, progress) }
                if (viaWav.isSuccess) return viaWav.getOrThrow()
                if (viaWav.exceptionOrNull() is ImportException) throw viaWav.exceptionOrNull()!!
                // unusual WAV flavour: fall through to the platform decoder
            }
        } finally {
            tmp.delete()
        }
        return importViaCodec(context, uri, out, progress)
    }

    private class Sink(val out: File, val channels: Int, val inRate: Int) {
        private val outCh = if (channels >= 2) 2 else 1
        private val writer = WavWriter(out, SAMPLE_RATE, outCh, 24)
        private val resamplers = if (inRate != SAMPLE_RATE) Array(outCh) { Resampler(inRate, SAMPLE_RATE) } else null
        private var inFrames = 0L
        private var chanBuf = Array(outCh) { FloatArray(0) }
        private val outLists = Array(outCh) { FloatBuffer() }
        private var inter = FloatArray(0)

        /** [data] is interleaved with [channels] channels. */
        fun write(data: FloatArray, frames: Int) {
            if (frames == 0) return
            inFrames += frames
            if (resamplers == null && channels == outCh) { writer.write(data, 0, frames * outCh); return }
            if (chanBuf[0].size < frames) chanBuf = Array(outCh) { FloatArray(frames) }
            for (c in 0 until outCh) { val b = chanBuf[c]; for (i in 0 until frames) b[i] = data[i * channels + c] }
            if (resamplers == null) { emit(chanBuf, frames); return }
            for (c in 0 until outCh) { val l = outLists[c]; l.clear(); resamplers[c].process(chanBuf[c], 0, frames) { l.add(it) } }
            emitLists()
        }

        private fun emitLists() {
            val n = outLists[0].size
            if (inter.size < n * outCh) inter = FloatArray(n * outCh)
            for (c in 0 until outCh) { val l = outLists[c].data; for (i in 0 until n) inter[i * outCh + c] = l[i] }
            writer.write(inter, 0, n * outCh)
        }

        private fun emit(ch: Array<FloatArray>, n: Int) {
            if (inter.size < n * outCh) inter = FloatArray(n * outCh)
            for (c in 0 until outCh) for (i in 0 until n) inter[i * outCh + c] = ch[c][i]
            writer.write(inter, 0, n * outCh)
        }

        fun finish(): ImportedAudio {
            if (resamplers != null) {
                for (c in 0 until outCh) { val l = outLists[c]; l.clear(); resamplers[c].finish(inFrames) { l.add(it) } }
                emitLists()
            }
            writer.close()
            return ImportedAudio(writer.frames, outCh, inRate, resamplers != null)
        }

        fun abort() { runCatching { writer.close() }; out.delete() }
    }

    private class FloatBuffer {
        var data = FloatArray(8192); var size = 0
        fun clear() { size = 0 }
        fun add(v: Float) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
    }

    private fun importWav(src: File, out: File, progress: (Float) -> Boolean): ImportedAudio {
        WavSource(src).use { s ->
            if (s.frames == 0L) throw ImportException("That file has no audio in it")
            val ch = if (s.channels >= 2) 2 else 1
            val sink = Sink(out, ch, s.info.sampleRate)
            try {
                val block = 16384
                val l = FloatArray(block); val r = FloatArray(block); val inter = FloatArray(block * ch)
                var pos = 0L
                while (pos < s.frames) {
                    val n = minOf(block.toLong(), s.frames - pos).toInt()
                    s.read(pos, n, l, r, 0)
                    if (ch == 2) for (i in 0 until n) { inter[i * 2] = l[i]; inter[i * 2 + 1] = r[i] } else System.arraycopy(l, 0, inter, 0, n)
                    sink.write(inter, n)
                    pos += n
                    if (!progress(pos.toFloat() / s.frames)) { sink.abort(); throw ImportException("Import cancelled") }
                }
                return sink.finish()
            } catch (e: Exception) {
                sink.abort(); throw e
            }
        }
    }

    private fun importViaCodec(context: Context, uri: Uri, out: File, progress: (Float) -> Boolean): ImportedAudio {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        var sink: Sink? = null
        try {
            try { ex.setDataSource(context, uri, null) } catch (e: Exception) { throw ImportException("This file type is not supported") }
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { trackIndex = i; format = f; break }
            }
            if (trackIndex < 0 || format == null) throw ImportException("No audio found in that file")
            ex.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            // ask for float output where the decoder can do it (keeps >16-bit sources intact)
            runCatching { format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
            codec = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) { throw ImportException("This phone cannot decode $mime") }
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var floats = FloatArray(0)
            var stall = 0
            while (!outputDone) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, size, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        encoding = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    }
                    oi >= 0 -> {
                        stall = 0
                        if (info.size > 0) {
                            if (sink == null) sink = Sink(out, channels, rate)
                            val bb = codec.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                            bb.position(info.offset); bb.limit(info.offset + info.size)
                            val samples: Int
                            when (encoding) {
                                AudioFormat.ENCODING_PCM_FLOAT -> {
                                    val fb = bb.asFloatBuffer(); samples = fb.remaining()
                                    if (floats.size < samples) floats = FloatArray(samples)
                                    fb.get(floats, 0, samples)
                                }
                                AudioFormat.ENCODING_PCM_16BIT -> {
                                    val sb = bb.asShortBuffer(); samples = sb.remaining()
                                    if (floats.size < samples) floats = FloatArray(samples)
                                    for (i in 0 until samples) floats[i] = sb.get(i) * (1f / 32768f)
                                }
                                else -> throw ImportException("Unsupported decoded audio format")
                            }
                            sink!!.write(floats, samples / channels)
                            if (durationUs > 0 && !progress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))) {
                                throw ImportException("Import cancelled")
                            }
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    else -> if (inputDone && ++stall > 500) outputDone = true
                }
            }
            val s = sink ?: throw ImportException("That file has no audio in it")
            val res = s.finish()
            if (res.frames == 0L) { out.delete(); throw ImportException("That file has no audio in it") }
            return res
        } catch (e: Exception) {
            sink?.abort()
            if (e is ImportException) throw e
            throw ImportException("Could not read that audio file (${e.javaClass.simpleName})")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { ex.release() }
        }
    }
}

package app.booth.export

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import app.booth.audio.Wav
import java.io.File
import java.io.RandomAccessFile

/** Encodes a 16-bit PCM WAV to AAC-LC in an .m4a container, for sharing a small listening copy. */
object M4aEncoder {
    fun encode(wav: File, out: File, bitrate: Int = 256_000, progress: Progress) {
        val info = Wav.readInfo(wav)
        require(info.format.bytes == 2) { "16-bit input expected" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, info.sampleRate, info.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val raf = RandomAccessFile(wav, "r")
        var muxerStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            raf.seek(info.dataOffset)
            val totalBytes = info.frames * info.frameBytes
            var readBytes = 0L
            val chunk = ByteArray(8192 - 8192 % info.frameBytes)
            val bi = MediaCodec.BufferInfo()
            var track = -1
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val want = minOf(chunk.size.toLong(), buf.remaining().toLong() - buf.remaining() % info.frameBytes, totalBytes - readBytes).toInt()
                        val pts = readBytes / info.frameBytes * 1_000_000L / info.sampleRate
                        if (want <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            raf.readFully(chunk, 0, want)
                            buf.put(chunk, 0, want)
                            readBytes += want
                            codec.queueInputBuffer(ii, 0, want, pts, 0)
                            if (!progress(readBytes.toFloat() / totalBytes)) throw ExportCancelled()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(bi, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start(); muxerStarted = true
                    }
                    oi >= 0 -> {
                        val ob = codec.getOutputBuffer(oi)!!
                        if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                        if (bi.size > 0 && muxerStarted) {
                            ob.position(bi.offset); ob.limit(bi.offset + bi.size)
                            muxer.writeSampleData(track, ob, bi)
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { raf.close() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
    }
}

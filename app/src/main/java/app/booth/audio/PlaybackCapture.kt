package app.booth.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import app.booth.model.SAMPLE_RATE
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Records what other apps on the phone are playing (Android's playback capture) into a 16-bit WAV at the project
 * rate, next to the microphone take of the same session. The copy is taken inside Android's mixer, before the
 * loudspeaker, headphones or Bluetooth link: full digital quality, whatever the volume, and earlier than anyone
 * hears it by the whole output delay (docs/playback-capture.md).
 *
 * The file is this session's clock: [timelineOf] says which timeline frame the capture held at a moment of the
 * monotonic clock, which is what the microphone take is placed by.
 */
class PlaybackCapture {
    class Result(
        val file: File,
        val frames: Long,
        val channels: Int,
        /** Frames in blocks that held any sound at all (an app that forbids capture arrives as exact zeros). */
        val heardFrames: Long,
        /** File frame of the first sound, or -1. */
        val firstHeardFrame: Long,
        /** True when Android's own timestamps described the capture; false: block arrival times were used. */
        val hardwareClock: Boolean,
        /** Zero frames written because Android delivered nothing for a while (the file keeps real time). */
        val paddedFrames: Long,
        /** Android ended the capture before Stop (the user revoked it, or the system did). */
        val revoked: Boolean,
        val error: String?,
    )

    @Volatile private var session: Session? = null

    val active: Boolean get() = session != null
    /** Frames written so far. */
    val frames: Long get() = session?.written ?: 0L
    /** Loudest sample since the last call, 0..1 (for the meter). */
    fun pollPeak(): Float = session?.let { val p = it.peakAcc; it.peakAcc = 0f; p } ?: 0f
    /** Milliseconds since the capture last held any sound; Long.MAX_VALUE if it never did. */
    fun silentForMs(): Long = session?.let { if (it.lastSoundNs == 0L) Long.MAX_VALUE else (System.nanoTime() - it.lastSoundNs) / 1_000_000 } ?: Long.MAX_VALUE
    val everHeard: Boolean get() = (session?.heard ?: 0L) > 0
    val revoked: Boolean get() = session?.revoked ?: false

    /** Timeline frame the capture held at [monoNs] (System.nanoTime clock), with frame 0 of the file at [origin]. */
    fun timelineOf(monoNs: Double, origin: Long): Double? {
        val s = session ?: return null
        val t0 = s.t0Ns
        if (t0.isNaN()) return null
        return origin + (monoNs - t0) / NS_PER_FRAME
    }
    val hardwareClock: Boolean get() = session?.hwClock ?: false

    /**
     * Start capturing into [file]. Call after the foreground service of type mediaProjection is up.
     * [ownOnly]: capture rec_booth's own sound alone (the phone-audio click test) instead of everyone else's.
     * Returns null on success, or what went wrong.
     */
    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection, file: File, ownOnly: Boolean = false, onRevoked: () -> Unit): String? {
        if (session != null) return "Already capturing"
        val main = Handler(Looper.getMainLooper())
        var s: Session? = null
        val callback = object : MediaProjection.Callback() {
            override fun onStop() { s?.let { if (it.running) { it.revoked = true; onRevoked() } } }
        }
        try {
            projection.registerCallback(callback, main)
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                // never rec_booth's own sound; the click test is the opposite: its own clicks and nothing else
                .let { if (ownOnly) it.addMatchingUid(Process.myUid()) else it.excludeUid(Process.myUid()) }
                .build()
            var rec: AudioRecord? = null
            var channels = 2
            for (ch in intArrayOf(2, 1)) {
                val mask = if (ch == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                val r = runCatching {
                    AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        // about a second, so a busy moment never drops audio
                        .setBufferSizeInBytes(max(min * 4, SAMPLE_RATE * 2 * ch)).build()
                }.getOrNull()
                if (r != null && r.state == AudioRecord.STATE_INITIALIZED) { rec = r; channels = ch; break }
                r?.release()
            }
            if (rec == null) { runCatching { projection.unregisterCallback(callback) }; runCatching { projection.stop() }; return "This phone would not open playback capture at 48 kHz" }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release(); runCatching { projection.unregisterCallback(callback) }; runCatching { projection.stop() }
                return "Android would not start playback capture"
            }
            s = Session(projection, callback, rec, channels, file)
            session = s
            s.start()
            Log.i(TAG, "capture started: $SAMPLE_RATE Hz, $channels ch, 16-bit")
            return null
        } catch (e: Exception) {
            Log.e(TAG, "capture start failed", e)
            runCatching { projection.unregisterCallback(callback) }; runCatching { projection.stop() }
            return e.message ?: e.javaClass.simpleName
        }
    }

    /** Stop, close the file, give the projection back. Null if nothing was running. */
    fun stop(): Result? {
        val s = session ?: return null
        s.running = false
        if (Thread.currentThread() !== s) runCatching { s.join(2500) }
        runCatching { s.writer.close() }
        runCatching { s.projection.unregisterCallback(s.callback) }
        runCatching { s.projection.stop() }
        session = null
        val frames = runCatching { Wav.readInfo(s.file).frames }.getOrDefault(s.written)
        Log.i(TAG, "capture stopped: $frames frames, heard ${s.heard}, padded ${s.padded}, hwClock ${s.hwClock}, revoked ${s.revoked}")
        return Result(s.file, frames, s.channels, s.heard, s.firstHeard, s.hwClock, s.padded, s.revoked, s.failed)
    }

    private class Session(val projection: MediaProjection, val callback: MediaProjection.Callback, val record: AudioRecord, val channels: Int, val file: File) : Thread("booth-capture") {
        val writer = WavWriter(file, SAMPLE_RATE, channels, 16)
        @Volatile var running = true
        @Volatile var revoked = false
        @Volatile var written = 0L
        @Volatile var heard = 0L
        @Volatile var firstHeard = -1L
        @Volatile var padded = 0L
        @Volatile var peakAcc = 0f
        @Volatile var lastSoundNs = 0L
        @Volatile var t0Ns = Double.NaN
        @Volatile var hwClock = false
        @Volatile var failed: String? = null
        private val ts = AudioTimestamp()

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val block = SAMPLE_RATE / 50 // 20 ms
            val buf = ShortArray(block * channels)
            val bytes = ByteArray(buf.size * 2)
            val clock = CaptureClock()
            var startNs = 0L
            var lastDataNs = System.nanoTime()
            var lastCheckpoint = 0L
            var lastStamp = 0L
            var read = 0L // frames Android delivered (without padding)
            try {
                while (running) {
                    val n = record.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                    val now = System.nanoTime()
                    if (n < 0) { failed = "Playback capture stopped (error $n)"; break }
                    if (n == 0) {
                        // Nothing came. Android normally keeps delivering (zeros when nothing plays); should it ever
                        // stall, zeros are written so that the file stays on the clock.
                        if (startNs != 0L && now - lastDataNs > STALL_NS) {
                            val due = ((now - startNs) / NS_PER_FRAME).toLong() - written - SAMPLE_RATE / 20
                            if (due > 0) {
                                var left = due
                                java.util.Arrays.fill(bytes, 0)
                                while (left > 0) { val k = minOf(left, block.toLong()).toInt(); writer.writeRaw(bytes, k * channels * 2); left -= k }
                                written += due; padded += due
                            }
                        }
                        sleep(5)
                        continue
                    }
                    val frames = n / channels
                    if (startNs == 0L) startNs = now - (frames * NS_PER_FRAME).toLong()
                    lastDataNs = now
                    var pk = 0
                    for (i in 0 until n) {
                        val v = buf[i].toInt(); val a = abs(v); if (a > pk) pk = a
                        bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v shr 8).toByte()
                    }
                    writer.writeRaw(bytes, n * 2)
                    if (pk > SOUND) {
                        if (firstHeard < 0) firstHeard = written
                        heard += frames; lastSoundNs = now
                        val p = pk / 32768f; if (p > peakAcc) peakAcc = p
                    }
                    read += frames
                    written += frames
                    // the clock: when was frame 0 of the file captured, as far as can be told right now
                    clock.arrival(now - written * NS_PER_FRAME, now)
                    if (written - lastStamp >= SAMPLE_RATE / 5) {
                        lastStamp = written
                        if (record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && ts.nanoTime > 0 && ts.framePosition > 0) {
                            clock.hardware(ts.nanoTime - (ts.framePosition + (written - read)) * NS_PER_FRAME)
                        }
                        hwClock = clock.hardware
                        t0Ns = clock.t0()
                    }
                    if (written - lastCheckpoint >= SAMPLE_RATE * 2) { writer.checkpoint(); lastCheckpoint = written }
                }
            } catch (e: Exception) {
                Log.e(TAG, "capture thread failed", e)
                failed = "Could not write the phone audio: ${e.message}"
            }
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }

    companion object {
        private const val TAG = "BoothCapture"
        private const val NS_PER_FRAME = 1e9 / SAMPLE_RATE
        private const val STALL_NS = 200_000_000L
        /** Samples up to this size count as silence (16-bit): dither-sized values are not "sound". */
        const val SOUND = 2
    }
}

/**
 * When frame 0 of the capture file was captured, on the monotonic clock. Pure, so it is tested without Android.
 *
 * Two sources. Android's timestamps for the record, when it gives any: one reading is exact enough, the median of
 * the last few is used. Otherwise the arrival of blocks: "now − frames so far" is late by however long the block
 * waited, never early, so the smallest value of the last seconds is the estimate; it follows slow clock drift.
 */
class CaptureClock(private val windowNs: Long = 3_000_000_000L) {
    private val arrivals = ArrayDeque<Pair<Long, Double>>() // (seen at, t0 candidate), candidates increasing: a monotone queue
    private val stamps = ArrayDeque<Double>()
    var hardware = false; private set

    fun arrival(candidate: Double, nowNs: Long) {
        while (arrivals.isNotEmpty() && arrivals.last().second >= candidate) arrivals.removeLast()
        arrivals.addLast(nowNs to candidate)
        while (arrivals.first().first < nowNs - windowNs) arrivals.removeFirst()
    }

    fun hardware(t0: Double) {
        stamps.addLast(t0)
        while (stamps.size > 5) stamps.removeFirst()
        hardware = true
    }

    fun t0(): Double = when {
        hardware -> stamps.sorted()[stamps.size / 2]
        arrivals.isNotEmpty() -> arrivals.first().second
        else -> Double.NaN
    }
}

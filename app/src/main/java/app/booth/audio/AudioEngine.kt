package app.booth.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import app.booth.model.LoopRegion
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

enum class Transport { STOPPED, PLAYING, RECORDING }

enum class StopReason { USER, END_OF_PROJECT, INPUT_LOST, OUTPUT_CHANGED, FOCUS_LOST, ERROR }

enum class TimingQuality {
    /** Both streams reported hardware timestamps: position is measured. */
    MEASURED,
    /** A stream had no usable timestamps: position is an estimate from buffer sizes. */
    ESTIMATED,
}

data class InputDevice(val id: Int, val name: String, val type: Int, val isUsb: Boolean, val isBuiltIn: Boolean) {
    val key: String get() = "$type:$name"
}

data class InputStatus(
    val active: Boolean = false,
    val device: InputDevice? = null,
    /** True only when Android's UNPROCESSED source is in use. */
    val unprocessed: Boolean = false,
    /** True when the fallback VOICE_RECOGNITION source is in use (no AGC / noise suppression by Android's rules, but device-tuned). */
    val voiceRecognitionPath: Boolean = false,
    val silencedBySystem: Boolean = false,
    val error: String? = null,
)

data class OutputStatus(
    val name: String = "",
    val type: Int = AudioDeviceInfo.TYPE_UNKNOWN,
    /** True when sound would come out of the phone itself (speaker / earpiece). */
    val isSpeaker: Boolean = true,
    val isBluetooth: Boolean = false,
    val isUsb: Boolean = false,
)

data class TakeResult(
    val file: File,
    val frames: Long,
    /** Timeline frame of the first recorded sample, before any user latency offset. */
    val startFrame: Long,
    val quality: TimingQuality,
    /** How much individual timestamp readings disagreed (ms). */
    val jitterMs: Double,
    /** Clock drift between input and output hardware over the take (ms); 0 when unknown. */
    val driftMs: Double,
    val underruns: Int,
    val reason: StopReason,
    val inputDevice: InputDevice?,
    val output: OutputStatus,
    val silencedDuringTake: Boolean,
    /** Every reading of the two hardware clocks made during the take (five a second), for [ReportedDelay]. */
    val reported: List<ReportedDelay.Sample> = emptyList(),
    /** Take frames at which Android moved playback to another output device. */
    val routeChanges: List<Long> = emptyList(),
)

interface EngineListener {
    /** Always delivered on the main thread. */
    fun onTransportChanged(t: Transport, reason: StopReason) {}
    fun onTakeFinished(result: TakeResult) {}
    fun onInputStatus(status: InputStatus) {}
    fun onOutputStatus(status: OutputStatus) {}
    fun onDevicesChanged() {}
}

/**
 * Playback + capture engine built on AudioTrack / AudioRecord.
 *
 * It lives in the Application, not in an Activity, so rotation and leaving the app do not touch it; the
 * foreground service only keeps the process (and microphone access) alive.
 *
 * Timing: a take is not placed where "record was pressed". Instead both streams' hardware timestamps are
 * compared while recording to work out which beat frame was leaving the output at the instant the first vocal
 * sample was captured. That removes buffer and scheduling latency; what remains is whatever the hardware does
 * not report (and acoustic delay), which the user-adjustable offset covers.
 */
class AudioEngine(private val context: Context) {
    companion object {
        private const val TAG = "BoothEngine"
        private const val IN_BLOCK = 240 // 5 ms
        private const val NS_PER_FRAME = 1_000_000_000.0 / SAMPLE_RATE
        private val SPEAKER_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE, AudioDeviceInfo.TYPE_UNKNOWN,
        )
        private val BT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID,
        )
        private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY)
        private val INPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
        )

        fun describe(d: AudioDeviceInfo): InputDevice {
            val product = d.productName?.toString()?.trim().orEmpty()
            val usb = d.type in USB_TYPES
            val builtIn = d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            val name = when {
                builtIn -> "Phone microphone"
                usb -> product.ifEmpty { "USB microphone" }
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset microphone"
                d.type in BT_TYPES -> product.ifEmpty { "Bluetooth" } + " (Bluetooth mic)"
                else -> product.ifEmpty { "Audio input" }
            }
            return InputDevice(d.id, name, d.type, usb, builtIn)
        }

        fun describeOutput(d: AudioDeviceInfo?): OutputStatus {
            if (d == null) return OutputStatus("Phone speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, true)
            val product = d.productName?.toString()?.trim().orEmpty()
            val name = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "Phone speaker"
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headphones"
                in USB_TYPES -> product.ifEmpty { "USB audio" } + " (USB)"
                in BT_TYPES -> product.ifEmpty { "Bluetooth" } + " (Bluetooth)"
                else -> product.ifEmpty { "Audio output" }
            }
            return OutputStatus(name, d.type, d.type in SPEAKER_TYPES, d.type in BT_TYPES, d.type in USB_TYPES)
        }
    }

    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    var listener: EngineListener? = null

    // What to play. Swapped atomically by the owner (project edits, calibration).
    @Volatile private var projectProvider: () -> Project? = { null }
    @Volatile private var sources: SourceCache? = null

    @Volatile var transport: Transport = Transport.STOPPED; private set
    @Volatile var inputStatus = InputStatus(); private set
    @Volatile var outputStatus = OutputStatus(); private set
    @Volatile var monitorEnabled = false
    /** Monitoring is forced off while output goes to the phone speaker (it would feed back into the mic). */
    @Volatile var monitorBlocked = false; private set
    @Volatile var preferredInputKey: String? = null

    private var input: InputSession? = null
    @Volatile private var output: OutputSession? = null
    @Volatile private var stoppedPosition = 0L
    @Volatile private var playStartPosition = 0L
    /** The range Play repeats (null: play straight through). Recording and calibration always play straight. */
    @Volatile var loop: LoopRegion? = null; private set
    private val ring = MonitorRing(SAMPLE_RATE / 2)
    val livePeaks = LivePeaks()

    // meters (written by audio threads, read+reset by the UI)
    @Volatile private var inPeakAcc = 0f
    @Volatile var inputClippedAt = 0L; private set

    fun setSource(provider: () -> Project?, cache: SourceCache?) { projectProvider = provider; sources = cache }

    /** Peak of the input since the last call (0..1+). */
    fun pollInputPeak(): Float { val p = inPeakAcc; inPeakAcc = 0f; return p }

    // ------------------------------------------------------------------ devices

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { onDevices(removed = emptyList()) }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { onDevices(removed.toList()) }
    }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val s = input ?: return
            val mine = configs.firstOrNull { it.clientAudioSessionId == s.record.audioSessionId } ?: return
            val silenced = mine.isClientSilenced
            if (silenced) s.take?.silenced = true
            if (silenced != inputStatus.silencedBySystem) setInputStatus(inputStatus.copy(silencedBySystem = silenced))
        }
    }
    private var callbacksRegistered = false

    private fun registerCallbacks() {
        if (callbacksRegistered) return
        callbacksRegistered = true
        am.registerAudioDeviceCallback(deviceCallback, main)
        am.registerAudioRecordingCallback(recordingCallback, main)
    }

    fun inputDevices(): List<InputDevice> =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource && it.type in INPUT_TYPES }
            .map { describe(it) }.distinctBy { it.key }
            .sortedBy { if (it.isUsb) 0 else if (it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) 1 else if (it.isBuiltIn) 2 else 3 }

    /** Best guess at where playback will come out when nothing is playing yet. */
    fun likelyOutput(): OutputStatus {
        output?.let { return outputStatus }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val order = listOf(
            USB_TYPES, setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET), BT_TYPES - AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
        for (types in order) outs.firstOrNull { it.type in types }?.let { return describeOutput(it) }
        return describeOutput(null)
    }

    private fun pickInput(): AudioDeviceInfo? {
        val all = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource && it.type in INPUT_TYPES }
        preferredInputKey?.let { key -> all.firstOrNull { describe(it).key == key }?.let { return it } }
        return all.firstOrNull { it.type in USB_TYPES }
            ?: all.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            ?: all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    private fun onDevices(removed: List<AudioDeviceInfo>) {
        val s = input
        if (s != null) {
            val current = s.device
            val lost = current != null && removed.any { it.id == current.id }
            if (lost) {
                Log.w(TAG, "input device removed: ${current?.name}")
                if (s.take != null) {
                    finishTransport(StopReason.INPUT_LOST)
                }
                disarmInput()
                setInputStatus(InputStatus(active = false, error = "${current?.name ?: "Microphone"} was disconnected"))
                armInput()
            } else if (s.take == null) {
                // a better mic appeared (e.g. USB plugged in) -> switch to it while idle
                val want = pickInput()?.let { describe(it) }
                if (want != null && want.key != current?.key) { disarmInput(); armInput() }
            }
        }
        // headphones pulled while recording/playing through them
        val out = output
        if (out != null && removed.any { it.isSink && it.id == out.routedId } && transport != Transport.STOPPED) {
            finishTransport(StopReason.OUTPUT_CHANGED)
        }
        refreshOutputStatus()
        listener?.onDevicesChanged()
    }

    private fun refreshOutputStatus() {
        val st = output?.let { describeOutput(it.track.routedDevice) } ?: likelyOutput()
        if (st != outputStatus) {
            outputStatus = st
            listener?.onOutputStatus(st)
        }
        monitorBlocked = st.isSpeaker
    }

    private fun setInputStatus(st: InputStatus) {
        inputStatus = st
        main.post { listener?.onInputStatus(st) }
    }

    // ------------------------------------------------------------------ input

    val isInputArmed: Boolean get() = input != null

    /** Open the microphone so the level meter works and recording can start instantly. Main thread. */
    @SuppressLint("MissingPermission")
    fun armInput(): Boolean {
        if (input != null) return true
        registerCallbacks()
        val dev = pickInput()
        val unprocessedOk = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val attempts = buildList {
            if (unprocessedOk) add(MediaRecorder.AudioSource.UNPROCESSED)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        var lastError = "Could not open the microphone"
        for (src in attempts) {
            try {
                val fmt = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build()
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                if (min <= 0) { lastError = "This input does not support 48 kHz float capture"; continue }
                // ~1 s of headroom so a busy moment (disk flush, GC) never drops audio
                val rec = AudioRecord.Builder().setAudioSource(src).setAudioFormat(fmt)
                    .setBufferSizeInBytes(max(min * 2, SAMPLE_RATE * 4)).build()
                if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); continue }
                if (dev != null) rec.preferredDevice = dev
                disableEffects(rec.audioSessionId)
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    rec.release(); lastError = "Android would not start the microphone (is another app using it?)"; continue
                }
                val s = InputSession(rec, src)
                s.device = dev?.let { describe(it) }
                input = s
                s.start()
                setInputStatus(InputStatus(active = true, device = s.device, unprocessed = s.unprocessed, voiceRecognitionPath = s.voiceRecognition))
                // report where Android actually routed us once it has settled
                main.postDelayed({ confirmRouting(s) }, 400)
                return true
            } catch (e: SecurityException) {
                lastError = "Microphone permission is needed"; break
            } catch (e: Exception) {
                Log.w(TAG, "arm failed for source $src", e)
                lastError = e.message ?: lastError
            }
        }
        setInputStatus(InputStatus(active = false, error = lastError))
        return false
    }

    private fun confirmRouting(s: InputSession) {
        if (input !== s) return
        val routed = runCatching { s.record.routedDevice }.getOrNull() ?: return
        val d = describe(routed)
        if (d.key != s.device?.key) {
            s.device = d
            setInputStatus(inputStatus.copy(device = d))
        }
    }

    private fun disableEffects(session: Int) {
        // Belt and braces: make sure no voice processing is attached to our capture session.
        runCatching { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.apply { enabled = false; release() } }
        runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.apply { enabled = false; release() } }
        runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.apply { enabled = false; release() } }
    }

    /** Close the microphone. Ignored while a take is running. */
    fun disarmInput() {
        val s = input ?: return
        if (s.take != null) return
        input = null
        s.shutdown()
        inputStatus = InputStatus()
        main.post { listener?.onInputStatus(inputStatus) }
        if (transport == Transport.STOPPED) output?.let { if (!it.playing) stopOutput() }
    }

    fun restartInput() { if (input?.take == null) { disarmInput(); armInput() } }

    private inner class TakeState(val file: File, val passes: LoopRegion? = null, val passTag: Int = 0) {
        val writer = WavWriter(file, SAMPLE_RATE, 1, 24)
        /** Passes: stop on reaching this many frames (the session's lap limit). */
        var frameLimit = Long.MAX_VALUE
        @Volatile var limitHit = false
        @Volatile var startInFrame = -1L
        @Volatile var stopRequested = false
        @Volatile var silenced = false
        val done = CountDownLatch(1)
        var frames = 0L
        val estimates = ArrayList<Double>() // timeline frame of the take's first sample, sampled repeatedly
        val sampleFrames = ArrayList<Long>() // how far into the take each of those readings was made
        val routeChanges = ArrayList<Long>()
        var measured = 0
        var estimated = 0
        var lastSampleAt = 0L
        var lastCheckpointAt = 0L
        var underrunsAtStart = 0
        var firstReadNanos = 0L
        /** A session (no playback of ours): the clock the take is placed by, monotonic ns → timeline frame. */
        var sessionClock: ((Double) -> Double?)? = null
        var sessionHardware: () -> Boolean = { false }
        var sessionOrigin = 0L
    }

    private inner class InputSession(val record: AudioRecord, val source: Int) : Thread("booth-input") {
        val unprocessed get() = source == MediaRecorder.AudioSource.UNPROCESSED
        val voiceRecognition get() = source == MediaRecorder.AudioSource.VOICE_RECOGNITION
        @Volatile var running = true
        @Volatile var take: TakeState? = null
        @Volatile var device: InputDevice? = null
        @Volatile var failed: String? = null
        var inFrames = 0L // frames read since startRecording
        private val tsIn = AudioTimestamp()
        private val tsOut = AudioTimestamp()

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = FloatArray(IN_BLOCK)
            while (running) {
                val n = record.read(buf, 0, IN_BLOCK, AudioRecord.READ_BLOCKING)
                if (n <= 0) {
                    if (!running) break
                    if (n < 0) { failed = "Microphone stopped (error $n)"; break }
                    continue
                }
                val readNanos = System.nanoTime()
                var pk = 0f
                for (i in 0 until n) { val a = abs(buf[i]); if (a > pk) pk = a }
                if (pk > inPeakAcc) inPeakAcc = pk
                if (pk >= 0.999f) inputClippedAt = android.os.SystemClock.elapsedRealtime()
                if (monitorEnabled && !monitorBlocked) ring.write(buf, n)

                val t = take
                if (t != null) {
                    if (t.startInFrame < 0) { t.startInFrame = inFrames; t.firstReadNanos = readNanos }
                    if (!t.stopRequested) {
                        try {
                            t.writer.write(buf, 0, n)
                            t.frames += n
                            livePeaks.add(buf, 0, n)
                            if (t.frames - t.lastCheckpointAt >= SAMPLE_RATE * 2) { t.writer.checkpoint(); t.lastCheckpointAt = t.frames }
                            if (t.frames >= t.frameLimit && !t.limitHit) { t.limitHit = true; main.post { finishTransport(StopReason.USER) } }
                        } catch (e: Exception) {
                            failed = "Could not write the recording: ${e.message}"
                        }
                        if (t.frames - t.lastSampleAt >= SAMPLE_RATE / 5) { t.lastSampleAt = t.frames; sampleAlignment(t, readNanos, n) }
                    }
                    if (t.stopRequested || failed != null) { closeTake(t); if (failed != null) break }
                }
                inFrames += n
            }
            take?.let { closeTake(it) }
            runCatching { record.stop() }
            runCatching { record.release() }
            val f = failed
            if (f != null && running) main.post { onInputFailed(this, f) }
        }

        private fun closeTake(t: TakeState) {
            runCatching { t.writer.close() }
            take = null
            t.done.countDown()
        }

        /**
         * Work out which timeline frame was audible when the take's first sample was captured.
         * in:  capture time of an input frame, from AudioRecord's timestamp
         * out: which output frame is presented at a given time, from AudioTrack's timestamp
         */
        private fun sampleAlignment(t: TakeState, readNanos: Long, n: Int) {
            t.sessionClock?.let { clock ->
                // A session: nothing of ours plays. The other recording (what the phone plays) is the clock.
                var measured = true
                val tStartNs: Double = if (record.getTimestamp(tsIn, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && tsIn.nanoTime > 0) {
                    tsIn.nanoTime + (t.startInFrame - tsIn.framePosition) * NS_PER_FRAME
                } else {
                    measured = false
                    readNanos - (inFrames + n - t.startInFrame) * NS_PER_FRAME
                }
                val timeline = clock(tStartNs) ?: return
                if (!t.sessionHardware()) measured = false
                synchronized(t.estimates) {
                    t.estimates.add(timeline)
                    t.sampleFrames.add(t.frames)
                    if (measured) t.measured++ else t.estimated++
                }
                return
            }
            val out = output ?: return
            if (!out.playing) return
            // A take lies on the straight timeline. Recording from a looping Play first switches playback to straight
            // (within one block); readings are taken from then on, and the straight epoch also maps the moments
            // before it, so audio already queued from the loop is accounted for.
            // Record passes: the session's own epoch, started at A with the loop; its unwrapped clock runs straight on
            // through every wrap (A + time since the session started), and that is what the take is aligned with.
            val epoch = out.epoch
            if (t.passes != null) { if (epoch.tag != t.passTag) return } else if (epoch.loop != null) return
            var measured = true
            val tStartNs: Double = if (record.getTimestamp(tsIn, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && tsIn.nanoTime > 0) {
                tsIn.nanoTime + (t.startInFrame - tsIn.framePosition) * NS_PER_FRAME
            } else {
                measured = false
                // the block we just read ended "now"; assume the driver buffer was otherwise empty
                readNanos - (inFrames + n - t.startInFrame) * NS_PER_FRAME
            }
            val outFrame: Double = if (out.track.getTimestamp(tsOut) && tsOut.nanoTime > 0) {
                tsOut.framePosition + (tStartNs - tsOut.nanoTime) / NS_PER_FRAME
            } else {
                measured = false
                val w = out.written.get()
                (w - out.bufferFrames) + (tStartNs - out.lastWriteNanos) / NS_PER_FRAME
            }
            val timeline = epoch.unwrapped(outFrame)
            synchronized(t.estimates) {
                t.estimates.add(timeline)
                t.sampleFrames.add(t.frames)
                if (measured) t.measured++ else t.estimated++
            }
        }

        fun shutdown() {
            running = false
            runCatching { record.stop() }
            if (currentThread() !== this) runCatching { join(1500) }
        }
    }

    private fun onInputFailed(s: InputSession, message: String) {
        if (input !== s) return
        Log.w(TAG, "input failed: $message")
        if (transport == Transport.RECORDING) finishTransport(StopReason.INPUT_LOST)
        input = null
        setInputStatus(InputStatus(active = false, error = message))
    }

    // ------------------------------------------------------------------ output

    private sealed interface Request {
        class Start(val frame: Long, val loop: LoopRegion?, val tag: Int = 0) : Request
        data object Pause : Request
        class SetLoop(val loop: LoopRegion?) : Request
        /** Leave the loop at the next frame written, carrying on straight from there (recording from a looping Play). */
        data object Straighten : Request
    }

    private inner class OutputSession(val lowLatency: Boolean) : Thread("booth-output") {
        val track: AudioTrack
        val bufferFrames: Int
        @Volatile var running = true
        @Volatile var playing = false
        @Volatile var routedId = -1
        val written = AtomicLong(0)
        @Volatile var lastWriteNanos = 0L
        @Volatile var epoch = PlayEpoch(0, 0, null, true)
        /** Recent epochs, oldest first: queued audio from an older epoch is still mapped by it. */
        private val epochs = ArrayDeque<PlayEpoch>().apply { add(epoch) }
        private val requests = ConcurrentLinkedQueue<Request>()
        @Volatile var endReached = false
        private val ts = AudioTimestamp()
        private var position = 0L

        init {
            val fmt = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build()
            val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            // Background-safe default: ~170 ms of buffer rides out scheduling hiccups when the screen is off.
            // With monitoring on we trade that safety for low latency.
            val bytes = if (lowLatency) min else max(min * 2, 8192 * 8)
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(fmt).setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bytes)
                .setPerformanceMode(if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
            bufferFrames = track.bufferSizeInFrames
        }

        fun start(frame: Long, loop: LoopRegion?, tag: Int = 0) { requests.add(Request.Start(frame, loop, tag)) }
        fun pause() { requests.add(Request.Pause) }
        fun setLoop(loop: LoopRegion?) { requests.add(Request.SetLoop(loop)) }
        fun straighten() { requests.add(Request.Straighten) }

        private fun publish(e: PlayEpoch) {
            synchronized(epochs) {
                epochs.addLast(e)
                while (epochs.size > 8) epochs.removeFirst()
            }
            epoch = e
        }

        /** Output thread: apply what the transport asked for, at the next frame to be written. */
        private fun applyRequests() {
            while (true) {
                when (val r = requests.poll() ?: return) {
                    is Request.Start -> {
                        val loop = r.loop
                        position = if (loop != null && r.frame !in loop) loop.start else r.frame
                        publish(PlayEpoch(written.get(), position, loop, seek = true, tag = r.tag))
                        endReached = false
                        playing = true
                    }
                    Request.Pause -> playing = false
                    is Request.SetLoop -> if (playing && r.loop != epoch.loop) {
                        val loop = r.loop
                        // Switched on outside the range: jump to its start. Switched off: carry on from where the loop is.
                        if (loop != null && position !in loop) position = loop.start
                        publish(PlayEpoch(written.get(), position, loop, seek = false))
                        endReached = false
                    }
                    Request.Straighten -> if (playing && epoch.loop != null) publish(PlayEpoch(written.get(), position, null, seek = false))
                }
            }
        }


        /** Timeline frame currently audible (inside the loop while it repeats). */
        fun audiblePosition(): Long {
            if (!playing) return stoppedPosition
            val f: Double = if (track.getTimestamp(ts) && ts.nanoTime > 0) {
                ts.framePosition + (System.nanoTime() - ts.nanoTime) / NS_PER_FRAME
            } else {
                (written.get() - bufferFrames).toDouble()
            }
            return PlayEpoch.audible(synchronized(epochs) { epochs.toList() }, f)
        }

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val block = if (lowLatency) 240 else 1024
            val buf = FloatArray(block * 2)
            val mon = FloatArray(block)
            var mixer: Mixer? = null
            var mixerFor: SourceCache? = null
            var project: Project? = null
            val renderer = LoopRenderer { start, frames, out, dst -> mixer!!.render(project!!, start, frames, out, dst = dst) }
            var blocks = 0
            track.play()
            while (running) {
                applyRequests()
                val e = epoch
                project = if (playing) projectProvider() else null
                val cache = sources
                if (project != null && cache != null) {
                    if (mixer == null || mixerFor !== cache) { mixer = Mixer(cache); mixerFor = cache }
                    position = renderer.fill(position, e.loop, block, buf)
                    val p = project
                    if (e.loop == null && transport == Transport.PLAYING && position > p.length + SAMPLE_RATE / 4 && !endReached) {
                        endReached = true
                        // checked again when it runs: a loop switched on meanwhile cancels the stop
                        main.post { if (output === this && transport == Transport.PLAYING && epoch.loop == null) finishTransport(StopReason.END_OF_PROJECT) }
                    }
                } else {
                    java.util.Arrays.fill(buf, 0f)
                    if (playing) position = LoopMath.sourceAt(position, block.toLong(), e.loop)
                }
                // the live mic goes on top of the loop's seam fade, so monitoring never dips
                if (monitorEnabled && !monitorBlocked && input != null) {
                    val got = ring.read(mon, block)
                    for (i in 0 until got) { buf[i * 2] += mon[i]; buf[i * 2 + 1] += mon[i] }
                } else ring.clear()

                // a short write plays the rest of the same samples before anything new is rendered
                var off = 0
                while (off < block * 2 && running) {
                    val w = track.write(buf, off, block * 2 - off, AudioTrack.WRITE_BLOCKING)
                    if (w < 0) { Log.w(TAG, "AudioTrack write error $w"); running = false; break }
                    if (w == 0) break
                    off += w
                }
                written.addAndGet((off / 2).toLong())
                lastWriteNanos = System.nanoTime()
                if (++blocks % 32 == 1) {
                    val id = track.routedDevice?.id ?: -1
                    if (id != routedId) {
                        // playback moved to another device mid-take (a reconnect, a second pair of headphones)
                        if (routedId != -1) input?.take?.let { t -> synchronized(t.estimates) { t.routeChanges.add(t.frames) } }
                        routedId = id; main.post { refreshOutputStatus() }
                    }
                }
            }
            runCatching { track.pause(); track.flush() }
            runCatching { track.release() }
        }

        fun shutdown() {
            running = false
            // cut the sound immediately instead of letting the buffer play out
            runCatching { track.pause() }
            if (currentThread() !== this) runCatching { join(1000) }
        }
    }

    private fun ensureOutput(): OutputSession {
        output?.let { if (it.isAlive) return it }
        val o = OutputSession(lowLatency = monitorEnabled && !likelyOutput().isSpeaker)
        output = o
        o.start()
        return o
    }

    private fun stopOutput() {
        val o = output ?: return
        output = null
        o.shutdown()
    }

    /** Monitoring needs the output stream running even when the transport is stopped. */
    fun updateMonitoring() {
        refreshOutputStatus()
        if (inSession) return // nothing of ours plays during a session
        val want = monitorEnabled && !monitorBlocked && input != null
        val o = output
        if (want) {
            if (o == null) ensureOutput()
            else if (!o.lowLatency && transport == Transport.STOPPED) { stopOutput(); ensureOutput() }
        } else if (o != null && transport == Transport.STOPPED) stopOutput()
        main.postDelayed({ refreshOutputStatus() }, 500)
    }

    // ------------------------------------------------------------------ transport

    /** Timeline position to show: the frame you are hearing right now. */
    fun position(): Long {
        input?.take?.let { t -> if (t.sessionClock != null) return t.sessionOrigin + t.frames }
        return output?.takeIf { it.playing }?.audiblePosition() ?: stoppedPosition
    }

    /** True while a session take runs: nothing of ours plays, another app's playback is being recorded beside it. */
    val inSession: Boolean get() = input?.take?.sessionClock != null

    /**
     * Begin a session take into [file]: the microphone records, rec_booth plays nothing and takes no audio focus, so
     * another app can go on playing. [clock] gives the timeline frame for a moment of the monotonic clock (from the
     * recording of what the phone plays, whose first frame sits at [origin]).
     */
    fun recordSession(file: File, origin: Long, clock: (Double) -> Double?, hardware: () -> Boolean, maxFrames: Long): Boolean {
        val s = input ?: return false
        if (s.take != null || transport != Transport.STOPPED) return false
        val t = try { TakeState(file) } catch (e: Exception) { Log.e(TAG, "cannot create take file", e); return false }
        t.frameLimit = maxFrames
        t.sessionClock = clock; t.sessionHardware = hardware; t.sessionOrigin = origin
        livePeaks.reset()
        stopOutput() // monitoring off: our own sound must not play over the other app
        abandonFocus()
        playStartPosition = origin
        stoppedPosition = origin
        s.take = t
        setTransport(Transport.RECORDING, StopReason.USER)
        return true
    }

    val recordStartPosition: Long get() = playStartPosition

    /** Where Play starts from [frame]: there if it is inside the loop (or there is none), else at the loop start. */
    private fun playFrom(frame: Long): Long = loop?.let { if (frame in it) frame else it.start } ?: frame

    /** Stopped: move freely. Playing: jump there, or to the loop start when a loop repeats and [frame] is outside it. */
    fun seek(frame: Long) {
        val f = frame.coerceAtLeast(0)
        if (transport == Transport.RECORDING) return
        val o = output
        if (transport == Transport.PLAYING && o != null) {
            val s = playFrom(f)
            playStartPosition = s
            o.start(s, loop)
        } else stoppedPosition = f
    }

    fun play(): Boolean {
        if (transport != Transport.STOPPED) return true
        requestFocus()
        val o = ensureOutput()
        val s = playFrom(stoppedPosition)
        playStartPosition = s
        o.start(s, loop)
        setTransport(Transport.PLAYING, StopReason.USER)
        return true
    }

    /**
     * Repeat [region] while playing (null: play straight on). Takes effect at the next block when playing;
     * ignored by recording, which always runs straight.
     */
    fun setLoop(region: LoopRegion?) {
        if (region == loop) return
        loop = region
        if (transport == Transport.PLAYING) output?.setLoop(region)
    }

    private var passTags = 0

    /**
     * Begin a take into [file]. Starts playback from the current position if it is not already running.
     * With [passes], playback starts afresh at the loop start and goes round the loop while the one file records on
     * (Record passes); the take's start is then on the unwrapped clock of that session, A + time since it began.
     */
    fun record(file: File, passes: LoopRegion? = null, maxFrames: Long = Long.MAX_VALUE): Boolean {
        val s = input ?: return false
        if (s.take != null) return false
        val tag = if (passes != null) ++passTags else 0
        val t = try { TakeState(file, passes, tag) } catch (e: Exception) { Log.e(TAG, "cannot create take file", e); return false }
        t.frameLimit = maxFrames
        livePeaks.reset()
        requestFocus()
        val o = ensureOutput()
        t.underrunsAtStart = runCatching { o.track.underrunCount }.getOrDefault(0)
        if (passes != null) {
            playStartPosition = passes.start
            o.start(passes.start, passes, tag)
        } else if (transport == Transport.STOPPED) {
            playStartPosition = stoppedPosition
            o.start(stoppedPosition, null)
        } else {
            // recording from a looping Play: carry on straight from wherever the loop is
            o.straighten()
        }
        s.take = t
        setTransport(Transport.RECORDING, StopReason.USER)
        return true
    }

    /** Stop and stay where we are (the next play continues from here). */
    fun pause() = finishTransport(StopReason.USER, returnToStart = false)

    /** Stop and return to where playback started. */
    fun stop() = finishTransport(StopReason.USER, returnToStart = true)

    private fun finishTransport(reason: StopReason, returnToStart: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { finishTransport(reason, returnToStart) }; return }
        if (transport == Transport.STOPPED) return
        val o = output
        val s = input
        val take = s?.take
        val pos = o?.audiblePosition() ?: stoppedPosition
        var result: TakeResult? = null
        if (take != null) {
            val underruns = runCatching { (o?.track?.underrunCount ?: 0) - take.underrunsAtStart }.getOrDefault(0)
            take.stopRequested = true
            if (!take.done.await(2, TimeUnit.SECONDS)) {
                // input thread is stuck (device vanished mid-read): finalise the file ourselves
                runCatching { take.writer.close() }
                s.take = null
            }
            result = buildResult(take, reason, underruns, s)
        }
        o?.playing = false
        stoppedPosition = when {
            reason == StopReason.END_OF_PROJECT -> playStartPosition
            returnToStart -> playStartPosition
            else -> pos
        }
        val keepForMonitor = monitorEnabled && !monitorBlocked && input != null && reason != StopReason.OUTPUT_CHANGED
        stopOutput()
        if (keepForMonitor) ensureOutput()
        abandonFocus()
        setTransport(Transport.STOPPED, reason)
        result?.let { listener?.onTakeFinished(it) }
        refreshOutputStatus()
    }

    private fun buildResult(t: TakeState, reason: StopReason, underruns: Int, s: InputSession): TakeResult {
        val est: List<Double>
        val measured: Boolean
        val reported: List<ReportedDelay.Sample>
        val routeChanges: List<Long>
        synchronized(t.estimates) {
            est = t.estimates.toList(); measured = t.measured > 0 && t.measured >= t.estimated
            reported = if (t.estimated == 0) est.indices.map { ReportedDelay.Sample(t.sampleFrames[it], est[it]) } else emptyList()
            routeChanges = t.routeChanges.toList()
        }
        val frames = runCatching { Wav.readInfo(t.file).frames }.getOrDefault(t.frames)
        var start = playStartPosition.toDouble()
        var jitter = 0.0
        var drift = 0.0
        if (est.isNotEmpty()) {
            // The early readings define the position; later ones only tell us about clock drift.
            val head = est.take(15).sorted()
            start = head[head.size / 2]
            jitter = (head.last() - head.first()) / SAMPLE_RATE * 1000.0
            if (est.size >= 45) {
                val tail = est.takeLast(15).sorted()
                drift = (tail[tail.size / 2] - start) / SAMPLE_RATE * 1000.0
            }
        }
        return TakeResult(
            file = t.file, frames = frames, startFrame = Math.round(start),
            quality = if (measured) TimingQuality.MEASURED else TimingQuality.ESTIMATED,
            jitterMs = jitter, driftMs = drift, underruns = underruns.coerceAtLeast(0), reason = reason,
            inputDevice = s.device, output = if (t.sessionClock != null) likelyOutput() else outputStatus, silencedDuringTake = t.silenced,
            reported = reported, routeChanges = routeChanges,
        )
    }

    private fun setTransport(t: Transport, reason: StopReason) {
        transport = t
        if (Looper.myLooper() == Looper.getMainLooper()) listener?.onTransportChanged(t, reason)
        else main.post { listener?.onTransportChanged(t, reason) }
    }

    // ------------------------------------------------------------------ audio focus

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> finishTransport(StopReason.FOCUS_LOST)
            // "duck" requests (notification sounds) are ignored on purpose: a take must not be disturbed
        }
    }
    private val focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener(focusListener, main).build()

    private fun requestFocus() { runCatching { am.requestAudioFocus(focusRequest) } }
    private fun abandonFocus() { runCatching { am.abandonAudioFocusRequest(focusRequest) } }

    /** Headphones were unplugged ("becoming noisy"): never let the beat blast out of the speaker mid-take. */
    fun onBecomingNoisy() {
        // in a session the other app decides what happens to its playback; the recording goes on and notes the moment
        input?.take?.let { t -> if (t.sessionClock != null) { synchronized(t.estimates) { t.routeChanges.add(t.frames) }; return } }
        if (transport != Transport.STOPPED) finishTransport(StopReason.OUTPUT_CHANGED)
    }
}

/** Single-producer single-consumer ring carrying the live mic signal to the output for monitoring. */
private class MonitorRing(private val capacity: Int) {
    private val data = FloatArray(capacity)
    @Volatile private var w = 0L
    @Volatile private var r = 0L
    // keep monitoring delay bounded: if the reader falls behind by more than this, skip ahead
    private val maxLag = SAMPLE_RATE / 25 // 40 ms

    fun write(src: FloatArray, n: Int) {
        var p = w
        for (i in 0 until n) { data[(p % capacity).toInt()] = src[i]; p++ }
        w = p
    }

    fun read(dst: FloatArray, n: Int): Int {
        val wNow = w
        var p = r
        if (wNow - p > maxLag) p = wNow - n.coerceAtMost(maxLag)
        // Not a full block yet: play nothing and let the cushion grow by one block, rather than chopping the
        // signal. The cushion therefore settles at the smallest size this device's scheduling can sustain.
        if (wNow - p < n) { r = p; return 0 }
        for (i in 0 until n) { dst[i] = data[(p % capacity).toInt()]; p++ }
        r = p
        return n
    }

    fun clear() { r = w }
}

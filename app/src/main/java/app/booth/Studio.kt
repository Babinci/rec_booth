package app.booth

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.StatFs
import android.util.Log
import androidx.core.content.ContextCompat
import app.booth.audio.AudioEngine
import app.booth.audio.BleedAlign
import app.booth.audio.DelayMap
import app.booth.audio.TakeAligner
import app.booth.audio.ReportedDelay
import app.booth.audio.BeatImporter
import app.booth.audio.Calibration
import app.booth.audio.EngineListener
import app.booth.audio.ImportException
import app.booth.audio.InputStatus
import app.booth.audio.OutputStatus
import app.booth.audio.Peaks
import app.booth.audio.PlaybackCapture
import app.booth.audio.CaptureWatch
import app.booth.audio.SourceCache
import app.booth.audio.StopReason
import app.booth.audio.TakeResult
import app.booth.audio.TimingQuality
import app.booth.audio.Transport
import app.booth.audio.WavSource
import app.booth.data.Etude
import app.booth.data.EtudeBt
import app.booth.data.EtudeLog
import app.booth.data.ExportFolders
import app.booth.data.ProjectStore
import app.booth.data.ProjectSummary
import app.booth.data.Settings
import app.booth.export.ExportCancelled
import app.booth.export.Exporters
import app.booth.export.FileSink
import app.booth.export.M4aEncoder
import app.booth.export.safeName
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.History
import app.booth.model.Layers
import app.booth.model.LoopPasses
import app.booth.model.LoopRegion
import app.booth.model.PassSession
import app.booth.model.MIN_LOOP
import app.booth.model.LoopSnap
import app.booth.model.formatTimeMs
import app.booth.model.PendingTake
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.TrackKind
import app.booth.model.formatTime
import app.booth.model.newId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

data class Busy(val label: String, val progress: Float, val cancellable: Boolean = true)
/** The take being recorded; [passes] is the loop when it is a Record passes session. */
data class RecInfo(val trackId: String, val startFrame: Long, val takeName: String, val passes: LoopRegion? = null)
data class Toast(val id: Long, val text: String, val action: String? = null, val onAction: (() -> Unit)? = null)
/** What Record records: the microphone over the project (as always), the microphone and what the phone plays, or only the latter. */
enum class Sources { MIC, BOTH, PHONE }
/** Live state of the phone-audio track while a session records. [headphones]: the output is not a loudspeaker of any kind. */
data class PhoneStatus(val state: app.booth.audio.CaptureWatch.State, val peak: Float, val headphones: Boolean, val bluetooth: Boolean, val mic: Boolean)
/** The track phone audio is recorded to. An ordinary beat track by kind, so every version of rec_booth can open the project. */
const val PHONE_TRACK = "Phone"
/** A new session starts this long after everything already in the project. */
const val SESSION_GAP = 2L * SAMPLE_RATE
const val PLAYLIST_GAP = 2L * SAMPLE_RATE
/** Three hours: the longest a 16-bit stereo file can be and still be read back in one piece. */
const val MAX_SESSION_FRAMES = 3L * 60 * 60 * SAMPLE_RATE

/** One loop end set so far: the start if [start], else the end. */
data class LoopDraft(val start: Boolean, val frame: Long)

/**
 * The take list of track [trackId] at timeline frame [anchor]. [window] is the phrase Listen repeats; [listening] the
 * clip being auditioned on top. Never saved and never an undo step: only **Use** changes the project.
 */
data class TakeChoice(val trackId: String, val anchor: Long, val window: LoopRegion, val listening: String? = null)

enum class ExportKind(val title: String, val ext: String, val mime: String) {
    REAPER("REAPER project", "zip", "application/zip"),
    DAWPROJECT("DAWproject", "dawproject", "application/octet-stream"),
    STEMS("Track stems (WAV)", "zip", "application/zip"),
    MIX_WAV("Mix (WAV)", "wav", "audio/wav"),
    MIX_M4A("Mix (M4A)", "m4a", "audio/mp4"),
}

data class ExportResult(val kind: ExportKind, val file: File, val displayName: String, val note: String?)

/** A REAPER project written as a plain folder [name] (holding [rpp] and Media/) inside the picked folder [where]. */
data class FolderExport(val name: String, val rpp: String, val where: String, val files: Int, val bytes: Long)

/**
 * The one long-lived object behind the UI: the open project, its undo history and the audio engine.
 * It is owned by the Application so that neither rotation nor leaving the app can interrupt a take.
 */
class Studio(private val app: Application) : EngineListener {
    companion object { private const val TAG = "BoothStudio" }

    private val root: File = (app.getExternalFilesDir(null) ?: app.filesDir).let { File(it, "projects") }
    val store = ProjectStore(root)
    val settings = Settings(app)
    val engine = AudioEngine(app).also { it.listener = this }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Executors.newSingleThreadExecutor { Thread(it, "booth-io") }.asCoroutineDispatcher()

    val project = MutableStateFlow<Project?>(null)
    val transport = MutableStateFlow(Transport.STOPPED)
    val input = MutableStateFlow(InputStatus())
    val output = MutableStateFlow(OutputStatus())
    val monitor = MutableStateFlow(false)
    val selectedClip = MutableStateFlow<String?>(null)
    val recording = MutableStateFlow<RecInfo?>(null)
    val toast = MutableStateFlow<Toast?>(null)
    /** Something the user must not miss (a take was cut short, a recovery happened…). */
    val alert = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow<Busy?>(null)
    val historyState = MutableStateFlow(false to false)
    val peaksVersion = MutableStateFlow(0)
    val projects = MutableStateFlow<List<ProjectSummary>>(emptyList())
    val devicesVersion = MutableStateFlow(0)

    private val history = History()
    private var sources: SourceCache? = null
    private val peaks = ConcurrentHashMap<String, Peaks>()
    private var gestureBase: Project? = null
    @Volatile private var cancelBusy = false
    @Volatile var uiVisible = false
    private var calibration: CompletableDeferred<TakeResult>? = null

    /** The practice diary (1.8): one line per recording session, kept on this phone only. */
    val etudes = EtudeLog(File(app.filesDir, "etudes"))
    /** What the last Bluetooth take's link did, in words (shown in Timing & settings). */
    val lastBluetooth = MutableStateFlow<String?>(null)
    /** A finished take is being lined up with the beat it heard: no new take until it is on the timeline. */
    @Volatile private var aligning = false
    private var recordStartedAt = 0L
    private var toastId = 0L

    /** Half of a loop typed or set at the playhead, kept while the sheet is closed to find the other end. */
    val loopDraft = MutableStateFlow<LoopDraft?>(null)

    /** The open take list, if any (see [openTakes]). */
    val takeChoice = MutableStateFlow<TakeChoice?>(null)
    /** The track whose takes are open as lanes for comping (1.6), or null. */
    val compTrack = MutableStateFlow<String?>(null)
    /** Playhead and playing/stopped from before the first Listen, restored when the take list closes. */
    private var auditionRestore: Pair<Long, Boolean>? = null

    init {
        engine.monitorEnabled = settings.monitor
        engine.preferredInputKey = settings.inputKey
        monitor.value = settings.monitor
        refreshProjects()
        // the engine repeats whatever loop the open project has switched on (never during calibration)
        scope.launch { project.collect { syncLoop() } }
    }

    private fun syncLoop() {
        val choice = takeChoice.value
        engine.setLoop(
            when {
                calibration != null -> null
                choice?.listening != null -> choice.window
                else -> project.value?.activeLoop
            },
        )
    }

    // ------------------------------------------------------------------ projects

    fun refreshProjects() {
        scope.launch { projects.value = withContext(io) { store.list() } }
    }

    fun createProject(name: String): String {
        val p = store.create(name)
        refreshProjects()
        return p.id
    }

    fun renameProject(id: String, name: String) {
        if (project.value?.id == id) edit { it.copy(name = name.trim().ifEmpty { it.name }) }
        else scope.launch { withContext(io) { store.rename(id, name) }; refreshProjects() }
    }

    fun deleteProject(id: String) {
        if (project.value?.id == id) closeProject()
        scope.launch { withContext(io) { store.delete(id) }; refreshProjects() }
    }

    fun openProject(id: String): Boolean {
        if (project.value?.id == id) return true
        closeProject()
        var p = store.load(id) ?: return false
        store.recoverPendingTake(p)?.let { (np, msg) -> p = np; alert.value = msg }
        store.repairComp(p)?.let { (np, msg) -> p = np; alert.value = listOfNotNull(alert.value, msg).joinToString("\n\n") }
        sources = SourceCache(store.audioDir(id))
        history.clear(); publishHistory()
        loopDraft.value = null
        takeChoice.value = null; auditionRestore = null; compTrack.value = null
        project.value = p
        selectedClip.value = null
        engine.setSource(::playbackProject, sources)
        engine.seek(0)
        loadPeaks(p)
        return true
    }

    fun closeProject() {
        val p = project.value ?: return
        takeChoice.value = null; auditionRestore = null; compTrack.value = null
        if (transport.value != Transport.STOPPED) engine.stop()
        engine.disarmInput()
        engine.setSource({ null }, null)
        saveNow(p)
        project.value = null
        loopDraft.value = null
        sources?.close(); sources = null
        peaks.clear()
        history.clear(); publishHistory()
        refreshProjects()
    }

    private fun saveNow(p: Project) { scope.launch(io) { runCatching { store.save(p) }.onFailure { Log.e(TAG, "save failed", it) } } }

    /** Waits until every save queued so far is on disk (saves run in order on one thread). */
    suspend fun flushSaves() { withContext(io) {} }

    private fun publishHistory() { historyState.value = history.canUndo to history.canRedo }

    /** Track being recorded on. Its older audio stays silent until the take ends (the take will cover it). */
    @Volatile private var recordingTrackId: String? = null

    private class Playback(val base: Project, val rec: String?, val top: String?, val result: Project)
    @Volatile private var playback: Playback? = null

    /**
     * What the engine plays: the project, minus the older clips of the track being recorded on, with the take being
     * auditioned on top. Kept as one immutable snapshot per change, so the mixer's cached layout stays valid.
     */
    private fun playbackProject(): Project? {
        val p = project.value ?: return null
        val rec = recordingTrackId
        val top = takeChoice.value?.listening
        if (rec == null && top == null) return p
        playback?.let { if (it.base === p && it.rec == rec && it.top == top) return it.result }
        var r = p
        if (top != null) r = Edits.bringToTop(r, top)
        if (rec != null) r = r.copy(tracks = r.tracks.map { if (it.id == rec && it.clips.isNotEmpty()) it.copy(clips = emptyList(), comp = emptyList()) else it })
        playback = Playback(p, rec, top, r)
        return r
    }

    /** Frames of the take recorded so far (for the timer while recording passes: the playhead wraps). */
    fun recordedFrames(): Long = engine.livePeaks.count.toLong() * Peaks.BUCKET

    /** What the engine is fed right now (for tests). */
    internal fun playbackSnapshot(): Project? = playbackProject()

    // ------------------------------------------------------------------ takes

    /** Offer the takes of [trackId] at [anchor]. Returns a message when there is nothing to choose between. */
    fun openTakes(trackId: String, anchor: Long): String? {
        val p = project.value ?: return "No project open"
        if (transport.value == Transport.RECORDING) return "Stop the recording first"
        val t = p.track(trackId) ?: return "No such track"
        val takes = Layers.takesAt(t.clips, anchor)
        if (takes.size < 2) return "Only one take here: record another over it to compare"
        closeTakes(resume = true)
        takeChoice.value = TakeChoice(trackId, anchor, auditionWindow(p, takes, anchor))
        return null
    }

    /** The phrase Listen repeats: the marked loop if it holds the anchor, else the stretch every take covers. */
    private fun auditionWindow(p: Project, takes: List<Clip>, anchor: Long): LoopRegion {
        p.loopRegion?.let { if (anchor in it) return it }
        var (a, b) = Layers.commonSpan(takes)
        if (b - a < SAMPLE_RATE / 2) { // a very short shared bit: hear a second either side of it instead
            a = maxOf(takes.minOf { it.start }, anchor - SAMPLE_RATE)
            b = minOf(takes.maxOf { it.end }, anchor + SAMPLE_RATE)
        }
        if (b - a < MIN_LOOP) b = a + MIN_LOOP
        return LoopRegion(a, b)
    }

    /**
     * Hear [clipId] on top, repeating the take list's phrase with everything else playing as usual. Listening to
     * another take starts the phrase again, for a straight comparison; Listen on the take already playing stops.
     */
    fun listen(clipId: String) {
        val c = takeChoice.value ?: return
        if (transport.value == Transport.RECORDING) return
        if (c.listening == clipId) {
            takeChoice.value = c.copy(listening = null)
            engine.pause(); syncLoop(); engine.seek(c.window.start)
            return
        }
        if (auditionRestore == null) auditionRestore = engine.position() to (transport.value == Transport.PLAYING)
        takeChoice.value = c.copy(listening = clipId)
        syncLoop()
        engine.seek(c.window.start)
        if (transport.value != Transport.PLAYING) { TransportService.start(app); engine.play() }
    }

    /** Make [clipId] the take heard wherever it overlaps on its track (comp choices across it go): one undo step. */
    fun useTake(clipId: String) {
        val p = project.value ?: return
        val (track, clip) = p.findClip(clipId) ?: return
        if (Edits.bringToTop(p, clipId) == p) return
        edit { Edits.bringToTop(it, clipId) }
        say("${clip.name} is in use wherever it overlaps on ${track.name}")
    }

    // ------------------------------------------------------------------ comp

    /** Open the takes of [trackId] as lanes, to swipe phrases into what is heard. */
    fun openComp(trackId: String) {
        val p = project.value ?: return
        if (transport.value == Transport.RECORDING) { say("Stop the recording first"); return }
        if (p.track(trackId) == null) return
        closeTakes(resume = true)
        selectedClip.value = null
        compTrack.value = trackId
    }

    fun closeComp() { compTrack.value = null }

    /** Hear [clipId] in timeline frames [a, b): one undo step. Returns what happened, in words. */
    fun paintComp(clipId: String, a: Long, b: Long): String {
        val p = project.value ?: return ""
        val (_, c) = p.findClip(clipId) ?: return ""
        val s = maxOf(minOf(a, b), c.start); val e = minOf(maxOf(a, b), c.end)
        if (e <= s) return "${c.name} has no audio there".also(::say)
        val np = Edits.paintComp(p, clipId, s, e)
        if (np == p) return "${c.name} is already heard there".also(::say)
        edit { np }
        return "${c.name} from ${formatTime(s)} to ${formatTime(e)}".also(::say)
    }

    /** Hear [clipId] through the marked loop (the one-handed / accessible way to comp a phrase). */
    fun useMarkedRange(clipId: String): String {
        val r = project.value?.loopRegion ?: return "Mark a loop first: it sets the range".also(::say)
        return paintComp(clipId, r.start, r.endExclusive)
    }

    /** Forget every choice on [trackId]: the newest take is heard wherever takes overlap again. One undo step. */
    fun clearComp(trackId: String) {
        val t = project.value?.track(trackId) ?: return
        if (t.comp.isEmpty()) return
        edit { Edits.clearComp(it, trackId, 0, Long.MAX_VALUE) }
        say("Choices cleared: the newest take plays where takes overlap")
    }

    /**
     * Close the take list. Listening stops and the playhead, loop and playing/stopped state go back to how they were
     * before the first Listen; [resume] false keeps it stopped (Record, or the user stopped it).
     */
    fun closeTakes(resume: Boolean = true) {
        takeChoice.value ?: return
        takeChoice.value = null
        val r = auditionRestore
        auditionRestore = null
        syncLoop()
        if (r == null) return
        if (transport.value == Transport.PLAYING) engine.pause()
        engine.seek(r.first)
        if (resume && r.second) { TransportService.start(app); engine.play() }
    }

    // ------------------------------------------------------------------ editing

    /** Apply an edit as one undo step and autosave. */
    fun edit(transform: (Project) -> Project) {
        val p = project.value ?: return
        val np = Edits.normalizeLoop(transform(p))
        if (np == p) return
        history.push(p)
        project.value = np
        publishHistory()
        saveNow(np)
    }

    /** Dragging: many small changes that should become a single undo step. */
    fun beginGesture() { if (gestureBase == null) gestureBase = project.value }
    fun preview(transform: (Project) -> Project) { project.value?.let { project.value = transform(it) } }
    fun endGesture() {
        val base = gestureBase ?: return
        gestureBase = null
        val now = project.value?.let(Edits::normalizeLoop) ?: return
        project.value = now
        if (now != base) { history.push(base); publishHistory(); saveNow(now) }
    }

    /** Abandon a gesture: back to how the project was before it, with no undo step. */
    fun cancelGesture() {
        val base = gestureBase ?: return
        gestureBase = null
        project.value = base
    }

    fun undo() {
        if (transport.value == Transport.RECORDING) return
        val p = project.value ?: return
        history.undo(p)?.let { val np = keepArm(it, p).copy(pendingTake = null); project.value = np; saveNow(np); selectedClip.value = null }
        publishHistory()
    }

    fun redo() {
        if (transport.value == Transport.RECORDING) return
        val p = project.value ?: return
        history.redo(p)?.let { val np = keepArm(it, p).copy(pendingTake = null); project.value = np; saveNow(np); selectedClip.value = null }
        publishHistory()
    }

    /** Choose the track the next take goes to (null = none). Not an undoable edit. */
    fun setArmed(trackId: String?) {
        val p = project.value ?: return
        if (transport.value == Transport.RECORDING || p.armedTrackId == trackId) return
        if (trackId != null && p.track(trackId)?.kind != TrackKind.VOCAL) return
        val np = Edits.arm(p, trackId)
        project.value = np
        saveNow(np)
    }

    /**
     * Undo/redo restore clips, tracks and the loop range, but leave the record target, loop on/off and snap where the
     * user last put them (those are preferences, not edits).
     */
    private fun keepArm(restored: Project, current: Project): Project {
        val armed = if (current.armedTrackId == null || restored.track(current.armedTrackId) != null) restored.copy(armedTrackId = current.armedTrackId) else restored
        // a loop that the undone edit had removed comes back as it was; otherwise on/off stays as it is now
        val on = if (current.loopRegion == null) armed.loopEnabled else current.loopEnabled
        return armed.copy(loopEnabled = on && armed.loopRegion != null, loopSnap = current.loopSnap)
    }

    // ------------------------------------------------------------------ loop

    /** Switch repeating on or off (allowed while playing). Saved with the project, but not an undo step. */
    fun setLoopEnabled(on: Boolean) {
        val p = project.value ?: return
        if (on && p.loopRegion == null) return
        if (p.loopEnabled == on) return
        val np = p.copy(loopEnabled = on)
        project.value = np
        saveNow(np)
    }

    /** Snap for drawing and dragging loop edges. A preference: saved, not undoable. */
    fun setLoopSnap(snap: LoopSnap) {
        val p = project.value ?: return
        if (p.loopSnap == snap) return
        val np = p.copy(loopSnap = snap)
        project.value = np
        saveNow(np)
    }

    /** Loop edges can only change while stopped, so a gesture never moves a downbeat you are hearing. */
    fun loopEditable(): Boolean = transport.value == Transport.STOPPED && calibration == null

    /** Set the loop to [a, b) as one undo step and switch it on. Returns why it can't be set, or null. */
    fun setLoop(a: Long, b: Long): String? {
        val p = project.value ?: return "No project open"
        if (!loopEditable()) return "Stop playback to change the loop"
        val s = minOf(a, b); val e = maxOf(a, b)
        Edits.loopProblem(p, s, e)?.let { return it }
        loopDraft.value = null
        edit { Edits.setLoop(it, s, e, enable = true) }
        return null
    }

    fun clearLoop() {
        if (!loopEditable()) return
        loopDraft.value = null
        edit { Edits.clearLoop(it) }
    }

    /**
     * Set one end at [frame] (the playhead). With a loop already there, that end moves if the result is valid;
     * otherwise the end is kept as a draft until the other one is set. Returns a message for the user.
     */
    fun setLoopEdge(start: Boolean, frame: Long): String {
        val p = project.value ?: return "No project open"
        if (!loopEditable()) return "Stop playback to change the loop"
        val d = loopDraft.value
        val other: Long? = when {
            d != null && d.start != start -> d.frame
            d == null -> p.loopRegion?.let { if (start) it.endExclusive else it.start }
            else -> null
        }
        if (other != null) {
            val a = if (start) frame else other
            val b = if (start) other else frame
            if (b > a) setLoop(a, b)?.let { problem ->
                if (d == null) { loopDraft.value = LoopDraft(start, frame); return "${if (start) "Start" else "End"} kept at ${formatTimeMs(frame)}. $problem" }
                return problem
            } ?: return "Loop ${formatTimeMs(a)} to ${formatTimeMs(b)}"
        }
        if (Edits.loopProblem(p, 0, p.length) != null) return "Add audio to mark a loop"
        loopDraft.value = LoopDraft(start, frame)
        return if (start) "Start kept at ${formatTimeMs(frame)}. Move the playhead to the end and set it"
        else "End kept at ${formatTimeMs(frame)}. Move the playhead to the start and set it"
    }

    fun cancelLoopDraft() { loopDraft.value = null }

    fun addVocalTrack() = edit { p -> Edits.addTrack(p, Edits.nextVocalName(p), TrackKind.VOCAL, arm = true).first }

    fun say(text: String) { toast.value = Toast(++toastId, text) }

    // ------------------------------------------------------------------ waveforms

    fun peaksFor(file: String): Peaks? = peaks[file]

    private fun loadPeaks(p: Project) {
        val cache = sources ?: return
        val files = p.referencedFiles().filter { !peaks.containsKey(it) }
        if (files.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            for (f in files) {
                val src = cache.get(f) ?: continue
                runCatching { peaks[f] = Peaks.loadOrCompute(cache.file(f), src) }
                peaksVersion.value++
            }
        }
    }

    // ------------------------------------------------------------------ input / monitoring

    fun hasMicPermission() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Called when the studio screen is visible: open the mic so the meter shows the signal. */
    fun armInput() {
        if (project.value == null || !hasMicPermission()) return
        if (engine.armInput()) engine.updateMonitoring()
        output.value = engine.likelyOutput()
    }

    fun onBackground() {
        uiVisible = false
        closeTakes(resume = true)
        // Never hold the microphone open in the background unless a take (or playback) is actually running.
        if (transport.value == Transport.STOPPED && calibration == null) engine.disarmInput()
    }

    fun onForeground() {
        uiVisible = true
        if (project.value != null && transport.value == Transport.STOPPED) armInput()
    }

    fun setMonitor(on: Boolean) {
        settings.monitor = on
        engine.monitorEnabled = on
        monitor.value = on
        engine.updateMonitoring()
        if (on && engine.monitorBlocked) say("Monitoring is off while sound comes from the phone speaker — plug in headphones")
    }

    fun selectInput(key: String?) {
        settings.inputKey = key
        engine.preferredInputKey = key
        engine.restartInput()
        engine.updateMonitoring()
    }

    fun routeKey(): String = routeKey(engine.likelyOutput())

    fun routeKey(out: OutputStatus): String {
        // every Bluetooth device has its own delay, so each gets its own correction (1.11)
        val o = when { out.isUsb -> "usb"; out.isBluetooth -> "bt:" + out.name.removeSuffix(" (Bluetooth)"); out.isSpeaker -> "speaker"; else -> "wired" }
        return (input.value.device?.key ?: "default") + ">" + o
    }

    // ------------------------------------------------------------------ transport

    fun play() {
        if (project.value == null) return
        if (transport.value == Transport.STOPPED) {
            val p = project.value!!
            // with a loop on, the engine starts at the playhead if it is inside the loop, else at the loop start
            if (p.activeLoop == null && engine.position() >= p.length && p.length > 0) engine.seek(0)
            TransportService.start(app)
            engine.play()
        }
    }

    fun pause() { engine.pause() }
    fun stop() {
        if (transport.value == Transport.STOPPED) engine.seek(0) else engine.stop()
    }

    fun seek(frame: Long) { engine.seek(frame) }

    fun freeBytes(): Long = runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)

    /**
     * Start a take on the armed track. Returns an error message, or null on success.
     * [passes]: Record passes — playback starts at the loop start and goes round it, and every lap becomes a take
     * (one recording, cut when it stops). The red Record button always records straight on.
     */
    fun record(passes: Boolean = false): String? {
        var p = project.value ?: return "No project open"
        if (transport.value == Transport.RECORDING) return null
        if (aligning) return "Still lining up the last take: one moment"
        val loop = if (passes) { LoopPasses.problem(p)?.let { return it }; p.loopRegion!! } else null
        closeTakes(resume = false)
        closeComp()
        if (!hasMicPermission()) return "Microphone permission is needed to record"
        if (!engine.isInputArmed && !engine.armInput()) return input.value.error ?: "No microphone available"
        if (freeBytes() < 60L * 1024 * 1024) return "Not enough free storage to record safely (less than 60 MB left)"

        val from = loop?.start ?: engine.position()
        var track: Track? = p.track(p.armedTrackId)?.takeIf { it.kind == TrackKind.VOCAL }
        val before = p
        // The take goes to the armed track, even over existing audio: it lands on top, the older audio stays underneath.
        if (track == null) {
            val (np, t) = Edits.addTrack(p, Edits.nextVocalName(p), TrackKind.VOCAL, arm = true)
            p = np; track = t
        }
        val n = p.takeCounter + 1
        val takeName = "Take $n"
        val fileName = store.uniqueAudioName(p.id, "${track.name} take $n")
        val session = loop?.let { PassSession(newId(), it.start, it.endExclusive) }
        // a passes session saves its start estimate with the route's correction, for recovery after a crash
        val approx = if (session != null) from + (settings.offsetMs(routeKey()) * SAMPLE_RATE / 1000f).roundToInt() else from
        p = p.copy(takeCounter = n, pendingTake = PendingTake(fileName, track.id, takeName, approx, session))
        val file = File(store.audioDir(p.id), fileName)
        // Persist the intent first: if the process dies mid-take, reopening the project recovers the file.
        runCatching { store.save(p) }.onFailure { return "Could not write to storage: ${it.message}" }
        if (p.tracks != before.tracks) { history.push(before); publishHistory() }
        project.value = p
        selectedClip.value = null

        TransportService.start(app)
        recordStartedAt = System.currentTimeMillis()
        recordingTrackId = track.id
        val limit = loop?.let { LoopPasses.frameLimit(it) } ?: Long.MAX_VALUE
        if (!engine.record(file, loop, limit)) {
            recordingTrackId = null
            project.value = p.copy(pendingTake = null).also { saveNow(it) }
            return "Could not start recording"
        }
        recording.value = RecInfo(track.id, from, takeName, loop)
        return null
    }

    // ------------------------------------------------------------------ session: what the phone plays, as its own track (1.13)

    /** What Record records. */
    val sourcesState = MutableStateFlow(runCatching { Sources.valueOf(settings.sources) }.getOrDefault(Sources.MIC))
    /** While a session records: is the phone-audio track really receiving sound? Null otherwise. */
    val phone = MutableStateFlow<PhoneStatus?>(null)
    private val capture = PlaybackCapture()
    internal class Session(
        val mode: Sources, val origin: Long, val micFile: File, val phoneFile: File, val phoneTrackId: String,
        val phoneName: String, val takeName: String,
        /** The phone-audio click test: rec_booth's own clicks captured and heard, nothing kept (1.14). */
        val cal: Boolean = false,
    ) {
        val watch = CaptureWatch(); @Volatile var revoked = false
        /** Tests: what the capture would have reported, when no Android capture ran. */
        var capResult: PlaybackCapture.Result? = null
    }
    internal var session: Session? = null
    private var pendingSession: Session? = null
    val capturing: Boolean get() = session != null || pendingSession != null

    fun setSources(s: Sources) {
        if (transport.value == Transport.RECORDING) return
        settings.sources = s.name
        sourcesState.value = s
    }

    /** Checked before Android's capture dialog is shown, so nobody consents for nothing. Null: go ahead. */
    fun sessionProblem(): String? {
        project.value ?: return "No project open"
        if (transport.value == Transport.RECORDING) return "Already recording"
        if (aligning) return "Still lining up the last take: one moment"
        if (!hasMicPermission()) return "Microphone permission is needed to record (Android asks for it for phone audio too)"
        if (!engine.isInputArmed && !engine.armInput()) return input.value.error ?: "No microphone available"
        if (freeBytes() < 300L * 1024 * 1024) return "Not enough free storage to record a session safely (less than 300 MB left)"
        return null
    }

    /**
     * The user agreed to Android's capture dialog ([resultCode], [data]): prepare the tracks and the files, save the
     * intent to record, and ask the foreground service to come up; it calls [beginSession] once Android allows the
     * capture to start. Returns an error message, or null.
     */
    fun recordSession(resultCode: Int, data: Intent): String? {
        sessionProblem()?.let { return it }
        if (sourcesState.value == Sources.MIC) return record()
        val (s, error) = prepareSession()
        if (s == null) return error
        pendingSession = s
        if (!TransportService.startCapture(app, resultCode, data)) {
            pendingSession = null
            project.value?.let { p -> project.value = p.copy(pendingTake = null).also { saveNow(it) } }
            return "Android did not allow the recording service to start (${TransportService.lastStartError ?: "unknown reason"})"
        }
        return null
    }

    /** The tracks, the two file names and the saved intent to record, for a session in the current [sourcesState]. */
    internal fun prepareSession(): Pair<Session?, String?> {
        var p = project.value ?: return null to "No project open"
        val mode = sourcesState.value
        if (transport.value != Transport.STOPPED) engine.pause()
        closeTakes(resume = false)
        closeComp()
        val before = p
        var phoneTrack = p.tracks.firstOrNull { it.kind == TrackKind.BEAT && it.name == PHONE_TRACK }
        if (phoneTrack == null) {
            val (np, t) = Edits.addTrack(p, PHONE_TRACK, TrackKind.BEAT, arm = false)
            p = np.copy(tracks = np.tracks.filter { it.kind == TrackKind.BEAT } + np.tracks.filter { it.kind != TrackKind.BEAT })
            phoneTrack = t
        }
        var vocal: Track? = null
        if (mode == Sources.BOTH) {
            vocal = p.track(p.armedTrackId)?.takeIf { it.kind == TrackKind.VOCAL }
            if (vocal == null) {
                val (np, t) = Edits.addTrack(p, Edits.nextVocalName(p), TrackKind.VOCAL, arm = true)
                p = np; vocal = t
            }
        }
        // a session goes after everything already in the project, so sessions never land on top of each other
        val origin = if (p.length == 0L) 0L else p.length + SESSION_GAP
        val n = p.takeCounter + 1
        val phoneName = "Phone $n"
        val phoneFile = store.uniqueAudioName(p.id, phoneName)
        val micFile = store.uniqueAudioName(p.id, if (vocal != null) "${vocal.name} take $n" else "microphone of phone-only session $n (not kept)")
        val pending = if (vocal != null) PendingTake(micFile, vocal.id, "Take $n", origin, playbackFile = phoneFile, playbackTrackId = phoneTrack.id)
        else PendingTake(phoneFile, phoneTrack.id, phoneName, origin)
        p = p.copy(takeCounter = n, pendingTake = pending)
        runCatching { store.save(p) }.onFailure { return null to "Could not write to storage: ${it.message}" }
        if (p.tracks != before.tracks) { history.push(before); publishHistory() }
        project.value = p
        selectedClip.value = null
        val dir = store.audioDir(p.id)
        return Session(mode, origin, File(dir, micFile), File(dir, phoneFile), phoneTrack.id, phoneName, if (vocal != null) "Take $n" else phoneName) to null
    }

    /** Called by the service as soon as it is in the foreground with the capture type: now Android hands the capture over. */
    fun beginSession(resultCode: Int, data: Intent): Boolean {
        val s = pendingSession ?: return false
        pendingSession = null
        val p = project.value
        fun fail(msg: String): Boolean {
            s.phoneFile.delete(); s.micFile.delete()
            if (p != null && p.pendingTake != null) project.value = p.copy(pendingTake = null).also { saveNow(it) }
            alert.value = msg
            return false
        }
        if (p == null && !s.cal) return fail("The project was closed before the recording could start")
        val projection = runCatching {
            app.getSystemService(android.media.projection.MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        }.onFailure { Log.e(TAG, "no projection", it) }.getOrNull() ?: return fail("Android did not hand over the phone audio. Nothing was recorded.")
        capture.start(projection, s.phoneFile, ownOnly = s.cal) { onCaptureRevoked(s) }?.let { return fail("Phone audio could not be recorded: $it") }
        val maxFrames = if (s.cal) Calibration.TOTAL + 16L * SAMPLE_RATE else MAX_SESSION_FRAMES
        if (!engine.recordSession(s.micFile, s.origin, { ns -> capture.timelineOf(ns, s.origin) }, { capture.hardwareClock }, maxFrames)) {
            capture.stop()
            return fail("Could not start recording")
        }
        session = s
        if (s.cal) {
            scope.launch {
                delay(700) // both recordings are running and the capture's clock has settled
                if (session === s) runCatching { clickPlayer() }.onFailure { Log.e(TAG, "click test: could not play", it) }
                // the microphone may hear the last click as late as the test can measure, and a little more
                delay(Calibration.CAPTURE_MAX_MS + 500L)
                if (session === s) engine.stop()
            }
            return true
        }
        p!!
        recordStartedAt = System.currentTimeMillis()
        recordingTrackId = p.pendingTake?.trackId
        recording.value = RecInfo(p.pendingTake?.trackId ?: s.phoneTrackId, s.origin, s.takeName)
        val am = app.getSystemService(android.media.AudioManager::class.java)
        scope.launch {
            while (session === s) {
                val state = s.watch.update(android.os.SystemClock.elapsedRealtime(), capture.silentForMs(), runCatching { am.isMusicActive }.getOrDefault(false), capture.revoked)
                val out = engine.likelyOutput()
                phone.value = PhoneStatus(state, capture.pollPeak(), headphones = !(out.isSpeaker || out.isBluetooth), bluetooth = out.isBluetooth, mic = s.mode == Sources.BOTH)
                if (s.watch.justBlocked) {
                    vibrate()
                    TransportService.refresh(app)
                    if (!uiVisible) TransportService.notifyAlert(app, blockedText(phone.value!!, short = true))
                }
                delay(500)
            }
            phone.value = null
        }
        return true
    }

    /** What to tell the musician when a player is playing and nothing of it arrives. */
    fun blockedText(st: PhoneStatus, short: Boolean): String = when {
        !st.mic -> "Phone audio is silent: this player does not let other apps record it." + if (short) "" else " Try another player, or import the files into rec_booth (＋ Track → Playlist)."
        st.headphones -> "The beat is NOT being recorded: this player does not let other apps record it, and with headphones the microphone cannot hear it either." +
            if (short) "" else " Use a loudspeaker, another player, or import the files into rec_booth (＋ Track → Playlist)."
        st.bluetooth -> "Phone audio is silent: this player does not let other apps record it. Over a Bluetooth speaker the microphone still records voice and music together; with Bluetooth headphones the beat is NOT being recorded." +
            if (short) "" else " For separate tracks import the files into rec_booth (＋ Track → Playlist)."
        else -> "Phone audio is silent: this player does not let other apps record it. The microphone is still recording voice and music together." +
            if (short) "" else " For separate tracks import the files into rec_booth (＋ Track → Playlist)."
    }

    private fun vibrate() {
        runCatching {
            val v = app.getSystemService(android.os.Vibrator::class.java)
            v?.vibrate(android.os.VibrationEffect.createOneShot(150, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun onCaptureRevoked(s: Session) {
        if (session !== s) return
        s.revoked = true
        engine.stop()
    }

    /** Both recordings of a session have stopped: put them on their tracks, the voice lined up with the phone audio. */
    private fun finishSession(s: Session, result: TakeResult) {
        if (s.cal) { finishCapCal(s, result); return }
        session = null
        val cap = s.capResult ?: capture.stop()
        val p = project.value ?: return
        val pt = p.pendingTake
        if (pt == null) { Log.w(TAG, "session finished without pending entry"); return }
        val startedAt = recordStartedAt.takeIf { it > 0 } ?: (System.currentTimeMillis() - result.frames * 1000 / SAMPLE_RATE)
        val minFrames = SAMPLE_RATE / 5L
        val phoneOk = cap != null && cap.heardFrames > 0 && cap.frames >= minFrames
        val blockedMs = s.watch.blockedMs
        val stopNote = when {
            s.revoked || cap?.revoked == true -> "The recording stopped because Android ended the capture of phone audio."
            result.reason != StopReason.USER -> stopExplanation(result, saved = true)
            cap?.error != null -> cap.error
            else -> null
        }
        val phoneClip = if (phoneOk) Clip(newId(), s.phoneFile.name, s.phoneName, s.origin, 0, cap!!.frames, cap.frames, cap.channels) else { s.phoneFile.delete(); null }
        val nothing = if (blockedMs > 0) "A player was playing, but nothing of it arrived: it does not let other apps record it."
        else "Nothing was playing on the phone during the recording (or the player's sound never reached the capture)."
        val before = p.copy(pendingTake = null)

        if (s.mode == Sources.PHONE) {
            result.file.delete()
            if (phoneClip == null) {
                project.value = before.also { saveNow(it) }
                alert.value = listOfNotNull(stopNote, "No phone audio was recorded. $nothing").joinToString("\n\n")
                return
            }
            val np = Edits.addClip(before, s.phoneTrackId.takeIf { before.track(it) != null } ?: before.tracks.first().id, phoneClip)
            history.push(before); publishHistory()
            project.value = np; saveNow(np); selectedClip.value = phoneClip.id; loadPeaks(np)
            sessionSidecar(s.phoneFile, BleedAlign.Result.NOT_HEARD, s, result, cap!!, "phone-only", null, null)
            logEtude(p.name, startedAt, result.copy(frames = cap.frames), "phone", 0, 0, null)
            val msg = "${s.phoneName} saved · ${formatTime(cap.frames)} of phone audio"
            val notes = listOfNotNull(stopNote, blockedNote(blockedMs))
            if (notes.isEmpty()) say(msg) else alert.value = (listOf("$msg.") + notes).joinToString("\n\n")
            return
        }

        if (result.frames < minFrames) {
            result.file.delete(); s.phoneFile.delete()
            project.value = before.also { saveNow(it) }
            if (stopNote != null) alert.value = stopNote else say("Too short — nothing recorded")
            return
        }
        if (phoneClip == null) { placeSession(s, pt, result, cap, null, null, startedAt, stopNote, nothing); return }
        // The voice is lined up with the phone audio by the music the microphone heard (a loudspeaker), piece by piece.
        val played = Project(id = p.id, name = p.name, createdAt = 0, tracks = listOf(Track(s.phoneTrackId, PHONE_TRACK, TrackKind.BEAT, clips = listOf(phoneClip))))
        val audioDir = store.audioDir(p.id)
        aligning = true
        cancelBusy = false
        val label = "Lining up the voice with the phone audio…"
        busy.value = Busy(label, 0f, cancellable = true)
        scope.launch {
            val bt = withContext(Dispatchers.Default) {
                var last = 0f
                runCatching {
                    TakeAligner.alignLong(result.file, played, audioDir, result.startFrame) { f ->
                        if (f - last > 0.01f) { last = f; busy.value = Busy(label, f, cancellable = true) }
                        !cancelBusy
                    }
                }.onFailure { Log.e(TAG, "session alignment failed", it) }.getOrDefault(BleedAlign.Result.NOT_HEARD)
            }
            busy.value = null
            aligning = false
            val now = project.value
            if (now?.id == p.id && now.pendingTake == pt) placeSession(s, pt, result, cap, phoneClip, bt, startedAt, stopNote, nothing)
        }
    }

    // ------------------------------------------------------------------ phone-audio click test (1.14)

    /** Result of the phone-audio click test, for the settings sheet; [running] while it plays and listens. */
    class CapCal(val running: Boolean, val ok: Boolean = false, val lagMs: Double = 0.0, val spreadMs: Double = 0.0, val detected: Int = 0, val message: String = "", val route: String = "")
    val capCal = MutableStateFlow<CapCal?>(null)
    /** Plays the test clicks like any player plays music, and returns when they have ended. Replaced in tests. */
    internal var clickPlayer: suspend () -> Unit = { playClicks() }

    private suspend fun playClicks() = withContext(Dispatchers.IO) {
        val t = Calibration.template()
        val n = Calibration.TOTAL.toInt()
        val pcm = ShortArray(n * 2)
        for (k in 0 until Calibration.CLICKS) {
            val at = Calibration.clickPosition(k).toInt()
            for (i in t.indices) { val v = (t[i] * 32767f).roundToInt().toShort(); pcm[(at + i) * 2] = v; pcm[(at + i) * 2 + 1] = v }
        }
        val attrs = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val format = android.media.AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build()
        val track = android.media.AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(format)
            .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            // until the last frame has really been played (a player can take a while to start), 12 s at most
            val until = android.os.SystemClock.elapsedRealtime() + 12_000
            while (track.playbackHeadPosition < n && android.os.SystemClock.elapsedRealtime() < until) delay(50)
        } finally {
            runCatching { track.stop() }; track.release()
        }
    }

    /** Checked before Android's dialog is shown for the click test. Null: go ahead. */
    fun capCalProblem(): String? {
        if (transport.value != Transport.STOPPED) return "Stop playback or recording first"
        if (capturing || calibration != null || aligning || busy.value != null) return "Busy: one moment"
        if (!hasMicPermission()) return "Microphone permission is needed"
        if (!engine.isInputArmed && !engine.armInput()) return input.value.error ?: "No microphone available"
        return null
    }

    /**
     * The phone-audio click test, after the user agreed to Android's capture dialog: rec_booth plays twelve clicks the
     * way a player plays music, records them as phone audio and through the microphone at the same time, and the
     * time between the two is this output's delay for sessions where the music cannot be heard (headphones).
     */
    fun calibrateCapture(resultCode: Int, data: Intent): String? {
        capCalProblem()?.let { return it }
        val dir = File(app.cacheDir, "capcal").also { it.deleteRecursively(); it.mkdirs() }
        val s = Session(Sources.BOTH, 0L, File(dir, "mic.wav"), File(dir, "phone.wav"), "", "", "", cal = true)
        pendingSession = s
        capCal.value = CapCal(running = true)
        if (!TransportService.startCapture(app, resultCode, data)) {
            pendingSession = null; capCal.value = null
            return "Android did not allow the test to start (${TransportService.lastStartError ?: "unknown reason"})"
        }
        return null
    }

    private fun finishCapCal(s: Session, result: TakeResult) {
        session = null
        val cap = s.capResult ?: capture.stop()
        val route = routeKey(result.output)
        scope.launch {
            val r = withContext(Dispatchers.Default) {
                runCatching { measureCaptureLag(s.phoneFile, s.micFile, result.startFrame, s.origin, s.revoked || cap?.revoked == true) }
                    .onFailure { Log.e(TAG, "click test failed", it) }.getOrDefault(CapCal(false, message = "The test could not be read."))
            }
            // the last test's two recordings stay on the phone (a few seconds of clicks), for when a result looks wrong
            runCatching {
                val keep = File(app.getExternalFilesDir(null) ?: app.filesDir, "diagnostics/capcal").also { it.mkdirs() }
                s.phoneFile.copyTo(File(keep, "phone.wav"), overwrite = true); s.micFile.copyTo(File(keep, "mic.wav"), overwrite = true)
                File(keep, "result.txt").writeText("ok=${r.ok} lagMs=${r.lagMs} spreadMs=${r.spreadMs} detected=${r.detected} micStart=${result.startFrame} route=$route output=${result.output.name}\n${r.message}\n")
            }
            Log.i(TAG, "click test: ok=${r.ok} lagMs=${"%.1f".format(r.lagMs)} detected=${r.detected} micStart=${result.startFrame} micFrames=${result.frames}")
            s.micFile.parentFile?.deleteRecursively()
            if (r.ok) settings.setCaptureLag(route, r.lagMs.toFloat(), "click", System.currentTimeMillis())
            capCal.value = CapCal(false, r.ok, r.lagMs, r.spreadMs, r.detected, r.message, route)
            if (!uiVisible) engine.disarmInput()
        }
    }

    /** The two recordings of a click test → the delay, or why not. Files in, numbers out. */
    internal fun measureCaptureLag(phone: File, mic: File, micStart: Long, origin: Long, revoked: Boolean): CapCal {
        if (revoked) return CapCal(false, message = "Android ended the capture before the test was over. Try again.")
        fun mono(f: File): FloatArray = WavSource(f).use { w ->
            val n = w.frames.toInt(); val l = FloatArray(n); val r = FloatArray(n)
            w.read(0, n, l, r, 0)
            if (w.channels == 2) for (i in 0 until n) l[i] = (l[i] + r[i]) / 2f
            l
        }
        if (!phone.exists() || !mic.exists()) return CapCal(false, message = "The test recording did not finish.")
        val (c, m) = Calibration.captureLag(mono(phone), mono(mic), micStart, origin)
        if (c.uneven) return CapCal(false, detected = c.detected,
            message = "The phone's audio stalled while the clicks were playing (only ${c.detected} of ${Calibration.CLICKS} came in step). Nothing was stored. Try again.")
        if (!c.ok || m == null) return CapCal(false, detected = c.detected,
            message = "The test clicks did not arrive in the phone-audio recording (${c.detected} of ${Calibration.CLICKS}). Is the media volume muted? If not, this phone does not let rec_booth record its own sound, and the delay cannot be measured this way.")
        if (m.uneven) return CapCal(false, detected = m.detected,
            message = "The clicks arrived at uneven delays, so there is no single delay to use. This usually means the audio route is unstable (Bluetooth, or a device that was just connected). Try again.")
        if (!m.ok) return CapCal(false, detected = m.detected,
            message = "Could not hear the test clicks clearly (${m.detected} of ${Calibration.CLICKS}). Turn the volume up and hold one headphone (or earbud) right against the microphone, in a quiet room.")
        return CapCal(false, true, m.lagFrames * 1000.0 / SAMPLE_RATE, m.spreadMs, m.detected)
    }

    /** One line for the settings sheet: what a session without audible music would use for [route]. */
    fun captureLagLine(route: String): String {
        val lag = settings.captureLag(route)
        val days = if (lag.at > 0) ((System.currentTimeMillis() - lag.at) / 86_400_000L).coerceAtLeast(0) else 0
        val ago = if (days == 0L) "today" else if (days == 1L) "yesterday" else "$days days ago"
        return when (lag.source) {
            "click" -> "${lag.ms.roundToInt()} ms, measured by the click test $ago"
            "take" -> "${lag.ms.roundToInt()} ms, measured in a session $ago (the music was heard in the microphone)"
            else -> "${lag.ms.roundToInt()} ms, assumed: not measured on this phone"
        }
    }

    private fun blockedNote(blockedMs: Long): String? =
        if (blockedMs >= 3000) "For about ${formatTime(blockedMs * SAMPLE_RATE / 1000, tenths = false)} a player was playing but nothing of it arrived (it does not let other apps record it): the phone track is silent there."
        else null

    private fun placeSession(s: Session, pt: PendingTake, result: TakeResult, cap: PlaybackCapture.Result?, phoneClip: Clip?, bt: BleedAlign.Result?, startedAt: Long, stopNote: String?, nothing: String) {
        val p = project.value ?: return
        val route = routeKey(result.output) // the output the session's music went to
        val lag = settings.captureLag(route)
        val lagMs = lag.ms
        val lagAgeDays = if (lag.at > 0) ((System.currentTimeMillis() - lag.at) / 86_400_000L).coerceAtLeast(0) else 0
        val lagFrames = (lagMs * SAMPLE_RATE / 1000f).roundToInt()
        val aligned = phoneClip != null && bt != null && bt.heard
        // Not heard (headphones): the two clocks through the session, plus the usual delay of this kind of output.
        val reported = if (phoneClip != null && !aligned) ReportedDelay.analyse(result.reported, result.startFrame, result.frames, -lagFrames, result.routeChanges) else null
        val byClocks = reported != null && reported.usable
        val placements = when {
            aligned -> DelayMap.place(bt!!.segments, result.startFrame, result.frames)
            byClocks -> DelayMap.place(reported!!.segments, result.startFrame, result.frames)
            else -> DelayMap.place(listOf(DelayMap.Segment(0, if (phoneClip != null) lagFrames else 0)), result.startFrame, result.frames)
        }.filter { it.until - it.from > 0 }
        val length = placements.sumOf { it.until - it.from }
        val before = p.copy(pendingTake = null)
        var np = before
        if (phoneClip != null) np = Edits.addClip(np, s.phoneTrackId.takeIf { np.track(it) != null } ?: np.tracks.first().id, phoneClip)
        val clips = placements.map { Clip(newId(), pt.file, pt.name, it.start, it.from, it.until - it.from, result.frames, 1) }
        val trackId = pt.trackId.takeIf { np.track(it) != null } ?: np.tracks.last().id
        for (c in clips) np = Edits.addClip(np, trackId, c)
        history.push(before); publishHistory()
        project.value = np
        saveNow(np)
        selectedClip.value = clips.firstOrNull()?.id
        loadPeaks(np)
        val method = if (aligned) "session-bleed" else if (phoneClip == null) "session-no-phone" else if (byClocks) "session-clocks" else "session-estimate"
        sessionSidecar(result.file, bt ?: BleedAlign.Result.NOT_HEARD, s, result, cap, method, reported, if (aligned || phoneClip == null) null else lag)
        logEtude(p.name, startedAt, result, "session", 0, 0, bt)
        // A session that heard its music measured this output's delay: remembered for the times it cannot be heard
        // (the same headphones turned down, a quiet song). A click test for the output is never overwritten.
        if (aligned && !bt!!.weak && bt.coverage >= 0.5 && bt.track.size >= 10 && lag.source != "click") {
            val ms = bt.track.map { it.second }.sorted().let { it[it.size / 2] }
            if (ms >= Calibration.CAPTURE_MIN_MS && ms <= Calibration.CAPTURE_MAX_MS + 100) settings.setCaptureLag(route, ms.toFloat(), "take", System.currentTimeMillis())
        }

        val head = "${pt.name} saved · ${formatTime(length)}" + if (phoneClip != null) " · voice and phone audio on two tracks" else ""
        val notes = ArrayList<String>()
        stopNote?.let { notes += it }
        val out = result.output
        if (phoneClip == null) {
            notes += "No phone audio was recorded. $nothing " +
                (if (out.isSpeaker || out.isBluetooth) "If the music came from a loudspeaker, the microphone recording holds voice and music together. " else "With headphones the beat is not in the microphone recording either. ") +
                "For separate tracks with a player like this, import the files into rec_booth (＋ Track → Playlist) and record over them."
        } else if (aligned) {
            blockedNote(s.watch.blockedMs)?.let { notes += it }
        } else {
            val kind = if (out.isBluetooth) "Bluetooth" else if (out.isSpeaker) "the phone speaker" else if (out.isUsb) "USB audio" else "wired headphones"
            val within = if (out.isBluetooth) "±100 ms" else "±25 ms"
            val ago = if (lagAgeDays == 0L) "today" else if (lagAgeDays == 1L) "yesterday" else "$lagAgeDays days ago"
            notes += "The music could not be heard in the microphone (headphones, or too quiet), so the voice was placed by the phone's clocks and " + when (lag.source) {
                "click" -> "the delay of this output measured by the click test $ago (${lagMs.roundToInt()} ms)." + (if (out.isBluetooth) " A Bluetooth link can settle at a different delay each time it connects: repeat the test if the voice sits early or late." else "")
                "take" -> "the delay of this output measured in a session $ago where the music was heard (${lagMs.roundToInt()} ms)."
                else -> "the usual delay of $kind (${lagMs.roundToInt()} ms, not measured on this device). Expect it within about $within: listen, and nudge the take if needed. To measure it once: ⋮ → Timing & settings → Phone audio."
            }
            blockedNote(s.watch.blockedMs)?.let { notes += it }
        }
        if (result.silencedDuringTake) notes += "Android muted the microphone for part of this session (a call or another app was using it)."
        lastSession.value = if (aligned) sessionSummary(bt!!) else if (phoneClip == null) "no phone audio" else "placed by the clocks, ${lagMs.roundToInt()} ms ${if (lag.measured) "measured" else "assumed"}"
        if (aligned && notes.isEmpty() && bt!!.jumps == 0 && bt.dropouts == 0) say("$head · ${sessionSummary(bt)}")
        else if (aligned) alert.value = (listOf("$head.", sessionSummary(bt!!) + ".") + notes).joinToString("\n\n")
        else alert.value = (listOf("$head.") + notes).joinToString("\n\n")
        if (!uiVisible && stopNote != null) TransportService.notifyAlert(app, stopNote)
    }

    /** What the last session's alignment found, in words. */
    val lastSession = MutableStateFlow<String?>(null)

    /** One line, e.g. "the music reaches the microphone 187 ms after the phone plays it, 2 jumps up to 30 ms, corrected". */
    fun sessionSummary(r: BleedAlign.Result): String {
        val parts = ArrayList<String>()
        parts += "the music reaches the microphone ${Math.round(r.latencyMs)} ms after the phone plays it"
        if (r.jumps == 1) parts += "1 jump of ${Math.round(r.maxJumpMs)} ms"
        if (r.jumps > 1) parts += "${r.jumps} jumps up to ${Math.round(r.maxJumpMs)} ms"
        if (abs(r.driftMs) >= 1) parts += "${Math.round(abs(r.driftMs))} ms drift" + if (abs(r.driftPpm) >= 5) " (${Math.round(abs(r.driftPpm))} ppm)" else ""
        return parts.joinToString(", ") + if (r.weak) " (the music is faint in the microphone: one steady delay corrected)" else ", corrected"
    }

    private fun sessionSidecar(file: File, bt: BleedAlign.Result, s: Session, result: TakeResult, cap: PlaybackCapture.Result?, method: String, reported: ReportedDelay.Result?, lag: Settings.CaptureLag?) {
        val facts = buildMap {
            put("app", appVersion()); put("timing", result.quality.name); put("method", method)
            put("session", s.mode.name); put("phoneFile", s.phoneFile.name); put("origin", s.origin.toString())
            if (cap != null) {
                put("phoneFrames", cap.frames.toString()); put("phoneHeardFrames", cap.heardFrames.toString()); put("phoneChannels", cap.channels.toString())
                put("captureClock", if (cap.hardwareClock) "hardware" else "arrival"); put("paddedFrames", cap.paddedFrames.toString())
            }
            put("blockedMs", s.watch.blockedMs.toString())
            if (lag != null) {
                put("lagMs", lag.ms.roundToInt().toString()); put("lagSource", lag.source)
                if (lag.at > 0) put("lagAgeDays", ((System.currentTimeMillis() - lag.at) / 86_400_000L).coerceAtLeast(0).toString())
            }
            if (bt.driftPpm != 0.0) put("driftPpm", "%.0f".format(java.util.Locale.US, bt.driftPpm))
            put("clockDriftMs", "%.1f".format(java.util.Locale.US, result.driftMs))
            if (result.routeChanges.isNotEmpty()) put("routeChanges", result.routeChanges.size.toString())
        }
        TakeAligner.writeSidecar(file, bt, result.startFrame, result.output.name, facts, reported)
    }

    /**
     * Several audio files as one playlist: end to end on one beat track, two seconds apart. rec_booth then plays them
     * itself, which works with every output and needs no capture; it is the way for music a player will not let be
     * recorded, as long as the music exists as files.
     */
    fun importPlaylist(uris: List<Uri>) {
        val p0 = project.value ?: return
        if (uris.isEmpty() || busy.value != null) return
        if (uris.size == 1) { importAudio(uris[0]); return }
        cancelBusy = false
        busy.value = Busy("Importing…", 0f)
        scope.launch {
            val done = ArrayList<Edits.PlaylistItem>()
            val failed = ArrayList<String>()
            for ((i, uri) in uris.withIndex()) {
                if (cancelBusy) break
                val display = BeatImporter.displayName(app, uri)
                val base = display.substringBeforeLast('.').ifEmpty { "Beat" }
                val fileName = store.uniqueAudioName(p0.id, base)
                val out = File(store.audioDir(p0.id), fileName)
                try {
                    val res = withContext(Dispatchers.IO) {
                        var last = 0f
                        BeatImporter.import(app, uri, out) { f ->
                            if (f - last > 0.01f) { last = f; busy.value = Busy("Importing ${i + 1} of ${uris.size}: $base…", (i + f) / uris.size) }
                            !cancelBusy
                        }
                    }
                    done.add(Edits.PlaylistItem(fileName, base, res.frames, res.channels))
                } catch (e: Exception) {
                    out.delete()
                    if (!cancelBusy) failed.add("$display (${e.message ?: e.javaClass.simpleName})")
                }
            }
            busy.value = null
            if (done.isNotEmpty()) {
                edit { p -> Edits.addPlaylist(p, done, PLAYLIST_GAP) }
                project.value?.let { loadPeaks(it) }
            }
            val msg = "Imported ${done.size} of ${uris.size} files as a playlist (one after another, 2 s apart)"
            if (failed.isEmpty()) say(msg) else alert.value = "$msg.\n\nCould not import: ${failed.joinToString("; ")}"
        }
    }

    // ------------------------------------------------------------------ engine callbacks (main thread)

    override fun onTransportChanged(t: Transport, reason: StopReason) {
        transport.value = t
        if (t == Transport.STOPPED) {
            // stopped while a take was being auditioned (Stop, the notification, headphones out): stay stopped
            takeChoice.value?.let { c ->
                if (c.listening != null) {
                    takeChoice.value = c.copy(listening = null)
                    auditionRestore = auditionRestore?.copy(second = false)
                    syncLoop()
                }
            }
            // a take that just ended gets its own, more detailed message from onTakeFinished
            val wasRecording = recording.value != null
            recording.value = null
            recordingTrackId = null
            if (!uiVisible && calibration == null) engine.disarmInput()
            if (!wasRecording && calibration == null) {
                if (reason == StopReason.FOCUS_LOST) say("Paused: another app started playing audio")
                if (reason == StopReason.OUTPUT_CHANGED) say("Paused: headphones or audio output disconnected")
            }
        }
    }

    override fun onInputStatus(status: InputStatus) { input.value = status }
    override fun onOutputStatus(status: OutputStatus) { output.value = status }
    override fun onDevicesChanged() { devicesVersion.value++; output.value = engine.likelyOutput() }

    override fun onTakeFinished(result: TakeResult) {
        calibration?.let { it.complete(result); return }
        session?.let { finishSession(it, result); return }
        val p = project.value ?: return
        val pt = p.pendingTake
        if (pt == null) { Log.w(TAG, "take finished without pending entry"); return }
        val startedAt = recordStartedAt.takeIf { it > 0 } ?: (System.currentTimeMillis() - result.frames * 1000 / SAMPLE_RATE)
        val long = result.frames >= SAMPLE_RATE * 2L && result.frames <= TakeAligner.MAX_FRAMES
        // Over Bluetooth the phone's own account of the output delay through the take is a second delay map: the one
        // used when the beat cannot be heard (headphones), and kept as evidence when it can.
        val route = routeKey()
        val reported = if (result.output.isBluetooth && settings.alignMode != "off")
            ReportedDelay.analyse(result.reported, result.startFrame, result.frames, (settings.offsetMs(route) * SAMPLE_RATE / 1000f).roundToInt(), result.routeChanges)
        else null
        fun facts(heard: Boolean): Map<String, String> = buildMap {
            put("app", appVersion()); put("timing", result.quality.name)
            put("method", if (heard) "bleed" else if (reported?.usable == true) "reported" else "estimate")
            if (result.output.isBluetooth && settings.calibratedAt(route) > 0) {
                put("calMs", "%+.0f".format(settings.offsetMs(route))); put("calAgeDays", calibrationAgeDays(route).toString())
            }
            if (result.routeChanges.isNotEmpty()) put("routeChanges", result.routeChanges.size.toString())
        }
        if (!wantsAlignment(result.output) || !long) {
            // over Bluetooth and not lined up by ear: leave a note next to the take saying why, for the export's README
            if (result.output.isBluetooth) TakeAligner.writeSidecar(result.file, BleedAlign.Result.NOT_HEARD, result.startFrame, result.output.name, facts(false) +
                ("reason" to (if (settings.alignMode == "off") "lining up is switched off in Timing & settings" else "the take is shorter than 2 s or longer than 20 min")), reported)
            place(pt, result, null, startedAt, reported); return
        }
        // The beat came from a loudspeaker: find it in the take and line the take up with it (docs/bluetooth-recording.md).
        // The pending entry stays saved until the take is on the timeline, so a crash here is recovered like any other.
        val played = p.copy(tracks = p.tracks.map { if (it.id == pt.trackId) it.copy(clips = emptyList(), comp = emptyList()) else it })
        val loop = pt.passes?.let { LoopRegion(it.loopStart, it.loopEnd) }
        val audioDir = store.audioDir(p.id)
        aligning = true
        cancelBusy = false
        val label = if (result.output.isBluetooth) "Lining up with the Bluetooth speaker…" else "Lining up with the beat…"
        busy.value = Busy(label, 0f, cancellable = true)
        scope.launch {
            val bt = withContext(Dispatchers.Default) {
                var last = 0f
                runCatching {
                    TakeAligner.align(result.file, played, audioDir, result.startFrame, loop) { f ->
                        if (f - last > 0.02f) { last = f; busy.value = Busy(label, f, cancellable = true) }
                        !cancelBusy
                    }.also { TakeAligner.writeSidecar(result.file, it, result.startFrame, result.output.name, facts(it.heard), reported) }
                }.onFailure { Log.e(TAG, "alignment failed", it) }.getOrDefault(BleedAlign.Result.NOT_HEARD)
            }
            busy.value = null
            aligning = false
            // the project may have been closed meanwhile (then the pending take is recovered on next open)
            val now = project.value
            if (now?.id == p.id && now.pendingTake == pt) place(pt, result, bt, startedAt, reported)
        }
    }

    /** Whether a take played over [output] should be lined up by the beat the microphone heard. */
    private fun appVersion(): String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"

    private fun wantsAlignment(output: OutputStatus): Boolean = when (settings.alignMode) {
        "always" -> output.isBluetooth || output.isSpeaker
        "off" -> false
        else -> output.isBluetooth
    }

    private fun calibrationAgeDays(route: String): Long = ((System.currentTimeMillis() - settings.calibratedAt(route)) / 86_400_000L).coerceAtLeast(0)

    /** What to say about a Bluetooth take placed by the phone's reported delay (the beat was not heard: headphones). */
    private fun headphoneNote(result: TakeResult, r: ReportedDelay.Result, short: Boolean): String {
        val route = routeKey()
        val name = result.output.name.removeSuffix(" (Bluetooth)")
        val measured = settings.calibratedAt(route) > 0
        val days = calibrationAgeDays(route)
        val test = "%+.0f ms".format(settings.offsetMs(route))
        if (short) return "Bluetooth headphones, reported delay ${ReportedDelay.summary(r)}, headphone test $test"
        return buildString {
            append("Playback was over Bluetooth ($name) and the beat could not be heard in the take, so these were treated as headphones: the take was placed by the delay the phone reports (${ReportedDelay.summary(r)})")
            if (result.routeChanges.isNotEmpty()) append("; the output device changed during the take, a new stretch starts there")
            if (measured) {
                append(", plus the headphone test for $name ($test, ${if (days == 0L) "today" else if (days == 1L) "1 day ago" else "$days days ago"}).")
                if (days > 7) append(" That test is over a week old: repeat it if takes sit early or late.")
            } else append(". $name has not been measured yet, and what a phone reports for Bluetooth is usually off by a constant for each pair of headphones. Once: open Timing & settings, hold one earbud against the phone's microphone and tap Measure automatically. Later takes use the result.")
            append(" If this was a speaker, it was too quiet or too far for the microphone.")
        }
    }

    private fun place(pt: PendingTake, result: TakeResult, bt: BleedAlign.Result?, startedAt: Long, reported: ReportedDelay.Result? = null) {
        val p = project.value ?: return
        if (bt != null && result.output.isBluetooth) lastBluetooth.value = BleedAlign.summary(bt, result.output.isBluetooth)
        val byReport = !(bt != null && bt.heard) && reported != null && reported.usable
        if (byReport) lastBluetooth.value = headphoneNote(result, reported!!, short = true)
        pt.passes?.let { finishPasses(p, pt, it, result, bt, startedAt, reported.takeIf { byReport }); return }
        val minFrames = SAMPLE_RATE / 5
        if (result.frames < minFrames) {
            result.file.delete()
            project.value = p.copy(pendingTake = null).also { saveNow(it) }
            if (result.reason != StopReason.USER) alert.value = stopExplanation(result, saved = false) else say("Too short — nothing recorded")
            return
        }
        val aligned = bt != null && bt.heard
        // Lined up by ear: each stretch goes where the beat it heard is, and the route's manual offset is not added
        // (it stands for delay nobody measured; here it was measured). Otherwise: the engine's estimate plus the offset.
        // Not heard over Bluetooth (headphones): the same kind of map, from the delay the phone reported through the
        // take; the route's offset (the headphone test) is already in it.
        val placements = if (aligned) DelayMap.place(bt!!.segments, result.startFrame, result.frames)
        else if (byReport) DelayMap.place(reported!!.segments, result.startFrame, result.frames) else {
            val offset = (settings.offsetMs(routeKey()) * SAMPLE_RATE / 1000f).roundToInt()
            var start = result.startFrame + offset
            var clipOffset = 0L
            if (start < 0) { clipOffset = -start; start = 0 }
            listOf(DelayMap.Placement(start, clipOffset, result.frames))
        }.filter { it.until - it.from > 0 }
        val length = placements.sumOf { it.until - it.from }
        if (length < minFrames) {
            project.value = p.copy(pendingTake = null).also { saveNow(it) }
            say("Too short — nothing recorded"); return
        }
        val clips = placements.map { Clip(newId(), pt.file, pt.name, it.start, it.from, it.until - it.from, result.frames, 1) }
        val before = p.copy(pendingTake = null)
        val trackId = pt.trackId.takeIf { before.track(it) != null } ?: before.tracks.last().id
        var np = before
        for (c in clips) np = Edits.addClip(np, trackId, c)
        history.push(before); publishHistory()
        project.value = np
        saveNow(np)
        selectedClip.value = clips.first().id
        loadPeaks(np)
        logEtude(p.name, startedAt, result, "take", 0, 0, bt)

        val notes = ArrayList<String>()
        if (aligned) {
            notes += BleedAlign.summary(bt!!, result.output.isBluetooth) + "."
        } else {
            if (result.quality == TimingQuality.ESTIMATED) notes += "This audio hardware did not report timing, so the take was placed by estimate. Listen back and nudge it if needed."
            if (result.underruns > 0) notes += "Playback stuttered ${result.underruns}× during the take, so the timing may be off after those points."
            if (abs(result.driftMs) > 8) notes += "The microphone and the playback device run on separate clocks and drifted ${"%.0f".format(abs(result.driftMs))} ms over this take."
            if (result.output.isBluetooth) notes += if (byReport) headphoneNote(result, reported!!, short = false)
            else if (bt != null) "Playback was over Bluetooth, but the beat could not be heard in the take (speaker too quiet or too far), so it was placed by estimate. Bluetooth delay is large: listen back and nudge it."
            else if (settings.alignMode == "off") "Playback was over Bluetooth, whose delay varies. Lining up with the speaker is switched off in Timing & settings, so the take was placed by estimate."
            else "Playback was over Bluetooth, whose delay varies. This take is too short or too long (over 20 minutes) to be lined up automatically, so it was placed by estimate."
        }
        if (result.silencedDuringTake) notes += "Android muted the microphone for part of this take (a call or another app was using it)."

        if (result.reason != StopReason.USER) {
            alert.value = (listOf(stopExplanation(result, saved = true)) + notes).joinToString("\n\n")
            if (!uiVisible) TransportService.notifyAlert(app, stopExplanation(result, saved = true))
        } else if (aligned && notes.size == 1 && bt!!.jumps == 0 && bt.dropouts == 0) {
            // lined up, the link was steady and there is nothing else to say: a passing message, not a dialog
            say("${pt.name} saved · ${formatTime(length)} · ${BleedAlign.summary(bt!!, result.output.isBluetooth)}")
        } else if (byReport && notes.size == 1 && reported!!.jumps == 0 && result.routeChanges.isEmpty() && settings.calibratedAt(routeKey()) > 0 && calibrationAgeDays(routeKey()) <= 7) {
            // measured headphones, a steady link: nothing to decide, a passing message
            say("${pt.name} saved · ${formatTime(length)} · ${headphoneNote(result, reported, short = true)}")
        } else if (notes.isNotEmpty()) {
            alert.value = (listOf("${pt.name} saved (${formatTime(length)}).") + notes).joinToString("\n\n")
        } else {
            say("${pt.name} saved · ${formatTime(length)}")
        }
    }

    /** A Record passes session ended: cut the one file into a take per lap, all in one undo step and one save. */
    private fun finishPasses(p: Project, pt: PendingTake, s: PassSession, result: TakeResult, bt: BleedAlign.Result?, startedAt: Long, reported: ReportedDelay.Result? = null) {
        val before = p.copy(pendingTake = null)
        if (result.frames < SAMPLE_RATE / 20) {
            result.file.delete()
            project.value = before.also { saveNow(it) }
            if (result.reason != StopReason.USER) alert.value = stopExplanation(result, saved = false) else say("Too short — nothing recorded")
            return
        }
        val aligned = bt != null && bt.heard
        val clips = if (aligned) {
            // each stretch of the recording has its own measured delay: laps are cut where the beat really wrapped
            LoopPasses.splitMapped(s, pt.file, pt.name, result.frames, bt!!.segments.map { it.fromFrame to result.startFrame - it.lagFrames })
        } else if (reported != null) {
            LoopPasses.splitMapped(s, pt.file, pt.name, result.frames, reported.segments.map { it.fromFrame to result.startFrame - it.lagFrames })
        } else {
            val offset = (settings.offsetMs(routeKey()) * SAMPLE_RATE / 1000f).roundToInt()
            LoopPasses.split(s, pt.file, pt.name, result.startFrame + offset, result.frames)
        }
        val trackId = pt.trackId.takeIf { before.track(it) != null } ?: before.tracks.last().id
        var np = before
        for (c in clips) np = Edits.addClip(np, trackId, c)
        history.push(before); publishHistory()
        project.value = np
        saveNow(np)
        selectedClip.value = null
        loadPeaks(np)
        val (full, part) = LoopPasses.counts(clips, s)
        logEtude(p.name, startedAt, result, "passes", full, part, bt)
        val summary = (if (full > 0) "$full full ${if (full == 1) "pass" else "passes"}" else "No full pass") + (if (part > 0) " · $part partial" else "")
        val notes = ArrayList<String>()
        if (aligned) {
            // said in the passing message below; a dialog only when the link jumped (a lap may hold a jump)
            if (bt!!.jumps > 0) notes += BleedAlign.summary(bt, result.output.isBluetooth) + ". A pass in which the delay jumped is lined up by the larger part of it."
        } else {
            if (result.quality == TimingQuality.ESTIMATED) notes += "This audio hardware did not report timing, so the passes were placed by estimate."
            if (result.underruns > 0) notes += "Playback stuttered ${result.underruns}× during the passes, so the timing may be off after those points."
            if (abs(result.driftMs) > 8) notes += "The microphone and the playback device drifted ${"%.0f".format(abs(result.driftMs))} ms apart over this recording."
            if (reported != null) { if (reported.jumps > 0 || result.routeChanges.isNotEmpty() || settings.calibratedAt(routeKey()) == 0L || calibrationAgeDays(routeKey()) > 7) notes += headphoneNote(result, reported, short = false) }
            else if (bt != null && result.output.isBluetooth) notes += "Playback was over Bluetooth, but the beat could not be heard in the recording, so the passes were placed by estimate."
        }
        if (result.reason != StopReason.USER || notes.isNotEmpty()) {
            alert.value = (listOf(if (result.reason != StopReason.USER) stopExplanation(result, saved = true) else "${pt.name}: $summary.") + notes).joinToString("\n\n")
            if (!uiVisible && result.reason != StopReason.USER) TransportService.notifyAlert(app, stopExplanation(result, saved = true))
        }
        // the moment most of the session's takes share (all of them, unless the first lap started late and the last
        // is a short partial), so Review lists them together
        val anchor = clips.map { it.start }.maxByOrNull { f -> clips.count { f >= it.start && f < it.end } } ?: s.loopStart
        val tail = if (aligned) " · " + BleedAlign.summary(bt!!, result.output.isBluetooth) else ""
        toast.value = Toast(++toastId, "${pt.name}: $summary$tail", "Review takes") { openTakes(trackId, anchor)?.let { say(it) } }
    }

    // ------------------------------------------------------------------ etudes

    private fun logEtude(beat: String, startedAt: Long, result: TakeResult, mode: String, passes: Int, partial: Int, bt: BleedAlign.Result?) {
        val out = result.output
        val route = when { out.isBluetooth -> "bt"; out.isUsb -> "usb"; out.isSpeaker -> "speaker"; else -> "wired" }
        val version = appVersion()
        val e = Etude(
            id = newId() + newId(), beat = beat.take(120).ifBlank { "Untitled" },
            startedAt = java.time.Instant.ofEpochMilli(startedAt).toString(),
            durationMs = result.frames * 1000 / SAMPLE_RATE, mode = mode, passes = passes, partialPasses = partial,
            route = route, output = out.name.take(80),
            bt = if (!out.isBluetooth) null else if (bt == null || !bt.heard) EtudeBt(aligned = false) else EtudeBt(
                true, bt.latencyMs.coerceIn(-1000.0, 5000.0), bt.jumps, bt.maxJumpMs.coerceIn(0.0, 5000.0), bt.dropouts, bt.driftMs.coerceIn(-5000.0, 5000.0),
            ),
            app = version.take(20),
        )
        scope.launch(Dispatchers.IO) {
            runCatching { etudes.add(e) }.onFailure { Log.e(TAG, "etude not logged", it) }
        }
    }

    private fun stopExplanation(r: TakeResult, saved: Boolean): String {
        val at = formatTime(r.frames)
        val what = when (r.reason) {
            StopReason.INPUT_LOST -> "${r.inputDevice?.name ?: "The microphone"} was disconnected"
            StopReason.OUTPUT_CHANGED -> "The headphones / audio output were disconnected"
            StopReason.FOCUS_LOST -> "Another app took over the audio (a call, alarm or media player)"
            StopReason.ERROR -> "An audio error occurred"
            else -> "Recording stopped"
        }
        return if (saved) "$what, so recording stopped after $at. Everything up to that point is saved on the timeline."
        else "$what before anything was recorded."
    }

    // ------------------------------------------------------------------ import

    fun importAudio(uri: Uri) {
        val p0 = project.value ?: return
        if (busy.value != null) return
        cancelBusy = false
        busy.value = Busy("Importing…", 0f)
        scope.launch {
            val display = BeatImporter.displayName(app, uri)
            val base = display.substringBeforeLast('.').ifEmpty { "Beat" }
            val fileName = store.uniqueAudioName(p0.id, base)
            val out = File(store.audioDir(p0.id), fileName)
            try {
                val res = withContext(Dispatchers.IO) {
                    var last = 0f
                    BeatImporter.import(app, uri, out) { f ->
                        if (f - last > 0.01f) { last = f; busy.value = Busy("Importing $base…", f) }
                        !cancelBusy
                    }
                }
                val isFirstBeat = project.value?.tracks?.none { it.kind == TrackKind.BEAT } ?: true
                edit { p ->
                    val (np, t) = Edits.addTrack(p, if (isFirstBeat) "Beat" else base.take(24), TrackKind.BEAT, arm = false)
                    // keep the beat on top, vocals below
                    val ordered = np.copy(tracks = np.tracks.filter { it.kind == TrackKind.BEAT } + np.tracks.filter { it.kind != TrackKind.BEAT })
                    Edits.addClip(ordered, t.id, Clip(newId(), fileName, base, 0, 0, res.frames, res.frames, res.channels))
                }
                project.value?.let { loadPeaks(it) }
                say(if (res.resampled) "Imported $display (converted ${res.sourceRate / 1000.0} kHz → 48 kHz)" else "Imported $display")
            } catch (e: ImportException) {
                out.delete()
                if (!cancelBusy) alert.value = "Could not import “$display”: ${e.message}"
            } catch (e: Exception) {
                out.delete()
                Log.e(TAG, "import failed", e)
                alert.value = "Could not import “$display”: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy.value = null
            }
        }
    }

    fun cancelBusy() { cancelBusy = true }

    // ------------------------------------------------------------------ export

    suspend fun export(kind: ExportKind): ExportResult? {
        val p = project.value ?: return null
        val cache = sources ?: return null
        if (p.length == 0L) { alert.value = "There is nothing to export yet."; return null }
        if (transport.value != Transport.STOPPED) engine.stop()
        cancelBusy = false
        busy.value = Busy("Preparing ${kind.title}…", 0f)
        val dir = File(app.cacheDir, "exports").also { it.deleteRecursively(); it.mkdirs() }
        val base = safeName(p.name)
        val display = when (kind) {
            ExportKind.REAPER -> "$base (REAPER).zip"
            ExportKind.DAWPROJECT -> "$base.dawproject"
            ExportKind.STEMS -> "$base (stems).zip"
            ExportKind.MIX_WAV -> "$base (mix).wav"
            ExportKind.MIX_M4A -> "$base (mix).m4a"
        }
        val out = File(dir, display)
        return try {
            var last = -1f
            val progress: (Float) -> Boolean = { f ->
                if (f - last > 0.01f) { last = f; busy.value = Busy("Preparing ${kind.title}…", f) }
                !cancelBusy
            }
            val note = withContext(Dispatchers.IO) {
                when (kind) {
                    ExportKind.REAPER -> { Exporters.reaperZip(p, cache, out, TakeAligner.exportEvidence(p, store.audioDir(p.id), appVersion()), progress); null }
                    ExportKind.DAWPROJECT -> { Exporters.dawProject(p, cache, out, progress); null }
                    ExportKind.STEMS -> { Exporters.stemsZip(p, cache, out, dir, progress); null }
                    ExportKind.MIX_WAV -> mixNote(Exporters.mixWav(p, cache, out, 24, progress))
                    ExportKind.MIX_M4A -> {
                        val wav = File(dir, "mix-tmp.wav")
                        try {
                            val r = Exporters.mixWav(p, cache, wav, 16) { progress(it * 0.6f) }
                            M4aEncoder.encode(wav, out) { progress(0.6f + it * 0.4f) }
                            mixNote(r)
                        } finally { wav.delete() }
                    }
                }
            }
            ExportResult(kind, out, display, note)
        } catch (e: ExportCancelled) {
            out.delete(); null
        } catch (e: Exception) {
            Log.e(TAG, "export failed", e)
            out.delete()
            alert.value = "Export failed: ${e.message ?: e.javaClass.simpleName}"
            null
        } finally {
            busy.value = null
        }
    }

    /** The remembered export folder, if rec_booth may still write there. */
    fun exportTree(): Uri? = settings.exportTree?.let { Uri.parse(it) }?.takeIf { ExportFolders.usable(app, it) }

    fun exportTreeLabel(tree: Uri): String = ExportFolders.label(app, tree)

    /** Remember a folder just picked in the system folder picker. False if Android would not let rec_booth keep it. */
    fun rememberExportTree(tree: Uri): Boolean {
        if (!ExportFolders.remember(app, tree)) return false
        settings.exportTree = tree.toString()
        return true
    }

    /**
     * Write the REAPER project as a new folder (`<name>/<name>.rpp` + `Media/…`) straight into the picked folder
     * [tree], no ZIP. A cancelled or failed export removes the half-written folder again.
     */
    suspend fun exportReaperFolder(tree: Uri): FolderExport? {
        val p = project.value ?: return null
        val cache = sources ?: return null
        if (p.length == 0L) { alert.value = "There is nothing to export yet."; return null }
        if (transport.value != Transport.STOPPED) engine.stop()
        cancelBusy = false
        val title = "Saving REAPER project folder…"
        busy.value = Busy(title, 0f)
        val resolver = app.contentResolver
        var made: Uri? = null
        return try {
            var last = -1f
            var files = 0; var bytes = 0L
            withContext(Dispatchers.IO) {
                val (dir, name) = ExportFolders.newFolder(resolver, tree, safeName(p.name))
                made = dir
                val inner = ExportFolders.Sink(resolver, dir)
                val counting = FileSink { path ->
                    files++
                    object : java.io.FilterOutputStream(inner.open(path)) {
                        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); bytes += len }
                        override fun write(b: Int) { out.write(b); bytes++ }
                    }
                }
                Exporters.reaperFolder(p, cache, counting, TakeAligner.exportEvidence(p, store.audioDir(p.id), appVersion())) { f ->
                    if (f - last > 0.01f) { last = f; busy.value = Busy(title, f) }
                    !cancelBusy
                }
                FolderExport(name, "${safeName(p.name)}.rpp", ExportFolders.label(app, tree), files, bytes)
            }
        } catch (e: ExportCancelled) {
            made?.let { ExportFolders.delete(resolver, it) }; null
        } catch (e: Exception) {
            Log.e(TAG, "folder export failed", e)
            made?.let { ExportFolders.delete(resolver, it) }
            alert.value = "Could not save the project folder there: ${(e.message ?: e.javaClass.simpleName).trimEnd('.')}. Nothing was left behind; try again or pick another folder."
            null
        } finally {
            busy.value = null
        }
    }

    private fun mixNote(r: Exporters.MixResult): String? =
        if (r.gainApplied < 1f) "The mix was peaking over full scale, so the whole file was turned down by %.1f dB to avoid distortion.".format(-20 * Math.log10(r.gainApplied.toDouble()))
        else null

    /** Copy an exported file to wherever the user picked in the system file picker (Drive, Downloads, …). */
    suspend fun saveTo(result: ExportResult, uri: Uri): Boolean {
        cancelBusy = false
        busy.value = Busy("Saving…", 0f)
        return try {
            withContext(Dispatchers.IO) {
                val os = app.contentResolver.openOutputStream(uri, "w") ?: throw java.io.IOException("Destination could not be opened")
                os.use { o ->
                    var last = -1f
                    Exporters.copy(result.file, o) { f -> if (f - last > 0.02f) { last = f; busy.value = Busy("Saving…", f) }; !cancelBusy }
                }
            }
            true
        } catch (e: ExportCancelled) {
            runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) }
            false
        } catch (e: Exception) {
            Log.e(TAG, "saveTo failed", e)
            alert.value = "Could not save the file there: ${e.message ?: e.javaClass.simpleName}"
            false
        } finally {
            busy.value = null
        }
    }

    // ------------------------------------------------------------------ housekeeping

    fun unusedAudioBytes(): Long = project.value?.let { p -> store.unusedAudio(p).sumOf { it.length() } } ?: 0L

    /** Delete recordings no clip uses any more. This also clears undo history (it could bring them back). */
    fun deleteUnusedAudio() {
        val p = project.value ?: return
        if (transport.value != Transport.STOPPED) return
        history.clear(); publishHistory()
        val files = store.unusedAudio(p)
        var freed = 0L
        for (f in files) {
            sources?.forget(f.name); peaks.remove(f.name)
            freed += f.length()
            f.delete(); File(f.parentFile, f.name + ".pk").delete(); TakeAligner.sidecar(f).delete()
        }
        say("Freed ${freed / (1024 * 1024)} MB")
    }

    // ------------------------------------------------------------------ latency calibration

    suspend fun calibrate(): Calibration.Result {
        if (project.value == null) return Calibration.Result(false, 0.0, 0.0, 0, "Open a project first.")
        if (transport.value != Transport.STOPPED) engine.stop()
        if (!engine.isInputArmed && !engine.armInput()) return Calibration.Result(false, 0.0, 0.0, 0, "No microphone available.")
        val dir = File(app.cacheDir, "calibration").also { it.deleteRecursively(); it.mkdirs() }
        val audio = File(dir, "audio").also { it.mkdirs() }
        withContext(Dispatchers.IO) { Calibration.writeSignal(File(audio, "clicks.wav")) }
        var cp = Project(id = "calibration", name = "calibration", createdAt = 0)
        val (np, t) = Edits.addTrack(cp, "Clicks", TrackKind.BEAT, false)
        cp = Edits.addClip(np, t.id, Clip("c", "clicks.wav", "clicks", 0, 0, Calibration.TOTAL, Calibration.TOTAL, 1))
        val cache = SourceCache(audio)
        val wasMonitoring = engine.monitorEnabled
        val take = File(dir, "take.wav")
        val deferred = CompletableDeferred<TakeResult>()
        try {
            engine.monitorEnabled = false
            engine.updateMonitoring()
            engine.setSource({ cp }, cache)
            engine.seek(0)
            calibration = deferred
            if (!engine.record(take)) return Calibration.Result(false, 0.0, 0.0, 0, "Could not start the test recording.")
            delay(Calibration.TOTAL * 1000L / SAMPLE_RATE + 300)
            engine.stop()
            val result = withTimeoutOrNull(4000) { deferred.await() }
                ?: return Calibration.Result(false, 0.0, 0.0, 0, "The test recording did not finish.")
            if (result.reason != StopReason.USER && result.reason != StopReason.END_OF_PROJECT) {
                return Calibration.Result(false, 0.0, 0.0, 0, "The test was interrupted (audio device changed).")
            }
            return withContext(Dispatchers.Default) {
                val rec = WavSource(take).use { s ->
                    val l = FloatArray(s.frames.toInt()); val r = FloatArray(s.frames.toInt())
                    s.read(0, s.frames.toInt(), l, r, 0); l
                }
                Calibration.analyse(rec, result.startFrame)
            }
        } finally {
            calibration = null
            if (transport.value != Transport.STOPPED) engine.stop()
            engine.setSource(::playbackProject, sources)
            engine.seek(0)
            engine.monitorEnabled = wasMonitoring
            engine.updateMonitoring()
            cache.close()
            dir.deleteRecursively()
        }
    }
}

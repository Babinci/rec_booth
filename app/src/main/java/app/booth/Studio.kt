package app.booth

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.StatFs
import android.util.Log
import androidx.core.content.ContextCompat
import app.booth.audio.AudioEngine
import app.booth.audio.BeatImporter
import app.booth.audio.Calibration
import app.booth.audio.EngineListener
import app.booth.audio.ImportException
import app.booth.audio.InputStatus
import app.booth.audio.OutputStatus
import app.booth.audio.Peaks
import app.booth.audio.SourceCache
import app.booth.audio.StopReason
import app.booth.audio.TakeResult
import app.booth.audio.TimingQuality
import app.booth.audio.Transport
import app.booth.audio.WavSource
import app.booth.data.ProjectStore
import app.booth.data.ProjectSummary
import app.booth.data.Settings
import app.booth.export.ExportCancelled
import app.booth.export.Exporters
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

    fun refreshProjects() { scope.launch { projects.value = withContext(io) { store.list() } } }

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

    fun routeKey(): String {
        val out = engine.likelyOutput()
        val o = when { out.isUsb -> "usb"; out.isBluetooth -> "bt"; out.isSpeaker -> "speaker"; else -> "wired" }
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
        val p = project.value ?: return
        val pt = p.pendingTake
        if (pt == null) { Log.w(TAG, "take finished without pending entry"); return }
        pt.passes?.let { finishPasses(p, pt, it, result); return }
        val minFrames = SAMPLE_RATE / 5
        if (result.frames < minFrames) {
            result.file.delete()
            project.value = p.copy(pendingTake = null).also { saveNow(it) }
            if (result.reason != StopReason.USER) alert.value = stopExplanation(result, saved = false) else say("Too short — nothing recorded")
            return
        }
        val key = routeKey()
        val offset = (settings.offsetMs(key) * SAMPLE_RATE / 1000f).roundToInt()
        var start = result.startFrame + offset
        var clipOffset = 0L
        if (start < 0) { clipOffset = -start; start = 0 }
        val length = result.frames - clipOffset
        if (length < minFrames) {
            project.value = p.copy(pendingTake = null).also { saveNow(it) }
            say("Too short — nothing recorded"); return
        }
        val clip = Clip(newId(), pt.file, pt.name, start, clipOffset, length, result.frames, 1)
        val before = p.copy(pendingTake = null)
        val np = Edits.addClip(before, pt.trackId.takeIf { before.track(it) != null } ?: before.tracks.last().id, clip)
        history.push(before); publishHistory()
        project.value = np
        saveNow(np)
        selectedClip.value = clip.id
        loadPeaks(np)

        val notes = ArrayList<String>()
        if (result.quality == TimingQuality.ESTIMATED) notes += "This audio hardware did not report timing, so the take was placed by estimate. Listen back and nudge it if needed."
        if (result.underruns > 0) notes += "Playback stuttered ${result.underruns}× during the take, so the timing may be off after those points."
        if (result.silencedDuringTake) notes += "Android muted the microphone for part of this take (a call or another app was using it)."
        if (abs(result.driftMs) > 8) notes += "The microphone and the playback device run on separate clocks and drifted ${"%.0f".format(abs(result.driftMs))} ms over this take."
        if (result.output.isBluetooth) notes += "Playback was over Bluetooth, whose delay varies. Wired or USB headphones give tighter timing."

        if (result.reason != StopReason.USER) {
            alert.value = (listOf(stopExplanation(result, saved = true)) + notes).joinToString("\n\n")
            if (!uiVisible) TransportService.notifyAlert(app, stopExplanation(result, saved = true))
        } else if (notes.isNotEmpty()) {
            alert.value = (listOf("${pt.name} saved (${formatTime(length)}).") + notes).joinToString("\n\n")
        } else {
            say("${pt.name} saved · ${formatTime(length)}")
        }
    }

    /** A Record passes session ended: cut the one file into a take per lap, all in one undo step and one save. */
    private fun finishPasses(p: Project, pt: PendingTake, s: PassSession, result: TakeResult) {
        val before = p.copy(pendingTake = null)
        if (result.frames < SAMPLE_RATE / 20) {
            result.file.delete()
            project.value = before.also { saveNow(it) }
            if (result.reason != StopReason.USER) alert.value = stopExplanation(result, saved = false) else say("Too short — nothing recorded")
            return
        }
        val offset = (settings.offsetMs(routeKey()) * SAMPLE_RATE / 1000f).roundToInt()
        val u = result.startFrame + offset
        val clips = LoopPasses.split(s, pt.file, pt.name, u, result.frames)
        val trackId = pt.trackId.takeIf { before.track(it) != null } ?: before.tracks.last().id
        var np = before
        for (c in clips) np = Edits.addClip(np, trackId, c)
        history.push(before); publishHistory()
        project.value = np
        saveNow(np)
        selectedClip.value = null
        loadPeaks(np)
        val (full, part) = LoopPasses.counts(clips, s)
        val summary = (if (full > 0) "$full full ${if (full == 1) "pass" else "passes"}" else "No full pass") + (if (part > 0) " · $part partial" else "")
        val notes = ArrayList<String>()
        if (result.quality == TimingQuality.ESTIMATED) notes += "This audio hardware did not report timing, so the passes were placed by estimate."
        if (result.underruns > 0) notes += "Playback stuttered ${result.underruns}× during the passes, so the timing may be off after those points."
        if (abs(result.driftMs) > 8) notes += "The microphone and the playback device drifted ${"%.0f".format(abs(result.driftMs))} ms apart over this recording."
        if (result.reason != StopReason.USER || notes.isNotEmpty()) {
            alert.value = (listOf(if (result.reason != StopReason.USER) stopExplanation(result, saved = true) else "${pt.name}: $summary.") + notes).joinToString("\n\n")
            if (!uiVisible && result.reason != StopReason.USER) TransportService.notifyAlert(app, stopExplanation(result, saved = true))
        }
        // the moment most of the session's takes share (all of them, unless the first lap started late and the last
        // is a short partial), so Review lists them together
        val anchor = clips.map { it.start }.maxByOrNull { f -> clips.count { f >= it.start && f < it.end } } ?: s.loopStart
        toast.value = Toast(++toastId, "${pt.name}: $summary", "Review takes") { openTakes(trackId, anchor)?.let { say(it) } }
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
                    ExportKind.REAPER -> { Exporters.reaperZip(p, cache, out, progress); null }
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
            f.delete(); File(f.parentFile, f.name + ".pk").delete()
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

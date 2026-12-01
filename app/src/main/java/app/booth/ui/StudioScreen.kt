package app.booth.ui

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import app.booth.model.Layers
import app.booth.model.LoopRegion
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Compare
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.HeadsetOff
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.booth.Studio
import app.booth.audio.InputStatus
import app.booth.audio.OutputStatus
import app.booth.audio.Transport
import app.booth.model.Edits
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.TrackKind
import app.booth.model.formatTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.log10

private enum class Sheet { NONE, INPUT, EXPORT, SETTINGS, TEMPO, RENAME, LOOP }

@Composable
fun StudioScreen(studio: Studio, project: Project, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val transport by studio.transport.collectAsState()
    val input by studio.input.collectAsState()
    val output by studio.output.collectAsState()
    val monitor by studio.monitor.collectAsState()
    val selectedClip by studio.selectedClip.collectAsState()
    val recording by studio.recording.collectAsState()
    val history by studio.historyState.collectAsState()
    val peaksVersion by studio.peaksVersion.collectAsState()

    val timeline = remember(project.id) { TimelineState() }
    val vScroll = rememberScrollState()
    var sheet by remember { mutableStateOf(Sheet.NONE) }
    var trackSheet by remember { mutableStateOf<String?>(null) }
    var micDenied by remember { mutableStateOf(false) }
    val level = remember { LevelState() }

    // ---- permissions
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    var pendingRecord by remember { mutableStateOf(false) }
    var pendingPasses by remember { mutableStateOf(false) }
    var sessionWanted by remember { mutableStateOf(false) }
    fun startRecording(passes: Boolean = false) {
        if (!passes && studio.sourcesState.value != app.booth.Sources.MIC) { sessionWanted = true; return }
        studio.record(passes)?.let { studio.alert.value = it }
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micDenied = !granted
        if (granted) { studio.armInput(); if (pendingRecord) startRecording(pendingPasses) }
        pendingRecord = false; pendingPasses = false
    }
    LaunchedEffect(input.device?.key) { level.signalSeen = false }
    LaunchedEffect(project.id) {
        if (studio.hasMicPermission()) studio.armInput() else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
    fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT >= 33 && !studio.settings.notificationAsked) {
            studio.settings.notificationAsked = true
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---- keep the screen on while working (optional)
    val view = LocalView.current
    DisposableEffect(transport, studio.settings.keepScreenOn) {
        view.keepScreenOn = studio.settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    // ---- per-frame: playhead, follow, input meter. When nothing moves, only keep up with seeks, without frames.
    LaunchedEffect(project.id) {
        var wasRunning = false
        while (true) {
            val still = studio.transport.value == Transport.STOPPED && !wasRunning && !studio.input.value.active &&
                level.level == 0f && level.hold == 0f && !level.clipped
            if (still) {
                val pos = studio.engine.position()
                if (pos != timeline.playhead) timeline.playhead = pos
                level.reset()
                delay(16)
                continue
            }
            withFrameNanos { now ->
                val pos = studio.engine.position()
                if (pos != timeline.playhead) timeline.playhead = pos
                // Follow while running, and once more after a stop so the playhead's jump back is visible.
                val running = studio.transport.value != Transport.STOPPED
                if (running || wasRunning) timeline.follow()
                wasRunning = running
                level.update(studio.engine.pollInputPeak(), now, studio.engine.inputClippedAt)
            }
        }
    }
    // first layout / first beat: show the whole thing
    LaunchedEffect(project.id, project.length > 0, timeline.width > 0f) {
        val key = project.id + (project.length > 0)
        if (timeline.width > 0f && timeline.fittedFor != key) { timeline.fit(project.length); timeline.fittedFor = key }
    }

    // ---- sources: microphone, what the phone plays, or both (1.13)
    val sources by studio.sourcesState.collectAsState()
    val phone by studio.phone.collectAsState()
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == android.app.Activity.RESULT_OK && data != null) studio.recordSession(r.resultCode, data)?.let { studio.alert.value = it }
        else studio.say("Not recording: Android's dialog was cancelled")
    }
    fun startSession() {
        studio.sessionProblem()?.let { studio.alert.value = it; return }
        val mpm = context.getSystemService(android.media.projection.MediaProjectionManager::class.java)
        // Android 14+: ask for the whole phone straight away, not for "one app" (which would capture nothing useful)
        val intent = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        runCatching { captureLauncher.launch(intent) }.onFailure { studio.alert.value = "Android's capture dialog could not be opened: ${it.message}" }
    }
    val playlistLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) studio.importPlaylist(uris)
    }
    val importPlaylist = { playlistLauncher.launch(arrayOf("audio/*", "application/ogg")) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) studio.importAudio(uri)
    }
    val import = { importLauncher.launch(arrayOf("audio/*", "application/ogg")) }
    LaunchedEffect(sessionWanted) { if (sessionWanted) { sessionWanted = false; startSession() } }
    var sourcesNote by remember { mutableStateOf(!studio.settings.sourcesSeen) }
    var sourcesDialog by remember { mutableStateOf(false) }
    val noteSeen = { studio.settings.sourcesSeen = true; sourcesNote = false }
    val sourceStrip: @Composable (Modifier) -> Unit = { m ->
        SourceStrip(sources, phone, isRec = transport == Transport.RECORDING, hasBeat = project.tracks.any { t -> t.kind == TrackKind.BEAT && t.name != app.booth.PHONE_TRACK && t.clips.isNotEmpty() },
            showNote = sourcesNote, blocked = { studio.blockedText(it, short = false) }, onPick = { noteSeen(); studio.setSources(it) },
            onAsk = { noteSeen(); sourcesDialog = true }, onNoteSeen = noteSeen, modifier = m)
    }
    if (sourcesDialog) SourcesDialog(sources, onPick = { studio.setSources(it); sourcesDialog = false }, onDismiss = { sourcesDialog = false })

    val onRecord: () -> Unit = {
        when {
            transport == Transport.RECORDING -> studio.stop()
            !studio.hasMicPermission() -> { pendingRecord = true; micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
            else -> { askNotificationsOnce(); startRecording() }
        }
    }
    val onRecordPasses: () -> Unit = {
        when {
            transport == Transport.RECORDING -> {}
            sources != app.booth.Sources.MIC -> studio.say("Record passes works with the voice alone: choose Voice under “What do you record?”")
            !studio.hasMicPermission() -> { pendingRecord = true; pendingPasses = true; micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
            else -> { askNotificationsOnce(); startRecording(passes = true) }
        }
    }
    val onPlayPause: () -> Unit = {
        if (transport == Transport.STOPPED) { askNotificationsOnce(); studio.play() } else studio.pause()
    }
    val isRec = transport == Transport.RECORDING
    val onLoop: () -> Unit = {
        if (project.loopRegion == null) sheet = Sheet.LOOP else studio.setLoopEnabled(!project.loopEnabled)
    }
    val onEditLoop: () -> Unit = { if (isRec) studio.say("Stop the recording first") else sheet = Sheet.LOOP }
    val loop = LoopControls(project, onLoop, onEditLoop, recording?.passes != null)
    val rowHeight = if (landscape) 58.dp else 76.dp
    val headerWidth = if (landscape) 132.dp else 112.dp

    val topBar: @Composable () -> Unit = {
        TopBar(
            project = project, recording = isRec, recTrack = project.track(recording?.trackId)?.name, timeline = timeline,
            recStart = recording?.startFrame ?: 0, canUndo = history.first && !isRec, canRedo = history.second && !isRec,
            onBack = { if (isRec) studio.say("Stop the recording first") else onClose() },
            onUndo = studio::undo, onRedo = studio::redo,
            onExport = { if (isRec) studio.say("Stop the recording first") else sheet = Sheet.EXPORT },
            onMenu = { sheet = it }, compact = landscape,
            passes = recording?.passes, recordedFrames = studio::recordedFrames,
        )
    }
    val inputStrip: @Composable (Modifier) -> Unit = { m ->
        InputStrip(
            input = input, output = output, monitor = monitor, monitorBlocked = output.isSpeaker, level = level,
            micDenied = micDenied && !studio.hasMicPermission(), modifier = m,
            onDevice = { sheet = Sheet.INPUT },
            onMonitor = { studio.setMonitor(!monitor) },
            onGrant = {
                if (!studio.hasMicPermission()) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    // if Android no longer shows the dialog, the settings page is the only way
                    if (micDenied) runCatching {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    }
                }
            },
        )
    }
    val compTrackId by studio.compTrack.collectAsState()
    val compTrack = project.track(compTrackId)
    val body: @Composable (Modifier) -> Unit = { m ->
        Box(m) {
            if (compTrack != null) {
                CompEditor(studio, project, compTrack, timeline, peaksVersion, Modifier.fillMaxSize())
            } else if (project.tracks.isEmpty()) {
                EmptyProject(input = input, signalSeen = level.signalSeen, hasPermission = studio.hasMicPermission(), onImport = import, onAddVocal = studio::addVocalTrack, compact = landscape)
            } else {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.width(headerWidth).fillMaxHeight().background(Ink.Surface)) {
                        Box(Modifier.height(RULER_HEIGHT).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            IconButton(onClick = { timeline.fit(project.length) }, modifier = Modifier.size(RULER_HEIGHT + 8.dp)) {
                                Icon(Icons.Rounded.FitScreen, "Zoom to fit", tint = Ink.Dim, modifier = Modifier.size(16.dp))
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(vScroll)) {
                            project.tracks.forEach { t ->
                                TrackHeader(
                                    t, armed = project.armedTrackId == t.id, audible = project.isAudible(t), height = rowHeight, enabled = !isRec,
                                    onOpen = { trackSheet = t.id },
                                    onMute = { studio.edit { Edits.setMuted(it, t.id, !t.muted) } },
                                    onSolo = { studio.edit { Edits.setSolo(it, t.id, !t.solo) } },
                                    onArm = { studio.setArmed(if (project.armedTrackId == t.id) null else t.id) },
                                )
                            }
                            AddTrackRow(enabled = !isRec, onImport = import, onAddVocal = studio::addVocalTrack, onPlaylist = importPlaylist)
                            Spacer(Modifier.height(72.dp)) // so the last track can scroll out from under the clip toolbar
                        }
                    }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(Ink.Line))
                    TimelineLanes(
                        studio, project, timeline, vScroll, rowHeight, selectedClip, transport, recording, peaksVersion,
                        Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
            // clip tools float over the bottom of the timeline when a clip is selected
            val sel = project.findClip(selectedClip)
            androidx.compose.animation.AnimatedVisibility(
                visible = sel != null && !isRec && !timeline.dragging && compTrack == null, enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            ) {
                if (sel != null) ClipTools(studio, project, sel.second.id, timeline)
            }
            if (timeline.loopEdit && project.tracks.isNotEmpty() && compTrack == null) {
                LoopEditBar(
                    project, stopped = transport == Transport.STOPPED, onDone = { timeline.loopEdit = false },
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = RULER_HEIGHT + 6.dp, start = 8.dp, end = 8.dp),
                )
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Ink.Bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { topBar() }
                        inputStrip(Modifier.width(300.dp).padding(end = 8.dp))
                    }
                    sourceStrip(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 4.dp))
                    HorizontalDivider(color = Ink.Line)
                    body(Modifier.weight(1f).fillMaxWidth())
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(Ink.Line))
                TransportRail(transport, timeline, loop, onPlayPause, { studio.stop() }, onRecord, { studio.seek(0) })
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                topBar()
                inputStrip(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
                sourceStrip(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp))
                HorizontalDivider(color = Ink.Line)
                body(Modifier.weight(1f).fillMaxWidth())
                HorizontalDivider(color = Ink.Line)
                TransportBar(transport, timeline, loop, onPlayPause, { studio.stop() }, onRecord, { studio.seek(0) })
            }
        }
    }

    // ---- sheets & dialogs
    trackSheet?.let { id ->
        val t = project.track(id)
        if (t == null) trackSheet = null else TrackSheet(studio, project, t, onDismiss = { trackSheet = null })
    }
    when (sheet) {
        Sheet.INPUT -> InputSheet(studio, input, output, monitor, onDismiss = { sheet = Sheet.NONE })
        Sheet.EXPORT -> ExportSheet(studio, project, onDismiss = { sheet = Sheet.NONE })
        Sheet.SETTINGS -> SettingsSheet(studio, input, output, onDismiss = { sheet = Sheet.NONE })
        Sheet.TEMPO -> TempoDialog(project.bpm, onDismiss = { sheet = Sheet.NONE }) { bpm -> studio.edit { it.copy(bpm = bpm) }; sheet = Sheet.NONE }
        Sheet.RENAME -> NameDialog("Rename project", project.name, "Rename", onDismiss = { sheet = Sheet.NONE }) { n ->
            studio.renameProject(project.id, n); sheet = Sheet.NONE
        }
        Sheet.LOOP -> LoopSheet(studio, project, timeline.playhead, onDismiss = { sheet = Sheet.NONE }, onRecordPasses = { sheet = Sheet.NONE; onRecordPasses() }, onMark = {
            sheet = Sheet.NONE; timeline.loopEdit = true
            if (project.loopRegion == null) studio.say("Drag across the ruler to mark the loop")
        })
        Sheet.NONE -> {}
    }
    val takeChoice by studio.takeChoice.collectAsState()
    takeChoice?.let { TakesSheet(studio, project, it) }
    @Suppress("UNUSED_EXPRESSION") scope
}

// ---------------------------------------------------------------------------- top bar

@Composable
private fun TopBar(
    project: Project, recording: Boolean, recTrack: String?, timeline: TimelineState, recStart: Long,
    canUndo: Boolean, canRedo: Boolean, onBack: () -> Unit, onUndo: () -> Unit, onRedo: () -> Unit,
    onExport: () -> Unit, onMenu: (Sheet) -> Unit, compact: Boolean,
    passes: LoopRegion? = null, recordedFrames: () -> Long = { 0L },
) {
    var menu by remember { mutableStateOf(false) }
    val bg = if (recording) Ink.RecDeep else Ink.Bg
    Row(
        Modifier.fillMaxWidth().background(bg).height(if (compact) 48.dp else 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to projects", tint = Ink.Text) }
        if (recording) {
            RecDot()
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                // passes: the lap count and time matter most on a narrow screen, the track goes in the small line
                Text(if (passes == null) "RECORDING" else "RECORDING PASSES · ${(recTrack ?: "Vocal").uppercase()}", color = Ink.Rec,
                    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val elapsed by remember(recStart, passes) {
                    derivedStateOf {
                        if (passes == null) formatTime((timeline.playhead - recStart).coerceAtLeast(0))
                        else {
                            // the playhead wraps; the frames recorded so far don't
                            @Suppress("UNUSED_EXPRESSION") timeline.playhead
                            val f = recordedFrames()
                            "Pass ${f / passes.length + 1} · ${formatTime(f)}"
                        }
                    }
                }
                Text(if (passes == null) "${recTrack ?: "Vocal"} · $elapsed" else elapsed, color = Ink.Text, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { contentDescription = "Recording timer $elapsed" })
            }
        } else {
            Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable { onMenu(Sheet.RENAME) }.padding(horizontal = 4.dp, vertical = 2.dp)) {
                Text(project.name, style = MaterialTheme.typography.titleMedium, color = Ink.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${bpmText(project.bpm)} BPM · 48 kHz", style = MaterialTheme.typography.labelSmall, color = Ink.Dim, maxLines = 1)
            }
        }
        IconButton(onClick = onUndo, enabled = canUndo) { Icon(Icons.AutoMirrored.Rounded.Undo, "Undo") }
        IconButton(onClick = onRedo, enabled = canRedo) { Icon(Icons.AutoMirrored.Rounded.Redo, "Redo") }
        IconButton(onClick = onExport, enabled = !recording) { Icon(Icons.Rounded.IosShare, "Export") }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Edit loop…") }, onClick = { menu = false; onMenu(Sheet.LOOP) })
                DropdownMenuItem(text = { Text("Tempo…") }, onClick = { menu = false; onMenu(Sheet.TEMPO) })
                DropdownMenuItem(text = { Text("Microphone & monitoring") }, onClick = { menu = false; onMenu(Sheet.INPUT) })
                DropdownMenuItem(text = { Text("Timing & settings") }, onClick = { menu = false; onMenu(Sheet.SETTINGS) })
                DropdownMenuItem(text = { Text("Rename project") }, onClick = { menu = false; onMenu(Sheet.RENAME) })
            }
        }
    }
}

fun bpmText(bpm: Double): String = if (bpm == Math.rint(bpm)) bpm.toInt().toString() else "%.1f".format(bpm)

@Composable
private fun RecDot(size: Dp = 12.dp) {
    val t = rememberInfiniteTransition(label = "rec")
    val a by t.animateFloat(1f, 0.25f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "recAlpha")
    Box(Modifier.size(size).alpha(a).background(Ink.Rec, CircleShape))
}

// ---------------------------------------------------------------------------- input strip

class LevelState {
    var level by mutableFloatStateOf(0f)   // 0..1 on a dB scale
    var hold by mutableFloatStateOf(0f)
    var clipped by mutableStateOf(false)
    var db by mutableFloatStateOf(-90f)
    /** True once real signal (above -45 dB) has been seen on the current input. */
    var signalSeen by mutableStateOf(false)
    private var holdUntil = 0L
    private var lastNanos = 0L

    /** Forget the frame time, so the next update after a pause does not see one long frame. */
    fun reset() { lastNanos = 0L }

    fun update(peak: Float, now: Long, clippedAt: Long) {
        val dt = if (lastNanos == 0L) 0f else (now - lastNanos) / 1e9f
        lastNanos = now
        val d = if (peak <= 1e-5f) -90f else 20f * log10(peak)
        val norm = ((d + 60f) / 60f).coerceIn(0f, 1f)
        if (d > -45f && !signalSeen) signalSeen = true
        // instant attack, ~25 dB/s release: reads like a hardware meter
        val fallen = level - dt * 0.42f
        level = if (norm > fallen) norm else fallen.coerceAtLeast(0f)
        if (norm >= hold) { hold = norm; holdUntil = now + 1_200_000_000L } else if (now > holdUntil) hold = (hold - dt * 0.6f).coerceAtLeast(level)
        val nowDb = level * 60f - 60f
        if (kotlin.math.abs(nowDb - db) > 0.5f) db = nowDb
        val c = clippedAt != 0L && android.os.SystemClock.elapsedRealtime() - clippedAt < 2500
        if (c != clipped) clipped = c
    }
}

@Composable
private fun InputStrip(
    input: InputStatus, output: OutputStatus, monitor: Boolean, monitorBlocked: Boolean, level: LevelState, micDenied: Boolean,
    modifier: Modifier, onDevice: () -> Unit, onMonitor: () -> Unit, onGrant: () -> Unit,
) {
    Row(modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        val dev = input.device
        val icon = when {
            !input.active -> Icons.Rounded.MicOff
            dev?.isUsb == true -> Icons.Rounded.Usb
            else -> Icons.Rounded.Mic
        }
        val label = when {
            micDenied -> "Allow microphone"
            input.error != null && !input.active -> "No input"
            !input.active -> "Microphone off"
            else -> dev?.name ?: "Microphone"
        }
        Row(
            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(Ink.Surface)
                .clickable(onClick = if (micDenied || (!input.active && input.error == null)) onGrant else onDevice)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = if (input.active) (if (dev?.isUsb == true) Ink.Good else Ink.Text) else Ink.Warn, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = Ink.Text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false))
                    if (input.silencedBySystem) {
                        Spacer(Modifier.width(6.dp))
                        Text("MUTED BY ANDROID", style = MaterialTheme.typography.labelSmall, color = Ink.Warn, maxLines = 1)
                    }
                }
                Spacer(Modifier.height(5.dp))
                LevelMeter(level, active = input.active, modifier = Modifier.fillMaxWidth().height(7.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                if (!input.active) "" else if (level.clipped) "CLIP" else if (level.db <= -59f) "-∞" else "%.0f".format(level.db),
                style = TimeStyle.copy(fontSize = 11.sp), color = if (level.clipped) Ink.Rec else Ink.Dim,
                modifier = Modifier.width(30.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        val monOn = monitor && !monitorBlocked && input.active
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(if (monOn) Ink.Good.copy(alpha = 0.18f) else Ink.Surface)
                .border(1.dp, if (monOn) Ink.Good else Color.Transparent, RoundedCornerShape(12.dp))
                .clickable(onClick = onMonitor)
                .semantics { contentDescription = if (monitor) "Monitoring on" else "Monitoring off" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (monitor && monitorBlocked) Icons.Rounded.HeadsetOff else Icons.Rounded.Headphones, null,
                tint = if (monOn) Ink.Good else if (monitor) Ink.Warn else Ink.Dim, modifier = Modifier.size(20.dp))
        }
    }
    @Suppress("UNUSED_EXPRESSION") output
}

@Composable
private fun LevelMeter(level: LevelState, active: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(Ink.Line, size = size, cornerRadius = r)
        if (!active) return@Canvas
        val w = size.width * level.level
        if (w > 1f) {
            // green up to -12 dB, amber to -3 dB, red above
            val a = size.width * 0.8f
            val b = size.width * 0.95f
            drawRoundRect(Ink.Good, size = Size(minOf(w, a), size.height), cornerRadius = r)
            if (w > a) drawRect(Ink.Warn, Offset(a, 0f), Size(minOf(w, b) - a, size.height))
            if (w > b) drawRect(Ink.Rec, Offset(b, 0f), Size(w - b, size.height))
        }
        val hx = size.width * level.hold
        if (hx > 2f) drawRect(if (level.clipped) Ink.Rec else Ink.Text, Offset(hx - 2f, 0f), Size(2f, size.height))
    }
}

// ---------------------------------------------------------------------------- track headers

@Composable
private fun TrackHeader(
    t: Track, armed: Boolean, audible: Boolean, height: Dp, enabled: Boolean,
    onOpen: () -> Unit, onMute: () -> Unit, onSolo: () -> Unit, onArm: () -> Unit,
) {
    val color = Ink.track(t.color)
    Row(Modifier.fillMaxWidth().height(height).clickable(onClick = onOpen)) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(color.copy(alpha = if (audible) 1f else 0.35f)))
        Column(Modifier.weight(1f).fillMaxHeight().padding(start = 8.dp, end = 4.dp), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.name, style = MaterialTheme.typography.labelLarge, color = if (audible) Ink.Text else Ink.Dim, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (t.gainDb != 0f) Text("%+.0f".format(t.gainDb), style = TimeStyle.copy(fontSize = 10.sp), color = Ink.Dim)
            }
            Spacer(Modifier.height(if (height < 64.dp) 3.dp else 7.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Toggle("M", t.muted, Ink.Warn, "Mute ${t.name}", onMute)
                Toggle("S", t.solo, Ink.Accent, "Solo ${t.name}", onSolo)
                if (t.kind == TrackKind.VOCAL) {
                    Box(
                        Modifier.size(width = 28.dp, height = 26.dp).clip(RoundedCornerShape(7.dp))
                            .background(if (armed) Ink.Rec.copy(alpha = 0.2f) else Ink.Raised)
                            .border(1.dp, if (armed) Ink.Rec else Color.Transparent, RoundedCornerShape(7.dp))
                            .clickable(enabled = enabled, onClick = onArm)
                            .semantics { contentDescription = if (armed) "${t.name} armed for recording" else "Arm ${t.name}" },
                        contentAlignment = Alignment.Center,
                    ) { Box(Modifier.size(10.dp).background(if (armed) Ink.Rec else Ink.Faint, CircleShape)) }
                }
            }
        }
    }
    HorizontalDivider(color = Ink.Line.copy(alpha = 0.6f))
}

@Composable
private fun Toggle(label: String, on: Boolean, color: Color, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(width = 28.dp, height = 26.dp).clip(RoundedCornerShape(7.dp)).background(if (on) color else Ink.Raised)
            .clickable(onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (on) Color(0xFF1A1400) else Ink.Dim)
    }
}

@Composable
private fun AddTrackRow(enabled: Boolean, onImport: () -> Unit, onAddVocal: () -> Unit, onPlaylist: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(8.dp)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, Ink.Line, RoundedCornerShape(10.dp))
                .clickable(enabled = enabled) { menu = true }.alpha(if (enabled) 1f else 0.4f),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Rounded.Add, null, tint = Ink.Dim, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("Track", style = MaterialTheme.typography.labelLarge, color = Ink.Dim)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("New vocal track") }, leadingIcon = { Icon(Icons.Rounded.Mic, null) }, onClick = { menu = false; onAddVocal() })
            DropdownMenuItem(text = { Text("Import beat or audio…") }, leadingIcon = { Icon(Icons.Rounded.LibraryMusic, null) }, onClick = { menu = false; onImport() })
            DropdownMenuItem(text = { Text("Playlist: several files in a row…") }, leadingIcon = { Icon(Icons.Rounded.LibraryMusic, null) }, onClick = { menu = false; onPlaylist() })
        }
    }
}

// ---------------------------------------------------------------------------- what Record records

/** The three choices in plain words: short for the row on the main screen, long for the chooser. */
private class SourceWords(val source: app.booth.Sources, val short: String, val long: String, val what: String)
private val SOURCE_WORDS = listOf(
    SourceWords(app.booth.Sources.MIC, "Voice", "Voice only", "The microphone alone: over a beat you import into rec_booth, or over nothing."),
    SourceWords(app.booth.Sources.BOTH, "Voice + music", "Voice + music from another app",
        "Spotify or another player keeps playing (if that app allows recording). Its music records on one track, your voice on another, lined up."),
    SourceWords(app.booth.Sources.PHONE, "Music", "Music from another app", "Only what the other app plays, as a track to record your voice over later."),
)
internal const val START_NOW_LINE = "When you tap Record, Android asks to “start recording or casting”: tap Start now. rec_booth takes the sound only, never the screen."
private const val START_NOW_SHORT = "tap Record, then Start now when Android asks (sound only, never your screen)."
internal const val BLOCKED_HINT = "That music app doesn't allow recording. For files, use +\u00A0Track\u00A0→\u00A0Playlist."

/**
 * Stopped: what Record records ("What do you record?"). Recording a session: whether the phone-audio track is really
 * receiving sound.
 */
@Composable
private fun SourceStrip(
    sources: app.booth.Sources, phone: app.booth.PhoneStatus?, isRec: Boolean, hasBeat: Boolean, showNote: Boolean,
    blocked: (app.booth.PhoneStatus) -> String, onPick: (app.booth.Sources) -> Unit, onAsk: () -> Unit, onNoteSeen: () -> Unit, modifier: Modifier = Modifier,
) {
    Column(modifier) {
        if (phone != null) {
            val (label, color) = when (phone.state) {
                app.booth.audio.CaptureWatch.State.RECEIVING -> "Phone audio: receiving" to Ink.Good
                app.booth.audio.CaptureWatch.State.BLOCKED -> "Phone audio: SILENT" to Ink.Rec
                app.booth.audio.CaptureWatch.State.REVOKED -> "Phone audio: Android ended the capture" to Ink.Rec
                else -> "Phone audio: waiting for a player to play" to Ink.Dim
            }
            val db = if (phone.peak <= 1e-5f) -90f else 20f * log10(phone.peak)
            val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(color, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(label, style = MaterialTheme.typography.titleSmall, color = color)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Ink.Raised)) {
                    Box(Modifier.fillMaxWidth(norm).fillMaxHeight().background(if (phone.state == app.booth.audio.CaptureWatch.State.RECEIVING) Ink.Good else Ink.Faint))
                }
            }
            if (phone.state == app.booth.audio.CaptureWatch.State.BLOCKED) {
                Spacer(Modifier.height(4.dp))
                Text(BLOCKED_HINT, style = MaterialTheme.typography.labelLarge, color = Ink.Warn)
                Spacer(Modifier.height(2.dp))
                Text(blocked(phone), style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
            }
        } else {
            if (showNote) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, Ink.Accent, RoundedCornerShape(10.dp))
                        .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 2.dp),
                ) {
                    Text("New: record the music another app plays (Spotify, a playlist…) on its own track, next to your voice. Pick below what to record.",
                        style = MaterialTheme.typography.bodySmall, color = Ink.Text)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text("How it works", style = MaterialTheme.typography.labelLarge, color = Ink.Accent,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onAsk() }.padding(horizontal = 10.dp, vertical = 8.dp))
                        Text("Got it", style = MaterialTheme.typography.labelLarge, color = Ink.Accent,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onNoteSeen() }.padding(horizontal = 10.dp, vertical = 8.dp))
                    }
                }
            }
            Row(Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = !isRec) { onAsk() }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("What do you record?", style = MaterialTheme.typography.labelLarge, color = Ink.Text)
                Spacer(Modifier.width(6.dp))
                Text("ⓘ", style = MaterialTheme.typography.labelLarge, color = Ink.Accent)
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                for ((i, w) in SOURCE_WORDS.withIndex()) {
                    val on = sources == w.source
                    Box(
                        Modifier.weight(if (w.source == app.booth.Sources.BOTH) 1.5f else 1f).padding(end = if (i < SOURCE_WORDS.size - 1) 6.dp else 0.dp)
                            .clip(RoundedCornerShape(8.dp)).background(if (on) Ink.Accent else Ink.Raised)
                            .semantics { contentDescription = w.long + if (on) ", chosen" else "" }
                            .clickable(enabled = !isRec) { onPick(w.source) }.padding(horizontal = 6.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(w.short, style = MaterialTheme.typography.labelLarge, color = if (on) Ink.Bg else Ink.Text, maxLines = 1) }
                }
            }
            if (sources != app.booth.Sources.MIC) {
                Spacer(Modifier.height(4.dp))
                Text(
                    (if (sources == app.booth.Sources.BOTH) "The other app's music gets its own track, next to your voice." else "The other app's music is recorded on its own track.") +
                        " Start it playing there, " + START_NOW_SHORT + (if (hasBeat) " The tracks of this project stay silent meanwhile." else ""),
                    style = MaterialTheme.typography.bodySmall, color = Ink.Dim,
                )
            }
        }
    }
}

/** "What do you record?": the three choices with what each does, and Android's question explained. */
@Composable
private fun SourcesDialog(sources: app.booth.Sources, onPick: (app.booth.Sources) -> Unit, onDismiss: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.clip(RoundedCornerShape(18.dp)).background(Ink.Surface).border(1.dp, Ink.Line, RoundedCornerShape(18.dp))
                .verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            Text("What do you record?", style = MaterialTheme.typography.titleMedium, color = Ink.Text)
            Spacer(Modifier.height(10.dp))
            for (w in SOURCE_WORDS) {
                val on = sources == w.source
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(12.dp)).background(Ink.Raised)
                        .border(1.5.dp, if (on) Ink.Accent else Color.Transparent, RoundedCornerShape(12.dp))
                        .clickable { onPick(w.source) }.padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(w.long, style = MaterialTheme.typography.titleSmall, color = if (on) Ink.Accent else Ink.Text)
                    Spacer(Modifier.height(2.dp))
                    Text(w.what, style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
                }
            }
            Text("With music from another app: " + START_NOW_LINE.replaceFirstChar { it.lowercase() } + " Android asks every time.",
                style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
            Spacer(Modifier.height(6.dp))
            Text("While it records, a line under the meter says whether the music is arriving: “receiving” or “SILENT”. Some players do not let other apps record them; " +
                "for music you have as files, +\u00A0Track\u00A0→\u00A0Playlist plays them inside rec_booth instead. The tracks of the project stay silent while another app's music is recorded.",
                style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text("Close", style = MaterialTheme.typography.labelLarge, color = Ink.Accent,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onDismiss() }.padding(horizontal = 12.dp, vertical = 10.dp))
            }
        }
    }
}

// ---------------------------------------------------------------------------- empty state

@Composable
private fun EmptyProject(input: InputStatus, signalSeen: Boolean, hasPermission: Boolean, onImport: () -> Unit, onAddVocal: () -> Unit, compact: Boolean) {
    val steps: @Composable (Modifier) -> Unit = { m ->
        Step(1, "Import a beat", "WAV, MP3, M4A… from this phone or Google Drive", Icons.Rounded.LibraryMusic, false, onImport, m)
        val micOk = input.active
        Step(
            2, if (micOk) input.device?.name ?: "Microphone ready" else if (!hasPermission) "Allow the microphone" else "Connect your microphone",
            if (micOk && signalSeen) "Signal received — the meter above shows your level"
            else if (micOk) "Say something: the meter above should move"
            else "Plug in the USB mic; it is picked automatically",
            if (input.device?.isUsb == true) Icons.Rounded.Usb else Icons.Rounded.Mic, micOk && signalSeen, null, m,
        )
        Step(3, "Add a vocal track", "Armed and ready — then press the red button", Icons.Rounded.Add, false, onAddVocal, m)
    }
    if (compact) {
        Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            steps(Modifier.weight(1f))
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            Text("Three steps to your first take", style = MaterialTheme.typography.titleLarge, color = Ink.Text)
            Spacer(Modifier.height(4.dp))
            steps(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Step(n: Int, title: String, body: String, icon: ImageVector, done: Boolean, onClick: (() -> Unit)?, modifier: Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(16.dp)).background(Ink.Surface)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(if (done) Ink.Good.copy(alpha = 0.18f) else Ink.Raised, CircleShape), contentAlignment = Alignment.Center) {
            if (done) Icon(Icons.Rounded.Check, null, tint = Ink.Good) else Icon(icon, null, tint = Ink.Accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("STEP $n", style = MaterialTheme.typography.labelSmall, color = Ink.Faint)
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ink.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }
    }
}

// ---------------------------------------------------------------------------- clip tools

@Composable
private fun ClipTools(studio: Studio, project: Project, clipId: String, timeline: TimelineState) {
    val nudge = SAMPLE_RATE / 100L // 10 ms
    val (track, clip) = project.findClip(clipId) ?: return
    val name = clip.name
    val covered = Layers.isCovered(track.clips, clipId)
    var trackMenu by remember { mutableStateOf(false) }
    Row(
        Modifier.clip(RoundedCornerShape(16.dp)).background(Ink.Raised).border(1.dp, Ink.Line, RoundedCornerShape(16.dp))
            .horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolButton(Icons.Rounded.ContentCut, "Split") {
            val p = studio.project.value ?: return@ToolButton
            val (np, right) = Edits.split(p, clipId, timeline.playhead)
            if (right == null) studio.say("Move the playhead inside “$name” to split it there") else studio.edit { np }
        }
        ToolButton(Icons.Rounded.ChevronLeft, "−10 ms") { studio.edit { p -> p.findClip(clipId)?.let { Edits.moveClip(p, clipId, it.second.start - nudge) } ?: p } }
        ToolButton(Icons.Rounded.ChevronRight, "+10 ms") { studio.edit { p -> p.findClip(clipId)?.let { Edits.moveClip(p, clipId, it.second.start + nudge) } ?: p } }
        ToolButton(Icons.Rounded.ContentCopy, "Copy") {
            val p = studio.project.value ?: return@ToolButton
            val (np, id) = Edits.duplicate(p, clipId)
            studio.edit { np }; studio.selectedClip.value = id
        }
        val anchor = Layers.takeAnchor(track.clips, clipId, timeline.playhead)
        if (anchor != null) ToolButton(Icons.Rounded.Compare, "Takes (${Layers.takesAt(track.clips, anchor).size})") {
            studio.openTakes(track.id, anchor)?.let { studio.say(it) }
        }
        if (covered) ToolButton(Icons.Rounded.Layers, "On top") {
            studio.edit { Edits.bringToTop(it, clipId) }
            studio.say("$name is on top: it is what you hear where it overlaps")
        }
        Box {
            ToolButton(Icons.Rounded.SwapVert, "Track") { trackMenu = true }
            DropdownMenu(expanded = trackMenu, onDismissRequest = { trackMenu = false }) {
                val i = project.tracks.indexOfFirst { it.id == track.id }
                val above = project.tracks.getOrNull(i - 1)
                val below = project.tracks.getOrNull(i + 1)
                fun moveTo(t: Track) {
                    trackMenu = false
                    studio.edit { p -> p.findClip(clipId)?.let { Edits.moveClipToTrack(p, clipId, t.id, it.second.start) } ?: p }
                    studio.say("$name moved to ${t.name}")
                }
                DropdownMenuItem(
                    text = { Text(above?.let { "Move to ${it.name} (above)" } ?: "Move up a track") }, enabled = above != null,
                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, null) }, onClick = { above?.let(::moveTo) },
                )
                DropdownMenuItem(
                    text = { Text(below?.let { "Move to ${it.name} (below)" } ?: "Move down a track") }, enabled = below != null,
                    leadingIcon = { Icon(Icons.Rounded.ArrowDownward, null) }, onClick = { below?.let(::moveTo) },
                )
                DropdownMenuItem(
                    text = { Text("Move to a new track") }, leadingIcon = { Icon(Icons.Rounded.Add, null) },
                    onClick = {
                        trackMenu = false
                        val p = studio.project.value ?: return@DropdownMenuItem
                        val (np, newTrack) = Edits.moveClipToNewTrack(p, clipId)
                        studio.edit { np }
                        np.track(newTrack)?.let { studio.say("$name moved to ${it.name}") }
                    },
                )
                Text(
                    "Or drag the take up or down onto any track.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 240.dp),
                )
            }
        }
        ToolButton(Icons.Rounded.DeleteOutline, "Delete", tint = Ink.Rec) { studio.edit { Edits.deleteClip(it, clipId) }; studio.selectedClip.value = null }
        Box(Modifier.width(1.dp).height(28.dp).background(Ink.Line))
        IconButton(onClick = { studio.selectedClip.value = null }) { Icon(Icons.Rounded.Close, "Deselect", tint = Ink.Dim) }
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, tint: Color = Ink.Text, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 7.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = Ink.Dim, maxLines = 1)
    }
}

// ---------------------------------------------------------------------------- transport

@Composable
private fun TimeReadout(timeline: TimelineState, recording: Boolean, large: Boolean) {
    val text by remember { derivedStateOf { formatTime(timeline.playhead) } }
    Text(text, style = TimeStyle.copy(fontSize = if (large) 30.sp else 22.sp), color = if (recording) Ink.Rec else Ink.Text,
        modifier = Modifier.semantics { contentDescription = "Position $text" })
}

@Composable
private fun RecordButton(recording: Boolean, size: Dp, onClick: () -> Unit) {
    // the ring only pulses while recording; no animation (and no frames) otherwise
    val pulse = if (recording) {
        val t = rememberInfiniteTransition(label = "ring")
        t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100)), label = "pulse").value
    } else 0f
    Box(
        Modifier.size(size).clip(CircleShape).clickable(onClick = onClick)
            .semantics { contentDescription = if (recording) "Stop recording" else "Record" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = this.size.minDimension / 2
            if (recording) {
                drawCircle(Ink.Rec.copy(alpha = 0.35f * (1f - pulse)), radius = r * (0.72f + 0.28f * pulse))
                drawCircle(Ink.Rec, radius = r * 0.72f)
                val s = r * 0.5f
                drawRoundRect(Color.White, Offset(center.x - s / 2, center.y - s / 2), Size(s, s), CornerRadius(s * 0.18f))
            } else {
                drawCircle(Ink.Text, radius = r * 0.86f, style = androidx.compose.ui.graphics.drawscope.Stroke(r * 0.08f))
                drawCircle(Ink.Rec, radius = r * 0.66f)
            }
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, description: String, size: Dp = 52.dp, filled: Boolean = false, onClick: () -> Unit) {
    IconButton(
        onClick = onClick, modifier = Modifier.size(size),
        colors = IconButtonDefaults.iconButtonColors(containerColor = if (filled) Ink.Raised else Color.Transparent, contentColor = Ink.Text),
    ) { Icon(icon, description, modifier = Modifier.size(size * 0.52f)) }
}

/** What the transport needs to show and switch the loop. */
private class LoopControls(val project: Project, val onToggle: () -> Unit, val onEdit: () -> Unit, val recordingPasses: Boolean = false) {
    val on: Boolean get() = project.loopEnabled && project.loopRegion != null
}

private fun transportStatus(transport: Transport, loop: LoopControls, long: Boolean): String = when (transport) {
    Transport.RECORDING -> when {
        loop.recordingPasses -> if (long) "Recording\npasses" else "Passes"
        loop.on -> if (long) "Recording\nloop paused" else "Loop paused"
        long -> "Recording — safe to switch apps"
        else -> "Recording"
    }
    Transport.PLAYING -> if (loop.on) (if (long) "Playing\nloop" else "Playing · loop") else "Playing"
    else -> "Ready"
}

@Composable
private fun TransportBar(
    transport: Transport, timeline: TimelineState, loop: LoopControls, onPlayPause: () -> Unit, onStop: () -> Unit, onRecord: () -> Unit, onStart: () -> Unit,
) {
    val rec = transport == Transport.RECORDING
    Row(
        Modifier.fillMaxWidth().background(if (rec) Ink.RecDeep else Ink.Surface).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            TimeReadout(timeline, rec, large = true)
            // on a phone the loop switch lives under the clock, so the clock and Record keep their size
            // narrower than a Pixel (360 dp phones): no room beside the loop switch, the status goes under it in one line
            val narrow = LocalConfiguration.current.screenWidthDp < 380
            Row(verticalAlignment = Alignment.CenterVertically) {
                LoopButton(loop.project, loop.onToggle, loop.onEdit)
                if (!narrow) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        transportStatus(transport, loop, long = true),
                        style = MaterialTheme.typography.labelSmall, color = if (rec) Ink.Rec else Ink.Dim, maxLines = 2,
                    )
                }
            }
            if (narrow) Text(transportStatus(transport, loop, long = false), style = MaterialTheme.typography.labelSmall,
                color = if (rec) Ink.Rec else Ink.Dim, maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 2.dp))
        }
        RoundButton(Icons.Rounded.SkipPrevious, "Go to start", onClick = onStart)
        RoundButton(Icons.Rounded.Stop, "Stop", onClick = onStop)
        Spacer(Modifier.width(4.dp))
        RoundButton(if (transport == Transport.STOPPED) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (transport == Transport.STOPPED) "Play" else "Pause",
            size = 58.dp, filled = true, onClick = onPlayPause)
        Spacer(Modifier.width(10.dp))
        RecordButton(rec, 68.dp, onRecord)
    }
}

@Composable
private fun TransportRail(
    transport: Transport, timeline: TimelineState, loop: LoopControls, onPlayPause: () -> Unit, onStop: () -> Unit, onRecord: () -> Unit, onStart: () -> Unit,
) {
    val rec = transport == Transport.RECORDING
    Column(
        Modifier.width(132.dp).fillMaxHeight().background(if (rec) Ink.RecDeep else Ink.Surface).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            TimeReadout(timeline, rec, large = false)
            Text(transportStatus(transport, loop, long = false),
                style = MaterialTheme.typography.labelSmall, color = if (rec) Ink.Rec else Ink.Dim, maxLines = 1)
        }
        LoopButton(loop.project, loop.onToggle, loop.onEdit)
        RecordButton(rec, 72.dp, onRecord)
        RoundButton(if (transport == Transport.STOPPED) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (transport == Transport.STOPPED) "Play" else "Pause",
            size = 56.dp, filled = true, onClick = onPlayPause)
        Row {
            RoundButton(Icons.Rounded.SkipPrevious, "Go to start", size = 48.dp, onClick = onStart)
            RoundButton(Icons.Rounded.Stop, "Stop", size = 48.dp, onClick = onStop)
        }
    }
}

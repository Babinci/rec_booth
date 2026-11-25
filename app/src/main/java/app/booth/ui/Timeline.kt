package app.booth.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.booth.RecInfo
import app.booth.Studio
import app.booth.audio.Peaks
import app.booth.audio.Transport
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.Project
import app.booth.model.TrackKind
import app.booth.model.Layers
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.formatTimeMs
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@Stable
class TimelineState {
    var pxPerSec by mutableFloatStateOf(30f)
    var scrollSec by mutableFloatStateOf(0f)
    var playhead by mutableLongStateOf(0L)
    var touching by mutableStateOf(false)
    /** A clip is being dragged (the clip toolbar steps aside so every row stays visible). */
    var dragging by mutableStateOf(false)
    var width by mutableFloatStateOf(0f)
    /** Loop editing on the ruler: a drag there draws the loop, and its edges can be dragged (only while stopped). */
    var loopEdit by mutableStateOf(false)
    var leftPad = 0f
    var fittedFor: String? = null

    fun x(frame: Long): Float = ((frame.toDouble() / SAMPLE_RATE - scrollSec) * pxPerSec).toFloat()
    fun frame(x: Float): Long = ((x.toDouble() / pxPerSec + scrollSec) * SAMPLE_RATE).toLong().coerceAtLeast(0)
    private fun minScroll() = -leftPad / pxPerSec

    fun scrollByPx(dx: Float) { scrollSec = max(minScroll(), scrollSec + dx / pxPerSec) }

    fun zoom(factor: Float, anchorX: Float) {
        val t = anchorX / pxPerSec + scrollSec
        pxPerSec = (pxPerSec * factor).coerceIn(0.4f, 6000f)
        scrollSec = max(minScroll(), t - anchorX / pxPerSec)
    }

    /** Show the whole project (or the first 30 s of an empty one). */
    fun fit(length: Long) {
        if (width <= 0f) return
        val seconds = if (length > 0) length.toFloat() / SAMPLE_RATE else 30f
        pxPerSec = ((width - leftPad * 2) / (seconds * 1.04f)).coerceIn(0.4f, 6000f)
        scrollSec = minScroll()
    }

    /** Keep the playhead on screen during playback, paging rather than creeping. */
    fun follow() {
        if (touching || width <= 0f) return
        val px = x(playhead)
        if (px > width * 0.92f || px < 0f) scrollSec = max(minScroll(), playhead.toFloat() / SAMPLE_RATE - (width * 0.12f) / pxPerSec)
    }
}

private sealed interface Hit {
    data object Ruler : Hit
    /** A loop edge, in loop-edit mode: the start if [start], else the end. */
    data class LoopEdge(val start: Boolean) : Hit
    data class Handle(val clipId: String, val left: Boolean, val trackId: String) : Hit
    /**
     * Inside a clip. [top] is the clip heard there; [selectedHere] the selected clip if it also spans this point
     * (it may be covered); [under] the clip a tap selects when the touch is on the "hidden audio" bar.
     */
    data class Body(val top: String, val trackId: String, val selectedHere: String?, val under: String?) : Hit
    data class Lane(val trackId: String?) : Hit
}

private enum class Mode { NONE, PAN, PINCH, SCRUB, MOVE, TRIM_L, TRIM_R, LOOP_DRAW, LOOP_EDGE }

val RULER_HEIGHT = 30.dp

/**
 * The clip area: ruler, lanes, waveforms, playhead — one canvas, one gesture handler.
 *
 *  - drag empty space: scroll · pinch: zoom · tap / drag the ruler: move the playhead
 *  - tap a clip: select · drag a selected clip: move it, also up or down onto another track · drag its edge grips: trim
 *  - long-press any clip: pick it up and move it straight away
 *  - tap the thin bar of a clip that covers older audio: select the clip underneath (tap again to go deeper)
 *  - any tap on a vocal track also makes it the record target
 *
 * Overlapping clips on a track are drawn in their stacking order (see [Layers]): only the part of a clip that is
 * heard is drawn, a thin bar marks where older audio is hidden underneath, and the selected clip's full outline
 * is drawn on top so it can be found even where it is covered.
 */
@Composable
fun TimelineLanes(
    studio: Studio,
    project: Project,
    state: TimelineState,
    vScroll: ScrollState,
    rowHeight: Dp,
    selectedClip: String?,
    transport: Transport,
    recording: RecInfo?,
    peaksVersion: Int,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val projectState: State<Project> = rememberUpdatedState(project)
    val selectedState = rememberUpdatedState(selectedClip)
    val transportState = rememberUpdatedState(transport)
    val rowPx = with(density) { rowHeight.toPx() }
    val rulerPx = with(density) { RULER_HEIGHT.toPx() }
    val dp = density.density
    state.leftPad = 10f * dp

    val labelPaint = remember(dp) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f * dp; color = Ink.Dim.toArgb(); typeface = Typeface.MONOSPACE }
    }
    val namePaint = remember(dp) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * dp; color = Ink.Text.toArgb(); typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    }
    val wavePaint = remember { Paint().apply { strokeWidth = 1f; isAntiAlias = false } }
    val scratch = remember { arrayOf(FloatArray(0)) }

    /** Track row under canvas y (may be outside the track list). */
    fun rowAt(y: Float): Int = kotlin.math.floor((y - rulerPx + vScroll.value) / rowPx).toInt()

    fun hitTest(pos: Offset): Hit {
        // loop edges win only while editing the loop (and stopped); 48 dp wide, the nearer edge if they overlap
        val loop = projectState.value.loopRegion
        if (state.loopEdit && loop != null && transportState.value == Transport.STOPPED && pos.y < rulerPx + 18f * dp) {
            val da = abs(pos.x - state.x(loop.start)); val db = abs(pos.x - state.x(loop.endExclusive))
            if (min(da, db) <= 24f * dp) return Hit.LoopEdge(start = da < db || (da == db && pos.x < state.x(loop.start)))
        }
        if (pos.y < rulerPx) return Hit.Ruler
        val p = projectState.value
        val row = rowAt(pos.y)
        val track = p.tracks.getOrNull(row) ?: return Hit.Lane(null)
        val sel = selectedState.value
        val grip = 26f * dp
        // the selected clip's grips win, and extend a little outside it (even where it is covered)
        track.clips.firstOrNull { it.id == sel }?.let { c ->
            val x0 = state.x(c.start); val x1 = state.x(c.end)
            val inner = min(grip, (x1 - x0) / 3f)
            if (pos.x >= x0 - grip && pos.x <= x0 + inner) return Hit.Handle(c.id, true, track.id)
            if (pos.x <= x1 + grip && pos.x >= x1 - inner) return Hit.Handle(c.id, false, track.id)
        }
        // otherwise whatever is on top there: the clip list is the stacking order
        val f = state.frame(pos.x)
        val stack = track.clips.filter { f >= it.start && f < it.end } // bottom → top
        val top = stack.lastOrNull() ?: return Hit.Lane(track.id)
        val selHere = stack.indexOfFirst { it.id == sel }
        val yInRow = pos.y - rulerPx + vScroll.value - row * rowPx
        val under = if (stack.size > 1 && yInRow > rowPx - 24f * dp) {
            // on the bar: the clip just below the selected one, or just below the top one; wraps around
            when { selHere > 0 -> stack[selHere - 1]; selHere == 0 -> top; else -> stack[stack.size - 2] }.id
        } else null
        return Hit.Body(top.id, track.id, stack.getOrNull(selHere)?.id, under)
    }

    fun snap(p: Project, clip: Clip, wantStart: Long): Long {
        val threshold = (10f * dp / state.pxPerSec * SAMPLE_RATE).toLong()
        val targets = ArrayList<Long>(16)
        targets.add(0L); targets.add(state.playhead)
        for (t in p.tracks) for (c in t.clips) if (c.id != clip.id) { targets.add(c.start); targets.add(c.end) }
        var best = wantStart
        var bestD = threshold + 1
        for (t in targets) {
            val d1 = abs(wantStart - t)
            if (d1 < bestD) { bestD = d1; best = t }
            val d2 = abs(wantStart + clip.length - t)
            if (d2 < bestD) { bestD = d2; best = t - clip.length }
        }
        return best.coerceAtLeast(0)
    }

    Canvas(
        modifier
            .semantics {
                contentDescription = "Timeline"
                project.loopRegion?.let {
                    stateDescription = "Loop ${formatTimeMs(it.start)} to ${formatTimeMs(it.endExclusive)}, " + if (project.loopEnabled) "on" else "off"
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val hit = hitTest(down.position)
                    val editable = transportState.value != Transport.RECORDING
                    state.touching = true
                    var mode = Mode.NONE
                    var base: Project? = null
                    var baseClip: Clip? = null
                    var lastSnapped = false
                    var lifted = false
                    var total = Offset.Zero
                    var lastPos = down.position
                    var moveTrack: String? = null
                    var loopAnchor = 0L
                    val loopGesture = state.loopEdit && editable && transportState.value == Transport.STOPPED
                    fun loopFrame(x: Float): Long {
                        val p = projectState.value
                        return Edits.snapToGrid(state.frame(x), p.bpm, p.loopSnap).coerceIn(0L, p.length)
                    }
                    fun loopSay() { studio.project.value?.loopRegion?.let { studio.say("Loop ${formatTimeMs(it.start)} to ${formatTimeMs(it.endExclusive)}") } }

                    fun beginClipOp(m: Mode, clipId: String) {
                        val p = projectState.value
                        val (t, c) = p.findClip(clipId) ?: return
                        studio.beginGesture(); base = p; baseClip = c; mode = m; moveTrack = t.id
                        if (m == Mode.MOVE) state.dragging = true
                    }

                    /** Moving a clip: along time by the horizontal drag, onto whichever track row the finger is over. */
                    fun applyMove() {
                        val b = base ?: return
                        val bc = baseClip ?: return
                        val want = bc.start + (total.x / state.pxPerSec * SAMPLE_RATE).toLong()
                        val snapped = snap(b, bc, want)
                        val isSnapped = snapped != want.coerceAtLeast(0)
                        if (isSnapped && !lastSnapped) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        lastSnapped = isSnapped
                        val target = b.tracks[rowAt(lastPos.y).coerceIn(0, b.tracks.lastIndex)].id
                        if (target != moveTrack) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); moveTrack = target }
                        studio.preview { Edits.moveClipToTrack(b, bc.id, target, snapped) }
                    }

                    /** While moving a clip, a finger near the top or bottom edge scrolls the tracks. */
                    fun edgeScroll(): Boolean {
                        val zone = 44f * dp
                        val upper = rulerPx + zone
                        val lower = size.height - zone
                        val depth = when {
                            lastPos.y < upper -> -(upper - lastPos.y) / zone
                            lastPos.y > lower -> (lastPos.y - lower) / zone
                            else -> 0f
                        }
                        if (depth == 0f) return false
                        return vScroll.dispatchRawDelta(depth.coerceIn(-1f, 1f) * 10f * dp) != 0f
                    }

                    val decided = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.changes.count { it.pressed } >= 2) { mode = Mode.PINCH; break }
                            val c = e.changes.firstOrNull { it.id == down.id } ?: e.changes.first()
                            if (!c.pressed) { lifted = true; break }
                            total = c.position - down.position
                            if (total.getDistance() > viewConfiguration.touchSlop) break
                        }
                        true
                    }
                    if (decided == null && editable && hit is Hit.Body) {
                        // long press: pick the clip up (the selected one if it is here, even where it is covered)
                        val id = hit.selectedHere ?: hit.top
                        studio.selectedClip.value = id
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        beginClipOp(Mode.MOVE, id)
                    }

                    if (!lifted) {
                        if (mode == Mode.NONE) {
                            mode = when {
                                hit is Hit.LoopEdge && loopGesture -> Mode.LOOP_EDGE
                                hit is Hit.Ruler && loopGesture && projectState.value.length > 0 -> Mode.LOOP_DRAW
                                hit is Hit.Ruler && editable -> Mode.SCRUB
                                hit is Hit.Handle && editable -> if (hit.left) Mode.TRIM_L else Mode.TRIM_R
                                hit is Hit.Body && hit.selectedHere != null && editable -> Mode.MOVE
                                decided == null -> Mode.NONE
                                else -> Mode.PAN
                            }
                            if (mode == Mode.TRIM_L || mode == Mode.TRIM_R) beginClipOp(mode, (hit as Hit.Handle).clipId)
                            if (mode == Mode.MOVE && base == null) beginClipOp(mode, (hit as Hit.Body).selectedHere!!)
                            lastPos = down.position + total
                            if (mode == Mode.SCRUB) studio.seek(state.frame(down.position.x + total.x))
                            if (mode == Mode.LOOP_DRAW) { studio.beginGesture(); base = projectState.value; loopAnchor = loopFrame(down.position.x) }
                            if (mode == Mode.LOOP_EDGE) {
                                val r = projectState.value.loopRegion!!
                                studio.beginGesture(); base = projectState.value
                                loopAnchor = if ((hit as Hit.LoopEdge).start) r.endExclusive else r.start // the edge that stays
                            }
                            // the finger has already moved past the slop: follow it from here, not from the next move
                            if (mode == Mode.LOOP_DRAW || mode == Mode.LOOP_EDGE) base?.let { b ->
                                val f = loopFrame(down.position.x + total.x)
                                studio.preview { Edits.setLoop(b, loopAnchor, f, enable = mode == Mode.LOOP_DRAW) }
                            }
                        }
                        while (true) {
                            // moving a clip: also wake up when the finger rests, to keep scrolling at the edges
                            val e = if (mode == Mode.MOVE && base != null) withTimeoutOrNull(20) { awaitPointerEvent() } else awaitPointerEvent()
                            if (e == null) { if (edgeScroll()) applyMove(); continue }
                            val pressed = e.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                // a pinch while drawing the loop cancels the draft; while moving a clip it keeps the move
                                if (base != null) {
                                    if (mode == Mode.LOOP_DRAW || mode == Mode.LOOP_EDGE) studio.cancelGesture() else studio.endGesture()
                                    base = null; baseClip = null
                                }
                                mode = Mode.PINCH
                                val zoom = e.calculateZoom()
                                val c = e.calculateCentroid(useCurrent = true)
                                val pan = e.calculatePan()
                                if (zoom != 1f) state.zoom(zoom, c.x)
                                state.scrollByPx(-pan.x)
                                e.changes.forEach { it.consume() }
                                continue
                            }
                            val ch = pressed.first()
                            val delta = ch.positionChange()
                            total += delta
                            if (mode == Mode.NONE && total.getDistance() > viewConfiguration.touchSlop) mode = Mode.PAN
                            val b = base; val bc = baseClip
                            when (mode) {
                                Mode.PAN, Mode.PINCH -> {
                                    state.scrollByPx(-delta.x)
                                    vScroll.dispatchRawDelta(-delta.y)
                                }
                                Mode.SCRUB -> studio.seek(state.frame(ch.position.x))
                                Mode.LOOP_DRAW, Mode.LOOP_EDGE -> if (b != null) {
                                    val f = loopFrame(ch.position.x)
                                    studio.preview { Edits.setLoop(b, loopAnchor, f, enable = mode == Mode.LOOP_DRAW) }
                                }
                                Mode.MOVE -> if (b != null && bc != null) {
                                    lastPos = ch.position
                                    edgeScroll()
                                    applyMove()
                                }
                                Mode.TRIM_L -> if (b != null && bc != null) {
                                    val want = bc.start + (total.x / state.pxPerSec * SAMPLE_RATE).toLong()
                                    studio.preview { Edits.trimStart(b, bc.id, want) }
                                }
                                Mode.TRIM_R -> if (b != null && bc != null) {
                                    val want = bc.end + (total.x / state.pxPerSec * SAMPLE_RATE).toLong()
                                    studio.preview { Edits.trimEnd(b, bc.id, want) }
                                }
                                Mode.NONE -> {}
                            }
                            ch.consume()
                        }
                    }

                    if (base != null) {
                        studio.endGesture()
                        if (mode == Mode.LOOP_DRAW || mode == Mode.LOOP_EDGE) loopSay()
                    }
                    state.touching = false
                    state.dragging = false

                    if (mode == Mode.NONE && decided != null && editable) {
                        // a plain tap
                        val f = state.frame(down.position.x)
                        val tapped = when (hit) { is Hit.Body -> hit.trackId; is Hit.Handle -> hit.trackId; is Hit.Lane -> hit.trackId; else -> null }
                        if (tapped != null && projectState.value.track(tapped)?.kind == TrackKind.VOCAL) studio.setArmed(tapped)
                        when (hit) {
                            is Hit.Ruler, is Hit.LoopEdge -> studio.seek(f)
                            is Hit.Body -> when {
                                hit.under != null -> {
                                    studio.selectedClip.value = hit.under
                                    projectState.value.findClip(hit.under)?.let { (t, c) ->
                                        studio.say(if (Layers.isCovered(t.clips, c.id)) "${c.name} (underneath)" else "${c.name} (on top)")
                                    }
                                }
                                hit.selectedHere == hit.top -> studio.seek(f)
                                else -> studio.selectedClip.value = hit.top
                            }
                            is Hit.Handle -> studio.seek(f)
                            is Hit.Lane -> { studio.selectedClip.value = null; studio.seek(f) }
                        }
                    }
                }
            },
    ) {
        if (state.width != size.width) {
            state.width = size.width
        }
        @Suppress("UNUSED_EXPRESSION") peaksVersion
        val w = size.width
        val h = size.height
        val vOff = vScroll.value.toFloat()

        // lanes
        clipRect(0f, rulerPx, w, h) {
            project.tracks.forEachIndexed { i, t ->
                val top = rulerPx + i * rowPx - vOff
                if (top > h || top + rowPx < rulerPx) return@forEachIndexed
                if (i % 2 == 1) drawRect(Ink.Surface.copy(alpha = 0.55f), Offset(0f, top), Size(w, rowPx))
                drawLine(Ink.Line.copy(alpha = 0.6f), Offset(0f, top + rowPx), Offset(w, top + rowPx), 1f)
                val audible = project.isAudible(t)
                val color = Ink.track(t.color)
                // only what is heard is drawn: each clip where it is on top
                for (sp in Layers.visible(t.clips, t.comp)) {
                    val c = t.clips[sp.index]
                    drawClipPart(studio, state, c, sp.start, sp.end, color, audible, c.id == selectedClip, top, rowPx, dp, namePaint, wavePaint, scratch)
                    for ((a, b) in Layers.hiddenUnder(t.clips, sp)) drawHiddenMark(state, a, b, top, rowPx, dp, if (audible) 1f else 0.4f)
                }
                if (t.clips.size > 1) for (pc in Layers.pieces(t, project.crossfadeFrames)) drawFades(state, pc, top, rowPx, dp, if (audible) 1f else 0.4f)
                t.clips.firstOrNull { it.id == selectedClip }?.let { drawSelection(state, it, top, rowPx, dp) }
                if (recording != null && recording.trackId == t.id) drawLiveTake(studio, state, recording, top, rowPx, dp, wavePaint, scratch)
            }
            // time zero and project end guides
            val zx = state.x(0)
            if (zx in 0f..w) drawLine(Ink.Line, Offset(zx, rulerPx), Offset(zx, h), 1f)
            // the loop, faintly over the lanes
            project.loopRegion?.let { r ->
                val x0 = max(state.x(r.start), -2f); val x1 = min(state.x(r.endExclusive), w + 2f)
                if (x1 > x0) drawRect(Ink.Accent.copy(alpha = if (project.loopEnabled) 0.07f else 0.03f), Offset(x0, rulerPx), Size(x1 - x0, h - rulerPx))
            }
        }

        // ruler
        drawRect(Ink.Bg, Offset.Zero, Size(w, rulerPx))
        drawLine(Ink.Line, Offset(0f, rulerPx - 0.5f), Offset(w, rulerPx - 0.5f), 1f)
        val steps = floatArrayOf(0.1f, 0.2f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f, 600f, 1800f)
        val step = steps.firstOrNull { it * state.pxPerSec >= 64f * dp } ?: steps.last()
        val minor = step / if (step == 15f || step == 30f) 3f else 5f
        var tk = (kotlin.math.floor(state.scrollSec / minor).toInt()).coerceAtLeast(0)
        while (true) {
            val sec = tk * minor
            val x = (sec - state.scrollSec) * state.pxPerSec
            if (x > w) break
            if (x >= -1f) {
                val major = abs(sec / step - Math.round(sec / step)) < 0.001f
                drawLine(if (major) Ink.Faint else Ink.Line, Offset(x, if (major) rulerPx * 0.42f else rulerPx * 0.72f), Offset(x, rulerPx), 1f)
                if (major) {
                    val total = Math.round(sec * 10)
                    val label = if (step < 1f) "%d:%02d.%d".format(total / 600, (total / 10) % 60, total % 10) else "%d:%02d".format(total / 600, (total / 10) % 60)
                    drawIntoCanvas { it.nativeCanvas.drawText(label, x + 4f * dp, rulerPx * 0.52f, labelPaint) }
                }
            }
            tk++
        }

        // loop bracket along the bottom of the ruler: bright when on, dim when off; edges labelled while editing
        project.loopRegion?.let { r ->
            val x0 = state.x(r.start); val x1 = state.x(r.endExclusive)
            if (x1 >= -24f * dp && x0 <= w + 24f * dp) {
                val on = project.loopEnabled
                val col = Ink.Accent.copy(alpha = if (on) 0.95f else 0.4f)
                val top = rulerPx * 0.7f
                drawRect(col.copy(alpha = if (on) 0.35f else 0.15f), Offset(x0, top), Size(x1 - x0, rulerPx - top))
                val edgeTop = if (state.loopEdit) 0f else rulerPx * 0.45f
                val edgeW = (if (state.loopEdit) 3f else 2f) * dp
                drawRect(col, Offset(x0, edgeTop), Size(edgeW, rulerPx - edgeTop))
                drawRect(col, Offset(x1 - edgeW, edgeTop), Size(edgeW, rulerPx - edgeTop))
                if (state.loopEdit) {
                    loopLabel(formatTimeMs(r.start), x0 + 5f * dp, rulerPx * 0.58f, labelPaint, alignRight = false)
                    loopLabel(formatTimeMs(r.endExclusive), x1 - 5f * dp, rulerPx * 0.58f, labelPaint, alignRight = true)
                }
            }
        }

        // playhead
        val px = state.x(state.playhead)
        if (px in -2f..w + 2f) {
            val col = if (transport == Transport.RECORDING) Ink.Rec else Ink.Text
            drawLine(col, Offset(px, rulerPx * 0.5f), Offset(px, h), 1.5f * dp)
            val head = Path().apply {
                moveTo(px - 6f * dp, rulerPx * 0.36f); lineTo(px + 6f * dp, rulerPx * 0.36f)
                lineTo(px + 6f * dp, rulerPx * 0.62f); lineTo(px, rulerPx * 0.98f); lineTo(px - 6f * dp, rulerPx * 0.62f); close()
            }
            drawPath(head, col)
        }
    }
}

/** A loop-edge time on a dark backing, so it reads over the ruler's own labels. */
private fun DrawScope.loopLabel(text: String, x: Float, baseline: Float, paint: Paint, alignRight: Boolean) {
    val tw = paint.measureText(text)
    val left = if (alignRight) x - tw else x
    val pad = 3f * density
    drawRect(Ink.Bg, Offset(left - pad, baseline - paint.textSize), Size(tw + pad * 2, paint.textSize + pad))
    val old = paint.color
    paint.color = Ink.Accent.toArgb()
    drawIntoCanvas { it.nativeCanvas.drawText(text, left, baseline, paint) }
    paint.color = old
}

private fun DrawScope.waveform(
    x0: Float, x1: Float, mid: Float, half: Float, color: Color, wavePaint: Paint, scratch: Array<FloatArray>,
    peakAt: (Float, Float) -> Float,
) {
    val from = max(0f, x0).toInt()
    val to = min(size.width, x1).toInt()
    val n = to - from
    if (n <= 0) return
    if (scratch[0].size < n * 4) scratch[0] = FloatArray(n * 4 + 256)
    val pts = scratch[0]
    var k = 0
    for (i in 0 until n) {
        val xa = (from + i).toFloat()
        val pk = peakAt(xa, xa + 1f)
        // gentle expansion so quiet passages are still visible
        val a = max(0.6f, pk.toDouble().pow(0.7).toFloat() * half)
        pts[k++] = xa + 0.5f; pts[k++] = mid - a; pts[k++] = xa + 0.5f; pts[k++] = mid + a
    }
    wavePaint.color = color.toArgb()
    drawIntoCanvas { it.nativeCanvas.drawLines(pts, 0, k, wavePaint) }
}

/** Draw the part of clip [c] between timeline frames [from] and [to] (where it is on top). */
private fun DrawScope.drawClipPart(
    studio: Studio, state: TimelineState, c: Clip, from: Long, to: Long, color: Color, audible: Boolean, selected: Boolean,
    rowTop: Float, rowPx: Float, dp: Float, namePaint: Paint, wavePaint: Paint, scratch: Array<FloatArray>,
) {
    val px0 = state.x(from)
    val px1 = state.x(to)
    if (px1 < 0f || px0 > size.width || px1 - px0 < 0.5f) return
    clipRect(left = max(px0, 0f), top = 0f, right = min(px1, size.width), bottom = size.height) {
        drawClip(studio, state, c, px0, px1, color, audible, selected, rowTop, rowPx, dp, namePaint, wavePaint, scratch)
    }
}

/** Thin bar inside the bottom of a clip, over the timeline range [from, to) where older audio lies hidden under it. */
private fun DrawScope.drawHiddenMark(state: TimelineState, from: Long, to: Long, rowTop: Float, rowPx: Float, dp: Float, alpha: Float) {
    val x0 = max(state.x(from) + 2f * dp, -4f)
    val x1 = min(state.x(to) - 2f * dp, size.width + 4f)
    if (x1 - x0 < 1f) return
    val bottom = rowTop + rowPx - 5f * dp
    drawRoundRect(Ink.Text.copy(alpha = 0.32f * alpha), Offset(x0, bottom - 6f * dp), Size(x1 - x0, 2.5f * dp), CornerRadius(1.25f * dp))
}

/** Fade lines of a heard piece, where they are wide enough to see; a crossfade shows as an X. */
private fun DrawScope.drawFades(state: TimelineState, pc: app.booth.model.Piece, rowTop: Float, rowPx: Float, dp: Float, alpha: Float) {
    val top = rowTop + 5f * dp
    val bottom = rowTop + rowPx - 5f * dp
    val color = Ink.Text.copy(alpha = 0.55f * alpha)
    if (pc.fadeIn > 0) {
        val x0 = state.x(pc.start); val x1 = state.x(pc.start + pc.fadeIn)
        if (x1 - x0 >= 3f * dp && x1 > 0f && x0 < size.width) drawLine(color, Offset(x0, bottom), Offset(x1, top), 1.2f * dp)
    }
    if (pc.fadeOut > 0) {
        val x0 = state.x(pc.end - pc.fadeOut); val x1 = state.x(pc.end)
        if (x1 - x0 >= 3f * dp && x1 > 0f && x0 < size.width) drawLine(color, Offset(x0, top), Offset(x1, bottom), 1.2f * dp)
    }
}

/** Full outline and trim grips of the selected clip, on top of everything (also where it is covered). */
private fun DrawScope.drawSelection(state: TimelineState, c: Clip, rowTop: Float, rowPx: Float, dp: Float) {
    val x0 = state.x(c.start)
    val x1 = state.x(c.end)
    if (x1 < 0f || x0 > size.width) return
    val top = rowTop + 5f * dp
    val height = rowPx - 10f * dp
    val vx0 = max(x0, -20f)
    val vx1 = min(x1, size.width + 20f)
    drawRoundRect(Ink.Text, Offset(vx0, top), Size(max(2f, vx1 - vx0), height), CornerRadius(6f * dp), style = Stroke(2f * dp))
    val gh = min(height * 0.5f, 30f * dp)
    val gy = top + (height - gh) / 2f
    for (gx in floatArrayOf(x0 + 3f * dp, x1 - 7f * dp)) {
        drawRoundRect(Ink.Text, Offset(gx, gy), Size(4f * dp, gh), CornerRadius(2f * dp))
    }
}

/** Draw clip [c] whole (the caller clips it); its name goes at the left of the visible part [px0, px1]. */
private fun DrawScope.drawClip(
    studio: Studio, state: TimelineState, c: Clip, px0: Float, px1: Float, color: Color, audible: Boolean, selected: Boolean,
    rowTop: Float, rowPx: Float, dp: Float, namePaint: Paint, wavePaint: Paint, scratch: Array<FloatArray>,
) {
    val x0 = state.x(c.start)
    val x1 = state.x(c.end)
    if (x1 < 0f || x0 > size.width) return
    val top = rowTop + 5f * dp
    val height = rowPx - 10f * dp
    val alpha = if (audible) 1f else 0.4f
    val r = CornerRadius(6f * dp)
    val vx0 = max(x0, -20f)
    val vx1 = min(x1, size.width + 20f)
    drawRoundRect(color.copy(alpha = (if (selected) 0.36f else 0.2f) * alpha), Offset(vx0, top), Size(max(2f, vx1 - vx0), height), r)

    val peaks: Peaks? = studio.peaksFor(c.file)
    val labelSpace = if (height > 44f * dp) 14f * dp else 0f
    val mid = top + labelSpace + (height - labelSpace) / 2f
    val half = (height - labelSpace) / 2f - 3f * dp
    if (peaks != null) {
        val framesPerPx = SAMPLE_RATE / state.pxPerSec
        waveform(x0, x1, mid, half, color.copy(alpha = alpha), wavePaint, scratch) { xa, xb ->
            val f0 = c.offset + ((xa - x0) * framesPerPx).toLong()
            val f1 = c.offset + ((xb - x0) * framesPerPx).toLong()
            peaks.peak(f0, max(f1, f0 + 1))
        }
    } else {
        drawLine(color.copy(alpha = 0.5f * alpha), Offset(max(x0, 0f), mid), Offset(min(x1, size.width), mid), 1f)
    }

    drawRoundRect(color.copy(alpha = 0.75f * alpha), Offset(vx0, top), Size(max(2f, vx1 - vx0), height), r, style = Stroke(1f * dp))
    val lx0 = max(max(x0, px0), 0f)
    val lx1 = min(x1, px1)
    if (labelSpace > 0f && lx1 - lx0 > 46f * dp) {
        namePaint.alpha = (255 * alpha).toInt()
        clipRect(lx0, top, lx1 - 4f * dp, top + height) {
            drawIntoCanvas { it.nativeCanvas.drawText(c.name, lx0 + 7f * dp, top + 14f * dp, namePaint) }
        }
    }
}

private fun DrawScope.drawLiveTake(
    studio: Studio, state: TimelineState, rec: RecInfo, rowTop: Float, rowPx: Float, dp: Float, wavePaint: Paint, scratch: Array<FloatArray>,
) {
    val live = studio.engine.livePeaks
    val total = live.count.toLong() * Peaks.BUCKET
    // Record passes: only the lap being sung, from the loop start, with its own stretch of the recording
    val lap = rec.passes?.length
    val from = if (lap != null) total / lap * lap else 0L
    val frames = total - from
    val startFrame = rec.passes?.start ?: rec.startFrame
    val x0 = state.x(startFrame)
    val x1 = max(x0 + 2f, state.x(startFrame + frames))
    if (x1 < 0f || x0 > size.width) return
    val top = rowTop + 5f * dp
    val height = rowPx - 10f * dp
    val vx0 = max(x0, -20f); val vx1 = min(x1, size.width + 20f)
    drawRoundRect(Ink.Rec.copy(alpha = 0.22f), Offset(vx0, top), Size(max(2f, vx1 - vx0), height), CornerRadius(6f * dp))
    val framesPerPx = SAMPLE_RATE / state.pxPerSec
    waveform(x0, x1, top + height / 2f, height / 2f - 3f * dp, Ink.Rec, wavePaint, scratch) { xa, xb ->
        val f0 = from + ((xa - x0) * framesPerPx).toLong()
        live.peak(f0, max(f0 + 1, from + ((xb - x0) * framesPerPx).toLong()))
    }
    drawRoundRect(Ink.Rec, Offset(vx0, top), Size(max(2f, vx1 - vx0), height), CornerRadius(6f * dp), style = Stroke(1.5f * dp))
}

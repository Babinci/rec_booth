package app.booth.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.booth.Studio
import app.booth.model.Clip
import app.booth.model.CompRange
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.formatTime
import kotlin.math.abs

/**
 * Comping (1.6): the takes of one track as lanes on the timeline's time scale. Swipe along a lane across a phrase and,
 * when you lift your finger, that phrase is heard from that take (one undo step). The top row shows what is heard.
 * A second finger (pinch) zooms and abandons the swipe; a vertical drag scrolls the lanes. Tap a lane to select it for
 * the buttons below (the same commands without swiping).
 */
@Composable
fun CompEditor(studio: Studio, project: Project, track: Track, timeline: TimelineState, peaksVersion: Int, modifier: Modifier = Modifier) {
    val order = remember(track.id) { LaneOrder() }
    val lanes = order.of(track.clips)
    var selectedId by remember(track.id) { mutableStateOf<String?>(null) }
    var draft by remember(track.id) { mutableStateOf<CompRange?>(null) }
    val spans = Layers.visible(track.clips, track.comp)
    val loop = project.loopRegion
    val dp = LocalDensity.current.density

    Column(modifier.background(Ink.Bg)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Edit comp · ${track.name}", style = MaterialTheme.typography.titleSmall, color = Ink.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val d = draft
                Text(
                    if (d != null) "${track.clips.firstOrNull { it.id == d.clipId }?.name ?: ""} · ${formatTime(d.start)}–${formatTime(d.endExclusive)} — lift to use"
                    else "Swipe along a take to hear that phrase from it",
                    style = MaterialTheme.typography.bodySmall, color = if (d != null) Ink.Accent else Ink.Dim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (track.comp.isNotEmpty()) TextButton(onClick = { studio.clearComp(track.id) }) { Text("Clear choices") }
            TextButton(onClick = { studio.closeComp() }) { Text("Done") }
        }
        // the same commands without swiping, for one hand or a screen reader (up here, where messages never cover them)
        val sel = track.clips.firstOrNull { it.id == selectedId }
        Row(
            Modifier.fillMaxWidth().background(Ink.Surface).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sel == null) {
                Text("Tap a take to choose by button instead", style = MaterialTheme.typography.bodySmall, color = Ink.Dim, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                FilledTonalButton(onClick = { studio.useMarkedRange(sel.id) }, enabled = loop != null) {
                    Text(if (loop != null) "Use marked range from ${sel.name}" else "Mark a loop to use its range")
                }
                OutlinedButton(onClick = { studio.useTake(sel.id) }) { Text("Use all of ${sel.name}") }
            }
        }
        // ruler + what is heard: drag to scroll, pinch to zoom, tap to move the playhead
        Canvas(
            Modifier.fillMaxWidth().height(64.dp).testTag("comp-heard")
                .semantics { contentDescription = "Heard: " + spans.joinToString { "${track.clips[it.index].name} ${formatTime(it.start)} to ${formatTime(it.end)}" } }
                .pointerInput(track.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var moved = 0f
                        timeline.touching = true
                        while (true) {
                            val ev = awaitPointerEvent()
                            if (ev.changes.none { it.pressed }) break
                            val zoom = ev.calculateZoom()
                            if (zoom != 1f) timeline.zoom(zoom, ev.calculateCentroid().x)
                            val pan = ev.calculatePan().x
                            moved += abs(pan)
                            timeline.scrollByPx(-pan)
                            ev.changes.forEach { it.consume() }
                        }
                        timeline.touching = false
                        if (moved < viewConfiguration.touchSlop) studio.seek(timeline.frame(down.position.x))
                    }
                },
        ) {
            @Suppress("UNUSED_EXPRESSION") peaksVersion
            drawRuler(timeline, dp)
            val top = 22f * dp
            val h = size.height - top - 4f * dp
            loop?.let { shade(timeline, it.start, it.endExclusive, 0f, size.height, Ink.Accent.copy(alpha = 0.08f)) }
            for (s in spans) {
                val c = track.clips[s.index]
                val x0 = timeline.x(s.start).coerceAtLeast(0f)
                val x1 = timeline.x(s.end).coerceAtMost(size.width)
                if (x1 <= x0) continue
                drawRect(Ink.track(track.color).copy(alpha = 0.28f), Offset(x0, top), Size(x1 - x0, h))
                wave(studio, c, s.start, s.end, timeline, top, h, Ink.track(track.color))
                label(c.name, x0 + 4f * dp, top + 12f * dp, Ink.Text, dp, x1 - x0 - 8f * dp)
                drawLine(Ink.Bg, Offset(x0, top), Offset(x0, top + h), 2f * dp)
            }
            playhead(timeline, 0f, size.height)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.Line))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            for (c in lanes) {
                val isSel = selectedId == c.id
                val index = track.clips.indexOf(c)
                val heardHere = spans.filter { it.index == index }
                Canvas(
                    Modifier.fillMaxWidth().height(56.dp).testTag("lane-${c.name}")
                        .background(if (isSel) Ink.Raised else Color.Transparent)
                        .semantics {
                            contentDescription = "${c.name}, ${formatTime(c.start)} to ${formatTime(c.end)}"
                            stateDescription = if (heardHere.isEmpty()) "not heard" else "heard " + heardHere.joinToString { "${formatTime(it.start)} to ${formatTime(it.end)}" }
                            selected = isSel
                            onClick(label = "Select") { selectedId = c.id; true }
                        }
                        .pointerInput(c.id, track.id) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var total = Offset.Zero
                                var painting = false
                                var abandoned = false
                                fun range(x: Float): CompRange {
                                    val a = timeline.frame(down.position.x); val b = timeline.frame(x)
                                    return CompRange(maxOf(minOf(a, b), c.start), minOf(maxOf(a, b), c.end), c.id)
                                }
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.changes.count { it.pressed } > 1) {
                                        // a second finger: abandon the swipe and zoom instead
                                        if (painting) { draft = null; painting = false; studio.say("Swipe abandoned") }
                                        abandoned = true
                                        val zoom = ev.calculateZoom()
                                        if (zoom != 1f) timeline.zoom(zoom, ev.calculateCentroid().x)
                                        timeline.scrollByPx(-ev.calculatePan().x)
                                        ev.changes.forEach { it.consume() }
                                        continue
                                    }
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: ev.changes.first()
                                    if (!ch.pressed) {
                                        if (painting) {
                                            draft = null
                                            val r = range(ch.position.x)
                                            selectedId = c.id
                                            studio.paintComp(c.id, r.start, r.endExclusive)
                                        } else if (!abandoned && abs(total.x) < viewConfiguration.touchSlop && abs(total.y) < viewConfiguration.touchSlop) {
                                            selectedId = c.id
                                        }
                                        break
                                    }
                                    if (ev.changes.none { it.pressed }) break
                                    if (ch.isConsumed && !painting) abandoned = true // the lanes are scrolling
                                    total += ch.positionChange()
                                    if (!painting && !abandoned) {
                                        val slop = viewConfiguration.touchSlop
                                        if (abs(total.x) > slop && abs(total.x) > abs(total.y)) painting = true
                                        else if (abs(total.y) > slop) abandoned = true // a vertical drag scrolls
                                    }
                                    if (painting) {
                                        ch.consume()
                                        draft = range(ch.position.x).takeIf { it.endExclusive > it.start }
                                    }
                                }
                            }
                        },
                ) {
                    @Suppress("UNUSED_EXPRESSION") peaksVersion
                    val top = 4f * dp
                    val h = size.height - 8f * dp
                    loop?.let { shade(timeline, it.start, it.endExclusive, 0f, size.height, Ink.Accent.copy(alpha = 0.08f)) }
                    val x0 = timeline.x(c.start)
                    val x1 = timeline.x(c.end)
                    // the take: dim where something else is heard, bright where it is
                    drawRoundRect(Ink.Surface, Offset(x0, top), Size(x1 - x0, h), CornerRadius(4f * dp))
                    wave(studio, c, c.start, c.end, timeline, top, h, Ink.Dim.copy(alpha = 0.55f))
                    for (s in heardHere) {
                        drawRect(Ink.track(track.color).copy(alpha = 0.25f), Offset(timeline.x(s.start), top), Size(timeline.x(s.end) - timeline.x(s.start), h))
                        wave(studio, c, s.start, s.end, timeline, top, h, Ink.track(track.color))
                    }
                    // phrases chosen from this take (by a swipe), as a bar along the top
                    for (r in track.comp) if (r.clipId == c.id) drawRect(Ink.Accent, Offset(timeline.x(r.start), top), Size(timeline.x(r.endExclusive) - timeline.x(r.start), 3f * dp))
                    draft?.let { d ->
                        if (d.clipId == c.id) {
                            val dx0 = timeline.x(d.start); val dx1 = timeline.x(d.endExclusive)
                            drawRect(Ink.Accent.copy(alpha = 0.3f), Offset(dx0, 0f), Size(dx1 - dx0, size.height))
                            drawRect(Ink.Accent, Offset(dx0, 0f), Size(dx1 - dx0, size.height), style = Stroke(2f * dp))
                        }
                    }
                    label(c.name, maxOf(x0, 0f) + 4f * dp, top + 13f * dp, if (heardHere.isEmpty()) Ink.Dim else Ink.Text, dp, x1 - maxOf(x0, 0f) - 8f * dp)
                    drawLine(Ink.Line.copy(alpha = 0.6f), Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1f)
                    playhead(timeline, 0f, size.height)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Lanes keep the order they had when the editor opened (by start, laps in lap order); new takes go below. */
private class LaneOrder {
    private var ids: List<String> = emptyList()
    fun of(clips: List<Clip>): List<Clip> {
        val known = ids.toSet()
        val fresh = clips.withIndex().filter { (_, c) -> c.id !in known && c.length > 0 }
            .sortedWith(compareBy({ it.value.start }, { it.value.passSession ?: "" }, { it.value.passIndex ?: 0 }, { it.index }))
            .map { it.value.id }
        ids = ids.filter { id -> clips.any { it.id == id } } + fresh
        val byId = clips.associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }
}

private fun DrawScope.shade(t: TimelineState, a: Long, b: Long, top: Float, bottom: Float, color: Color) {
    val x0 = t.x(a); val x1 = t.x(b)
    if (x1 > 0 && x0 < size.width) drawRect(color, Offset(x0, top), Size(x1 - x0, bottom - top))
}

private fun DrawScope.playhead(t: TimelineState, top: Float, bottom: Float) {
    val x = t.x(t.playhead)
    if (x in 0f..size.width) drawLine(Ink.Text, Offset(x, top), Offset(x, bottom), 2f)
}

private fun DrawScope.wave(studio: Studio, c: Clip, from: Long, to: Long, t: TimelineState, top: Float, h: Float, color: Color) {
    val peaks = studio.peaksFor(c.file)
    val mid = top + h / 2
    var px = maxOf(t.x(from), 0f)
    val end = minOf(t.x(to), size.width)
    val step = 2f
    while (px < end) {
        val f0 = c.offset + (t.frame(px) - c.start)
        val f1 = f0 + (step / t.pxPerSec * SAMPLE_RATE).toLong().coerceAtLeast(1)
        val v = (peaks?.peak(f0, f1) ?: 0.05f).coerceIn(0.02f, 1f)
        drawLine(color, Offset(px, mid - v * h / 2), Offset(px, mid + v * h / 2), 1.5f)
        px += step
    }
}

private fun DrawScope.label(text: String, x: Float, baseline: Float, color: Color, dp: Float, room: Float) {
    if (room < 24f * dp) return
    val paint = Paint().apply { this.color = color.toArgb(); textSize = 12f * dp; isAntiAlias = true }
    var s = text
    while (s.length > 2 && paint.measureText(s) > room) s = s.dropLast(2) + "…"
    drawIntoCanvas { it.nativeCanvas.drawText(s, x, baseline, paint) }
}

private fun DrawScope.drawRuler(t: TimelineState, dp: Float) {
    val steps = floatArrayOf(0.1f, 0.25f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f)
    val step = steps.firstOrNull { it * t.pxPerSec >= 64f * dp } ?: 300f
    val paint = Paint().apply { color = Ink.Dim.toArgb(); textSize = 10f * dp; isAntiAlias = true }
    var s = (kotlin.math.floor(t.scrollSec / step) * step).coerceAtLeast(0f)
    while (true) {
        val frame = (s * SAMPLE_RATE).toLong()
        val x = t.x(frame)
        if (x > size.width) break
        if (x >= 0) {
            drawLine(Ink.Line, Offset(x, 0f), Offset(x, 18f * dp), 1f)
            drawIntoCanvas { it.nativeCanvas.drawText(formatTime(frame, tenths = step < 1f), x + 3f * dp, 12f * dp, paint) }
        }
        s += step
    }
}

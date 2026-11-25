package app.booth.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.booth.Studio
import app.booth.TakeChoice
import app.booth.model.Clip
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.formatTime

/**
 * The takes of one track at one moment: listen to each on top of the rest of the song, then **Use** one.
 * Closing it (Done, Back, swiping it away) puts playback back the way it was before the first Listen.
 */
@Composable
fun TakesSheet(studio: Studio, project: Project, choice: TakeChoice) {
    val track = project.track(choice.trackId)
    val peaksVersion by studio.peaksVersion.collectAsState()
    // fixed when the list opens, so choosing a take does not reshuffle the rows
    val order = remember(choice.trackId, choice.anchor) { track?.let { Layers.takesAt(it.clips, choice.anchor).map(Clip::id) } ?: emptyList() }
    BoothSheet("Takes at ${formatTime(choice.anchor)}", onDismiss = { studio.closeTakes() }) {
        if (track == null) { Text("This track is gone.", color = Ink.Dim); return@BoothSheet }
        val takes = Layers.takesAt(track.clips, choice.anchor).sortedBy { order.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val heard = Layers.heardAt(track.clips, choice.anchor, track.comp)?.id
        val lo = takes.minOfOrNull { it.start } ?: 0L
        val hi = maxOf(takes.maxOfOrNull { it.end } ?: 1L, lo + 1)
        Text(
            "${track.name} · Listen plays the phrase ${formatTime(choice.window.start)}–${formatTime(choice.window.endExclusive)} " +
                "on repeat with that take on top. Use chooses it wherever it overlaps on this track; elsewhere the audio underneath still plays.",
            style = MaterialTheme.typography.bodySmall, color = Ink.Dim,
        )
        Spacer(Modifier.height(8.dp))
        for (c in takes) {
            val inUse = c.id == heard
            // heard here, but other takes chosen elsewhere across it: "Use all" still has something to do
            val whole = inUse && app.booth.model.Edits.bringToTop(project, c.id) == project
            val listening = choice.listening == c.id
            Column(
                Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (listening) Ink.Raised else Color.Transparent).padding(8.dp)
                    .semantics { contentDescription = "${c.name}, ${formatTime(c.start)} to ${formatTime(c.end)}"; stateDescription = if (inUse) "in use" else "not in use" },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(c.name, style = MaterialTheme.typography.titleSmall, color = if (inUse) Ink.Accent else Ink.Text)
                        Text("${formatTime(c.start)}–${formatTime(c.end)}" + when { whole -> " · in use"; inUse -> " · in use here"; else -> "" },
                            style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
                    }
                    OutlinedButton(onClick = { studio.listen(c.id) }) { Text(if (listening) "Stop" else "Listen") }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = { studio.useTake(c.id) }, enabled = !whole) { Text(when { whole -> "In use"; inUse -> "Use all"; else -> "Use" }) }
                }
                Spacer(Modifier.height(6.dp))
                TakeStrip(studio, c, lo, hi, choice, peaksVersion, inUse)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            // line by line instead of whole takes: the takes as lanes, swipe a phrase from one
            TextButton(onClick = { studio.openComp(choice.trackId) }) { Text("Edit comp…") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { studio.closeTakes() }) { Text("Done") }
        }
    }
}

/** The take's waveform on a shared time scale, so the rows line up; the phrase Listen repeats is shaded. */
@Composable
private fun TakeStrip(studio: Studio, c: Clip, lo: Long, hi: Long, choice: TakeChoice, peaksVersion: Int, inUse: Boolean) {
    val peaks = studio.peaksFor(c.file)
    val color = if (inUse) Ink.Accent else Ink.Dim
    Canvas(Modifier.fillMaxWidth().height(28.dp)) {
        @Suppress("UNUSED_EXPRESSION") peaksVersion
        val span = (hi - lo).toFloat()
        fun x(f: Long) = (f - lo) / span * size.width
        drawRect(Ink.Line.copy(alpha = 0.5f), Offset(x(choice.window.start), 0f), Size(x(choice.window.endExclusive) - x(choice.window.start), size.height))
        val x0 = x(c.start); val x1 = x(c.end)
        val mid = size.height / 2
        val step = 2f
        var px = x0
        while (px < x1) {
            val f0 = c.offset + ((px / size.width) * span + lo - c.start).toLong()
            val f1 = f0 + (step / size.width * span).toLong().coerceAtLeast(1)
            val v = (peaks?.peak(f0, f1) ?: 0.1f).coerceAtLeast(0.03f)
            drawLine(color, Offset(px, mid - v * mid), Offset(px, mid + v * mid), strokeWidth = 1.5f)
            px += step
        }
        drawLine(Ink.Text, Offset(x(choice.anchor), 0f), Offset(x(choice.anchor), size.height), strokeWidth = 2f)
    }
}

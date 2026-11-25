package app.booth.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.booth.Studio
import app.booth.audio.Transport
import app.booth.model.Edits
import app.booth.model.LoopPasses
import app.booth.model.LoopSnap
import app.booth.model.Project
import app.booth.model.formatTimeMs
import app.booth.model.parseTime

/** "0:14.250 to 0:22.250 · 8.000 s" */
fun loopText(p: Project): String? = p.loopRegion?.let {
    "${formatTimeMs(it.start)} to ${formatTimeMs(it.endExclusive)} · ${"%.3f".format(it.length / 48_000.0)} s"
}

/**
 * The repeat switch beside the clock. Tap: loop on/off (opens the editor when there is no loop yet).
 * Long press: edit the loop.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LoopButton(project: Project, onToggle: () -> Unit, onEdit: () -> Unit) {
    val on = project.loopEnabled && project.loopRegion != null
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.heightIn(min = 40.dp).clip(shape)
            .background(if (on) Ink.Accent.copy(alpha = 0.18f) else Ink.Raised)
            .border(1.dp, if (on) Ink.Accent else Color.Transparent, shape)
            .combinedClickable(onClick = onToggle, onLongClick = onEdit, onLongClickLabel = "Edit loop")
            .semantics {
                contentDescription = "Loop"
                stateDescription = when { project.loopRegion == null -> "not set"; on -> "on"; else -> "off" }
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Repeat, null, tint = if (on) Ink.Accent else Ink.Dim, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(5.dp))
        Text("Loop", style = MaterialTheme.typography.labelMedium, color = if (on) Ink.Accent else Ink.Dim)
    }
}

/** Shown over the timeline while editing the loop on the ruler. */
@Composable
fun LoopEditBar(project: Project, stopped: Boolean, onDone: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(14.dp)).background(Ink.Raised).border(1.dp, Ink.Accent, RoundedCornerShape(14.dp))
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Repeat, null, tint = Ink.Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        val text = when {
            !stopped -> "Stop playback to change the loop"
            project.loopRegion == null -> "Drag across the ruler"
            else -> "${formatTimeMs(project.loopRegion.start)} to ${formatTimeMs(project.loopRegion.endExclusive)} · drag across the ruler or an edge"
        }
        Text(text, style = MaterialTheme.typography.bodySmall, color = Ink.Text, modifier = Modifier.weight(1f, fill = false))
        TextButton(onClick = onDone) { Text("Done") }
    }
}

@Composable
fun LoopSheet(studio: Studio, project: Project, playhead: Long, onDismiss: () -> Unit, onMark: () -> Unit, onRecordPasses: () -> Unit = {}) {
    val transport by studio.transport.collectAsState()
    val draft by studio.loopDraft.collectAsState()
    val selected by studio.selectedClip.collectAsState()
    val stopped = transport == Transport.STOPPED
    var message by remember { mutableStateOf<String?>(null) }
    val r = project.loopRegion
    BoothSheet("Loop", onDismiss) {
        if (project.length <= 0) {
            Text("Add audio to mark a loop. Then Play repeats the part you mark, so you can rehearse a verse.", color = Ink.Dim)
            return@BoothSheet
        }
        Text(loopText(project) ?: "No loop yet", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { contentDescription = r?.let { "Loop ${formatTimeMs(it.start)} to ${formatTimeMs(it.endExclusive)}" } ?: "No loop yet" })
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Repeat while playing", style = MaterialTheme.typography.bodyLarge)
                Text(if (r == null) "Mark a loop first" else "Play goes round the loop until you stop. Record still records straight on.",
                    style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = project.loopEnabled && r != null, enabled = r != null, onCheckedChange = { studio.setLoopEnabled(it) })
        }
        if (!stopped) {
            Spacer(Modifier.height(8.dp))
            Text("Stop playback to change the loop.", style = MaterialTheme.typography.bodySmall, color = Ink.Warn)
        }

        if (r != null) {
            Label("Record")
            val passProblem = LoopPasses.problem(project)
            OutlinedButton(
                onClick = onRecordPasses, enabled = transport != Transport.RECORDING && passProblem == null, modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.FiberManualRecord, null, tint = if (passProblem == null) Ink.Rec else Ink.Faint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp)); Text("Record passes")
            }
            Text(
                passProblem ?: "Plays from the loop start and goes round; every lap you sing is kept as its own take. Stop when you're " +
                    "done, then pick the best. The red Record button still records straight on.",
                style = MaterialTheme.typography.bodySmall, color = if (passProblem == null) Ink.Dim else Ink.Warn, modifier = Modifier.padding(top = 4.dp),
            )
        }

        Label("Mark")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onMark, enabled = stopped, modifier = Modifier.weight(1f)) { Text("Mark on ruler") }
            val clip = project.findClip(selected)?.second
            OutlinedButton(
                onClick = { clip?.let { message = studio.setLoop(it.start, it.end) ?: "Loop set to “${it.name}”" } },
                enabled = stopped && clip != null, modifier = Modifier.weight(1f),
            ) { Text("Use selected clip") }
        }
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { message = studio.setLoopEdge(true, playhead) }, enabled = stopped, modifier = Modifier.weight(1f)) { Text("Start at playhead") }
            OutlinedButton(onClick = { message = studio.setLoopEdge(false, playhead) }, enabled = stopped, modifier = Modifier.weight(1f)) { Text("End at playhead") }
        }
        draft?.let { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${if (d.start) "Start" else "End"} kept at ${formatTimeMs(d.frame)}. Close this, move the playhead, then set the ${if (d.start) "end" else "start"}.",
                    style = MaterialTheme.typography.bodySmall, color = Ink.Dim, modifier = Modifier.weight(1f))
                TextButton(onClick = { studio.cancelLoopDraft(); message = null }) { Text("Cancel") }
            }
        }

        Label("Exact times")
        var startText by remember(r) { mutableStateOf(r?.let { formatTimeMs(it.start) } ?: "") }
        var endText by remember(r) { mutableStateOf(r?.let { formatTimeMs(it.endExclusive) } ?: "") }
        val a = parseTime(startText); val b = parseTime(endText)
        val problem = when {
            startText.isNotBlank() && a == null -> "Start: type a time like 0:14.250"
            endText.isNotBlank() && b == null -> "End: type a time like 0:22.250"
            a != null && b != null -> Edits.loopProblem(project, a, b)
            else -> null
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(startText, { startText = it.take(12) }, label = { Text("Start") }, singleLine = true, enabled = stopped,
                isError = startText.isNotBlank() && a == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            OutlinedTextField(endText, { endText = it.take(12) }, label = { Text("End") }, singleLine = true, enabled = stopped,
                isError = endText.isNotBlank() && b == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            TextButton(
                onClick = { if (a != null && b != null) message = studio.setLoop(a, b) ?: "Loop ${formatTimeMs(a)} to ${formatTimeMs(b)}" },
                enabled = stopped && a != null && b != null && problem == null && (r == null || a != r.start || b != r.endExclusive),
            ) { Text("Set") }
        }
        if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall, color = Ink.Warn, modifier = Modifier.padding(top = 4.dp))

        if (Edits.gridUsable(project.bpm)) {
            Label("Snap on the ruler")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((s, name) in listOf(LoopSnap.FREE to "Free", LoopSnap.BEAT to "Beat", LoopSnap.BAR to "Bar")) {
                    FilterChip(selected = project.loopSnap == s, onClick = { studio.setLoopSnap(s) }, label = { Text(name) })
                }
            }
            Text("Grid at ${bpmText(project.bpm)} BPM, counted in 4/4 from 0:00. Typed times and clip edges stay exact.",
                style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }

        message?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium, color = Ink.Text, modifier = Modifier.semantics { contentDescription = it })
        }
        if (r != null) {
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = { studio.clearLoop(); message = "Loop removed" }, enabled = stopped) { Text("Remove loop", color = if (stopped) Ink.Rec else Ink.Faint) }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = Ink.Faint, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
}

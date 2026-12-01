package app.booth.ui

import app.booth.model.CROSSFADE_CHOICES_MS
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import app.booth.FolderExport
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.booth.ExportKind
import app.booth.ExportResult
import app.booth.Studio
import app.booth.audio.Calibration
import app.booth.audio.InputStatus
import app.booth.audio.OutputStatus
import app.booth.model.Edits
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.Track
import app.booth.model.TrackKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoothSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = Ink.Surface, contentColor = Ink.Text) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun Note(text: String, warn: Boolean = false) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (warn) Ink.Warn.copy(alpha = 0.12f) else Ink.Raised).padding(12.dp)) {
        if (warn) { Icon(Icons.Rounded.WarningAmber, null, tint = Ink.Warn, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(10.dp)) }
        Text(text, style = MaterialTheme.typography.bodySmall, color = if (warn) Ink.Text else Ink.Dim)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelSmall, color = Ink.Faint, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
}

// ---------------------------------------------------------------------------- track

@Composable
fun TrackSheet(studio: Studio, project: Project, track: Track, onDismiss: () -> Unit) {
    var confirmDelete by remember { mutableStateOf(false) }
    var merging by remember { mutableStateOf(false) }
    var name by remember(track.id) { mutableStateOf(track.name) }
    BoothSheet(if (track.kind == TrackKind.BEAT) "Beat track" else "Vocal track", onDismiss) {
        OutlinedTextField(
            value = name, onValueChange = { name = it.take(40) }, label = { Text("Name") }, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { studio.edit { Edits.renameTrack(it, track.id, name) } }),
            modifier = Modifier.fillMaxWidth(),
        )
        if (name.trim() != track.name && name.isNotBlank()) {
            TextButton(onClick = { studio.edit { Edits.renameTrack(it, track.id, name) } }) { Text("Save name") }
        }

        SectionLabel("Volume")
        var db by remember(track.id) { mutableFloatStateOf(track.gainDb) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(
                value = dbToSlider(db), onValueChange = { v -> db = sliderToDb(v); studio.beginGesture(); studio.preview { Edits.setGain(it, track.id, db) } },
                onValueChangeFinished = { studio.endGesture() }, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            Text(if (db <= -60f) "−∞ dB" else "%+.1f dB".format(db), style = TimeStyle.copy(fontSize = 14.sp), modifier = Modifier.width(76.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { db = 0f; studio.edit { Edits.setGain(it, track.id, 0f) } }) { Text("Reset to 0 dB") }
            FilledTonalButton(onClick = { studio.edit { Edits.setMuted(it, track.id, !track.muted) } }) { Text(if (track.muted) "Unmute" else "Mute") }
            FilledTonalButton(onClick = { studio.edit { Edits.setSolo(it, track.id, !track.solo) } }) { Text(if (track.solo) "Unsolo" else "Solo") }
        }

        if (track.kind == TrackKind.VOCAL) {
            SectionLabel("Recording")
            val armed = project.armedTrackId == track.id
            SwitchRow("Record onto this track", "The next take lands here", armed) { on -> studio.setArmed(if (on) track.id else null) }
            val playhead = remember(track.id) { studio.engine.position() }
            val n = Layers.takesAt(track.clips, playhead).size
            OutlinedButton(
                onClick = { onDismiss(); studio.openTakes(track.id, playhead)?.let { studio.say(it) } }, enabled = n >= 2,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (n >= 2) "Takes at playhead ($n)" else "Takes at playhead: only ${if (n == 1) "one take" else "no take"} there") }
            if (track.clips.size >= 2) OutlinedButton(onClick = { onDismiss(); studio.openComp(track.id) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (track.comp.isEmpty()) "Edit comp (choose phrase by phrase)" else "Edit comp (${track.comp.size} chosen)")
            }
        }

        SectionLabel("Arrange")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { studio.edit { Edits.moveTrack(it, track.id, -1) } }, enabled = project.tracks.firstOrNull()?.id != track.id) {
                Icon(Icons.Rounded.ArrowUpward, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Up")
            }
            OutlinedButton(onClick = { studio.edit { Edits.moveTrack(it, track.id, 1) } }, enabled = project.tracks.lastOrNull()?.id != track.id) {
                Icon(Icons.Rounded.ArrowDownward, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Down")
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { merging = true }, enabled = track.clips.isNotEmpty() && project.tracks.size > 1) {
                Icon(Icons.AutoMirrored.Rounded.CallMerge, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Merge into…")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { confirmDelete = true }, colors = ButtonDefaults.textButtonColors(contentColor = Ink.Rec)) {
                Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete track")
            }
        }
        Spacer(Modifier.height(6.dp))
        Text("To move a single take, select it and drag it up or down, or use Track in its toolbar.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
    }
    if (merging) {
        val n = track.clips.size
        val targets = project.tracks.filter { it.id != track.id }.sortedBy { if (it.kind == track.kind) 0 else 1 }
        AlertDialog(
            onDismissRequest = { merging = false },
            title = { Text("Merge “${track.name}” into…") },
            text = {
                Column {
                    Text(
                        "Its $n ${if (n == 1) "take moves" else "takes move"} onto the track you pick, at the same times, on top of what is " +
                            "there: where they overlap, they are what you hear, and the older audio stays underneath. “${track.name}” is " +
                            "then removed; its volume, mute and solo are not carried over. You can undo this.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                        targets.forEach { t ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                                    merging = false; onDismiss()
                                    studio.edit { Edits.mergeTrack(it, track.id, t.id) }
                                    studio.say("${track.name} merged into ${t.name}")
                                }.padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(10.dp).background(Ink.track(t.color), CircleShape))
                                Spacer(Modifier.width(12.dp))
                                Text(t.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                Text("${t.clips.size} ${if (t.clips.size == 1) "clip" else "clips"}", style = MaterialTheme.typography.labelSmall, color = Ink.Dim)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { merging = false }) { Text("Cancel") } },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete “${track.name}”?") },
            text = { Text(if (track.clips.isEmpty()) "The track is empty." else "Its ${track.clips.size} clip(s) leave the timeline. You can undo this; the audio files stay in the project until you free up space.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDismiss(); studio.edit { Edits.deleteTrack(it, track.id) } }) { Text("Delete", color = Ink.Rec) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

// Slider is perceptual: the top half covers -12..+6 dB where mixing happens, the bottom half fades to silence.
private fun dbToSlider(db: Float): Float = when {
    db <= -60f -> 0f
    db < -12f -> (db + 60f) / 48f * 0.4f
    else -> 0.4f + (db + 12f) / 18f * 0.6f
}

private fun sliderToDb(v: Float): Float {
    val db = if (v < 0.4f) -60f + v / 0.4f * 48f else -12f + (v - 0.4f) / 0.6f * 18f
    val snapped = if (kotlin.math.abs(db) < 0.4f) 0f else db
    return if (v <= 0.005f) -60f else (snapped * 2).roundToInt() / 2f
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onChange(!checked) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

// ---------------------------------------------------------------------------- input & monitoring

@Composable
fun InputSheet(studio: Studio, input: InputStatus, output: OutputStatus, monitor: Boolean, onDismiss: () -> Unit) {
    val devicesVersion by studio.devicesVersion.collectAsState()
    val devices = remember(devicesVersion, input) { studio.engine.inputDevices() }
    val chosen = studio.settings.inputKey
    BoothSheet("Microphone", onDismiss) {
        if (input.error != null && !input.active) { Note(input.error, warn = true); Spacer(Modifier.height(10.dp)) }
        DeviceRow("Automatic", "Uses a USB microphone whenever one is connected", Icons.Rounded.Tune, chosen == null || devices.none { it.key == chosen }) { studio.selectInput(null) }
        for (d in devices) {
            val active = input.device?.key == d.key && input.active
            DeviceRow(d.name, if (active) "In use now" else if (d.isUsb) "USB" else null, if (d.isUsb) Icons.Rounded.Usb else Icons.Rounded.Mic, chosen == d.key) { studio.selectInput(d.key) }
        }
        Spacer(Modifier.height(10.dp))
        Note(
            if (input.active) {
                (if (input.unprocessed) "Capturing 48 kHz mono, saved as 24-bit WAV, using Android’s unprocessed input path — no noise suppression, gain control or effects are added."
                else if (input.voiceRecognitionPath) "Capturing 48 kHz mono, saved as 24-bit WAV. This device does not offer Android’s fully unprocessed input, so rec_booth uses the next cleanest path (no gain control or noise suppression) and adds nothing itself."
                else "Capturing 48 kHz mono, saved as 24-bit WAV. This device only offers the standard microphone path, which may include the manufacturer’s own processing. rec_booth adds nothing itself.") +
                    " Set your level on the microphone itself: aim for peaks around −12 dB and never the red CLIP."
            } else "rec_booth works with class-compliant USB microphones (most RØDE USB mics are). If yours does not appear, replug it and check the cable supports data.",
        )

        SectionLabel("Hear yourself")
        SwitchRow("Monitor through headphones", "Plays your microphone into the headphones while you record", monitor) { studio.setMonitor(it) }
        if (monitor && output.isSpeaker) {
            Note("Monitoring is paused because sound is coming from the phone speaker — it would feed back into the microphone. Plug in headphones.", warn = true)
        } else {
            Note("Software monitoring passes through Android, so your voice arrives a little late (typically 20–60 ms, more over Bluetooth). If your microphone has its own headphone jack with direct monitoring, plug in there and leave this switch off: that path has no delay at all.")
        }

        SectionLabel("Playback goes to")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (output.isSpeaker) Icons.AutoMirrored.Rounded.VolumeUp else Icons.Rounded.Headphones, null, tint = Ink.Dim, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(output.name.ifEmpty { "Phone speaker" }, style = MaterialTheme.typography.bodyLarge)
        }
        if (output.isSpeaker) { Spacer(Modifier.height(8.dp)); Note("The beat will play from the phone speaker and leak into your vocal recording. Use headphones for clean takes.", warn = true) }
        if (output.isBluetooth) { Spacer(Modifier.height(8.dp)); Note("Bluetooth adds a large, variable delay. rec_booth compensates using what the headphones report, but wired or USB headphones are more reliable for tight timing.", warn = true) }
    }
}

@Composable
private fun DeviceRow(title: String, subtitle: String?, icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) Ink.Raised else Color.Transparent).clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (selected) Ink.Accent else Ink.Dim, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }
        if (selected) Icon(Icons.Rounded.Check, "Selected", tint = Ink.Accent, modifier = Modifier.size(20.dp))
    }
}

// ---------------------------------------------------------------------------- export

@Composable
fun ExportSheet(studio: Studio, project: Project, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<ExportResult?>(null) }
    var saved by remember { mutableStateOf<String?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data
        val res = result
        if (r.resultCode == Activity.RESULT_OK && uri != null && res != null) {
            scope.launch { if (studio.saveTo(res, uri)) saved = "Saved “${res.displayName}”" }
        }
    }

    // REAPER project: a plain folder (.rpp + Media/) written into a folder picked once and offered again after
    var reaper by remember { mutableStateOf(false) }
    var folderDone by remember { mutableStateOf<FolderExport?>(null) }
    var tree by remember { mutableStateOf(studio.exportTree()) }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            if (studio.rememberExportTree(uri)) tree = uri
            else studio.say("Android would not let rec_booth keep this folder, so it will ask again next time")
            scope.launch { folderDone = studio.exportReaperFolder(uri) }
        }
    }
    fun pickFolder() {
        runCatching { treeLauncher.launch(tree?.let { app.booth.data.ExportFolders.root(it) }) }
            .onFailure { studio.alert.value = "No folder picker is available on this device. Use “ZIP file instead”." }
    }

    BoothSheet("Export", onDismiss) {
        val res = result
        val done = folderDone
        if (done != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).background(Ink.Good.copy(alpha = 0.16f), CircleShape), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Check, null, tint = Ink.Good) }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Saved folder “${done.name}”", style = MaterialTheme.typography.titleMedium)
                    Text("in ${done.where} · ${done.files} files · ${sizeText(done.bytes)}", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
                }
            }
            Spacer(Modifier.height(12.dp))
            Note("Inside: ${done.rpp} and a Media folder with every take. Copy or sync the whole “${done.name}” folder to the computer and open ${done.rpp} in REAPER. You can see it in the Files app.")
            Spacer(Modifier.height(10.dp))
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Done") }
            TextButton(onClick = { folderDone = null; reaper = false }) { Text("Export something else") }
        } else if (res == null && reaper) {
            Text("REAPER project", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Note("A folder with the .rpp and a Media folder holding every take, no ZIP. Keeps tracks, names, clip positions and edits, takes and comps, volume, mute/solo, tempo.")
            Spacer(Modifier.height(14.dp))
            val t = tree
            if (t != null) {
                Button(onClick = { scope.launch { folderDone = studio.exportReaperFolder(t) } }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(Icons.Rounded.SaveAlt, null); Spacer(Modifier.width(10.dp)); Text("Save into ${studio.exportTreeLabel(t)}")
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { pickFolder() }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Pick another folder…") }
            } else {
                Button(onClick = { pickFolder() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(Icons.Rounded.SaveAlt, null); Spacer(Modifier.width(10.dp)); Text("Pick a folder…")
                }
            }
            Spacer(Modifier.height(8.dp))
            Note("Pick a folder such as Music or Documents, or a folder your sync app watches. rec_booth makes a new project folder in it each time and never overwrites one. The folder is remembered for next time.")
            TextButton(onClick = { reaper = false; scope.launch { result = studio.export(ExportKind.REAPER) } }) { Text("ZIP file instead (to send or upload to Drive)") }
            TextButton(onClick = { reaper = false }) { Text("Back") }
        } else if (res == null) {
            Text("${project.tracks.size} track${if (project.tracks.size == 1) "" else "s"} · ${app.booth.model.formatTime(project.length, tenths = false)}", style = MaterialTheme.typography.bodyMedium, color = Ink.Dim)
            Spacer(Modifier.height(10.dp))
            SectionLabel("Keep working on it — multitrack")
            ExportOption(Icons.Rounded.Folder, "REAPER project", "A folder with the .rpp and every audio file, saved where you pick. Open the .rpp and carry on. Keeps tracks, names, clip positions and edits, takes, volume, mute/solo, tempo.") {
                reaper = true
            }
            ExportOption(Icons.Rounded.GraphicEq, "DAWproject", "Open interchange format for Bitwig, Studio One, Cubase 14… Same content as the REAPER export.") {
                scope.launch { result = studio.export(ExportKind.DAWPROJECT) }
            }
            ExportOption(Icons.Rounded.AudioFile, "Track stems", "One 24-bit WAV per track, all starting at 0:00 so they line up in any DAW. Edits baked in; volume and mute are not.") {
                scope.launch { result = studio.export(ExportKind.STEMS) }
            }
            SectionLabel("Listen or share — single file")
            ExportOption(Icons.Rounded.MusicNote, "Mix · WAV", "Stereo 24-bit, exactly what you hear.") { scope.launch { result = studio.export(ExportKind.MIX_WAV) } }
            ExportOption(Icons.Rounded.MusicNote, "Mix · M4A", "Small AAC file for sending to someone.") { scope.launch { result = studio.export(ExportKind.MIX_M4A) } }
            Spacer(Modifier.height(10.dp))
            Note("rec_booth has no effects, pan or automation, so there is nothing of that kind to lose in transfer. Vocals are exported exactly as recorded.")
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).background(Ink.Good.copy(alpha = 0.16f), CircleShape), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Check, null, tint = Ink.Good) }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(res.displayName, style = MaterialTheme.typography.titleMedium)
                    Text("${res.kind.title} · ${sizeText(res.file.length())} · ready", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
                }
            }
            res.note?.let { Spacer(Modifier.height(12.dp)); Note(it) }
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = res.kind.mime; putExtra(Intent.EXTRA_TITLE, res.displayName)
                    }
                    runCatching { saveLauncher.launch(intent) }.onFailure { studio.alert.value = "No file picker is available on this device." }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Icon(Icons.Rounded.SaveAlt, null); Spacer(Modifier.width(10.dp)); Text("Save to Drive or phone…") }
            Spacer(Modifier.height(10.dp))
            FilledTonalButton(
                onClick = {
                    runCatching {
                        val uri = FileProvider.getUriForFile(context, "app.booth.files", res.file)
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = res.kind.mime; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, res.displayName)
                            clipData = ClipData.newRawUri(res.displayName, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(send, "Send ${res.displayName}"))
                    }.onFailure { studio.alert.value = "Sharing is not available: ${it.message}" }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Icon(Icons.Rounded.Share, null); Spacer(Modifier.width(10.dp)); Text("Share…") }
            Spacer(Modifier.height(12.dp))
            saved?.let { Text(it, color = Ink.Good, style = MaterialTheme.typography.bodyMedium); Spacer(Modifier.height(8.dp)) }
            Note("“Save to…” opens Android’s file picker: choose Drive in its menu (☰) to upload, or any folder on the phone. “Share” lists Drive too, if the Drive app is installed.")
            TextButton(onClick = { result = null; saved = null }) { Text("Export something else") }
        }
    }
}

@Composable
private fun ExportOption(icon: ImageVector, title: String, body: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Ink.Raised).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Ink.Accent, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }
    }
}

fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    else -> "${bytes / 1024} KB"
}

// ---------------------------------------------------------------------------- settings & timing

@Composable
fun SettingsSheet(studio: Studio, input: InputStatus, output: OutputStatus, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val route = remember(input, output) { studio.routeKey() }
    var offset by remember(route) { mutableFloatStateOf(studio.settings.offsetMs(route)) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Calibration.Result?>(null) }
    var keepOn by remember { mutableStateOf(studio.settings.keepScreenOn) }
    var unused by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(Unit) { unused = studio.unusedAudioBytes() }
    var alignMode by remember { mutableStateOf(studio.settings.alignMode) }
    val lastBt by studio.lastBluetooth.collectAsState()
    var etudeLine by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        etudeLine = withContext(Dispatchers.IO) {
            val (n, ms) = studio.etudes.day(java.time.LocalDate.now())
            "Today: $n ${if (n == 1) "etude" else "etudes"}, ${ms / 60000} min"
        }
    }

    // Bluetooth can leave several hundred ms unreported; everything else stays within the old ±300 ms
    val limit = if (output.isBluetooth) 900f else 300f
    var measuredAt by remember(route) { mutableLongStateOf(studio.settings.calibratedAt(route)) }
    BoothSheet("Timing & settings", onDismiss) {
        SectionLabel("Vocal timing")
        Text("${input.device?.name ?: "Microphone"}  →  ${output.name.ifEmpty { "Phone speaker" }}", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(6.dp))
        Note("rec_booth lines each take up with the beat using the timing the audio hardware reports, so buffer delays are already cancelled. Hardware does not always report everything; this offset corrects what is left. It is remembered for this microphone + output pair and applies to new takes.")
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { offset = (offset - 1f).coerceAtLeast(-limit); studio.settings.setOffsetMs(route, offset) }) { Icon(Icons.Rounded.Remove, "1 ms earlier") }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("%+.0f ms".format(offset), style = TimeStyle.copy(fontSize = 26.sp))
                Text(if (offset < 0) "takes are placed earlier" else if (offset > 0) "takes are placed later" else "no extra shift", style = MaterialTheme.typography.labelSmall, color = Ink.Dim)
            }
            IconButton(onClick = { offset = (offset + 1f).coerceAtMost(limit); studio.settings.setOffsetMs(route, offset) }) { Icon(Icons.Rounded.Add, "1 ms later") }
        }
        Slider(value = offset, onValueChange = { offset = it.roundToInt().toFloat() }, onValueChangeFinished = { studio.settings.setOffsetMs(route, offset) }, valueRange = if (output.isBluetooth) -limit..limit else -150f..150f)
        if (measuredAt > 0) {
            val days = ((System.currentTimeMillis() - measuredAt) / 86_400_000L).coerceAtLeast(0)
            Text("Measured for this output " + (if (days == 0L) "today" else if (days == 1L) "1 day ago" else "$days days ago") + (if (output.isBluetooth && days > 7) " · worth repeating" else ""), style = MaterialTheme.typography.labelSmall, color = Ink.Dim)
        } else if (output.isBluetooth) Text("Not measured yet for ${output.name}", style = MaterialTheme.typography.labelSmall, color = Ink.Dim)
        Spacer(Modifier.height(6.dp))
        if (running) {
            Text("Playing test clicks and listening…", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            FilledTonalButton(onClick = {
                running = true; result = null
                scope.launch { result = studio.calibrate(); running = false }
            }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Measure automatically") }
            Spacer(Modifier.height(8.dp))
            Text("Hold one headphone cup against the microphone (or use the speaker), stay quiet, and tap. Bluetooth earbuds or AirPods: hold one earbud right against the microphone at the bottom of the phone, volume up; do this once for each pair. rec_booth plays 12 clicks for about 6 seconds and measures where they land.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
        }
        result?.let { r ->
            Spacer(Modifier.height(10.dp))
            if (r.ok) {
                val suggested = -r.residualMs.toFloat()
                Note("Measured: clicks landed %+.1f ms from where they should be (%d clicks, agreeing within %.1f ms). Suggested offset: %+.0f ms.".format(r.residualMs, r.detected, r.spreadMs, suggested))
                Spacer(Modifier.height(8.dp))
                Button(onClick = { offset = suggested.roundToInt().toFloat().coerceIn(-limit, limit); studio.settings.setOffsetMs(route, offset); measuredAt = System.currentTimeMillis(); studio.settings.setCalibratedAt(route, measuredAt); result = null; studio.say("Offset set to %+.0f ms".format(offset)) }) { Text("Use %+.0f ms".format(suggested)) }
            } else Note(r.message, warn = true)
        }
        Spacer(Modifier.height(6.dp))
        Text("Already recorded something that sits early or late? Select the clip and use the −10 ms / +10 ms buttons, or drag it.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)

        val project by studio.project.collectAsState()
        project?.let { p ->
            SectionLabel("Where takes overlap — this project")
            Note("Where a newer take starts or ends on top of older audio on the same track, the two blend over this time, inside the newer take's edges. 3 ms only stops clicks; 10 ms blends without blurring the first syllable. Every export uses the same crossfades.")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                CROSSFADE_CHOICES_MS.forEach { ms ->
                    FilterChip(
                        selected = p.crossfadeMs == ms, onClick = { studio.edit { it.copy(crossfadeMs = ms) } },
                        label = { Text("$ms ms") },
                    )
                }
            }
        }

        SectionLabel("Voice + music from another app, with headphones")
        PhoneAudioDelay(studio, route, output)

        SectionLabel("Loudspeakers and Bluetooth")
        Note("When the beat plays from a Bluetooth speaker, the microphone hears it too. rec_booth finds the beat in each take and lines the take up with it, also when the Bluetooth delay jumps or drifts during the take. The recording itself is never changed.")
        Spacer(Modifier.height(6.dp))
        Note("Bluetooth headphones or AirPods: the microphone cannot hear the beat, so the take is placed by the delay the phone reports through the take, plus the test above measured once for that pair.")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            for ((key, label) in listOf("bt" to "Bluetooth", "always" to "Any loudspeaker", "off" to "Off")) {
                FilterChip(selected = alignMode == key, onClick = { alignMode = key; studio.settings.alignMode = key }, label = { Text(label) })
            }
        }
        lastBt?.let { Spacer(Modifier.height(8.dp)); Text("Last take: $it", style = MaterialTheme.typography.bodySmall, color = Ink.Dim) }

        SectionLabel("Etudes")
        etudeLine?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        Note("Every recording session is noted on this phone only: the project name, when, how long, how many passes, and whether it was over Bluetooth. Never audio.")

        SectionLabel("Recording")
        SwitchRow("Keep screen on in the studio", null, keepOn) { keepOn = it; studio.settings.keepScreenOn = it }

        SectionLabel("Storage")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Unused recordings", style = MaterialTheme.typography.bodyLarge)
                Text(if (unused < 0) "…" else if (unused == 0L) "Nothing to clean up" else "${sizeText(unused)} from deleted takes — removing them clears undo history", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
            }
            OutlinedButton(onClick = { studio.deleteUnusedAudio(); unused = 0 }, enabled = unused > 0) { Text("Free up") }
        }

        SectionLabel("Good to know")
        Note(
            "• Recording and playback continue when you switch apps or lock the screen; a notification stays visible the whole time.\n" +
                "• A take always goes to the armed track (tap a vocal track to arm it). Where it overlaps older audio on that track, the newest clip is the one you hear; the older audio stays underneath, marked by a thin bar, and comes back if you trim, move or delete the newer clip.\n" +
                "• Tap that thin bar to select the take underneath (tap again to go deeper), then On top to hear it instead.\n" +
                "• Drag a selected take up or down to move it to another track; it lands on top there. To fold a whole track into another, open the track and use Merge into….\n" +
                "• Projects live in this app’s storage on the phone. Uninstalling rec_booth deletes them — export what you want to keep.\n" +
                "• USB microphones must be class-compliant (no driver needed). Android decides the final routing; the strip at the top always shows what is really in use.\n" +
                "• Imported beats are converted to 48 kHz WAV inside the project, so exports never depend on the original file.",
        )
        val context = LocalContext.current
        val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
        Spacer(Modifier.height(10.dp))
        Text("rec_booth ${version ?: ""}", style = MaterialTheme.typography.labelSmall, color = Ink.Faint)
    }
}

// ---------------------------------------------------------------------------- small dialogs

@Composable
fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value, onValueChange = { value = it.copy(text = it.text.take(60)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (value.text.isNotBlank()) onConfirm(value.text.trim()) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(value.text.trim()) }, enabled = value.text.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun TempoDialog(bpm: Double, onDismiss: () -> Unit, onConfirm: (Double) -> Unit) {
    var text by remember { mutableStateOf(bpmText(bpm)) }
    val taps = remember { ArrayList<Long>() }
    val parsed = text.replace(',', '.').toDoubleOrNull()?.takeIf { it in 30.0..300.0 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tempo") },
        text = {
            Column {
                Text("rec_booth does not stretch or snap audio to tempo. This value is written into exports so REAPER opens with the right grid.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it.take(6) }, singleLine = true, label = { Text("BPM") }, isError = parsed == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Box(
                        Modifier.size(64.dp).clip(CircleShape).background(Ink.Raised).border(1.dp, Ink.Line, CircleShape).clickable {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (taps.isNotEmpty() && now - taps.last() > 2500) taps.clear()
                            taps.add(now)
                            if (taps.size > 8) taps.removeAt(0)
                            if (taps.size >= 3) {
                                val avg = (taps.last() - taps.first()).toDouble() / (taps.size - 1)
                                text = bpmText(Math.round(60000.0 / avg * 2) / 2.0)
                            }
                        },
                        contentAlignment = Alignment.Center,
                    ) { Text("TAP", fontWeight = FontWeight.Bold, color = Ink.Accent) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { parsed?.let(onConfirm) }, enabled = parsed != null) { Text("Set") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


/**
 * The delay of the current output for Mic + Phone sessions where the microphone cannot hear the music: what is in
 * use (measured or assumed) and the click test that measures it (1.14).
 */
@Composable
private fun PhoneAudioDelay(studio: Studio, route: String, output: OutputStatus) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val cal by studio.capCal.collectAsState()
    var line by remember(route, cal) { mutableStateOf(studio.captureLagLine(route)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) studio.calibrateCapture(r.resultCode, data)?.let { studio.alert.value = it }
        else studio.say("Not measured: Android's dialog was cancelled")
    }
    Note("With headphones the microphone cannot hear the music, so the voice is placed by the delay of the output: how long after the phone-audio track holds a sound you hear it. With a loudspeaker this is measured from the music in every session and nothing needs doing.")
    Spacer(Modifier.height(6.dp))
    Text(output.name.ifEmpty { "Phone speaker" } + ": " + line, style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(8.dp))
    if (cal?.running == true) {
        Text("Playing test clicks and listening…", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        FilledTonalButton(onClick = {
            val problem = studio.capCalProblem()
            if (problem != null) studio.alert.value = problem
            else {
                val mpm = context.getSystemService(android.media.projection.MediaProjectionManager::class.java)
                val intent = if (android.os.Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                else mpm.createScreenCaptureIntent()
                runCatching { launcher.launch(intent) }.onFailure { studio.alert.value = "Android's capture dialog could not be opened: ${it.message}" }
            }
        }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Measure phone-audio delay") }
        Spacer(Modifier.height(8.dp))
        Text("Plug in or connect the headphones, volume up, hold one cup or earbud right against the microphone, stay quiet, and tap. Android asks to \"start recording or casting\": tap Start now; rec_booth records its own twelve clicks only. Once for each pair of headphones.", style = MaterialTheme.typography.bodySmall, color = Ink.Dim)
    }
    cal?.takeIf { !it.running }?.let { r ->
        Spacer(Modifier.height(10.dp))
        if (r.ok) Note("Measured: the microphone heard the clicks %.0f ms after the phone-audio track held them (%d clicks, agreeing within %.1f ms). Sessions on this output now use it.".format(r.lagMs, r.detected, r.spreadMs))
        else Note(r.message, warn = true)
    }
    if (studio.settings.captureLag(route).measured) {
        TextButton(onClick = { studio.settings.clearCaptureLag(route); studio.capCal.value = null; line = studio.captureLagLine(route) }) { Text("Forget the measured delay") }
    }
}

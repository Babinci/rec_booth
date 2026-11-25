package app.booth.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.booth.BoothApp
import app.booth.Studio
import app.booth.data.ProjectSummary
import app.booth.model.formatTime
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val studio: Studio get() = (application as BoothApp).studio

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(Ink.Bg.toArgb())
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        super.onCreate(savedInstanceState)
        setContent {
            BoothTheme {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides Ink.Text) { Root(studio) }
            }
        }
    }

    override fun onStart() { super.onStart(); studio.onForeground() }

    override fun onStop() {
        super.onStop()
        // Rotation is handled in-place (configChanges), so a real onStop means the user left the app.
        if (!isChangingConfigurations) studio.onBackground()
    }
}

@Composable
private fun Root(studio: Studio) {
    val project by studio.project.collectAsState()
    val alert by studio.alert.collectAsState()
    val busy by studio.busy.collectAsState()
    val toast by studio.toast.collectAsState()
    val selectedClip by studio.selectedClip.collectAsState()

    Box(Modifier.fillMaxSize().background(Ink.Bg)) {
        val p = project
        if (p == null) ProjectList(studio) else {
            StudioScreen(studio, p, onClose = { studio.closeProject() })
            BackHandler { if (studio.transport.value == app.booth.audio.Transport.RECORDING) studio.say("Stop the recording first") else studio.closeProject() }
        }

        toast?.let { t ->
            LaunchedEffect(t.id) { delay(if (t.action != null) 10_000 else 3200); if (studio.toast.value?.id == t.id) studio.toast.value = null }
            // above the transport bar, and above the clip toolbar when a clip is selected so its buttons stay usable
            val lift = if (p != null && selectedClip != null) 184.dp else 108.dp
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 16.dp, end = 16.dp, bottom = lift), contentAlignment = Alignment.BottomCenter) {
                Snackbar(
                    containerColor = Ink.Raised, contentColor = Ink.Text, modifier = Modifier.widthIn(max = 480.dp),
                    action = t.action?.let { label -> { TextButton(onClick = { studio.toast.value = null; t.onAction?.invoke() }) { Text(label) } } },
                ) { Text(t.text) }
            }
        }
    }

    alert?.let { text ->
        AlertDialog(
            onDismissRequest = { studio.alert.value = null },
            text = { Text(text) },
            confirmButton = { TextButton(onClick = { studio.alert.value = null }) { Text("OK") } },
        )
    }
    busy?.let { b ->
        Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
            Column(Modifier.clip(RoundedCornerShape(20.dp)).background(Ink.Raised).padding(22.dp).widthIn(min = 260.dp)) {
                Text(b.label, style = MaterialTheme.typography.titleMedium, color = Ink.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(progress = { b.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${(b.progress.coerceIn(0f, 1f) * 100).toInt()}%", style = TimeStyle, color = Ink.Dim, modifier = Modifier.weight(1f))
                    if (b.cancellable) TextButton(onClick = { studio.cancelBusy() }) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun ProjectList(studio: Studio) {
    val projects by studio.projects.collectAsState()
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<ProjectSummary?>(null) }
    var deleting by remember { mutableStateOf<ProjectSummary?>(null) }
    LaunchedEffect(Unit) { studio.refreshProjects() }

    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 18.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("rec_booth", style = MaterialTheme.typography.headlineMedium, color = Ink.Text)
                    Text(if (projects.isEmpty()) "Record vocals over a beat" else "${projects.size} project${if (projects.size == 1) "" else "s"} on this phone",
                        style = MaterialTheme.typography.bodyMedium, color = Ink.Dim)
                }
            }
            if (projects.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(72.dp).background(Ink.Surface, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.GraphicEq, null, tint = Ink.Accent, modifier = Modifier.size(34.dp))
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("No projects yet", style = MaterialTheme.typography.titleLarge, color = Ink.Text)
                    Spacer(Modifier.height(6.dp))
                    Text("Start one, drop in a beat, and record. The take keeps running while you read your lyrics in another app.",
                        style = MaterialTheme.typography.bodyMedium, color = Ink.Dim, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Spacer(Modifier.height(90.dp))
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 300.dp), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(projects, key = { it.id }) { p ->
                        ProjectCard(p, onOpen = {
                            if (p.newerApp) studio.alert.value = "“${p.name}” was saved by a newer version of rec_booth. Install the newer rec_booth to open and edit it. Nothing in it has been changed."
                            else if (!studio.openProject(p.id)) studio.alert.value = "This project could not be opened."
                        }, onRename = { if (!p.newerApp) renaming = p }, onDelete = { deleting = p })
                    }
                }
            }
        }
        ExtendedFloatingActionButton(
            onClick = { creating = true }, containerColor = Ink.Accent, contentColor = androidx.compose.ui.graphics.Color(0xFF231A00),
            icon = { Icon(Icons.Rounded.Add, null) }, text = { Text("New project") },
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
        )
    }

    if (creating) {
        val suggestion = remember { "Session " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date()) }
        NameDialog("New project", suggestion, "Create", onDismiss = { creating = false }) { name ->
            creating = false
            studio.openProject(studio.createProject(name))
        }
    }
    renaming?.let { p -> NameDialog("Rename project", p.name, "Rename", onDismiss = { renaming = null }) { n -> studio.renameProject(p.id, n); renaming = null } }
    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete “${p.name}”?") },
            text = { Text("The project and all of its recordings (${sizeText(p.bytes)}) are removed from this phone. This cannot be undone.") },
            confirmButton = { TextButton(onClick = { studio.deleteProject(p.id); deleting = null }) { Text("Delete", color = Ink.Rec) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ProjectCard(p: ProjectSummary, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.Surface).clickable(onClick = onOpen).padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(p.name, style = MaterialTheme.typography.titleMedium, color = Ink.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val date = remember(p.modifiedAt) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(p.modifiedAt)) }
            if (p.newerApp) Text("Saved by a newer rec_booth · update to open", style = MaterialTheme.typography.bodySmall, color = Ink.Warn, maxLines = 1)
            else Text(
                if (p.trackCount == 0) "Empty · $date"
                else "${formatTime(p.lengthFrames, tenths = false)} · ${p.trackCount} track${if (p.trackCount == 1) "" else "s"} · ${sizeText(p.bytes)}",
                style = MaterialTheme.typography.bodySmall, color = Ink.Dim, maxLines = 1,
            )
            if (p.trackCount != 0) Text(date, style = MaterialTheme.typography.labelSmall, color = Ink.Faint)
        }
        Spacer(Modifier.width(8.dp))
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Project options", tint = Ink.Dim) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

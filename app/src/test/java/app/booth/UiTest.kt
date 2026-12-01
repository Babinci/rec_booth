package app.booth

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import app.booth.audio.CaptureWatch
import app.booth.audio.Transport
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.CompRange
import app.booth.model.Layers
import app.booth.model.LoopRegion
import app.booth.model.LoopSnap
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import app.booth.model.newId
import app.booth.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlinx.coroutines.asCoroutineDispatcher
import kotlin.math.PI
import kotlin.math.sin

/**
 * The real app on a simulated Android 14 phone (Robolectric), driven by touch like a user would: open an old-style
 * project where takes were spread over several tracks, and consolidate it. Screenshots go to -Dbooth.shots=DIR.
 *
 * Portrait, 411 × 891 dp at 3× (a typical large phone). Rows are 76 dp, the ruler 30 dp, the timeline fits the project.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xxhdpi")
class UiTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<BoothApp>()
    private val studio get() = app.studio
    private val d = 3f
    private val shots = System.getProperty("booth.shots")?.let { File(it).also { f -> f.mkdirs() } }

    /** Screenshot of every window (the app, sheets, dialogs, menus), drawn in software the way the phone would. */
    private fun shot(name: String) {
        // Draw even without screenshots: under Robolectric nothing else runs the draw pass, and the timeline learns
        // its width (and fits itself to the project) while drawing. Without this the test only passed with shots on.
        val dir = shots
        rule.waitForIdle()
        rule.runOnIdle {
            val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            @Suppress("UNCHECKED_CAST")
            val roots = (global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>)
                .filter { it.isShown && it.width > 0 }
            val main = roots.first()
            val bmp = Bitmap.createBitmap(main.width, main.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            for (v in roots) {
                val lp = v.layoutParams as? WindowManager.LayoutParams
                var x = lp?.x?.toFloat() ?: 0f
                var y = lp?.y?.toFloat() ?: 0f
                if (v !== main && lp != null && (lp.gravity and Gravity.CENTER) == Gravity.CENTER) {
                    x = (main.width - v.width) / 2f; y = (main.height - v.height) / 2f
                }
                if (v !== main && lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) canvas.drawColor(android.graphics.Color.argb((lp.dimAmount * 255).toInt(), 0, 0, 0))
                canvas.save(); canvas.translate(x, y); v.draw(canvas); canvas.restore()
            }
            if (dir != null) File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun tone(file: File, seconds: Double, freq: Double, amp: Float) {
        val n = (seconds * SAMPLE_RATE).toInt()
        val x = FloatArray(n) { (amp * sin(2 * PI * freq * it / SAMPLE_RATE) * (0.6 + 0.4 * sin(2 * PI * 1.7 * it / SAMPLE_RATE))).toFloat() }
        WavWriter(file, SAMPLE_RATE, 1, 24).use { it.write(x, 0, n) }
    }

    private fun take(dir: File, name: String, startSec: Double, seconds: Double, freq: Double): Clip {
        val file = "$name.wav"
        tone(File(dir, file), seconds, freq, 0.5f)
        val n = (seconds * SAMPLE_RATE).toLong()
        return Clip(newId(), file, name, (startSec * SAMPLE_RATE).toLong(), 0, n, n, 1)
    }

    /** Like a project from an older version: the old app put each take recorded over another on a new track. Plus spare tracks. */
    private fun oldStyleProject(): Project {
        val root = File(app.getExternalFilesDir(null) ?: app.filesDir, "projects")
        val store = ProjectStore(root)
        var p = store.create("Demo session")
        val audio = store.audioDir(p.id)
        val ids = HashMap<String, String>()
        for (name in listOf("Beat", "Vocal 5", "Vocal 7", "Vocal 8") + (9..16).map { "Vocal $it" }) {
            val (np, t) = Edits.addTrack(p, name, if (name == "Beat") TrackKind.BEAT else TrackKind.VOCAL, arm = name == "Vocal 5")
            p = np; ids[name] = t.id
        }
        p = Edits.addClip(p, ids["Beat"]!!, take(audio, "beat", 0.0, 20.0, 82.0))
        p = Edits.addClip(p, ids["Vocal 5"]!!, take(audio, "Take 15", 2.0, 8.0, 220.0))
        p = Edits.addClip(p, ids["Vocal 7"]!!, take(audio, "Take 16", 5.0, 3.0, 330.0))
        p = Edits.addClip(p, ids["Vocal 8"]!!, take(audio, "Take 17", 12.0, 4.0, 262.0))
        store.save(p)
        return p
    }

    // timeline geometry (canvas pixels): fitted to the 20 s project, 10 dp padding at the left
    private var width = 0f
    private val pxPerSec get() = (width - 2 * 10 * d) / (20f * 1.04f)
    private fun x(sec: Double) = (sec * pxPerSec).toFloat() + 10 * d
    private fun y(row: Int, frac: Float = 0.5f) = (30 + row * 76 + 76 * frac) * d

    private fun project() = studio.project.value!!
    private fun clipsOf(track: String) = project().tracks.first { it.name == track }.clips.map { it.name }
    private fun trackOf(clip: String) = project().tracks.first { t -> t.clips.any { it.name == clip } }.name
    private fun selected() = project().findClip(studio.selectedClip.value)?.second?.name

    @Test
    fun consolidateTakesOntoOneTrack() {
        val p0 = oldStyleProject()
        ActivityScenario.launch(MainActivity::class.java).use {
            studio.refreshProjects()
            rule.waitUntil(10_000) { studio.projects.value.isNotEmpty() }
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            val timeline = rule.onNodeWithContentDescription("Timeline")
            width = timeline.fetchSemanticsNode().size.width.toFloat()
            rule.waitForIdle()
            shot("01-opened")

            // 1. tap Take 16 (Vocal 7, row 2) to select it, then drag it up one row onto Vocal 5
            timeline.performTouchInput { click(Offset(x(6.5), y(2))) }
            rule.waitForIdle()
            assertEquals("Take 16", selected())
            assertEquals("tapping a vocal track arms it", "Vocal 7", project().track(project().armedTrackId)?.name)
            timeline.performTouchInput {
                down(Offset(x(6.5), y(2)))
                for (i in 1..10) moveTo(Offset(x(6.5), y(2) - i * 7.6f * d))
                up()
            }
            rule.waitForIdle()
            assertEquals("Vocal 5", trackOf("Take 16"))
            assertEquals(listOf("Take 15", "Take 16"), clipsOf("Vocal 5"))
            assertEquals("not moved in time", 5L * SAMPLE_RATE, project().findClip(studio.selectedClip.value)!!.second.start)
            shot("02-dragged-up")

            // 2. one drag is one undo step
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            assertEquals("Vocal 7", trackOf("Take 16"))
            rule.onNodeWithContentDescription("Redo").performClick()
            rule.waitForIdle()
            assertEquals("Vocal 5", trackOf("Take 16"))

            // 3. the thin bar on Take 16 selects Take 15 underneath; On top makes it the one heard
            timeline.performTouchInput { click(Offset(x(6.5), y(1, 0.9f))) }
            rule.waitForIdle()
            assertEquals("Take 15", selected())
            shot("03-selected-underneath")
            rule.onNodeWithText("On top").performClick()
            rule.waitForIdle()
            assertEquals(listOf("Take 16", "Take 15"), clipsOf("Vocal 5"))
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            assertEquals(listOf("Take 15", "Take 16"), clipsOf("Vocal 5"))

            // 4. Take 17 (Vocal 8, row 3): select, Track ▸ move up
            timeline.performTouchInput { click(Offset(x(14.0), y(3))) }
            rule.waitForIdle()
            assertEquals("Take 17", selected())
            rule.onNode(hasText("Track") and hasAnySibling(hasText("Copy"))).performClick()
            rule.waitForIdle()
            shot("04-track-menu")
            rule.onNodeWithText("Move to Vocal 7 (above)").performClick()
            rule.waitForIdle()
            assertEquals("Vocal 7", trackOf("Take 17"))

            // 5. merge Vocal 7 into Vocal 5 from the track sheet
            rule.onNodeWithText("Vocal 7", useUnmergedTree = true).performClick() // the name, not the middle of the header (that is the S button)
            rule.waitForIdle()
            shot("05a-track-sheet")
            rule.onNodeWithText("Merge into…").performClick()
            rule.waitForIdle()
            shot("05-merge-dialog")
            rule.onNode(hasText("Vocal 5") and hasAnyAncestor(isDialog())).performClick()
            rule.waitForIdle()
            assertTrue(project().tracks.none { it.name == "Vocal 7" })
            assertEquals(listOf("Take 15", "Take 16", "Take 17"), clipsOf("Vocal 5"))
            assertEquals("Vocal 8 was armed by tapping Take 17 there, and stays armed", "Vocal 8", project().track(project().armedTrackId)?.name)
            shot("06-merged")

            // 6. crossfade length: Timing & settings
            rule.onNodeWithContentDescription("More").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Timing & settings").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("25 ms").performClick()
            rule.waitForIdle()
            assertEquals(25, project().crossfadeMs)
            shot("07-settings")
            androidx.test.espresso.Espresso.pressBack()
            rule.waitForIdle()

            // 7. drag a take to the bottom edge and hold: the tracks scroll and it lands on a track that was off screen
            timeline.performTouchInput { click(Offset(x(14.0), y(1))) }
            rule.waitForIdle()
            assertEquals("Take 17", selected())
            val h = timeline.fetchSemanticsNode().size.height.toFloat()
            val visibleRows = ((h / d - 30) / 76).toInt()
            timeline.performTouchInput {
                down(Offset(x(14.0), y(1)))
                for (i in 1..20) moveTo(Offset(x(14.0), y(1) + (h - 8 * d - y(1)) * i / 20f))
                advanceEventTime(1500)
                moveBy(Offset(0f, 1f))
            }
            rule.waitForIdle()
            shot("08a-holding-at-the-edge")
            rule.onAllNodesWithText("Split").assertCountEquals(0) // the clip toolbar steps aside while dragging
            timeline.performTouchInput { up() }
            rule.waitForIdle()
            rule.onAllNodesWithText("Split").assertCountEquals(1)
            val row = project().tracks.indexOfFirst { t -> t.clips.any { it.name == "Take 17" } }
            assertTrue("landed on row $row, $visibleRows rows fit on screen", row >= visibleRows)
            shot("08-dragged-past-the-edge")

            // everything was saved
            val store = ProjectStore(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects"))
            rule.waitUntil(5_000) { store.load(p0.id)?.let { it.tracks == project().tracks && it.crossfadeMs == 25 } == true }
        }
    }

    // ---------------------------------------------------------------------------------------- 1.3: loop

    /** Vocal 5 holds Take 15 (2–10 s) with Take 16 (5–8 s) recorded over it. */
    private fun twoTakesProject(): Project {
        var p = oldStyleProject()
        val v5 = p.tracks.first { it.name == "Vocal 5" }.id
        val t16 = p.tracks.first { it.name == "Vocal 7" }.clips.first()
        p = Edits.moveClipToTrack(p, t16.id, v5, t16.start)
        ProjectStore(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects")).save(p)
        return p
    }

    private fun heard(p: Project?, track: String, sec: Double) =
        p!!.tracks.first { it.name == track }.clips.lastOrNull { (sec * SAMPLE_RATE).toLong() in it.start until it.end }?.name

    @Test
    fun chooseATakeByEar() {
        val p0 = twoTakesProject()
        val json = File(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects"), "${p0.id}/project.json")
        ActivityScenario.launch(MainActivity::class.java).use {
            studio.refreshProjects()
            rule.waitUntil(10_000) { studio.projects.value.isNotEmpty() }
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            val timeline = rule.onNodeWithContentDescription("Timeline")
            width = timeline.fetchSemanticsNode().size.width.toFloat()
            shot("t01-opened")
            assertEquals("Take 16", heard(project(), "Vocal 5", 6.0))

            // 1. select Take 16: the clip tools offer its takes; the playhead (0:00) is outside, so the list is at 0:05
            timeline.performTouchInput { click(Offset(x(6.5), y(1))) }
            rule.waitForIdle()
            assertEquals("Take 16", selected())
            rule.onNodeWithText("Takes (2)").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Takes at 0:05.0").assertExists()
            val c = studio.takeChoice.value!!
            assertEquals(5L * SAMPLE_RATE, c.anchor)
            assertEquals("Listen repeats the stretch both takes cover", LoopRegion(5L * SAMPLE_RATE, 8L * SAMPLE_RATE), c.window)
            shot("t02-takes")
            val savedBefore = json.readText()
            val historyBefore = studio.historyState.value

            // 2. Listen to the older take: it plays on top, round the phrase; nothing is saved or undoable.
            // While playing, the playhead animates every frame, so the test clock is stepped by hand.
            rule.mainClock.autoAdvance = false
            rule.onAllNodesWithText("Listen")[0].performClick()
            frames()
            assertEquals("Take 15", project().findClip(studio.takeChoice.value?.listening)?.second?.name)
            assertEquals(Transport.PLAYING, studio.transport.value)
            assertEquals(c.window, studio.engine.loop)
            assertEquals("Take 15", heard(studio.playbackSnapshot(), "Vocal 5", 6.0))
            assertEquals("the project itself is untouched", "Take 16", heard(project(), "Vocal 5", 6.0))
            shot("t03-listening")
            // A/B: the other take starts the phrase again
            rule.onAllNodesWithText("Listen")[0].performClick()
            frames()
            assertEquals("Take 16", heard(studio.playbackSnapshot(), "Vocal 5", 6.0))
            assertEquals(savedBefore, json.readText())
            assertEquals(historyBefore, studio.historyState.value)

            // 3. Use the older take: one undo step, the list stays open and says which is in use
            rule.onNodeWithText("Use").performClick()
            frames()
            assertEquals("Take 15", heard(project(), "Vocal 5", 6.0))
            assertEquals(true, studio.historyState.value.first)
            rule.onNodeWithText("In use").assertExists()
            shot("t04-used")

            // 4. Done: playback goes back to how it was (stopped at 0:00, no loop)
            rule.onNodeWithText("Done").performClick()
            frames()
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertEquals(null, studio.takeChoice.value)
            assertEquals(Transport.STOPPED, studio.transport.value)
            assertEquals(0L, studio.engine.position())
            assertEquals(null, studio.engine.loop)
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            assertEquals("Take 16", heard(project(), "Vocal 5", 6.0))
            rule.onNodeWithContentDescription("Redo").performClick()
            rule.waitForIdle()
            assertEquals("Take 15", heard(project(), "Vocal 5", 6.0))

            // 5. from the track sheet, at the playhead; Stop while listening stays stopped, Done puts the playhead back
            studio.seek(7L * SAMPLE_RATE)
            studio.selectedClip.value = null
            rule.onNodeWithText("Vocal 5", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Takes at playhead (2)").performClick()
            rule.waitForIdle()
            assertEquals(7L * SAMPLE_RATE, studio.takeChoice.value?.anchor)
            rule.mainClock.autoAdvance = false
            rule.onAllNodesWithText("Listen")[1].performClick()
            frames()
            assertEquals(Transport.PLAYING, studio.transport.value)
            rule.runOnIdle { studio.stop() }
            frames()
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertEquals(null, studio.takeChoice.value?.listening)
            rule.onNodeWithText("Done").performClick()
            rule.waitForIdle()
            assertEquals(Transport.STOPPED, studio.transport.value)
            assertEquals(7L * SAMPLE_RATE, studio.engine.position())

            // 6. a clip with nothing under it offers no takes
            timeline.performTouchInput { click(Offset(x(14.0), y(3))) }
            rule.waitForIdle()
            assertEquals("Take 17", selected())
            rule.onAllNodesWithText("Takes (2)").assertCountEquals(0)
        }
    }

    // ---------------------------------------------------------------------------------------- 1.6: comp

    private fun comp(track: String = "Vocal 5") = project().tracks.first { it.name == track }.comp
    private fun nearRange(a: Double, b: Double, id: String, r: CompRange?) {
        assertEquals(id, r?.clipId)
        near(a, r!!.start); near(b, r.endExclusive)
    }

    @Test
    fun swipeAPhraseIntoTheComp() {
        val p0 = twoTakesProject()
        val root = File(app.getExternalFilesDir(null) ?: app.filesDir, "projects")
        ActivityScenario.launch(MainActivity::class.java).use {
            studio.refreshProjects()
            rule.waitUntil(10_000) { studio.projects.value.isNotEmpty() }
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            width = rule.onNodeWithContentDescription("Timeline").fetchSemanticsNode().size.width.toFloat()
            shot("c00-studio")
            val t15 = project().findClip(project().tracks.first { it.name == "Vocal 5" }.clips.first { it.name == "Take 15" }.id)!!.second.id
            val armed = project().armedTrackId

            // 1. track sheet → Edit comp: the track's takes as lanes, on the timeline's own scale
            rule.onNodeWithText("Vocal 5", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Edit comp (choose phrase by phrase)").performScrollTo().performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Edit comp · Vocal 5").assertExists()
            rule.onNodeWithTag("lane-Take 15").assertExists()
            rule.onNodeWithTag("lane-Take 16").assertExists()
            shot("c01-editor")

            // 2. swipe 5.5 → 7.5 s along Take 15 (under Take 16): on lift, that phrase is heard from Take 15, one undo step
            val lane15 = rule.onNodeWithTag("lane-Take 15")
            val lane16 = rule.onNodeWithTag("lane-Take 16")
            val undoBefore = studio.historyState.value
            lane15.performTouchInput { swipe(Offset(x(5.5), centerY), Offset(x(7.5), centerY), 400) }
            rule.waitForIdle()
            nearRange(5.5, 7.5, t15, comp().single())
            assertEquals("Take 16", heardComp(5.2)); assertEquals("Take 15", heardComp(6.5)); assertEquals("Take 16", heardComp(7.8))
            assertEquals("the engine plays it too", "Take 15", studio.playbackSnapshot()!!.tracks.first { it.name == "Vocal 5" }.let { t ->
                Layers.heardAt(t.clips, (6.5 * SAMPLE_RATE).toLong(), t.comp)?.name })
            shot("c02-swiped")

            // 3. right to left on Take 16, starting where it has no audio (4 s): only its own audio, 5–6 s, is chosen
            lane16.performTouchInput { swipe(Offset(x(6.0), centerY), Offset(x(4.0), centerY), 400) }
            rule.waitForIdle()
            assertEquals(2, comp().size)
            assertEquals("Take 16", comp()[0].let { r -> project().findClip(r.clipId)!!.second.name }); near(5.0, comp()[0].start); near(6.0, comp()[0].endExclusive)
            nearRange(6.0, 7.5, t15, comp()[1])

            // 4. a second finger abandons the swipe (and zooms); a vertical drag scrolls; neither changes the comp or arms
            val before = project()
            lane15.performTouchInput {
                down(0, Offset(x(8.0), centerY)); moveTo(0, Offset(x(8.6), centerY)); moveTo(0, Offset(x(9.2), centerY))
                down(1, Offset(x(9.5), centerY)); moveTo(1, Offset(x(9.9), centerY)); up(1); up(0)
            }
            rule.waitForIdle()
            assertEquals(before, project())
            lane15.performTouchInput { swipe(Offset(x(8.0), top + 4f), Offset(x(8.0), bottom - 2f), 300) }
            rule.waitForIdle()
            assertEquals(before, project())
            assertEquals(armed, project().armedTrackId)

            // 5. the same without swiping: select a lane, mark a range, Use marked range
            lane16.performTouchInput { click(Offset(x(7.0), centerY)) }
            rule.waitForIdle()
            rule.runOnIdle { studio.edit { Edits.setLoop(it, (7.2 * SAMPLE_RATE).toLong(), (9.0 * SAMPLE_RATE).toLong()) } }
            rule.onNodeWithText("Use marked range from Take 16").performClick()
            rule.waitForIdle()
            nearRange(7.2, 8.0, comp().last().clipId, comp().last())
            assertEquals("Take 16", heardComp(7.5))
            shot("c03-marked")

            // 6. undo walks back through the choices, redo forward
            rule.onNodeWithContentDescription("Undo").performClick(); rule.waitForIdle()
            assertEquals(2, comp().size) // (the loop came with that edit's step too: the loop was its own step)
            rule.onNodeWithContentDescription("Redo").performClick(); rule.waitForIdle()
            assertEquals("Take 16", heardComp(7.5))
            assertTrue(studio.historyState.value != undoBefore)

            // 7. saved: reopened from disk it is the same comp
            rule.waitUntil(5_000) { ProjectStore(root).load(p0.id)?.tracks == project().tracks }
            val saved = project().tracks.first { it.name == "Vocal 5" }.comp

            // 8. Done: back to the studio, which draws what is heard
            rule.onNodeWithText("Done").performClick()
            rule.waitForIdle()
            rule.onNodeWithContentDescription("Timeline").assertExists()
            assertEquals(null, studio.compTrack.value)
            shot("c04-back")
            rule.runOnIdle { studio.closeProject() }
            rule.waitForIdle()
            rule.runOnIdle { assertTrue(studio.openProject(p0.id)) }
            assertEquals(saved, comp())
        }
    }

    private fun heardComp(sec: Double) = project().tracks.first { it.name == "Vocal 5" }.let { t -> Layers.heardAt(t.clips, (sec * SAMPLE_RATE).toLong(), t.comp)?.name }

    private fun frames(n: Int = 5) { repeat(n) { rule.mainClock.advanceTimeByFrame() } }

    private fun loop() = project().loopRegion
    private fun near(sec: Double, frame: Long?) = assertEquals(sec, (frame ?: -1L).toDouble() / SAMPLE_RATE, 0.02)
    private val ruler get() = 15 * d

    @Test
    fun markAPhraseOnTheRulerAndRepeatIt() {
        val p0 = oldStyleProject()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            studio.refreshProjects()
            rule.waitUntil(10_000) { studio.projects.value.isNotEmpty() }
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            val timeline = rule.onNodeWithContentDescription("Timeline")
            width = timeline.fetchSemanticsNode().size.width.toFloat()
            shot("l01-opened")

            // with no loop, the ruler still scrubs
            timeline.performTouchInput { down(Offset(x(3.0), ruler)); for (i in 1..6) moveTo(Offset(x(3.0 + i), ruler)); up() }
            rule.waitForIdle()
            near(9.0, studio.engine.position())
            assertEquals(null, loop())

            // 1. the Loop button with no loop opens the editor; Mark on ruler, then drag right to left
            rule.onNodeWithContentDescription("Loop").performClick()
            rule.waitForIdle()
            shot("l02-sheet-empty")
            rule.onNodeWithText("Mark on ruler").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Drag across the ruler").assertExists()
            timeline.performTouchInput { down(Offset(x(8.0), ruler)); for (i in 1..8) moveTo(Offset(x(8.0 - i * 0.5), ruler)); up() }
            rule.waitForIdle()
            near(4.0, loop()?.start); near(8.0, loop()?.endExclusive)
            assertTrue("drawing a loop switches it on", project().loopEnabled)
            assertEquals("the scrub position is untouched by drawing", 9.0, studio.engine.position().toDouble() / SAMPLE_RATE, 0.02)
            shot("l03-drawn")

            // 2. drag the end edge; one release is one undo step
            timeline.performTouchInput { down(Offset(x(8.0) + 6 * d, ruler)); for (i in 1..8) moveTo(Offset(x(8.0 + i * 0.25), ruler)); up() }
            rule.waitForIdle()
            near(4.0, loop()?.start); near(10.0, loop()?.endExclusive)
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            near(8.0, loop()?.endExclusive)
            assertTrue("undo keeps the loop switched on", project().loopEnabled)
            rule.onNodeWithContentDescription("Redo").performClick()
            rule.waitForIdle()
            near(10.0, loop()?.endExclusive)

            // 3. bar snap at a fractional tempo (from the editor), then drag the start edge
            studio.edit { it.copy(bpm = 92.5) }
            rule.onNodeWithContentDescription("More").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Edit loop…").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Bar").performClick()
            rule.waitForIdle()
            assertEquals(LoopSnap.BAR, project().loopSnap)
            shot("l04-sheet-bar-snap")
            androidx.test.espresso.Espresso.pressBack()
            rule.waitUntil(5_000) { rule.onAllNodesWithText("Snap on the ruler".uppercase()).fetchSemanticsNodes().isEmpty() }
            rule.waitForIdle()
            timeline.performTouchInput { down(Offset(x(4.0) - 6 * d, ruler)); for (i in 1..12) moveTo(Offset(x(4.0) - 6 * d - i * 0.1f * pxPerSec, ruler)); up() }
            rule.waitForIdle()
            val bar = SAMPLE_RATE * 60.0 * 4 / 92.5 // 2.594… s
            assertEquals("snapped to bar 1 (2.595 s)", Edits.gridLine(1, 92.5, 4), loop()?.start)
            near(10.0, loop()?.endExclusive)
            assertTrue(bar > 0)

            // 4. Use selected clip: exactly the trimmed clip's bounds
            val t17 = project().tracks.flatMap { it.clips }.first { it.name == "Take 17" }
            studio.edit { Edits.trimStart(it, t17.id, (12.5 * SAMPLE_RATE).toLong() + 17) }
            rule.onNodeWithText("Done").performClick()
            rule.waitForIdle()
            timeline.performTouchInput { click(Offset(x(14.0), y(3))) }
            rule.waitForIdle()
            assertEquals("Take 17", selected())
            rule.onNodeWithContentDescription("Loop").performTouchInput { longClick() }
            rule.waitForIdle()
            rule.onNodeWithText("Use selected clip").performClick()
            rule.waitForIdle()
            val c = project().findClip(studio.selectedClip.value)!!.second
            assertEquals(c.start, loop()?.start); assertEquals(c.end, loop()?.endExclusive)
            assertEquals((12.5 * SAMPLE_RATE).toLong() + 17, loop()?.start)
            shot("l05-from-clip")

            // 5. typed times are exact to the frame, and an impossible one says why
            rule.onNodeWithText("Start", useUnmergedTree = true).assertExists()
            androidx.test.espresso.Espresso.pressBack()
            rule.waitForIdle()
            assertEquals(null, studio.setLoop(684_000, 912_000)) // 0:14.250 to 0:19.000
            assertEquals("A loop must be at least 20 ms long", studio.setLoop(684_000, 684_500))
            assertTrue(studio.setLoop(0, 60 * SAMPLE_RATE.toLong())!!.startsWith("The end is after the song ends"))
            assertEquals(684_000L, loop()?.start)

            // 6. tap toggles; the range stays when it is off, and the ruler scrubs again outside edit mode
            rule.onNodeWithContentDescription("Loop").performClick()
            rule.waitForIdle()
            assertEquals(false, project().loopEnabled)
            assertEquals(684_000L, loop()?.start)
            shot("l06-off")
            timeline.performTouchInput { down(Offset(x(2.0), ruler)); for (i in 1..4) moveTo(Offset(x(2.0 + i), ruler)); up() }
            rule.waitForIdle()
            near(6.0, studio.engine.position())
            assertEquals(684_000L, loop()?.start)
            // a pinch zooms as before (and does not touch the loop)
            val before = loop()
            timeline.performTouchInput { pinch(Offset(x(8.0), y(1)), Offset(x(9.0), y(1)), Offset(x(6.0), y(1)), Offset(x(11.0), y(1))) }
            rule.waitForIdle()
            assertEquals(before, loop())
            rule.onNodeWithContentDescription("Loop").performClick()
            rule.waitForIdle()
            assertTrue(project().loopEnabled)

            // 7. shortening the song past the loop end pulls it in, in the same undo step
            val beat = project().tracks.first { it.name == "Beat" }.clips.first()
            val vocals = project().tracks.flatMap { it.clips }.filter { it.id != beat.id }
            studio.edit { p -> vocals.fold(Edits.trimEnd(p, beat.id, 17L * SAMPLE_RATE)) { q, v -> Edits.deleteClip(q, v.id) } }
            assertEquals(17L * SAMPLE_RATE, loop()?.endExclusive) // song now ends at 0:17
            assertTrue(project().loopEnabled)
            studio.edit { Edits.trimEnd(it, beat.id, 10L * SAMPLE_RATE) } // now it ends before the loop starts
            assertEquals(null, loop())
            assertEquals(false, project().loopEnabled)
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            assertEquals(17L * SAMPLE_RATE, loop()?.endExclusive)
            assertTrue("undo brings the loop back switched on", project().loopEnabled)
            rule.onNodeWithContentDescription("Undo").performClick()
            rule.waitForIdle()
            assertEquals(912_000L, loop()?.endExclusive)

            // 8. landscape: the Loop switch is on the rail
            org.robolectric.RuntimeEnvironment.setQualifiers("+land")
            scenario.recreate()
            rule.waitForIdle()
            shot("l07-landscape")
            rule.onNodeWithContentDescription("Loop").performClick()
            rule.waitForIdle()
            assertEquals(false, project().loopEnabled)
            rule.onNodeWithContentDescription("Loop").performClick()
            rule.waitForIdle()
            assertTrue(project().loopEnabled)

            // 9. reopen: the loop, on/off and snap were saved
            rule.onNodeWithContentDescription("Back to projects").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            assertEquals(684_000L, loop()?.start)
            assertTrue(project().loopEnabled)
            assertEquals(LoopSnap.BAR, project().loopSnap)
            val store = ProjectStore(File(app.getExternalFilesDir(null) ?: app.filesDir, "projects"))
            rule.waitUntil(5_000) { store.load(p0.id)?.loopRegion == loop() }
        }
    }

    // ---- 1.16: "What do you record?" (the Mic + Phone choice was hard to find)

    private fun whatDoYouRecord(tag: String) {
        val p0 = oldStyleProject()
        ActivityScenario.launch(MainActivity::class.java).use {
            studio.refreshProjects()
            rule.waitUntil(10_000) { studio.projects.value.isNotEmpty() }
            rule.onNodeWithText("Demo session").performClick()
            rule.waitUntil(10_000) { studio.project.value?.id == p0.id }
            rule.waitForIdle()
            // first time: a note points at the choice; the choice itself is on the main screen in plain words
            assertTrue(!studio.settings.sourcesSeen)
            rule.onNodeWithText("New: record the music another app plays", substring = true).assertExists()
            rule.onNodeWithText("What do you record?").assertExists()
            for (w in listOf("Voice", "Voice + music", "Music")) rule.onNodeWithText(w).assertExists()
            shot("s$tag-01-first-time")

            // the chooser: three choices with what each does, and Android's question explained
            rule.onNodeWithText("What do you record?").performClick()
            rule.waitForIdle()
            for (w in listOf("Voice only", "Voice + music from another app", "Music from another app")) rule.onNode(hasText(w) and hasAnyAncestor(isDialog())).assertExists()
            rule.onNode(hasText("tap Start now", substring = true) and hasAnyAncestor(isDialog())).assertExists()
            shot("s$tag-02-chooser")
            rule.onNode(hasText("Voice + music from another app") and hasAnyAncestor(isDialog())).performClick()
            rule.waitForIdle()
            assertEquals(Sources.BOTH, studio.sourcesState.value)
            assertTrue("the note does not come back", studio.settings.sourcesSeen)
            assertEquals(0, rule.onAllNodesWithText("New: record the music another app plays", substring = true).fetchSemanticsNodes().size)
            rule.onNodeWithText("then Start now when Android asks", substring = true).assertExists()
            shot("s$tag-03-voice-and-music")

            // the control on the main screen works on its own, as the old one did
            rule.onNodeWithText("Music").performClick(); rule.waitForIdle()
            assertEquals(Sources.PHONE, studio.sourcesState.value)
            rule.onNodeWithText("Voice").performClick(); rule.waitForIdle()
            assertEquals(Sources.MIC, studio.sourcesState.value)
            assertEquals("MIC", studio.settings.sources)
            assertEquals(0, rule.onAllNodesWithText("then Start now when Android asks", substring = true).fetchSemanticsNodes().size)
            shot("s$tag-04-voice-only")
            rule.onNodeWithText("Voice + music").performClick(); rule.waitForIdle()
            assertEquals(Sources.BOTH, studio.sourcesState.value)

            // while a session records: the line says what the phone track is getting
            studio.phone.value = PhoneStatus(CaptureWatch.State.RECEIVING, 0.3f, headphones = true, bluetooth = false, mic = true)
            rule.waitForIdle()
            rule.onNodeWithText("Phone audio: receiving").assertExists()
            shot("s$tag-05-receiving")
            // a player that blocks capture: said in one short line, with the way that works for files
            studio.phone.value = PhoneStatus(CaptureWatch.State.BLOCKED, 0f, headphones = true, bluetooth = false, mic = true)
            rule.waitForIdle()
            rule.onNodeWithText("Phone audio: SILENT").assertExists()
            rule.onNodeWithText("That music app doesn't allow recording. For files, use +\u00A0Track\u00A0→\u00A0Playlist.").assertExists()
            rule.onNodeWithText("The beat is NOT being recorded", substring = true).assertExists()
            shot("s$tag-06-silent")
            studio.phone.value = null
        }
    }

    @Test
    fun whatDoYouRecordIsOnTheMainScreen() = whatDoYouRecord("412")

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h740dp-port-xxhdpi")
    fun whatDoYouRecordFitsANarrowPhone() = whatDoYouRecord("360")
}

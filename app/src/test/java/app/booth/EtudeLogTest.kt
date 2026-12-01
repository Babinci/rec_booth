package app.booth

import app.booth.data.Etude
import app.booth.data.EtudeBt
import app.booth.data.EtudeLog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.ZoneOffset

/** 1.8: the practice diary, kept on the phone. */
class EtudeLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun etude(i: Int, beat: String = "Demo session") = Etude(
        id = "etude%04d".format(i), beat = beat, startedAt = "2026-11-25T11:%02d:00Z".format(i % 60), durationMs = 60_000L + i,
        mode = if (i % 2 == 0) "passes" else "take", passes = i % 5, route = "bt", output = "Speaker (Bluetooth)",
        bt = EtudeBt(true, 190.5, 3, 40.0, 1, -2.5), app = "1.8",
    )

    @Test
    fun everySessionIsKeptInOrderAndSurvivesARestart() {
        val dir = tmp.newFolder("etudes")
        val log = EtudeLog(dir)
        for (i in 1..3) log.add(etude(i))
        assertEquals(listOf("etude0001", "etude0002", "etude0003"), EtudeLog(dir).all().map { it.id })
        assertEquals(190.5, EtudeLog(dir).all()[0].bt!!.latencyMs!!, 0.0)
    }

    @Test
    fun aDayCountsItsSessionsAndMinutes() {
        val log = EtudeLog(tmp.newFolder("etudes"))
        for (i in 1..3) log.add(etude(i))
        log.add(etude(4).copy(startedAt = "2026-11-26T09:00:00Z"))
        val (n, ms) = log.day(LocalDate.parse("2026-11-25"), ZoneOffset.UTC)
        assertEquals(3, n)
        assertEquals(3 * 60_000L + 1 + 2 + 3, ms)
    }
}

package app.booth

import app.booth.audio.BleedAlign
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/**
 * `BleedAlign.bestPath` (the Viterbi over the windows' candidates) against brute force on small instances: it returns
 * one candidate per window, and no other choice scores more than
 *
 *     Σ rel_j − 0.6 · #{ j : |lag_j − lag_{j−1}| > 3 ms } − 0.15 · |lag_0 − prior| / 1 s
 *
 * The same statement is proved in Lean for exact arithmetic (formal/RecBooth/Viterbi.lean, `bestPath_maximises_objective`);
 * here it is checked on the real floating-point code, so "no other scores more" is up to 1e-9.
 *
 * `bestPath`, `Win` and `Cand` are private to BleedAlign; they are reached by reflection so that the app's code is
 * left exactly as it is. Only the path is tested here, not the correlation estimator, whose accuracy is an empirical
 * claim checked by BleedAlignTest against the simulator.
 */
class BestPathTest {
    private val rate = BleedAlign.RATE.toDouble()
    private val cls = BleedAlign::class.java
    private val candCls = Class.forName("app.booth.audio.BleedAlign\$Cand")
    private val winCls = Class.forName("app.booth.audio.BleedAlign\$Win")
    private val newCand = candCls.getDeclaredConstructor(Double::class.java, Double::class.java).apply { isAccessible = true }
    private val newWin = winCls.getDeclaredConstructor(Int::class.java, List::class.java, Double::class.java, Boolean::class.java)
        .apply { isAccessible = true }
    private val bestPath = cls.getDeclaredMethod("bestPath", List::class.java, BleedAlign.Config::class.java).apply { isAccessible = true }

    private class C(val lag: Double, val rel: Double)

    private fun objective(path: List<C>, priorMs: Int): Double {
        val prior = priorMs * rate / 1000.0
        var s = path.sumOf { it.rel } - 0.15 * abs(path[0].lag - prior) / rate
        for (j in 1 until path.size) if (abs(path[j].lag - path[j - 1].lag) > rate * 3.0 / 1000) s -= 0.6
        return s
    }

    private fun bruteForce(wins: List<List<C>>, priorMs: Int): Double {
        var best = Double.NEGATIVE_INFINITY
        val idx = IntArray(wins.size)
        while (true) {
            best = maxOf(best, objective(wins.indices.map { wins[it][idx[it]] }, priorMs))
            var k = wins.size - 1
            while (k >= 0 && ++idx[k] == wins[k].size) { idx[k] = 0; k-- }
            if (k < 0) return best
        }
    }

    @Test
    fun bestPathMaximisesTheObjective() {
        val rnd = Random(20261125)
        var checked = 0
        var naiveLoses = 0 // the instances are not trivial: taking every window's first candidate is often worse
        repeat(20_000) {
            val priorMs = listOf(0, 200, 350)[rnd.nextInt(3)]
            val wins = List(1 + rnd.nextInt(6)) {
                // lags on a coarse grid around the 3 ms (24 sample) threshold, so ties and near-ties are common
                val lags = HashSet<Double>()
                List(1 + rnd.nextInt(4)) { C(pick(rnd, lags), if (rnd.nextInt(5) == 0) 1.0 else 0.5 + rnd.nextInt(6) * 0.1) }
            }
            val cfg = BleedAlign.Config(priorMs = priorMs)
            val reflWins = wins.mapIndexed { i, cs ->
                newWin.newInstance(i * 4000, cs.map { newCand.newInstance(it.lag, it.rel) }, 10.0, true)
            }
            val out = bestPath.invoke(BleedAlign, reflWins, cfg) as DoubleArray
            // one candidate per window (lags are distinct within a window, so the lag names the candidate)
            assertTrue(out.size == wins.size)
            val chosen = wins.indices.map { w -> wins[w].first { it.lag == out[w] } }
            val got = objective(chosen, priorMs)
            val best = bruteForce(wins, priorMs)
            assertTrue("bestPath scored $got, brute force $best", got >= best - 1e-9)
            if (objective(wins.map { it[0] }, priorMs) < best - 1e-9) naiveLoses++
            checked++
        }
        assertTrue(checked == 20_000)
        assertTrue("only $naiveLoses non-trivial instances", naiveLoses > 5_000)
    }

    private fun pick(rnd: Random, used: HashSet<Double>): Double {
        while (true) {
            val v = 1600.0 + rnd.nextInt(12) * 12.0 + if (rnd.nextInt(4) == 0) rnd.nextDouble() else 0.0
            if (used.add(v)) return v
        }
    }
}

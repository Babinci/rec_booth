package app.booth

import app.booth.audio.DelayMap
import app.booth.audio.DelayMap.Placement
import app.booth.audio.DelayMap.Segment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * Property tests that mirror, one by one, the theorems proved in Lean in `formal/` (see formal/README.md for the
 * table). Each test is named after its theorem. Inputs are synthetic and seeded: the same cases every run.
 *
 * The generators are deliberately hostile: equal and out-of-range starts, lags at the ends of `Int`, negative and
 * large nominal starts, a one-frame take, a single segment, an empty map, 1,000 segments. The theorems assume a
 * well-formed map, so the invariant tests run on `normalise(raw)`; the closed form (`place_eq_spec`) and N1 hold for
 * any input and are tested on the raw lists.
 *
 * Overflow: the Lean model uses unbounded integers. These generators stay inside |value| < 2^40 (README, "Overflow"),
 * except lags, which are Kotlin `Int` and so cover the whole `Int` range.
 */
class DelayMapFormalTest {

    class Case(val segs: List<Segment>, val n0: Long, val frames: Long, val kind: String)

    companion object {
        const val B40 = 1L shl 40

        fun lag(rnd: Random): Int = when (rnd.nextInt(10)) {
            0 -> Int.MIN_VALUE
            1 -> Int.MAX_VALUE
            2 -> rnd.nextInt()
            3 -> rnd.nextInt(5) - 2 // tiny, so neighbours often repeat
            else -> rnd.nextInt(60_000) - 8_000
        }

        fun longIn(rnd: Random, lo: Long, hi: Long): Long = lo + Math.floorMod(rnd.nextLong(), hi - lo + 1)

        /** A raw (not necessarily well-formed) case of the given kind. */
        fun raw(rnd: Random, kind: Int): Case {
            val frames: Long
            val n0: Long
            val segs = ArrayList<Segment>()
            when (kind) {
                0 -> { // typical, like DelayMapTest but not normalised
                    frames = 1L + rnd.nextInt(400_000)
                    n0 = rnd.nextInt(600_000).toLong() - 100_000
                    var at = 0L
                    repeat(1 + rnd.nextInt(8)) {
                        segs.add(Segment(at, rnd.nextInt(60_000) - 8_000))
                        at += 1 + rnd.nextInt((frames / 4).toInt().coerceAtLeast(1))
                    }
                }
                1 -> { // equal starts, repeated lags
                    frames = 1L + rnd.nextInt(1000)
                    n0 = rnd.nextInt(2000).toLong() - 1000
                    val pool = LongArray(3) { rnd.nextInt(frames.toInt() + 1).toLong() }
                    repeat(rnd.nextInt(10)) { segs.add(Segment(pool[rnd.nextInt(3)], rnd.nextInt(3) * 100)) }
                }
                2 -> { // starts outside the take: negative, = F, > F, unsorted
                    frames = 1L + rnd.nextInt(5000)
                    n0 = rnd.nextInt(20_000).toLong() - 10_000
                    repeat(rnd.nextInt(10)) { segs.add(Segment(longIn(rnd, -frames, 2 * frames), rnd.nextInt(4000) - 2000)) }
                }
                3 -> { // lags at the ends of Int
                    frames = 1L + rnd.nextInt(1_000_000)
                    n0 = longIn(rnd, -B40, B40)
                    var at = 0L
                    repeat(1 + rnd.nextInt(6)) { segs.add(Segment(at, lag(rnd))); at += 1 + rnd.nextInt(200_000) }
                }
                4 -> { // nominal start very negative
                    frames = 1L + rnd.nextInt(100_000)
                    n0 = -longIn(rnd, 0, B40)
                    var at = 0L
                    repeat(1 + rnd.nextInt(6)) { segs.add(Segment(at, rnd.nextInt(60_000) - 8_000)); at += 1 + rnd.nextInt(30_000) }
                }
                5 -> { // a one-frame take
                    frames = 1
                    n0 = rnd.nextInt(20).toLong() - 10
                    repeat(1 + rnd.nextInt(3)) { segs.add(Segment(rnd.nextInt(3).toLong() - 1, rnd.nextInt(21) - 10)) }
                }
                6 -> { // a single segment, anywhere
                    frames = 1L + rnd.nextInt(100_000)
                    n0 = rnd.nextInt(200_000).toLong() - 100_000
                    segs.add(Segment(rnd.nextInt(10).toLong(), lag(rnd)))
                }
                7 -> { // empty map
                    frames = 1L + rnd.nextInt(1000)
                    n0 = rnd.nextInt(2000).toLong() - 1000
                }
                8 -> { // 1,000 segments, close together, lag walking up and down (lots of overlap and gaps)
                    frames = 48_000L * 60 * (1 + rnd.nextInt(20))
                    n0 = rnd.nextInt(400_000).toLong() - 100_000
                    var at = 0L
                    var l = rnd.nextInt(20_000)
                    repeat(1000) {
                        segs.add(Segment(at, l))
                        at += 1 + rnd.nextInt((frames / 1000).toInt())
                        l += rnd.nextInt(4001) - 2000
                    }
                }
                else -> { // large values within the assumption
                    frames = longIn(rnd, 1, B40)
                    n0 = longIn(rnd, -B40, B40)
                    var at = 0L
                    repeat(1 + rnd.nextInt(6)) { segs.add(Segment(at, lag(rnd))); at += 1 + longIn(rnd, 0, frames / 3) }
                }
            }
            return Case(segs, n0, frames, "kind$kind")
        }

        const val KINDS = 10

        /** The closed form from the doc, as in `placeSpec` (Lean). */
        fun placeSpec(segs: List<Segment>, n0: Long, frames: Long): List<Placement> {
            val out = ArrayList<Placement>()
            var r = 0L
            for ((i, s) in segs.withIndex()) {
                val until = if (i + 1 < segs.size) segs[i + 1].fromFrame else frames
                val sh = n0 - s.lagFrames
                val first = maxOf(s.fromFrame, r - sh)
                if (first < until) { out.add(Placement(first + sh, first, until)); r = until + sh }
            }
            return out
        }

        fun untilOf(segs: List<Segment>, i: Int, frames: Long) = if (i + 1 < segs.size) segs[i + 1].fromFrame else frames

        fun kept(ps: List<Placement>, f: Long) = ps.any { it.from <= f && f < it.until }

        /** Frames worth looking at: every boundary and its neighbours, plus random ones. */
        fun sampleFrames(rnd: Random, segs: List<Segment>, ps: List<Placement>, frames: Long, extra: Int): LongArray {
            val xs = HashSet<Long>()
            for (b in listOf(0L, frames - 1)) xs.add(b)
            for (s in segs.take(300)) for (d in -1L..1L) xs.add(s.fromFrame + d)
            for (p in ps.take(300)) for (d in listOf(p.from - 1, p.from, p.until - 1, p.until)) xs.add(d)
            repeat(extra) { xs.add(longIn(rnd, 0, frames - 1)) }
            return xs.filter { it in 0 until frames }.toLongArray()
        }
    }

    private fun forEachWellFormed(seed: Long, n: Int, body: (Case, Random) -> Unit) {
        val rnd = Random(seed)
        repeat(n) {
            val c = raw(rnd, it % KINDS)
            body(Case(DelayMap.normalise(c.segs, c.frames), c.n0, c.frames, c.kind), rnd)
        }
    }

    @Test
    fun place_eq_spec() { // any input, well-formed or not
        val rnd = Random(1)
        repeat(30_000) {
            val c = raw(rnd, it % KINDS)
            assertEquals(c.kind, placeSpec(c.segs, c.n0, c.frames), DelayMap.place(c.segs, c.n0, c.frames))
        }
    }

    @Test
    fun I1_inBounds() = forEachWellFormed(2, 20_000) { c, _ ->
        for (p in DelayMap.place(c.segs, c.n0, c.frames))
            assertTrue(c.kind, 0 <= p.from && p.from < p.until && p.until <= c.frames && 0 <= p.start)
    }

    @Test
    fun I2_exact_and_I2_timelineOf() = forEachWellFormed(3, 20_000) { c, rnd ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        for (p in ps) {
            val l = DelayMap.lagAt(c.segs, p.from)
            assertEquals(c.kind, c.n0 + p.from - l, p.start)
            for (f in listOf(p.from, p.until - 1, longIn(rnd, p.from, p.until - 1))) assertEquals(l, DelayMap.lagAt(c.segs, f))
        }
        for (f in sampleFrames(rnd, c.segs, ps, c.frames, 20)) {
            if (kept(ps, f)) assertEquals(c.n0 + f - DelayMap.lagAt(c.segs, f), DelayMap.timelineOf(ps, f))
            else assertNull(DelayMap.timelineOf(ps, f)) // timelineOf_eq_none_iff
        }
    }

    @Test
    fun I34_pairwise_I3_sorted_I4_noOverlap() = forEachWellFormed(4, 20_000) { c, _ ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        for (i in ps.indices) for (j in i + 1 until ps.size) {
            assertTrue(ps[i].until <= ps[j].from) // Before, first half
            assertTrue(ps[i].start + (ps[i].until - ps[i].from) <= ps[j].start) // Before, second half
        }
    }

    @Test
    fun I4_strictMono() = forEachWellFormed(5, 10_000) { c, rnd ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        val fs = sampleFrames(rnd, c.segs, ps, c.frames, 30).filter { kept(ps, it) }.sorted()
        for (k in 1 until fs.size) assertTrue(DelayMap.timelineOf(ps, fs[k - 1])!! < DelayMap.timelineOf(ps, fs[k])!!)
    }

    @Test
    fun I5_minimalLoss_and_segment_of_frame() = forEachWellFormed(6, 20_000) { c, rnd ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        if (c.segs.isEmpty()) return@forEachWellFormed
        for (f in sampleFrames(rnd, c.segs, ps, c.frames, 30)) {
            // segment_of_frame: every frame of the take is in exactly one segment's stretch
            val idx = c.segs.indices.filter { c.segs[it].fromFrame <= f && f < untilOf(c.segs, it, c.frames) }
            assertEquals(1, idx.size)
            val s = c.segs[idx[0]]
            val target = c.n0 + f - DelayMap.lagAt(c.segs, f)
            val rhs = target < 0 || ps.any { it.from < s.fromFrame && target < it.end }
            assertEquals(c.kind, !kept(ps, f), rhs)
        }
    }

    @Test
    fun I5_false_for_empty_map() {
        // the statement as briefed, on the empty map: frame 0 is not kept, but 0 + 0 − lagAt 0 = 0 is not < 0 and
        // there is no earlier piece. The corrected statement needs f to lie in a segment.
        val ps = DelayMap.place(emptyList(), 0, 1)
        assertFalse(kept(ps, 0))
        assertFalse(0L + 0 - DelayMap.lagAt(emptyList(), 0) < 0 || ps.isNotEmpty())
    }

    @Test
    fun I6_continuity() = forEachWellFormed(7, 10_000) { c, rnd ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        for (p in ps.take(200)) if (p.until - p.from >= 2) {
            val f = longIn(rnd, p.from, p.until - 2)
            assertEquals(DelayMap.timelineOf(ps, f)!! + 1, DelayMap.timelineOf(ps, f + 1))
        }
    }

    @Test
    fun C1_errorBound() = forEachWellFormed(8, 10_000) { c, rnd ->
        val ps = DelayMap.place(c.segs, c.n0, c.frames)
        for (f in sampleFrames(rnd, c.segs, ps, c.frames, 10)) if (kept(ps, f)) {
            val eps = rnd.nextInt(500).toLong()
            val d = DelayMap.lagAt(c.segs, f) + longIn(rnd, -eps, eps) // a true delay within ε of the estimate
            val t = DelayMap.timelineOf(ps, f)!!
            assertTrue(Math.abs(t - (c.n0 + f - d)) <= eps)
        }
    }

    @Test
    fun place_bounds() = forEachWellFormed(9, 20_000) { c, _ ->
        val b = maxOf(Math.abs(c.n0), c.frames, c.segs.maxOfOrNull { Math.abs(it.lagFrames.toLong()) } ?: 0L) + 1
        for (p in DelayMap.place(c.segs, c.n0, c.frames)) assertTrue(0 <= p.start && p.start < p.end && p.end < 3 * b)
    }

    @Test
    fun N1_normalise_wellFormed_idempotent_and_identity_on_wellFormed() {
        val rnd = Random(10)
        repeat(30_000) {
            val c = raw(rnd, it % KINDS)
            val n = DelayMap.normalise(c.segs, c.frames)
            assertTrue(DelayMap.wellFormed(n, c.frames))
            assertEquals(n, DelayMap.normalise(n, c.frames))
            if (DelayMap.wellFormed(c.segs, c.frames)) assertEquals(c.segs, n) // normalise_of_wellFormed
        }
        // also for frames ≤ 0, where the Lean theorem holds too
        repeat(2000) {
            val c = raw(rnd, it % KINDS)
            val f = -rnd.nextInt(3).toLong()
            val n = DelayMap.normalise(c.segs, f)
            assertTrue(DelayMap.wellFormed(n, f)); assertEquals(n, DelayMap.normalise(n, f))
        }
    }

    @Test
    fun aThousandSegmentsKeepEveryInvariant() {
        val rnd = Random(11)
        repeat(20) {
            val c = raw(rnd, 8)
            val segs = DelayMap.normalise(c.segs, c.frames)
            assertTrue(segs.size > 900)
            val ps = DelayMap.place(segs, c.n0, c.frames)
            assertEquals(placeSpec(segs, c.n0, c.frames), ps)
            for (k in 1 until ps.size) { assertTrue(ps[k - 1].until <= ps[k].from); assertTrue(ps[k - 1].end <= ps[k].start) }
            assertNotNull(ps.firstOrNull())
        }
    }

    /**
     * Writes Kotlin's answers on a few thousand synthetic cases for `lake exe crosscheck` (formal/README.md), which
     * recomputes them with the Lean definitions. Raw (non-well-formed) inputs are included: the transcription has to
     * agree on every input, not only on the ones the theorems are about.
     */
    @Test
    fun exportCrossCheckCases() {
        val rnd = Random(20261125)
        val sb = StringBuilder("{\"cases\":[\n")
        var first = true
        repeat(3000) {
            val kind = if (it < 6) 8 else it % KINDS
            if (kind == 8 && it >= 6) return@repeat // big maps: only the first few
            val c = raw(rnd, kind)
            val norm = DelayMap.normalise(c.segs, c.frames)
            val psRaw = DelayMap.place(c.segs, c.n0, c.frames)
            val ps = DelayMap.place(norm, c.n0, c.frames)
            val fs = sampleFrames(rnd, norm, ps, c.frames, 8).take(40).toMutableList()
            fs.add(-1); fs.add(c.frames) // outside the take too
            if (!first) sb.append(",\n")
            first = false
            sb.append("{\"segs\":").append(segsJson(c.segs))
                .append(",\"n0\":").append(c.n0).append(",\"F\":").append(c.frames)
                .append(",\"wf\":").append(DelayMap.wellFormed(c.segs, c.frames))
                .append(",\"norm\":").append(segsJson(norm))
                .append(",\"placeRaw\":").append(psJson(psRaw))
                .append(",\"place\":").append(psJson(ps))
                .append(",\"lagAt\":[").append(fs.joinToString(",") { f -> "[$f,${DelayMap.lagAt(c.segs, f)}]" }).append("]")
                .append(",\"timelineOf\":[").append(fs.joinToString(",") { f -> "[$f,${DelayMap.timelineOf(ps, f) ?: "null"}]" }).append("]}")
        }
        sb.append("\n]}\n")
        val out = File(System.getProperty("formal.export") ?: "build/formal/crosscheck.json")
        out.parentFile?.mkdirs()
        out.writeText(sb.toString())
        assertTrue(out.length() > 0)
    }

    private fun segsJson(s: List<Segment>) = s.joinToString(",", "[", "]") { "[${it.fromFrame},${it.lagFrames}]" }
    private fun psJson(p: List<Placement>) = p.joinToString(",", "[", "]") { "[${it.start},${it.from},${it.until}]" }
}

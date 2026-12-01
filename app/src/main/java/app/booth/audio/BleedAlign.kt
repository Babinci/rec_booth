package app.booth.audio

import app.booth.audio.DelayMap.Segment
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lines a take up with the beat by listening for the beat in the take itself (see docs/bluetooth-recording.md).
 *
 * When the beat plays from a loudspeaker (a Bluetooth speaker, typically), the microphone hears it together with the
 * voice. The app knows exactly what it played, so the delay between "what was sent" and "what the mic heard" can be
 * measured from the recording, window by window: a delay map. The voice was performed against the beat as heard, so
 * shifting each stretch of the take by the delay measured there puts it on the beat's timeline, whatever the
 * Bluetooth link did (a large constant delay, slow drift, a jump after re-buffering).
 *
 * Pure Kotlin, no Android: the same code runs in the unit tests against a simulated Bluetooth link.
 *
 * Both signals come in at [RATE] (see [Decimator]), index-aligned: `ref[i]` is what the engine believes was audible
 * when `mic[i]` was captured. The result says by how much the mic really lags that belief.
 */
object BleedAlign {
    /** Analysis rate. 0–3.4 kHz holds kick, snare and most of a melody; 0.125 ms per sample before interpolation. */
    const val RATE = 8000
    /** The rate of the signals fed to [Decimator]: the project rate. */
    const val IN_RATE = 48_000
    const val DECIM = IN_RATE / RATE

    class Config(
        /**
         * Search range for the delay, relative to the engine's own estimate (ms). Wide on both sides (1.10): a phone
         * may already count most of the Bluetooth delay into its estimate, or more than all of it, or none, and what
         * a real phone and speaker do was never measured. 2 s is the widest the 4 s transform allows for 2 s windows.
         */
        val minLagMs: Int = -800,
        val maxLagMs: Int = 1200,
        /** Only used to choose between otherwise equal candidates. */
        val priorMs: Int = 150,
        /** A change of the delay smaller than this is left alone (ms). */
        val stepMs: Double = 5.0,
        /** A change at least this large, from one window to the next, is reported as a jump rather than drift (ms). */
        val jumpMs: Double = 12.0,
        /** Peak-to-noise ratio of the correlation below which a window does not count as "beat heard". */
        val minPnr: Double = 7.0,
        /**
         * Level the take's loudness over time first, and whiten by both spectra (SCOT) rather than the beat's alone.
         * Measured in the simulator with the voice 20–26 dB over the beat: both on finds the delay exactly, both off
         * finds nothing (docs/bluetooth-recording.md has the table).
         */
        val agc: Boolean = true,
        val scot: Boolean = true,
    )

    enum class EventKind { JUMP, DRIFT, DROPOUT }

    /** Something the link did. [atFrame] is a take frame (48 kHz); [ms] the delay change, or the gap's length. */
    data class Event(val kind: EventKind, val atFrame: Long, val ms: Double)

    data class Result(
        /** False: the beat was not found in the take (headphones, or too quiet); nothing to correct. */
        val heard: Boolean,
        /** The delay map: at least one segment when [heard], in take order, the first starting at frame 0. */
        val segments: List<Segment>,
        val events: List<Event>,
        /** Delay at the start of the take, beyond what the engine estimated (ms). */
        val latencyMs: Double,
        /** Share of the windows with beat in them where the beat was found. */
        val coverage: Double,
        /** Median peak-to-noise ratio of the windows used. */
        val pnr: Double,
        /** Measured delay per window: seconds into the take → ms (for the record kept next to the take). */
        val track: List<Pair<Double, Double>>,
        /** Slow change of the delay over the take that is not explained by jumps (ms). */
        val driftMs: Double = 0.0,
        /**
         * True: the beat is too faint to be found in any 2 s of the take, but averaged over the take it stands at one
         * delay in most parts of it. One steady delay is corrected; jumps and drift cannot be seen.
         */
        val weak: Boolean = false,
        /**
         * Sessions (1.14): how fast the two recordings run apart, in parts per million, when a steady rate describes
         * the take ([SessionAlign.followDrift]); 0 when none was fitted. Positive = the delay grows.
         */
        val driftPpm: Double = 0.0,
    ) {
        val jumps: Int get() = events.count { it.kind == EventKind.JUMP }
        val maxJumpMs: Double get() = events.filter { it.kind == EventKind.JUMP }.maxOfOrNull { abs(it.ms) } ?: 0.0
        val dropouts: Int get() = events.count { it.kind == EventKind.DROPOUT }
        /** Lag in force at take frame [frame]. */
        fun lagAt(frame: Long): Int = DelayMap.lagAt(segments, frame)

        companion object { val NOT_HEARD = Result(false, emptyList(), emptyList(), 0.0, 0.0, 0.0, emptyList()) }
    }

    /**
     * 48 kHz mono → [RATE], streaming: a windowed-sinc low-pass, keep every [DECIM]th sample, then pre-emphasis so the
     * bass does not dominate the correlation. Feed blocks with [push]; [take] returns everything so far.
     */
    class Decimator(expectedFrames: Long = 0) {
        private val taps = FloatArray(TAPS).also { h ->
            val fc = 3400.0 / IN_RATE
            var sum = 0.0
            for (i in 0 until TAPS) {
                val m = i - (TAPS - 1) / 2.0
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.42 - 0.5 * cos(2 * PI * i / (TAPS - 1)) + 0.08 * cos(4 * PI * i / (TAPS - 1))
                h[i] = (sinc * w).toFloat(); sum += h[i]
            }
            for (i in 0 until TAPS) h[i] = (h[i] / sum).toFloat()
        }
        private val hist = FloatArray(TAPS)
        private var histPos = 0
        private var phase = 0
        private var prev = 0f
        private var out = FloatArray(max(1024, (expectedFrames / DECIM + 16).toInt()))
        var size = 0; private set

        fun push(src: FloatArray, n: Int) {
            for (i in 0 until n) {
                hist[histPos] = src[i]
                histPos = (histPos + 1) % TAPS
                if (++phase == DECIM) {
                    phase = 0
                    var acc = 0f
                    var p = histPos
                    for (t in 0 until TAPS) { acc += hist[p] * taps[t]; if (++p == TAPS) p = 0 }
                    if (size == out.size) out = out.copyOf(size * 2)
                    out[size++] = acc - 0.9f * prev
                    prev = acc
                }
            }
        }

        fun take(): FloatArray = out.copyOf(size)

        companion object {
            const val TAPS = 73
            /** The filter delays its output by this many input frames (the same for both signals, so it cancels). */
            const val DELAY = (TAPS - 1) / 2
        }
    }

    private const val WINDOW = 2 * RATE          // 2 s of take per measurement
    private const val HOP = RATE / 2             // every 0.5 s
    private const val FFT = 32768
    private const val SUB = RATE / 5             // 0.2 s: locating a change, finding gaps
    private const val SUB_HOP = RATE / 20        // 50 ms
    private const val GAP_WIN = RATE * 2 / 5     // 0.4 s
    private const val GAP_HOP = RATE / 10        // 0.1 s
    private const val CONFIRM = 8                // windows (4 s) a far jump has to stay put to be believed

    private class Cand(val lag: Double, val rel: Double)
    private class Win(val start: Int, val cands: List<Cand>, val pnr: Double, val refActive: Boolean)

    /**
     * @param refLead how many samples of [ref] come before the take's first sample: `ref[refLead + i]` goes with
     *   `mic[i]`. The reference should also run on past the end of the take. Without that margin the beat that was
     *   playing just before and just after the take is taken for silence, and the first and last windows mislead.
     */
    fun analyse(ref: FloatArray, mic: FloatArray, cfg: Config = Config(), refLead: Int = 0, progress: (Float) -> Boolean = { true }): Result {
        val n = min(ref.size - refLead, mic.size)
        fun refAt(i: Int): Float { val j = i + refLead; return if (j >= 0 && j < ref.size) ref[j] else 0f }
        if (n < WINDOW) return Result.NOT_HEARD
        val minLag = cfg.minLagMs * RATE / 1000
        val maxLag = cfg.maxLagMs * RATE / 1000
        val range = maxLag - minLag
        require(WINDOW + range <= FFT) { "search range too wide" }

        var refPow = 0.0
        for (i in 0 until n) refPow += refAt(i).toDouble() * refAt(i)
        refPow /= n
        if (refPow < 1e-12) return Result.NOT_HEARD

        val rawMic = mic
        @Suppress("NAME_SHADOWING")
        val mic = if (cfg.agc) levelled(mic, n) else mic

        // 1. every window: the delay candidates, from a cross-correlation whitened by the beat's own spectrum
        val fft = Fft(FFT)
        val xr = DoubleArray(FFT); val xi = DoubleArray(FFT)
        val rr = DoubleArray(FFT); val ri = DoubleArray(FFT)
        val wins = ArrayList<Win>()
        // for a faint beat: the windows' correlations added up, three seconds at a time (see [faint])
        val sums = ArrayList<FloatArray>()
        var inSum = 0
        var start = 0
        while (start + WINDOW <= n) {
            if (!progress(start.toFloat() / n * 0.9f)) return Result.NOT_HEARD
            java.util.Arrays.fill(xr, 0.0); java.util.Arrays.fill(xi, 0.0)
            java.util.Arrays.fill(rr, 0.0); java.util.Arrays.fill(ri, 0.0)
            for (i in 0 until WINDOW) xr[i] = mic[start + i].toDouble() * hann(i, WINDOW)
            // the stretch of beat that could be in this window: from maxLag before it to minLag after it
            val r0 = start - maxLag
            var segPow = 0.0
            for (j in 0 until WINDOW + range) {
                val at = r0 + j
                rr[j] = refAt(at).toDouble(); segPow += rr[j] * rr[j]
            }
            segPow /= (WINDOW + range)
            val active = segPow > refPow * 0.02
            if (!active) { wins.add(Win(start, emptyList(), 0.0, false)); start += HOP; continue }
            fft.forward(xr, xi); fft.forward(rr, ri)
            var mean = 0.0
            for (k in 0 until FFT) mean += rr[k] * rr[k] + ri[k] * ri[k]
            mean /= FFT
            val eps = mean * 0.05
            for (k in 0 until FFT) {
                // conj(X)·R / (|R|² + ε): the room's impulse response as seen through this window
                val re = xr[k] * rr[k] + xi[k] * ri[k]
                val im = xr[k] * ri[k] - xi[k] * rr[k]
                val r2 = rr[k] * rr[k] + ri[k] * ri[k]
                val w = if (cfg.scot) 1.0 / (sqrt(r2 * (xr[k] * xr[k] + xi[k] * xi[k])) + eps * 1e-3) else 1.0 / (r2 + eps)
                xr[k] = re * w; xi[k] = im * w
            }
            fft.inverse(xr, xi)
            // xr[k] = c(lag) with k = maxLag − lag
            var peak = 0.0
            var sumSq = 0.0
            for (k in 0..range) { val a = abs(xr[k]); if (a > peak) peak = a; sumSq += xr[k] * xr[k] }
            val rms = sqrt(sumSq / (range + 1))
            val pnr = if (rms > 0) peak / rms else 0.0
            if (rms > 0) {
                if (inSum == 0) sums.add(FloatArray(range + 1))
                val acc = sums[sums.size - 1]
                for (k in 0..range) acc[k] += (xr[k] / rms).toFloat()
                inSum = (inSum + 1) % FAINT_GROUP
            }
            val cands = ArrayList<Cand>()
            if (pnr >= cfg.minPnr) {
                val guard = RATE / 500 // peaks closer than 2 ms are the same arrival
                var k = 1
                while (k < range) {
                    val a = abs(xr[k])
                    if (a >= peak * 0.5 && a >= abs(xr[k - 1]) && a >= abs(xr[k + 1])) {
                        // parabola through the peak and its neighbours for the fraction of a sample
                        val l = abs(xr[k - 1]); val r = abs(xr[k + 1])
                        val d = if (l + r - 2 * a != 0.0) 0.5 * (l - r) / (l + r - 2 * a) else 0.0
                        val lag = maxLag - (k + d)
                        if (cands.isEmpty() || abs(cands.last().lag - lag) > guard) cands.add(Cand(lag, a / peak))
                        else if (a / peak > cands.last().rel) cands[cands.size - 1] = Cand(lag, a / peak)
                    }
                    k++
                }
                if (cands.size > 8) { cands.sortByDescending { it.rel }; while (cands.size > 8) cands.removeAt(cands.size - 1) }
            }
            wins.add(Win(start, cands, pnr, true))
            start += HOP
        }

        val activeWins = wins.count { it.refActive }
        val used = wins.filter { it.cands.isNotEmpty() }
        if (activeWins == 0 || used.size < 3) return faint(sums, maxLag, range, n)
        val coverage = used.size.toDouble() / activeWins
        if (coverage < 0.25) return faint(sums, maxLag, range, n)

        // 2. one path through the candidates: the strongest, but changing delay costs (a beat repeats, so a window
        //    on its own can prefer a neighbouring repetition)
        val path = bestPath(used, cfg)
        // A move of 100 ms or more held for only the first or last four windows is usually where the beat begins or
        // stops (half-empty windows match a repetition as well as the real thing), not the link: keep the
        // neighbouring delay there. The price: a real jump that large in the last 3.5 s of a take is not corrected.
        val farS = RATE * 100.0 / 1000
        for (edge in 1..4) {
            if (path.size > edge + 4 && abs(path[path.size - edge] - path[path.size - edge - 1]) > farS)
                for (k in path.size - edge until path.size) path[k] = path[path.size - edge - 1]
            if (path.size > edge + 4 && abs(path[edge - 1] - path[edge]) > farS)
                for (k in 0 until edge) path[k] = path[edge]
        }
        // Nor does a link move by more than a quarter of a second and stay there: with a search this wide, that is the
        // same beat one repetition (often a whole bar) away, taken when the real delay left the search range or was
        // masked. Keep to the delay the take spends most of its time near.
        //
        // 1.15: what a far move is gets looked at instead of being thrown away. If the beat itself repeats at that
        // distance (the stretch of beat this window matched looks the same a figure or a bar further on, see
        // [Repetition]), the window is reading the same delay one repetition away. It is put back by exactly that
        // repetition, and what is left over is the link's own move, which is believed like any other: so a jump
        // that takes the delay past the end of the search range, or back in, is followed, and the delay may leave
        // the range for as long as it likes.
        //
        // A far move the beat does not explain is held as before, with one exception: where the beat looks nothing
        // like itself at that distance, and the take then stays at the new delay for four seconds, as clearly
        // heard as the take usually is, with no trace left at the old one, it can only be the link, and is
        // believed ([CONFIRM] windows).
        // The price that stays: a single real jump of more than 250 ms on a beat that has any likeness to itself
        // around that distance (most beats, at some multiple of a sixteenth) is not followed.
        run {
            val band = RATE * 250.0 / 1000
            // "most of its time", each window counted by how clearly it heard the beat (1.15): where the delay has
            // left the search range, what the search still finds are look-alikes of the beat, and those are faint.
            // Counted by number alone, a take that spent most of its length out of range was anchored on them.
            val order = path.indices.sortedBy { path[it] }
            val sorted = DoubleArray(order.size) { path[order[it]] }
            var bestLo = 0; var bestWeight = 0.0; var hi = 0; var weight = 0.0
            for (lo in sorted.indices) {
                while (hi < sorted.size && sorted[hi] - sorted[lo] <= band) { weight += used[order[hi]].pnr; hi++ }
                if (weight > bestWeight) { bestWeight = weight; bestLo = lo }
                weight -= used[order[lo]].pnr
            }
            // from a window inside that band outwards: a window is believed when it is within 250 ms of the last one
            // believed (so the delay may wander further than that in total, in steps), otherwise that one is held
            val from = sorted[bestLo]; val to = from + band
            val anchor = path.indexOfFirst { it in from..to }
            val raw = path.copyOf()
            val repetition = Repetition(ref, refLead, cfg)
            val stepS0 = cfg.stepMs * RATE / 1000
            // a delay that has left the search range leaves only chance likenesses behind, and those are faint
            val usualPnr = used.map { it.pnr }.sorted()[used.size / 2]
            fun walk(range: IntProgression) {
                var last = raw[anchor]
                var off = 0.0 // whole repetitions the search is reading the beat away from where it is
                for (k in range) {
                    val v = raw[k] + off
                    if (abs(v - last) <= band) { path[k] = v; last = v; continue }
                    val u = repetition.near(used[k].start, raw[k], v - last, band)
                    if (u != null) { off -= u; path[k] = raw[k] + off; last = path[k]; continue }
                    // a real jump? the beat is unlike itself there, the new delay stays, the old one is gone
                    val ahead = generateSequence(k) { it + range.step }.take(CONFIRM).toList()
                    val confirmed = repetition.pnr < Repetition.NO_PEAK && ahead.last() in path.indices && ahead.all { w ->
                        abs(raw[w] - raw[k]) <= stepS0 && used[w].cands.none { abs(it.lag + off - last) <= 2 * stepS0 }
                    } && ahead.map { used[it].pnr }.sorted()[CONFIRM / 2] >= usualPnr * 0.6
                    if (confirmed) { path[k] = v; last = v } else path[k] = last
                }
            }
            walk(anchor + 1 until path.size)
            walk(anchor - 1 downTo 0)
        }
        val pnrs = used.map { it.pnr }.sorted()

        // 3. cut it into stretches of one delay each
        val stepS = cfg.stepMs * RATE / 1000
        val jumpS = cfg.jumpMs * RATE / 1000
        val shortCorr = ShortCorr(ref, refLead, mic, n, cfg)
        class Seg(var from: Int, val lags: ArrayList<Double> = ArrayList()) { fun value(): Double = lags.sorted()[lags.size / 2] }
        val segs = ArrayList<Seg>()
        val events = ArrayList<Event>()
        var cur = Seg(0).also { it.lags.add(path[0]) }
        segs.add(cur)
        var i = 1
        while (i < used.size) {
            val ref0 = cur.value()
            val d = path[i] - ref0
            val next = if (i + 1 < used.size) path[i + 1] - ref0 else d
            val moved = abs(d) >= stepS && abs(next) >= stepS && d * next > 0 && abs(d - next) <= stepS
            if (!moved) {
                // within a step of the stretch's delay: it belongs to it (a lone outlier does not move the median)
                cur.lags.add(path[i]); i++; continue
            }
            val to = if (i + 1 < used.size) (path[i] + path[i + 1]) / 2 else path[i]
            val change = to - ref0
            // where exactly? somewhere between the last window that agreed and this one
            val lo = used[i - 1].start
            val hi = min(n - 1, used[i].start + WINDOW)
            val abrupt = abs(path[i] - path[i - 1]) >= jumpS || abs(change) >= jumpS
            // the delay just before the change, not the stretch's middle value (1.15): the short correlation only
            // looks within 2 ms of the delay it is given, and a stretch that drifted by more than that since its
            // middle was then not recognised before the jump, so the jump could be put at the start of the span
            // (seen on the emulator, whose clocks drift by 1 ms a second: a cut one second early)
            val justBefore = cur.lags.takeLast(3).sorted().let { it[it.size / 2] }
            var at = if (abrupt) locateChange(shortCorr, lo, hi, justBefore.roundToInt(), to.roundToInt()) else {
                // a slow change: step where the delay was half a step away, judged by how fast it is moving
                val perHop = abs(path[i] - path[i - 1]).coerceAtLeast(stepS / 20.0)
                val back = ((abs(d) - stepS / 2) / perHop * HOP).roundToInt().coerceIn(0, 4 * HOP)
                used[i].start + WINDOW / 2 - back
            }
            at = quietPoint(rawMic, n, at.coerceIn(0, n - 1))
            if (at <= cur.from) at = min(n - 1, cur.from + 1)
            // a jump's size is read right at the jump (the windows either side), so slow drift is not counted into it
            val size = if (abrupt) to - justBefore else change
            events.add(Event(if (abrupt) EventKind.JUMP else EventKind.DRIFT, at.toLong() * DECIM, size * 1000.0 / RATE))
            cur = Seg(at).also { it.lags.add(path[i]) }
            segs.add(cur)
            i++
        }
        if (!progress(0.95f)) return Result.NOT_HEARD

        // 4. gaps: stretches where the beat should be in the take but is not (the speaker fell silent)
        val gapEvents = findGaps(shortCorr, n, segs.map { it.from to it.value().roundToInt() })
        events.addAll(gapEvents)
        events.sortBy { it.atFrame }

        // is it one story? windows that disagree with their own stretch mean the "beat" found is noise
        var agree = 0
        var si = 0
        for (w in used.indices) {
            while (si + 1 < segs.size && segs[si + 1].from <= used[w].start + WINDOW / 2) si++
            if (abs(path[w] - segs[si].value()) <= stepS * 1.5) agree++
        }
        if (agree < used.size * 0.7 || segs.size > used.size / 3 + 1) return faint(sums, maxLag, range, n)
        val jumpSum = events.filter { it.kind == EventKind.JUMP }.sumOf { it.ms }

        val segments = DelayMap.normalise(segs.map { Segment(it.from.toLong() * DECIM, (it.value() * DECIM).roundToInt()) }, n.toLong() * DECIM)
        return Result(
            heard = true, segments = segments, events = events,
            latencyMs = segs.first().value() * 1000.0 / RATE, coverage = coverage, pnr = pnrs[pnrs.size / 2],
            track = used.indices.map { (used[it].start + WINDOW / 2).toDouble() / RATE to path[it] * 1000.0 / RATE },
            driftMs = (path.last() - path.first()) * 1000.0 / RATE - jumpSum,
        )
    }

    private const val FAINT_GROUP = 6 // windows added up per sum: 3 s of take

    /**
     * A beat too faint for any single window (a quiet or distant speaker under a loud voice): noise averages out when
     * the windows' correlations are added, the beat's peak does not, as long as the delay holds still. Heard this way
     * when the sum over the whole take peaks at least 5.5 times above its own noise AND at least two thirds of the
     * take's parts (4 to 6 of them) have their own highest peak within 12 ms of it. Voice alone does not pass: each
     * part would have to land on the same 24 ms out of 2 s by chance.
     */
    private fun faint(sums: List<FloatArray>, maxLag: Int, range: Int, n: Int): Result {
        val parts = min(6, sums.size / 2)
        if (parts < 4) return Result.NOT_HEARD
        val total = DoubleArray(range + 1)
        val part = Array(parts) { DoubleArray(range + 1) }
        for ((i, s) in sums.withIndex()) {
            val p = part[min(parts - 1, i * parts / sums.size)]
            for (k in 0..range) { p[k] += s[k]; total[k] += s[k] }
        }
        fun peakOf(x: DoubleArray): Int { var b = 0; for (k in 0..range) if (abs(x[k]) > abs(x[b])) b = k; return b }
        val at = peakOf(total)
        var sq = 0.0
        for (k in 0..range) sq += total[k] * total[k]
        val pnr = abs(total[at]) / sqrt(sq / (range + 1))
        val near = RATE * 12 / 1000
        val peaks = part.map { peakOf(it) }
        val agree = peaks.count { abs(it - at) <= near }
        if (pnr < 5.5 || agree * 3 < parts * 2 || at <= 0 || at >= range) return Result.NOT_HEARD
        val l = abs(total[at - 1]); val r = abs(total[at + 1]); val a = abs(total[at])
        val lag = maxLag - (at + if (l + r - 2 * a != 0.0) 0.5 * (l - r) / (l + r - 2 * a) else 0.0)
        return Result(
            heard = true, segments = listOf(Segment(0, (lag * DECIM).roundToInt())), events = emptyList(),
            latencyMs = lag * 1000.0 / RATE, coverage = agree.toDouble() / parts, pnr = pnr,
            track = peaks.indices.filter { abs(peaks[it] - at) <= near }.map { (it + 0.5) * n / parts / RATE to (maxLag - peaks[it]) * 1000.0 / RATE },
            weak = true,
        )
    }

    /**
     * The take with its loudness evened out over time (each sample divided by the level of the 80 ms around it), so
     * a loud word counts no more than the quiet moment after it, where the beat is easiest to hear.
     */
    private fun levelled(x: FloatArray, n: Int): FloatArray {
        val half = RATE * 40 / 1000
        val cum = DoubleArray(n + 1)
        for (i in 0 until n) cum[i + 1] = cum[i] + x[i].toDouble() * x[i]
        val floor = cum[n] / n * 0.01 + 1e-12
        return FloatArray(n) { i ->
            val a = max(0, i - half); val b = min(n, i + half + 1)
            (x[i] / sqrt((cum[b] - cum[a]) / (b - a) + floor)).toFloat()
        }
    }

    private fun hann(i: Int, n: Int): Double = 0.5 - 0.5 * cos(2 * PI * (i + 0.5) / n)

    /** Viterbi over the windows' candidates: reward = relative peak height, cost = changing the delay. */
    private fun bestPath(wins: List<Win>, cfg: Config): DoubleArray {
        val same = RATE * 3.0 / 1000 // within 3 ms: the same delay, free
        val switch = 0.6
        val far = RATE * 250.0 / 1000
        val prior = cfg.priorMs * RATE / 1000.0
        var score = DoubleArray(wins[0].cands.size) { wins[0].cands[it].rel - 0.15 * abs(wins[0].cands[it].lag - prior) / RATE }
        val back = ArrayList<IntArray>()
        for (w in 1 until wins.size) {
            val a = wins[w - 1].cands; val b = wins[w].cands
            val ns = DoubleArray(b.size); val nb = IntArray(b.size)
            for (j in b.indices) {
                var best = Double.NEGATIVE_INFINITY; var arg = 0
                for (k in a.indices) {
                    val d = abs(a[k].lag - b[j].lag)
                    // a re-buffer moves the delay by tens of ms; a move of a quarter second or more is far more
                    // likely the same beat one repetition away, so it has to be earned over several windows
                    val s = score[k] - (if (d <= same) 0.0 else if (d <= far) switch else 4 * switch)
                    if (s > best) { best = s; arg = k }
                }
                ns[j] = best + b[j].rel; nb[j] = arg
            }
            score = ns; back.add(nb)
        }
        var j = score.indices.maxByOrNull { score[it] } ?: 0
        val out = DoubleArray(wins.size)
        for (w in wins.size - 1 downTo 0) {
            out[w] = wins[w].cands[j].lag
            if (w > 0) j = back[w - 1][j]
        }
        return out
    }

    /**
     * The whitened correlation over 0.4 s of take starting at a given sample, read at one known delay: how far the
     * beat's peak stands above the noise there (around 4 means nothing is there).
     */
    private class ShortCorr(val ref: FloatArray, val refLead: Int, val mic: FloatArray, val n: Int, val cfg: Config) {
        private val size = 4096
        private val reach = RATE * 50 / 1000 // looked at 50 ms either side of the delay
        private val fft = Fft(size)
        private val xr = DoubleArray(size); private val xi = DoubleArray(size)
        private val rr = DoubleArray(size); private val ri = DoubleArray(size)
        /** Energy of the beat that the last [z] call looked for. */
        var power = 0.0; private set

        fun z(s: Int, lag: Int): Double {
            java.util.Arrays.fill(xr, 0.0); java.util.Arrays.fill(xi, 0.0); java.util.Arrays.fill(rr, 0.0); java.util.Arrays.fill(ri, 0.0)
            for (i in 0 until GAP_WIN) if (s + i in 0 until n) xr[i] = mic[s + i].toDouble() * hann(i, GAP_WIN)
            val r0 = s - lag - reach
            var p = 0.0
            for (j in 0 until GAP_WIN + 2 * reach) { val at = r0 + j + refLead; if (at >= 0 && at < ref.size) { rr[j] = ref[at].toDouble(); p += rr[j] * rr[j] } }
            power = p
            if (p <= 0.0) return 0.0
            fft.forward(xr, xi); fft.forward(rr, ri)
            var mean = 0.0
            for (k in 0 until size) mean += rr[k] * rr[k] + ri[k] * ri[k]
            val eps = mean / size * 0.05
            for (k in 0 until size) {
                val re = xr[k] * rr[k] + xi[k] * ri[k]; val im = xr[k] * ri[k] - xi[k] * rr[k]
                val r2 = rr[k] * rr[k] + ri[k] * ri[k]
                val w = if (cfg.scot) 1.0 / (sqrt(r2 * (xr[k] * xr[k] + xi[k] * xi[k])) + eps * 1e-3) else 1.0 / (r2 + eps)
                xr[k] = re * w; xi[k] = im * w
            }
            fft.inverse(xr, xi)
            var peak = 0.0; var sumSq = 0.0
            for (k in 0..2 * reach) {
                sumSq += xr[k] * xr[k]
                if (abs(k - reach) <= RATE / 500) peak = max(peak, abs(xr[k])) // within 2 ms of the delay
            }
            val rms = sqrt(sumSq / (2 * reach + 1))
            return if (rms > 0) peak / rms else 0.0
        }
    }

    /**
     * Does the beat repeat? For one window of the take that was matched at delay `lag`: is there a shift `u`, within
     * `band` of `about`, at which the beat is the same again (the stretch the window matched, against the stretch
     * `u` samples later)? Then a delay of `lag − u` explains the window just as well. Returns the best such `u`
     * (samples, with a fraction), or null when the beat is not the same again there.
     *
     * Two measures, because the two questions asked of this class need opposite caution:
     *  - "the same again" ([near] returns a shift): the two stretches are alike sample for sample, correlation at
     *    least [ALIKE]. A figure or a bar that is repeated. Two bars with the same drums and another melody are
     *    not: there the shift cannot be told from its neighbours a sixteenth away, and putting a window back by
     *    the wrong one would invent a jump (seen in the tests when this was judged more loosely).
     *  - "nothing like itself" ([pnr] below [NO_PEAK]): judged the way the take is matched, by the same whitened
     *    correlation, beat against beat. That one does find the same drums under another melody, so where even
     *    it shows no peak, nothing in the beat can have produced a match at this distance.
     */
    private class Repetition(val ref: FloatArray, val refLead: Int, val cfg: Config) {
        /** How far the whitened correlation's peak stood above the rest in the last [near] call. */
        var pnr = Double.MAX_VALUE; private set
        private val fft by lazy { Fft(FFT) }
        private val xr by lazy { DoubleArray(FFT) }; private val xi by lazy { DoubleArray(FFT) }
        private val yr by lazy { DoubleArray(FFT) }; private val yi by lazy { DoubleArray(FFT) }
        private val wr by lazy { DoubleArray(FFT) }; private val wi by lazy { DoubleArray(FFT) }

        fun near(start: Int, lag: Double, about: Double, band: Double): Double? {
            val reach = band.roundToInt()
            val span = WINDOW + 2 * reach
            pnr = Double.MAX_VALUE // "cannot tell" must not read as "nothing like itself"
            if (span > FFT) return null
            val i0 = start - lag.roundToInt() + refLead       // the stretch of beat the window matched
            val j0 = i0 + about.roundToInt() - reach          // where the other stretch may begin, earliest
            java.util.Arrays.fill(xr, 0.0); java.util.Arrays.fill(xi, 0.0); java.util.Arrays.fill(yr, 0.0); java.util.Arrays.fill(yi, 0.0)
            var ex = 0.0
            for (t in 0 until WINDOW) { val i = i0 + t; if (i >= 0 && i < ref.size) { xr[t] = ref[i].toDouble(); ex += xr[t] * xr[t] } }
            if (ex <= 0.0) return null
            val cum = DoubleArray(span + 1)
            for (t in 0 until span) { val j = j0 + t; if (j >= 0 && j < ref.size) yr[t] = ref[j].toDouble(); cum[t + 1] = cum[t] + yr[t] * yr[t] }
            // the beat is not playing in the other place (or hardly): nothing to compare
            if (cum[span] / span < ex / WINDOW * 0.25) return null
            fft.forward(xr, xi); fft.forward(yr, yi)
            var mean = 0.0
            for (k in 0 until FFT) mean += yr[k] * yr[k] + yi[k] * yi[k]
            val eps = mean / FFT * 0.05
            for (k in 0 until FFT) {
                val re = xr[k] * yr[k] + xi[k] * yi[k]; val im = xr[k] * yi[k] - xi[k] * yr[k]
                val y2 = yr[k] * yr[k] + yi[k] * yi[k]
                val w = if (cfg.scot) 1.0 / (sqrt(y2 * (xr[k] * xr[k] + xi[k] * xi[k])) + eps * 1e-3) else 1.0 / (y2 + eps)
                wr[k] = re * w; wi[k] = im * w
                xr[k] = re; xi[k] = im
            }
            fft.inverse(wr, wi); fft.inverse(xr, xi)
            // both: [m] = c(u) with u = about − reach + m, m = 0 … 2·reach
            var peak = 0.0; var sumSq = 0.0
            for (m in 0..2 * reach) { val a = abs(wr[m]); sumSq += a * a; if (a > peak) peak = a }
            val rms = sqrt(sumSq / (2 * reach + 1))
            if (rms > 0.0) pnr = peak / rms
            var best = 0.0; var bestM = -1
            for (m in 0..2 * reach) {
                val ey = cum[m + WINDOW] - cum[m]
                if (ey < ex * 0.25) continue
                val rho = xr[m] / sqrt(ex * ey)
                if (rho > best) { best = rho; bestM = m }
            }
            if (bestM < 0 || best < ALIKE) return null
            var frac = 0.0
            if (bestM in 1 until 2 * reach) {
                val l = xr[bestM - 1]; val c = xr[bestM]; val r = xr[bestM + 1]
                if (l + r - 2 * c != 0.0) frac = (0.5 * (l - r) / (l + r - 2 * c)).coerceIn(-0.5, 0.5)
            }
            return about.roundToInt() - reach + bestM + frac
        }

        companion object {
            /** How alike two stretches of beat have to be (correlation) to count as the same figure again. */
            const val ALIKE = 0.6
            /** Below this the beat's whitened correlation with itself shows no peak beyond chance. */
            const val NO_PEAK = 5.0
        }
    }

    /** The sample in [lo, hi] where the delay most likely went from [lagA] to [lagB]. */
    private fun locateChange(sc: ShortCorr, lo: Int, hi: Int, lagA: Int, lagB: Int): Int {
        val starts = ArrayList<Int>()
        var s = lo
        while (s + GAP_WIN <= hi) { starts.add(s); s += GAP_HOP / 2 }
        if (starts.isEmpty()) return (lo + hi) / 2
        val diff = DoubleArray(starts.size) { sc.z(starts[it], lagA) - sc.z(starts[it], lagB) }
        // boundary b: windows before it favour the old delay, from it on the new one
        var after = 0.0
        for (d in diff) after -= d
        var best = after; var bestAt = 0
        var before = 0.0
        for (b in 1..diff.size) {
            before += diff[b - 1]; after += diff[b - 1]
            if (before + after > best) { best = before + after; bestAt = b }
        }
        return if (bestAt >= starts.size) min(sc.n - 1, starts.last() + GAP_WIN) else starts[bestAt] + GAP_WIN / 2
    }

    /** The quietest 20 ms of the take within 150 ms of [at]: a cut there falls between words when it can. */
    private fun quietPoint(mic: FloatArray, n: Int, at: Int): Int {
        val frame = RATE / 50
        val reach = RATE * 150 / 1000
        var best = Double.MAX_VALUE; var bestAt = at
        var s = max(0, at - reach)
        while (s + frame <= min(n, at + reach)) {
            var e = 0.0
            for (i in s until s + frame) e += mic[i].toDouble() * mic[i]
            // prefer staying near the measured point when it is all much the same
            e *= 1.0 + 0.5 * abs(s + frame / 2 - at) / reach
            if (e < best) { best = e; bestAt = s + frame / 2 }
            s += frame / 4
        }
        return bestAt
    }

    /**
     * Gaps in the beat as heard (the speaker fell silent): the same whitened correlation over 0.4 s at a time, read
     * at the delay already known. Where the beat is playing but its peak sinks into the noise for a whole window,
     * twice running, that is a gap. Gaps shorter than about half a second are not seen, and nothing is reported
     * when the beat is too faint in the take to tell.
     */
    private fun findGaps(sc: ShortCorr, n: Int, segs: List<Pair<Int, Int>>): List<Event> {
        val starts = ArrayList<Int>(); val z = ArrayList<Double>(); val pow = ArrayList<Double>()
        var s = 0
        var segIdx = 0
        while (s + GAP_WIN <= n) {
            while (segIdx + 1 < segs.size && segs[segIdx + 1].first <= s) segIdx++
            z.add(sc.z(s, segs[segIdx].second)); pow.add(sc.power); starts.add(s)
            s += GAP_HOP
        }
        if (starts.size < 8) return emptyList()
        val usualPow = pow.sorted()[pow.size / 2]
        val live = BooleanArray(starts.size) { pow[it] > usualPow * 0.3 }
        val zLive = z.filterIndexed { i, _ -> live[i] }.sorted()
        if (zLive.size < 8) return emptyList()
        val usual = zLive[zLive.size / 2]
        if (usual < 10) return emptyList() // too faint to tell a gap from a loud word
        val out = ArrayList<Event>()
        var run = -1
        for (i in 0..starts.size) {
            val low = i < starts.size && live[i] && z[i] < usual * 0.3
            if (low && run < 0) run = i
            if (!low && run >= 0) {
                val count = i - run
                val lengthMs = (GAP_WIN + (count - 1) * GAP_HOP) * 1000.0 / RATE
                val nearChange = segs.drop(1).any { abs(it.first - starts[run]) < RATE }
                if (count >= 2 && !nearChange) out.add(Event(EventKind.DROPOUT, starts[run].toLong() * DECIM, lengthMs))
                run = -1
            }
        }
        return out
    }

    /** Radix-2 FFT on split real/imaginary arrays, tables precomputed. */
    class Fft(private val n: Int) {
        private val cosT = DoubleArray(n / 2) { cos(2 * PI * it / n) }
        private val sinT = DoubleArray(n / 2) { sin(2 * PI * it / n) }
        private val rev = IntArray(n).also { r ->
            val bits = Integer.numberOfTrailingZeros(n)
            for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun forward(re: DoubleArray, im: DoubleArray) = run(re, im, false)
        fun inverse(re: DoubleArray, im: DoubleArray) {
            run(re, im, true)
            for (i in 0 until n) { re[i] /= n; im[i] /= n }
        }

        private fun run(re: DoubleArray, im: DoubleArray, inv: Boolean) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
            }
            var len = 2
            while (len <= n) {
                val half = len / 2; val step = n / len
                var i = 0
                while (i < n) {
                    var k = 0
                    for (j in i until i + half) {
                        val wr = cosT[k]; val wi = if (inv) sinT[k] else -sinT[k]
                        val ur = re[j + half] * wr - im[j + half] * wi
                        val ui = re[j + half] * wi + im[j + half] * wr
                        re[j + half] = re[j] - ur; im[j + half] = im[j] - ui
                        re[j] += ur; im[j] += ui
                        k += step
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }

    /** One line for the musician, e.g. "Bluetooth delay 190 ms, 3 jumps up to 40 ms, corrected". */
    fun summary(r: Result, bluetooth: Boolean = true): String {
        val what = if (bluetooth) "Bluetooth" else "Speaker"
        if (!r.heard) return "$what: the beat could not be heard in the take, so it was placed by estimate"
        val parts = ArrayList<String>()
        parts += "$what delay ${r.latencyMs.roundToLong()} ms"
        if (r.jumps == 1) parts += "1 jump of ${r.maxJumpMs.roundToLong()} ms"
        if (r.jumps > 1) parts += "${r.jumps} jumps up to ${r.maxJumpMs.roundToLong()} ms"
        if (abs(r.driftMs) >= 1) parts += "${abs(r.driftMs).roundToLong()} ms drift"
        if (r.dropouts > 0) parts += "${r.dropouts} ${if (r.dropouts == 1) "dropout" else "dropouts"}"
        return parts.joinToString(", ") + if (r.weak) " (the beat is faint in the take: one steady delay corrected, jumps not tracked)" else ", corrected"
    }
}

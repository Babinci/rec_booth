package app.booth

import app.booth.audio.BleedAlign
import app.booth.model.SAMPLE_RATE
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * A Bluetooth speaker in a room, simulated: takes the beat the phone sends and a dry voice, and returns what the
 * phone's microphone would record. Everything is seeded, so a test sees the same samples every run.
 *
 *  - the link: a base delay, slow clock drift, a slow wander of a millisecond or two, jumps (the speaker re-buffers
 *    and carries on later or earlier), dropouts (silence for a while, the beat carrying on where it would have been)
 *  - the speaker: no bass below ~180 Hz, no air above ~7 kHz, soft clipping
 *  - the room: a 120 ms tail of reflections, and noise
 *
 * All synthetic: no recording of a person is involved.
 */
object BtSim {
    class Jump(val atSec: Double, val ms: Double)
    class Dropout(val atSec: Double, val ms: Double)

    class Link(
        val baseMs: Double = 180.0,
        val driftPpm: Double = 0.0,
        val wanderMs: Double = 0.0,
        val jumps: List<Jump> = emptyList(),
        val dropouts: List<Dropout> = emptyList(),
        /** After a jump the speaker plays this much faster/slower until it is back at the base delay (0: it stays). */
        val catchUpRate: Double = 0.0,
    ) {
        /** Delay in ms at [t] seconds into the recording (the ground truth the aligner is judged against). */
        fun delayMs(t: Double): Double {
            var d = baseMs + driftPpm * 1e-6 * t * 1000.0 + wanderMs * sin(2 * PI * t / 23.0)
            for (j in jumps) if (t >= j.atSec) {
                d += if (catchUpRate > 0) {
                    val left = abs(j.ms) - (t - j.atSec) * catchUpRate * 1000.0
                    if (left > 0) left * Math.signum(j.ms) else 0.0
                } else j.ms
            }
            return d
        }
        fun silent(t: Double): Boolean = dropouts.any { t >= it.atSec && t < it.atSec + it.ms / 1000.0 }
    }

    class Room(val beatLevel: Float = 0.5f, val voiceLevel: Float = 0.5f, val noise: Float = 0.003f, val reverb: Float = 0.35f, val invert: Boolean = false)

    /** A beat with a kick, snare, hats, a bass line and a lead that changes every bar; [bars] bars of 4/4. */
    fun beat(seconds: Double, bpm: Double = 92.5, seed: Long = 11, variation: Boolean = true): FloatArray {
        val n = (seconds * SAMPLE_RATE).toInt()
        val x = FloatArray(n)
        val rnd = Random(seed)
        val beatLen = 60.0 / bpm * SAMPLE_RATE
        val sixteenth = beatLen / 4
        val steps = (n / sixteenth).toInt() + 1
        val scale = doubleArrayOf(110.0, 130.81, 146.83, 164.81, 196.0, 220.0)
        fun hit(at: Int, len: Int, f: (Int) -> Double) { for (i in 0 until len) { val p = at + i; if (p in 0 until n) x[p] += f(i).toFloat() } }
        val noiseTable = FloatArray(SAMPLE_RATE) { rnd.nextFloat() * 2 - 1 }
        for (s in 0 until steps) {
            val at = (s * sixteenth).toInt()
            val inBar = s % 16
            val bar = s / 16
            val v = if (variation) Random(seed * 31 + bar).nextInt(4) else 0
            if (inBar == 0 || inBar == 10 || (v == 1 && inBar == 7) || (v == 3 && inBar == 14)) {
                hit(at, 9000) { i -> 0.8 * sin(2 * PI * (45.0 * i / SAMPLE_RATE + 60.0 * (1 - exp(-i / 900.0)) * 900.0 / SAMPLE_RATE)) * exp(-i / 2500.0) }
            }
            if (inBar == 4 || inBar == 12 || (v == 2 && inBar == 15)) {
                val o = (s * 7919) % 20000
                hit(at, 7000) { i -> 0.45 * noiseTable[(o + i) % SAMPLE_RATE] * exp(-i / 1500.0) + 0.3 * sin(2 * PI * 190.0 * i / SAMPLE_RATE) * exp(-i / 900.0) }
            }
            if (inBar % 2 == 0 || (v == 0 && inBar % 4 == 3)) {
                val o = (s * 104729) % 30000
                hit(at, 2200) { i -> 0.16 * (noiseTable[(o + i) % SAMPLE_RATE] - noiseTable[(o + i + 1) % SAMPLE_RATE]) * exp(-i / 420.0) }
            }
            if (inBar % 4 == 0 || inBar == 6) {
                val f = scale[(bar * 3 + inBar / 4 + (if (variation) Random(seed + bar * 5L + inBar).nextInt(3) else 0)) % scale.size] / 2
                hit(at, (sixteenth * 3).toInt()) { i -> 0.3 * tanh(2 * sin(2 * PI * f * i / SAMPLE_RATE)) * exp(-i / 9000.0) }
            }
            if (inBar % 2 == 1 || inBar == 8) {
                val f = scale[(Random(seed * 7 + (if (variation) bar else bar % 2) * 16L + inBar).nextInt(scale.size))] * 2
                hit(at, (sixteenth * 2).toInt()) { i -> 0.14 * (sin(2 * PI * f * i / SAMPLE_RATE) + 0.4 * sin(4 * PI * f * i / SAMPLE_RATE)) * exp(-i / 5000.0) }
            }
        }
        return x
    }

    /** Length of the loop [figureBeat] repeats exactly: one bar at 120 BPM. */
    const val FIGURE_LOOP_SEC = 2.0

    /**
     * The way a loop-based beat is built: a half-second figure (kick, off-beat hat) four times to the bar, with what
     * usually differs between them: a snare on two and four, a bass note that moves, a ghost kick and an open hat
     * once a bar, a short lead note. The bar itself repeats exactly. So the beat looks much like itself half a second
     * and a second away, and exactly like itself two seconds away. Generated, no song material.
     */
    fun figureBeat(seconds: Double, seed: Long = 23): FloatArray {
        val loop = (FIGURE_LOOP_SEC * SAMPLE_RATE).toInt()
        val bar = FloatArray(loop)
        val rnd = Random(seed)
        val noiseTable = FloatArray(SAMPLE_RATE) { rnd.nextFloat() * 2 - 1 }
        fun hit(at: Int, len: Int, f: (Int) -> Double) { for (i in 0 until len) bar[(at + i) % loop] += f(i).toFloat() }
        val beatLen = loop / 4
        val bass = doubleArrayOf(55.0, 55.0, 65.41, 49.0)
        for (b in 0 until 4) {
            val at = b * beatLen
            hit(at, 9000) { i -> 0.8 * sin(2 * PI * (45.0 * i / SAMPLE_RATE + 60.0 * (1 - exp(-i / 900.0)) * 900.0 / SAMPLE_RATE)) * exp(-i / 2500.0) }
            hit(at + beatLen / 2, 2200) { i -> 0.16 * (noiseTable[(1234 + i) % SAMPLE_RATE] - noiseTable[(1235 + i) % SAMPLE_RATE]) * exp(-i / 420.0) }
            if (b == 1 || b == 3) {
                val o = 5000 + b * 3001
                hit(at, 7000) { i -> 0.45 * noiseTable[(o + i) % SAMPLE_RATE] * exp(-i / 1500.0) + 0.3 * sin(2 * PI * 190.0 * i / SAMPLE_RATE) * exp(-i / 900.0) }
            }
            hit(at, beatLen * 3 / 4) { i -> 0.3 * tanh(2 * sin(2 * PI * bass[b] * i / SAMPLE_RATE)) * exp(-i / 9000.0) }
        }
        hit(beatLen * 2 + beatLen * 3 / 4, 6000) { i -> 0.5 * sin(2 * PI * (45.0 * i / SAMPLE_RATE + 60.0 * (1 - exp(-i / 900.0)) * 900.0 / SAMPLE_RATE)) * exp(-i / 2000.0) }
        hit(beatLen * 3 + beatLen / 2, 9000) { i -> 0.14 * noiseTable[(40000 + i) % SAMPLE_RATE] * exp(-i / 3000.0) }
        hit(beatLen + beatLen / 4, beatLen / 2) { i -> 0.14 * (sin(2 * PI * 440.0 * i / SAMPLE_RATE) + 0.4 * sin(2 * PI * 880.0 * i / SAMPLE_RATE)) * exp(-i / 5000.0) }
        val n = (seconds * SAMPLE_RATE).toInt() / loop * loop
        return FloatArray(n) { bar[it % loop] }
    }

    /** Something voice-like: syllables of a buzzy tone through moving formants, with consonant noise and breaths. */
    fun voice(seconds: Double, seed: Long = 5): FloatArray {
        val n = (seconds * SAMPLE_RATE).toInt()
        val x = FloatArray(n)
        val rnd = Random(seed)
        var t = (0.3 * SAMPLE_RATE).toInt()
        var phase = 0.0
        while (t < n) {
            val len = ((0.09 + rnd.nextDouble() * 0.16) * SAMPLE_RATE).toInt()
            val f0 = 95.0 + rnd.nextDouble() * 90
            val f1 = 350.0 + rnd.nextDouble() * 500; val f2 = 1000.0 + rnd.nextDouble() * 1400
            val fric = rnd.nextInt(3) == 0
            var b1a = 0.0; var b1b = 0.0; var b2a = 0.0; var b2b = 0.0
            for (i in 0 until len) {
                val p = t + i
                if (p >= n) break
                val env = sin(PI * i / len).pow(0.6)
                phase += f0 * (1 + 0.03 * sin(2 * PI * 5.5 * i / SAMPLE_RATE)) / SAMPLE_RATE
                val src = if (fric && i < len / 5) rnd.nextDouble() * 2 - 1 else 2 * (phase - floor(phase)) - 1
                // two resonators
                val r1 = resonate(src, f1, 0.985, b1a, b1b); b1b = b1a; b1a = r1
                val r2 = resonate(src, f2, 0.98, b2a, b2b); b2b = b2a; b2a = r2
                x[p] += (env * (0.02 * r1 + 0.012 * r2)).toFloat()
            }
            t += len + (if (rnd.nextInt(6) == 0) ((0.25 + rnd.nextDouble() * 0.5) * SAMPLE_RATE).toInt() else (rnd.nextDouble() * 0.05 * SAMPLE_RATE).toInt())
        }
        var pk = 0f
        for (v in x) if (abs(v) > pk) pk = abs(v)
        if (pk > 0) for (i in 0 until n) x[i] = x[i] / pk * 0.7f
        return x
    }

    private fun resonate(x: Double, f: Double, r: Double, y1: Double, y2: Double): Double =
        x + 2 * r * kotlin.math.cos(2 * PI * f / SAMPLE_RATE) * y1 - r * r * y2

    /**
     * What the microphone records for [frames] frames, when the engine believes beat frame `beatAt(i)` is audible at
     * recording frame i (`sent(i)` returns that sample; 0 where nothing plays) and the link delays it by [link].
     */
    fun record(frames: Int, sent: (Long) -> Float, voice: FloatArray?, link: Link, room: Room = Room(), seed: Long = 3): FloatArray {
        val rnd = Random(seed)
        // 1. the speaker's signal: the beat, late by the link's delay (linear interpolation between samples)
        val spk = FloatArray(frames)
        for (i in 0 until frames) {
            val t = i.toDouble() / SAMPLE_RATE
            if (link.silent(t)) continue
            val pos = i - link.delayMs(t) * SAMPLE_RATE / 1000.0
            val p0 = floor(pos).toLong(); val fr = (pos - p0).toFloat()
            spk[i] = sent(p0) * (1 - fr) + sent(p0 + 1) * fr
        }
        // 2. a small speaker: high-pass 180 Hz, low-pass 7 kHz, soft clip
        val hp = onePoleHigh(onePoleHigh(spk, 180.0), 180.0)
        val lp = onePoleLow(onePoleLow(hp, 7000.0), 7000.0)
        for (i in 0 until frames) lp[i] = tanh(lp[i] * 1.6f) / 1.6f
        // 3. the room: direct sound plus a decaying tail of reflections
        val taps = 40
        val tapAt = IntArray(taps) { 200 + rnd.nextInt((0.12 * SAMPLE_RATE).toInt()) }
        val tapGain = FloatArray(taps) { (rnd.nextFloat() * 2 - 1) * room.reverb * exp(-tapAt[it] / (0.04f * SAMPLE_RATE)) }
        val mic = FloatArray(frames)
        val sign = if (room.invert) -1f else 1f
        for (i in 0 until frames) {
            var v = lp[i]
            for (k in 0 until taps) { val j = i - tapAt[k]; if (j >= 0) v += lp[j] * tapGain[k] }
            mic[i] = sign * v * room.beatLevel
        }
        if (voice != null) for (i in 0 until min(frames, voice.size)) mic[i] += voice[i] * room.voiceLevel
        for (i in 0 until frames) mic[i] += (rnd.nextFloat() * 2 - 1) * room.noise
        return mic
    }

    private fun onePoleLow(x: FloatArray, fc: Double): FloatArray {
        val a = (1 - exp(-2 * PI * fc / SAMPLE_RATE)).toFloat()
        val y = FloatArray(x.size); var s = 0f
        for (i in x.indices) { s += a * (x[i] - s); y[i] = s }
        return y
    }

    private fun onePoleHigh(x: FloatArray, fc: Double): FloatArray {
        val low = onePoleLow(x, fc)
        return FloatArray(x.size) { x[it] - low[it] }
    }

    /** 48 kHz → the aligner's rate, as the app does it. */
    fun decimate(x: FloatArray): FloatArray = BleedAlign.Decimator(x.size.toLong()).also { it.push(x, x.size) }.take()

    /** How far the delay map is from the truth, over the take: worst and mean |error| in ms, away from [skipSec] of each change. */
    fun residual(r: BleedAlign.Result, link: Link, frames: Int, skipSec: Double = 0.5): Pair<Double, Double> {
        var worst = 0.0; var sum = 0.0; var count = 0
        var f = 0
        while (f < frames) {
            val t = f.toDouble() / SAMPLE_RATE
            val nearChange = link.jumps.any { abs(t - it.atSec) < skipSec } || link.dropouts.any { t > it.atSec - skipSec && t < it.atSec + it.ms / 1000.0 + skipSec }
            if (!nearChange) {
                val e = abs(r.lagAt(f.toLong()) * 1000.0 / SAMPLE_RATE - link.delayMs(t))
                worst = max(worst, e); sum += e; count++
            }
            f += SAMPLE_RATE / 20
        }
        return worst to (if (count > 0) sum / count else 0.0)
    }
}

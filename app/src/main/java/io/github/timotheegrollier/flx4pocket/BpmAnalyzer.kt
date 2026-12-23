package io.github.timotheegrollier.flx4pocket

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Beat grid estimation from multi-band onset energies: the tempo to a thousandth
 * of a BPM, so a grid holds for a whole track, and the time of one beat locked
 * onto the kick crest.
 *
 * Dual 2nd-order Butterworth filters isolate the sub-kick (< 125 Hz) and kick
 * punch (< 360 Hz) bands from offbeat hi-hats, rides, and pre-shifted claps.
 * Progressive-horizon comb fitting prevents aliasing on long tracks, and a fine
 * ~1 ms sweep + diode-smoothed punch-transient anchoring places every beat mark
 * within ~1–2 ms of the kick attack crest.
 *
 * Intentionally dependency-free and Android-free.
 */
object BpmAnalyzer {

    data class Result(
        val bpm: Double,
        val anchorSec: Double,
        val confidence: Double,
        val durationSec: Double
    )

    data class Estimate(val bpm: Double, val anchorSec: Double, val confidence: Double)

    /** 2nd-order Butterworth low-pass biquad coefficients + Direct Form II state. */
    private class LowPass2(fcHz: Double, sampleRate: Int) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val w0 = 2.0 * Math.PI * min(fcHz, sampleRate * 0.4) / max(1, sampleRate)
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * 0.7071067811865476)
            val a0 = 1.0 + alpha
            val num1 = (1.0 - cosW0) / a0
            b0 = num1 * 0.5
            b1 = num1
            b2 = b0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    /**
     * Collects coarse (~5.8 ms) and fine (~1 ms) multi-band energies of a PCM stream, the input of [estimate].
     * [durationSec], when known, sizes the arrays once: no growing copies in the middle of a set.
     */
    class Onsets(private val sampleRate: Int, durationSec: Double = 0.0) {
        private val hop = max(64, sampleRate / 172)
        private val fineHop = max(16, sampleRate / 1000)
        private val kickFilter = LowPass2(KICK_HZ, sampleRate)
        private val punchFilter = LowPass2(PUNCH_HZ, sampleRate)

        private val capacity = if (durationSec > 0.0) {
            (durationSec.coerceAtMost(MAX_ANALYSIS_SECONDS) * sampleRate).toInt().coerceAtLeast(16_384)
        } else {
            0
        }

        private var energies = FloatArray(max(16_384, capacity / hop + 2))
        private var kicks = FloatArray(max(16_384, capacity / hop + 2))
        private var punches = FloatArray(max(16_384, capacity / hop + 2))
        private var size = 0
        private var sum = 0.0
        private var kickSum = 0.0
        private var punchSum = 0.0
        private var count = 0

        private var fineFull = FloatArray(max(32_768, capacity / fineHop + 2))
        private var fineKick = FloatArray(max(32_768, capacity / fineHop + 2))
        private var finePunch = FloatArray(max(32_768, capacity / fineHop + 2))
        private var fineBeater = FloatArray(max(32_768, capacity / fineHop + 2))
        private var fineSize = 0
        private var fineSum = 0.0
        private var fineKickSum = 0.0
        private var finePunchSum = 0.0
        private var fineBeaterSum = 0.0
        private var fineCount = 0

        val seconds: Double get() = size.toDouble() * hop / sampleRate

        fun add(stereo: FloatArray, frames: Int) {
            for (f in 0 until frames) {
                val mono = (stereo[f * 2] + stereo[f * 2 + 1]) * 0.5
                val k = kickFilter.process(mono)
                val p = punchFilter.process(mono)
                val b = p - k // 125–360 Hz kick beater / sweep transient band, free of 50–100 Hz bass & >1 kHz hats/claps
                val sq = mono * mono
                val ksq = k * k
                val psq = p * p
                val bsq = b * b
                sum += sq
                kickSum += ksq
                punchSum += psq
                fineSum += sq
                fineKickSum += ksq
                finePunchSum += psq
                fineBeaterSum += bsq
                if (++count == hop) {
                    if (size == energies.size) {
                        energies = energies.copyOf(size * 2)
                        kicks = kicks.copyOf(size * 2)
                        punches = punches.copyOf(size * 2)
                    }
                    energies[size] = (sum / hop).toFloat()
                    kicks[size] = (kickSum / hop).toFloat()
                    punches[size] = (punchSum / hop).toFloat()
                    size++
                    sum = 0.0
                    kickSum = 0.0
                    punchSum = 0.0
                    count = 0
                }
                if (++fineCount == fineHop) {
                    if (fineSize == fineFull.size) {
                        fineFull = fineFull.copyOf(fineSize * 2)
                        fineKick = fineKick.copyOf(fineSize * 2)
                        finePunch = finePunch.copyOf(fineSize * 2)
                        fineBeater = fineBeater.copyOf(fineSize * 2)
                    }
                    fineFull[fineSize] = (fineSum / fineHop).toFloat()
                    fineKick[fineSize] = (fineKickSum / fineHop).toFloat()
                    finePunch[fineSize] = (finePunchSum / fineHop).toFloat()
                    fineBeater[fineSize] = (fineBeaterSum / fineHop).toFloat()
                    fineSize++
                    fineSum = 0.0
                    fineKickSum = 0.0
                    finePunchSum = 0.0
                    fineBeaterSum = 0.0
                    fineCount = 0
                }
            }
        }

        /** Null when there is less than eight seconds of audio or no clear pulse. */
        fun estimate(): Estimate? {
            if (seconds < 8.0) return null
            val fps = sampleRate.toDouble() / hop
            val rawE = energies.trimmed(size)
            val rawK = kicks.trimmed(size)
            val rawP = punches.trimmed(size)
            val coarse = estimateCoarse(rawE, rawK, rawP, fps) ?: return null
            if (fineSize < 256) {
                val kEnv = envelope(rawP, fps)
                return Estimate(60.0 * fps / coarse.period, anchor(kEnv, coarse.period) / fps, coarse.confidence)
            }
            val fineFps = sampleRate.toDouble() / fineHop
            val fullSlice = fineFull.trimmed(fineSize)
            val kickSlice = fineKick.trimmed(fineSize)
            val punchSlice = finePunch.trimmed(fineSize)
            val beaterSlice = fineBeater.trimmed(fineSize)
            val finePeriod0 = coarse.period * (hop.toDouble() / fineHop)
            val finePeriod = refineFinePeriod(fullSlice, kickSlice, punchSlice, beaterSlice, fineFps, finePeriod0)
            val anchorFine = anchorFineTransient(fullSlice, kickSlice, punchSlice, beaterSlice, fineFps, finePeriod)
            return Estimate(
                bpm = 60.0 * fineFps / finePeriod,
                anchorSec = anchorFine / fineFps,
                confidence = coarse.confidence
            )
        }
    }

    private data class Coarse(val period: Double, val confidence: Double)

    /**
     * Returns the tempo and the time of one beat in the analysed window.
     * Exposed for unit tests.
     */
    fun estimate(rawEnergy: FloatArray, fps: Double): Estimate? {
        val coarse = estimateCoarse(rawEnergy, null, null, fps) ?: return null
        val env = envelope(rawEnergy, fps)
        return Estimate(
            bpm = 60.0 * fps / coarse.period,
            anchorSec = anchor(env, coarse.period) / fps,
            confidence = coarse.confidence
        )
    }

    private fun estimateCoarse(
        rawFull: FloatArray,
        rawKick: FloatArray?,
        rawPunch: FloatArray?,
        fps: Double
    ): Coarse? {
        if (fps <= 0.0 || rawFull.size < 64) return null
        val n = rawFull.size
        val fullEnv = envelope(rawFull, fps)
        val kickEnv = rawKick?.let { envelope(it, fps) }
        val punchEnv = rawPunch?.let { envelope(it, fps) }
        val env = blendEnvelopes(punchEnv, kickEnv, fullEnv)
        val kickDominant = if (punchEnv != null && kickEnv != null) {
            blendTwo(punchEnv, kickEnv, 0.55, 0.45)
        } else {
            env
        }

        val minLag = max(2, (fps * 60.0 / MAX_BPM).roundToInt())
        val maxLag = min(n / 2, (fps * 60.0 / (MIN_BPM * 0.85)).roundToInt())
        if (maxLag <= minLag + 2) return null

        // Autocorrelation up to four beats of the slowest tempo.
        val top = min(n / 2, maxLag * 4 + 3)
        val acf = DoubleArray(top + 2)
        for (lag in minLag - 1..top) acf[lag] = correlation(env, lag)

        // A beat repeats after 2, 3 and 4 beats (a bar). Each value counts with its
        // neighbours since a beat period rarely matches a whole number of frames.
        val scores = DoubleArray(maxLag + 1)
        var bestScore = 0.0
        var total = 0.0
        for (lag in minLag..maxLag) {
            var score = 0.0
            for (m in 1..4) {
                var peak = 0.0
                for (k in lag * m - m / 2..min(top, lag * m + m / 2)) {
                    peak = max(peak, acf[k - 1] + acf[k] + acf[k + 1])
                }
                score += peak
            }
            scores[lag] = score
            total += score
            if (score > bestScore * 1.1) bestScore = score
        }
        if (bestScore <= 0.0) return null
        val confidence = bestScore * (maxLag - minLag + 1) / total

        // Collect strongest lag peaks and fold each (plus half/double octaves when in range) into [MIN_BPM, MAX_BPM).
        val folded = ArrayList<Double>()
        val used = BooleanArray(maxLag + 1)
        var picks = 0
        while (picks < CANDIDATES) {
            var pick = -1
            for (lag in minLag..maxLag) {
                if (!used[lag] && (pick < 0 || scores[lag] > scores[pick])) pick = lag
            }
            if (pick < 0) break
            picks++
            val from = max(minLag, (pick * 0.85).toInt())
            val to = min(maxLag, (pick * 1.15).toInt() + 1)
            for (k in from..to) used[k] = true
            val rough = peak(env, pick)
            if (rough < 4.0) continue
            var baseBpm = 60.0 * fps / rough
            while (baseBpm < MIN_BPM) baseBpm *= 2.0
            while (baseBpm >= MAX_BPM) baseBpm /= 2.0
            for (alt in doubleArrayOf(baseBpm, baseBpm * 2.0, baseBpm * 0.5)) {
                if (alt >= MIN_BPM && alt < MAX_BPM && folded.none { abs(it / alt - 1.0) < 0.008 }) {
                    folded.add(alt)
                }
            }
        }

        // Fit each candidate accurately using progressive horizon fitting so long tracks never skip narrow peaks.
        val fittedPeriods = ArrayList<Double>()
        val fittedScores = ArrayList<Double>()
        for (bpm in folded) {
            val fitted = fitPeriod(env, fps, 60.0 * fps / bpm)
            if (!(fitted >= 4.0)) continue
            val fittedBpm = 60.0 * fps / fitted
            if (fittedBpm < MIN_BPM * 0.98 || fittedBpm > MAX_BPM * 1.02) continue
            val sc = combScore(env, fitted, 0, n, COMB_BINS)
            fittedPeriods.add(fitted)
            fittedScores.add(sc)
        }
        if (fittedPeriods.isEmpty()) return null

        // Select winning candidate, guarding against false octave doubling when half-beats are mostly empty/hats
        // and recovering double-time techno (140..178 BPM) when kicks genuinely hit on every beat.
        var bestIdx = 0
        for (idx in 1 until fittedPeriods.size) {
            if (fittedScores[idx] > fittedScores[bestIdx]) bestIdx = idx
        }
        var bestPeriod = fittedPeriods[bestIdx]
        val halfPeriod = bestPeriod * 2.0 // half BPM (e.g. 160 -> 80)
        val halfBpm = 60.0 * fps / halfPeriod
        if (halfBpm >= MIN_BPM) {
            val altIdx = fittedPeriods.indices.firstOrNull { abs(fittedPeriods[it] / halfPeriod - 1.0) < 0.02 }
            if (altIdx != null) {
                val pSlow = fittedPeriods[altIdx]
                if (!hasAlternatingBeatPulse(env, kickDominant, pSlow)) {
                    bestPeriod = pSlow
                }
            }
        }

        // Refine over long autocorrelation lags, allowing slightly wider window if multi-beat tracking needs it.
        val period = refine(env, bestPeriod)
        return Coarse(period, if (confidence.isFinite()) confidence else 0.0)
    }

    /**
     * Checks whether the half-beat of [slowPeriod] genuinely carries strong rhythmic kicks/pulses
     * (e.g. 142 BPM vs 71 BPM), versus mostly empty or hat-only half-beats (e.g. 80 BPM vs 160 BPM).
     */
    private fun hasAlternatingBeatPulse(env: DoubleArray, kickDom: DoubleArray, slowPeriod: Double): Boolean {
        val bins = 64
        val wEnv = DoubleArray(bins)
        val wKick = DoubleArray(bins)
        for (i in env.indices) {
            val ph = i - floor(i / slowPeriod) * slowPeriod
            val b = min((ph / slowPeriod * bins).toInt(), bins - 1)
            wEnv[b] += env[i]
            wKick[b] += kickDom[i]
        }
        var peakBin = 0
        var peakVal = -1.0
        for (b in 0 until bins) {
            val v = wKick[(b + bins - 1) % bins] + wKick[b] + wKick[(b + 1) % bins]
            if (v > peakVal) {
                peakVal = v
                peakBin = b
            }
        }
        val mid = (peakBin + bins / 2) % bins
        val evenKick = peakVal
        val oddKick = maxOf(
            wKick[(mid + bins - 2) % bins] + wKick[(mid + bins - 1) % bins] + wKick[mid],
            wKick[(mid + bins - 1) % bins] + wKick[mid] + wKick[(mid + 1) % bins],
            wKick[mid] + wKick[(mid + 1) % bins] + wKick[(mid + 2) % bins]
        )
        val evenAll = wEnv[(peakBin + bins - 1) % bins] + wEnv[peakBin] + wEnv[(peakBin + 1) % bins]
        val oddAll = maxOf(
            wEnv[(mid + bins - 2) % bins] + wEnv[(mid + bins - 1) % bins] + wEnv[mid],
            wEnv[(mid + bins - 1) % bins] + wEnv[mid] + wEnv[(mid + 1) % bins],
            wEnv[mid] + wEnv[(mid + 1) % bins] + wEnv[(mid + 2) % bins]
        )
        val lagFast = max(1, (slowPeriod * 0.5).roundToInt())
        val lagSlow = max(2, slowPeriod.roundToInt())
        val acfFast = correlation(env, lagFast)
        val acfSlow = correlation(env, lagSlow)
        val halfRatio = if (evenKick > 0.0) oddKick / evenKick else if (evenAll > 0.0) oddAll / evenAll else 0.0
        return halfRatio >= 0.40 && acfFast >= acfSlow * 0.35
    }

    /** The final analysis keeps the octave the preview published, unless the two are not the same tempo. */
    fun sameOctave(bpm: Double, reference: Double): Double {
        if (reference <= 0.0 || bpm <= 0.0) return bpm
        return listOf(bpm / 2.0, bpm, bpm * 2.0).firstOrNull { abs(it / reference - 1.0) < 0.04 } ?: bpm
    }

    /** Causal diode peak-hold envelope: zero attack delay, bridges 50–120 Hz half-cycle dips. */
    private fun diodePeak(raw: FloatArray, fps: Double, releaseSec: Double): FloatArray {
        val out = FloatArray(raw.size)
        val decay = exp(-1.0 / max(1.0, fps * releaseSec))
        var held = 0.0
        for (i in raw.indices) {
            val v = raw[i].toDouble().coerceAtLeast(0.0)
            held = max(v, held * decay)
            out[i] = held.toFloat()
        }
        return out
    }

    /** Scale-invariant log-flux onset curve minus slow local background. */
    private fun envelope(rawEnergy: FloatArray, fps: Double): DoubleArray {
        val n = rawEnergy.size
        if (n < 2) return DoubleArray(n)
        var maxE = 0.0
        var sumE = 0.0
        for (i in 0 until n) {
            val v = rawEnergy[i].toDouble().coerceAtLeast(0.0)
            if (v > maxE) maxE = v
            sumE += v
        }
        if (maxE <= 1e-12) return DoubleArray(n)
        val meanE = sumE / n
        val ref = max(maxE * 0.08, meanE * 2.5)
        val gain = 12.0 / ref
        val onset = DoubleArray(n)
        var prevLog = ln(1.0 + gain * rawEnergy[0].toDouble().coerceAtLeast(0.0))
        for (i in 1 until n) {
            val curLog = ln(1.0 + gain * rawEnergy[i].toDouble().coerceAtLeast(0.0))
            onset[i] = max(0.0, curLog - prevLog)
            prevLog = curLog
        }
        val window = max(4, (fps * 0.35).roundToInt())
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + onset[i]
        val env = DoubleArray(n)
        for (i in 0 until n) {
            val from = max(0, i - window)
            val to = min(n, i + window + 1)
            val localMean = (prefix[to] - prefix[from]) / (to - from)
            env[i] = max(0.0, onset[i] - localMean)
        }
        return env
    }

    private fun rmsNorm(env: DoubleArray): Double {
        var sq = 0.0
        for (v in env) sq += v * v
        return if (sq > 1e-18) sqrt(sq / env.size) else 0.0
    }

    private fun blendTwo(a: DoubleArray, b: DoubleArray, wa: Double, wb: Double): DoubleArray =
        blendThree(a, b, null, wa, wb, 0.0)

    private fun blendEnvelopes(
        punch: DoubleArray?,
        kick: DoubleArray?,
        full: DoubleArray
    ): DoubleArray {
        if (punch == null || kick == null) return full
        return blendThree(punch, kick, full, 0.45, 0.35, 0.20)
    }

    /** Normalized weighted sum across up to three onset envelopes; skips silent bands cleanly. */
    private fun blendThree(
        a: DoubleArray,
        b: DoubleArray,
        c: DoubleArray?,
        wa: Double,
        wb: Double,
        wc: Double
    ): DoubleArray {
        val na = rmsNorm(a)
        val nb = rmsNorm(b)
        val nc = c?.let(::rmsNorm) ?: 0.0
        val sa = if (na > 0.0) wa / na else 0.0
        val sb = if (nb > 0.0) wb / nb else 0.0
        val wFallback = if (sa == 0.0 && sb == 0.0) 1.0 else wc
        val sc = if (c != null && nc > 0.0) wFallback / nc else 0.0
        val n = a.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            out[i] = a[i] * sa + b[i] * sb + (if (c != null) c[i] * sc else 0.0)
        }
        return out
    }

    /** Mean product of the envelope with itself [lag] frames later. */
    private fun correlation(env: DoubleArray, lag: Int): Double {
        if (lag <= 0 || lag >= env.size) return 0.0
        var sum = 0.0
        for (i in lag until env.size) sum += env[i] * env[i - lag]
        return sum / (env.size - lag)
    }

    /** Position, finer than one frame, of the autocorrelation peak within [radius] lags of [center]. */
    private fun peak(env: DoubleArray, center: Int, radius: Int = 2): Double {
        var best = center
        var top = -1.0
        for (lag in max(1, center - radius)..min(env.size - 1, center + radius)) {
            val value = correlation(env, lag)
            if (value > top) {
                top = value
                best = lag
            }
        }
        val before = correlation(env, best - 1)
        val after = correlation(env, best + 1)
        val curve = before - 2.0 * top + after
        return if (curve < 0.0) best + (0.5 * (before - after) / curve).coerceIn(-0.5, 0.5) else best.toDouble()
    }

    /** Active sub-window [from, to) of [len] frames carrying the strongest rhythmic onset energy. */
    private fun activeSlice(env: DoubleArray, len: Int): Pair<Int, Int> {
        if (env.size <= len) return 0 to env.size
        var sum = 0.0
        for (i in 0 until len) sum += env[i]
        var bestSum = sum
        var bestStart = 0
        for (i in len until env.size) {
            sum += env[i] - env[i - len]
            if (sum > bestSum) {
                bestSum = sum
                bestStart = i - len + 1
            }
        }
        return bestStart to min(env.size, bestStart + len)
    }

    /** Progressive-horizon comb search: skips intros cleanly on pass 1 and zooms to full-track sharpness without aliasing. */
    private fun fitPeriod(env: DoubleArray, fps: Double, p0: Double): Double {
        val (s25, e25) = activeSlice(env, (fps * 26.0).roundToInt())
        var period = searchPeriod(env, p0, 0.035, 128, s25, e25, COMB_WIDE_BINS)
        val (s90, e90) = activeSlice(env, (fps * 95.0).roundToInt())
        period = searchPeriod(env, period, 0.0045, 72, s90, e90, COMB_BINS)
        period = searchPeriod(env, period, 0.0009, 80, 0, env.size, COMB_BINS)
        period = searchPeriod(env, period, 0.00012, 32, 0, env.size, COMB_BINS)
        return period
    }

    private fun searchPeriod(
        env: DoubleArray,
        center: Double,
        reach: Double,
        steps: Int,
        from: Int,
        to: Int,
        bins: Int
    ): Double {
        var best = center
        var bestScore = -1.0
        for (j in 0..steps) {
            val period = center * (1.0 + reach * (2.0 * j / steps - 1.0))
            val score = combScore(env, period, from, to, bins)
            if (score > bestScore) {
                bestScore = score
                best = period
            }
        }
        return best
    }

    private fun combScore(env: DoubleArray, period: Double, from: Int, to: Int, bins: Int): Double {
        if (!(period > 1.0)) return 0.0
        val weight = DoubleArray(bins)
        for (i in from until to) {
            val v = env[i]
            if (v <= 0.0) continue
            val phase = i - floor(i / period) * period
            weight[min((phase / period * bins).toInt(), bins - 1)] += v
        }
        var best = -1.0
        for (bin in 0 until bins) {
            val around = weight[(bin + bins - 1) % bins] + weight[bin] + weight[(bin + 1) % bins]
            if (around > best) best = around
        }
        return best
    }

    /**
     * Follows the beat to 2, 4, 8 ... beats with a parabolic fit on the autocorrelation;
     * rejects wild outlier jumps while still tracking multi-beat locks across breakdowns.
     */
    private fun refine(env: DoubleArray, period: Double): Double {
        var refined = period
        var beats = 2
        while (true) {
            val lag = (beats * refined).roundToInt()
            val radius = min(8, max(2, beats / 8))
            if (lag + radius >= env.size) break
            val step = peak(env, lag, radius) / beats
            if (step > 0.0 && abs(step / refined - 1.0) < 0.004) refined = step
            beats *= 2
        }
        return refined
    }

    /** Linear amplitude flux of a diode-smoothed curve: avoids boosting offbeat quiet-to-bass gaps over kick-on-bass-tail. */
    private fun ampFlux(smoothed: FloatArray): DoubleArray {
        val n = smoothed.size
        val out = DoubleArray(n)
        var prev = sqrt(smoothed[0].toDouble().coerceAtLeast(0.0))
        for (i in 1 until n) {
            val cur = sqrt(smoothed[i].toDouble().coerceAtLeast(0.0))
            out[i] = max(0.0, cur - prev)
            prev = cur
        }
        return out
    }

    /**
     * Refines [finePeriod0] (~1 ms resolution) using weighted kick+punch+beater+full salient peaks:
     * sweeps a broad window on the dense core section first, then full-track sharp sweeps down
     * to a 2 ms kernel so multi-minute drift stays under ~1 ms.
     */
    private fun refineFinePeriod(
        fineFull: FloatArray,
        fineKick: FloatArray,
        finePunch: FloatArray,
        fineBeater: FloatArray,
        fineFps: Double,
        finePeriod0: Double
    ): Double {
        val punchEnv = envelope(diodePeak(finePunch, fineFps, 0.007), fineFps)
        val beaterEnv = ampFlux(diodePeak(fineBeater, fineFps, 0.005))
        val kickEnv = envelope(diodePeak(fineKick, fineFps, 0.010), fineFps)
        val fullEnv = envelope(fineFull, fineFps)
        val combinedLow = blendEnvelopes(beaterEnv, punchEnv, kickEnv)
        val env = blendEnvelopes(punchEnv, combinedLow, fullEnv)
        val n = env.size

        val chunk = max(32, (fineFps * 0.35).roundToInt())
        val rawIdx = IntArray(n / chunk + 2)
        val rawVal = DoubleArray(n / chunk + 2)
        var rawCount = 0
        var sumV = 0.0
        var i = 1
        while (i < n - 1) {
            val end = min(n - 1, i + chunk)
            var bestAt = -1
            var bestV = 0.0
            for (k in i until end) {
                val v = env[k]
                if (v > bestV && v >= env[k - 1] && v >= env[k + 1]) {
                    bestV = v
                    bestAt = k
                }
            }
            if (bestAt >= 0 && bestV > 0.0) {
                rawIdx[rawCount] = bestAt
                rawVal[rawCount] = bestV
                sumV += bestV
                rawCount++
            }
            i = end
        }
        if (rawCount < 8) return finePeriod0

        // Drop silent intro / breakdown noise below 15% of mean peak strength.
        val minVal = (sumV / rawCount) * 0.15
        val peakIdx = IntArray(rawCount)
        val peakVal = DoubleArray(rawCount)
        var count = 0
        for (p in 0 until rawCount) {
            if (rawVal[p] >= minVal) {
                peakIdx[count] = rawIdx[p]
                peakVal[count] = rawVal[p]
                count++
            }
        }
        if (count < 8) return finePeriod0

        // Locate the contiguous ~45 s window carrying highest rhythmic kick energy.
        val coreWin = fineFps * 45.0
        var coreFrom = 0
        var coreTo = count
        if (peakIdx[count - 1] - peakIdx[0] > coreWin) {
            var hiSum = 0.0
            var curSum = 0.0
            var left = 0
            var bestLeft = 0
            var bestRight = count
            for (right in 0 until count) {
                curSum += peakVal[right]
                while (peakIdx[right] - peakIdx[left] > coreWin && left < right) {
                    curSum -= peakVal[left]
                    left++
                }
                if (curSum > hiSum) {
                    hiSum = curSum
                    bestLeft = left
                    bestRight = right + 1
                }
            }
            coreFrom = bestLeft
            coreTo = bestRight
        }

        fun foldScore(period: Double, from: Int, to: Int, kernelRadius: Int): Double {
            val buckets = max(16, ceil(period).toInt())
            val bins = DoubleArray(buckets)
            for (p in from until to) {
                val ph = peakIdx[p] - floor(peakIdx[p] / period) * period
                bins[min(ph.toInt(), buckets - 1)] += peakVal[p]
            }
            var best = 0.0
            for (b in 0 until buckets) {
                var s = bins[b]
                for (r in 1..kernelRadius) {
                    val w = 1.0 - r.toDouble() / (kernelRadius + 1)
                    s += w * (bins[(b + buckets - r) % buckets] + bins[(b + r) % buckets])
                }
                if (s > best) best = s
            }
            return best
        }

        var bestP = finePeriod0
        // Stage 1: wide ±0.50% sweep on the dense core (radius 8 ms) avoids aliasing on long tracks.
        run {
            var bestS = foldScore(bestP, coreFrom, coreTo, 8)
            val center = bestP
            val steps = 96
            for (s in 0..steps) {
                val p = center * (1.0 + 0.005 * (2.0 * s / steps - 1.0))
                val sc = foldScore(p, coreFrom, coreTo, 8)
                if (sc > bestS) {
                    bestS = sc
                    bestP = p
                }
            }
        }
        // Stage 2 & 3: full-track sweeps tapering kernel down to ±2 ms for sub-millihertz kick locking.
        val sweeps = arrayOf(
            Triple(0.00055, 72, 4),
            Triple(0.00006, 64, 2)
        )
        for ((reach, steps, radius) in sweeps) {
            val center = bestP
            var bestS = foldScore(bestP, 0, count, radius)
            for (s in 0..steps) {
                val p = center * (1.0 + reach * (2.0 * s / steps - 1.0))
                val sc = foldScore(p, 0, count, radius)
                if (sc > bestS) {
                    bestS = sc
                    bestP = p
                }
            }
        }
        return bestP
    }

    /**
     * Folds ~1 ms diode-smoothed energy curves across one beat:
     * - [fineKick] (< 125 Hz) + [finePunch] (< 360 Hz) isolate the true kick beats, ignoring offbeat hats;
     * - within the kick beat window, [finePunch] locates the beater/punch attack transient directly
     *   (immune to > 1 kHz pre-shifted claps and hats) and places the anchor on the steep 30% rising edge
     *   into the kick crest. Falls back to [fineFull] only when low/mid bands are empty.
     */
    private fun anchorFineTransient(
        fineFull: FloatArray,
        fineKick: FloatArray,
        finePunch: FloatArray,
        fineBeater: FloatArray,
        fineFps: Double,
        period: Double
    ): Double {
        val buckets = ceil(period).toInt()
        if (buckets <= 4 || fineFull.size < 16) return 0.0
        val kickSmooth = diodePeak(fineKick, fineFps, 0.010)
        val punchSmooth = diodePeak(finePunch, fineFps, 0.007)
        val beaterSmooth = diodePeak(fineBeater, fineFps, 0.005)
        // Linear amplitude flux is immune to silence-to-bass ratio inflation when a short kick decays before an offbeat sub bassline.
        val beaterFlux = ampFlux(beaterSmooth)
        val punchFlux = ampFlux(punchSmooth)
        val kickFlux = ampFlux(kickSmooth)
        val punchEnv = envelope(punchSmooth, fineFps)
        val fullEnv = envelope(fineFull, fineFps)

        val useFullFallback = rmsNorm(punchEnv) < rmsNorm(fullEnv) * 0.04
        val activeFlux = if (useFullFallback) fullEnv else punchEnv

        val foldKickBeat = DoubleArray(buckets)
        val foldBeater = DoubleArray(buckets)
        val foldFlux = DoubleArray(buckets)
        val foldAmp = DoubleArray(buckets)
        val counts = IntArray(buckets)

        val nb = rmsNorm(beaterFlux).let { if (it > 0.0) 1.0 / it else 0.0 }
        val np = rmsNorm(punchFlux).let { if (it > 0.0) 1.0 / it else 0.0 }
        val nk = rmsNorm(kickFlux).let { if (it > 0.0) 1.0 / it else 0.0 }

        for (i in fineFull.indices) {
            val ph = i - floor(i / period) * period
            val b = min(ph.toInt(), buckets - 1)
            // Beat selection combines steep kick beater (125–360 Hz), punch (< 360 Hz) and sub (< 125 Hz) amplitude rise.
            foldKickBeat[b] += beaterFlux[i] * nb * 0.45 + punchFlux[i] * np * 0.40 + kickFlux[i] * nk * 0.15
            foldBeater[b] += beaterFlux[i]
            foldFlux[b] += activeFlux[i]
            val ampSample = if (useFullFallback) fineFull[i] else punchSmooth[i]
            foldAmp[b] += sqrt(ampSample.toDouble().coerceAtLeast(0.0))
            counts[b]++
        }
        for (b in 0 until buckets) {
            if (counts[b] > 0) foldAmp[b] /= counts[b]
        }

        // 1. Find unmistakable kick beat cluster (~11 ms smoothing; steep punch+beater beats slow bass swells).
        val smoothR = max(2, (fineFps * 0.005).roundToInt())
        var kickPeakBin = 0
        var bestKick = -1.0
        for (b in 0 until buckets) {
            var sum = 0.0
            for (d in -smoothR..smoothR) {
                val idx = (b + d + buckets) % buckets
                sum += if (useFullFallback) foldFlux[idx] else foldKickBeat[idx]
            }
            if (sum > bestKick) {
                bestKick = sum
                kickPeakBin = b
            }
        }

        // 2. Locate primary attack transient peak in [-30 ms .. +12 ms] around the kick cluster.
        val searchBack = (fineFps * 0.030).roundToInt()
        val searchFwd = (fineFps * 0.012).roundToInt()
        val fluxScale = foldFlux.maxOrNull()?.takeIf { it > 0.0 }?.let { 1.0 / it } ?: 0.0
        val beaterScale = foldBeater.maxOrNull()?.takeIf { it > 0.0 }?.let { 1.0 / it } ?: 0.0
        val fineAtkCurve = if (useFullFallback) foldFlux else DoubleArray(buckets) { idx ->
            foldFlux[idx] * fluxScale * 0.5 + foldBeater[idx] * beaterScale * 0.5
        }
        var maxAtk = 0.0
        var atkPeakOffset = 0
        for (d in -searchBack..searchFwd) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            if (fineAtkCurve[idx] > maxAtk) {
                maxAtk = fineAtkCurve[idx]
                atkPeakOffset = d
            }
        }
        if (maxAtk <= 0.0) return kickPeakBin.toDouble()

        // Prefer an earlier sharp click transient immediately preceding the main body spike (within -10 ms, >= 45% peak).
        val clickLookback = (fineFps * 0.010).roundToInt()
        var initialAtkOffset = atkPeakOffset
        for (d in max(-searchBack, atkPeakOffset - clickLookback)..atkPeakOffset) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            val prev = ((kickPeakBin + d - 1) % buckets + buckets) % buckets
            val next = ((kickPeakBin + d + 1) % buckets + buckets) % buckets
            if (fineAtkCurve[idx] >= maxAtk * 0.45 && fineAtkCurve[idx] >= fineAtkCurve[prev] && fineAtkCurve[idx] >= fineAtkCurve[next]) {
                initialAtkOffset = d
                break
            }
        }

        // 3. Measure pre-kick quiet trough ~[initialAtk - 35 ms .. initialAtk - 6 ms] strictly before the kick rises.
        val floorFar = (fineFps * 0.035).roundToInt()
        val floorNear = (fineFps * 0.006).roundToInt()
        var preFloor = Double.MAX_VALUE
        for (d in (initialAtkOffset - floorFar)..(initialAtkOffset - floorNear)) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            if (foldAmp[idx] < preFloor) preFloor = foldAmp[idx]
        }
        if (preFloor == Double.MAX_VALUE) preFloor = 0.0

        // 4. Measure initial punch crest height around [initialAtk - 1 ms .. initialAtk + 10 ms],
        // and locate the 30% rising front climbing into the kick crest.
        val crestFwd = (fineFps * 0.010).roundToInt()
        var crestAmp = 0.0
        for (d in (initialAtkOffset - 1)..(initialAtkOffset + crestFwd)) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            if (foldAmp[idx] > crestAmp) crestAmp = foldAmp[idx]
        }
        val thresh = preFloor + 0.30 * max(0.0, crestAmp - preFloor)
        var footOffset = initialAtkOffset.toDouble()
        val stepBackLim = min((fineFps * 0.012).roundToInt(), searchBack + initialAtkOffset + 2)
        val scanStart = initialAtkOffset - stepBackLim
        val scanEnd = initialAtkOffset + (fineFps * 0.004).roundToInt()
        for (o in scanStart..scanEnd) {
            val b0 = ((kickPeakBin + o - 1) % buckets + buckets) % buckets
            val b1 = ((kickPeakBin + o) % buckets + buckets) % buckets
            val a0 = foldAmp[b0]
            val a1 = foldAmp[b1]
            if (a1 >= thresh && a0 <= thresh && a1 > a0) {
                val frac = ((thresh - a0) / (a1 - a0)).coerceIn(0.0, 1.0)
                footOffset = o - 0.5 + frac
                break
            }
        }
        var a = kickPeakBin + footOffset
        a -= floor(a / period) * period
        return a
    }

    /**
     * Folds the whole stretch onto one beat and finds the leading attack of the kick
     * for direct energy-array estimates (unit tests).
     */
    private fun anchor(env: DoubleArray, period: Double): Double {
        val bins = ceil(period).toInt()
        if (bins <= 0) return 0.0
        val weight = DoubleArray(bins)
        val moment = DoubleArray(bins)
        for (i in env.indices) {
            val phase = i - floor(i / period) * period
            val bin = min(phase.toInt(), bins - 1)
            weight[bin] += env[i]
            moment[bin] += env[i] * phase
        }
        var best = 0
        var heaviest = -1.0
        for (bin in 0 until bins) {
            val w = weight[(bin + bins - 1) % bins] + weight[bin] + weight[(bin + 1) % bins]
            if (w > heaviest) {
                heaviest = w
                best = bin
            }
        }
        var peakBin = best
        if (weight[(best + bins - 1) % bins] > weight[(best + 1) % bins] * 1.15 &&
            weight[(best + bins - 1) % bins] >= weight[best] * 0.45
        ) {
            peakBin = (best + bins - 1) % bins
        }
        var mass = 0.0
        var sum = 0.0
        for (d in -1..0) {
            val bin = (peakBin + d + bins) % bins
            val turn = if (peakBin + d < 0) -period else if (peakBin + d >= bins) period else 0.0
            mass += weight[bin]
            sum += moment[bin] + turn * weight[bin]
        }
        val trail = (peakBin + 1) % bins
        val trailWeight = min(weight[trail], weight[peakBin] * 0.5)
        if (trailWeight > 0.0 && weight[trail] > 0.0) {
            val turn = if (peakBin + 1 >= bins) period else 0.0
            val scale = trailWeight / weight[trail]
            mass += trailWeight
            sum += (moment[trail] + turn * weight[trail]) * scale
        }
        if (mass <= 0.0) return 0.0
        var a = sum / mass
        a -= floor(a / period) * period
        return a
    }

    /** Below this the analysis reads the next octave up (50 BPM is 100, not a very slow pulse). */
    private const val MIN_BPM = 70.0

    /** Above this it reads the next octave down. One octave keeps 174 out of 87. */
    private const val MAX_BPM = 180.0

    /** Longest span the onset collector keeps: the grid never uses more than ten minutes. */
    private const val MAX_ANALYSIS_SECONDS = 600.0

    private const val CANDIDATES = 8
    private const val COMB_WIDE_BINS = 32
    private const val COMB_BINS = 64
    private const val KICK_HZ = 125.0
    private const val PUNCH_HZ = 360.0
}

/** The array itself once it is exactly [n] long, so a pre-sized analysis run copies nothing. */
private fun FloatArray.trimmed(n: Int): FloatArray = if (n == size) this else copyOf(n)

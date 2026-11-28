package io.github.timotheegrollier.flx4pocket

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Beat grid estimation from onset energies: the tempo to a thousandth of a BPM,
 * so a grid holds for a whole track, and the time of one beat.
 *
 * The tempo comes from the autocorrelation of the onset envelope; its strongest
 * lags are folded into one octave (70 to 180 BPM, where 174 is not 87 and 80
 * stays 80) and a comb search over the whole stretch says which one really runs
 * through the track. The beat is then followed over many bars, where a fraction
 * of a frame is a hundredth of a BPM. The phase is measured on the kick band
 * alone, so the grid sits on the kick drum and not on an offbeat hat.
 *
 * It is intentionally dependency-free and Android-free. When the estimate has
 * a low confidence the UI marks the BPM with "~", and the grid can always be
 * corrected by tapping the tempo.
 */
object BpmAnalyzer {

    data class Result(
        val bpm: Double,
        val anchorSec: Double,
        val confidence: Double,
        val durationSec: Double
    )

    data class Estimate(val bpm: Double, val anchorSec: Double, val confidence: Double)

    /** Collects the short-time energy of a PCM stream, the input of [estimate]. */
    class Onsets(private val sampleRate: Int) {
        private val hop = max(64, sampleRate / 172)
        private val fineHop = max(16, sampleRate / 1000)
        private val kickAlpha = 1.0 - exp(-2.0 * Math.PI * KICK_HZ / sampleRate)
        private var energies = FloatArray(16_384)
        private var kicks = FloatArray(16_384)
        private var size = 0
        private var sum = 0.0
        private var kickSum = 0.0
        private var kick = 0.0
        private var count = 0

        private var fineFull = FloatArray(32_768)
        private var fineKick = FloatArray(32_768)
        private var fineSize = 0
        private var fineSum = 0.0
        private var fineKickSum = 0.0
        private var fineCount = 0

        val seconds: Double get() = size.toDouble() * hop / sampleRate

        fun add(stereo: FloatArray, frames: Int) {
            for (f in 0 until frames) {
                val mono = (stereo[f * 2] + stereo[f * 2 + 1]) * 0.5
                // One-pole low pass: the kick and the bass, which mark the beat.
                kick += kickAlpha * (mono - kick)
                val sq = mono * mono
                val ksq = kick * kick
                sum += sq
                kickSum += ksq
                fineSum += sq
                fineKickSum += ksq
                if (++count == hop) {
                    if (size == energies.size) {
                        energies = energies.copyOf(size * 2)
                        kicks = kicks.copyOf(size * 2)
                    }
                    energies[size] = (sum / hop).toFloat()
                    kicks[size] = (kickSum / hop).toFloat()
                    size++
                    sum = 0.0
                    kickSum = 0.0
                    count = 0
                }
                if (++fineCount == fineHop) {
                    if (fineSize == fineFull.size) {
                        fineFull = fineFull.copyOf(fineSize * 2)
                        fineKick = fineKick.copyOf(fineSize * 2)
                    }
                    fineFull[fineSize] = (fineSum / fineHop).toFloat()
                    fineKick[fineSize] = (fineKickSum / fineHop).toFloat()
                    fineSize++
                    fineSum = 0.0
                    fineKickSum = 0.0
                    fineCount = 0
                }
            }
        }

        /** Null when there is less than eight seconds of audio or no clear pulse. */
        fun estimate(): Estimate? {
            if (seconds < 8.0) return null
            val fps = sampleRate.toDouble() / hop
            val rawE = energies.copyOf(size)
            val rawK = kicks.copyOf(size)
            val coarse = estimateCoarse(rawE, rawK, fps) ?: return null
            if (fineSize < 256) {
                val kEnv = envelope(rawK, fps)
                return Estimate(60.0 * fps / coarse.period, anchor(kEnv, coarse.period) / fps, coarse.confidence)
            }
            val fineFps = sampleRate.toDouble() / fineHop
            val fullSlice = fineFull.copyOf(fineSize)
            val kickSlice = fineKick.copyOf(fineSize)
            val finePeriod0 = coarse.period * (hop.toDouble() / fineHop)
            val finePeriod = refineFinePeriod(fullSlice, fineFps, finePeriod0)
            val anchorFine = anchorFineTransient(fullSlice, kickSlice, fineFps, finePeriod)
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
        val coarse = estimateCoarse(rawEnergy, null, fps) ?: return null
        val env = envelope(rawEnergy, fps)
        return Estimate(
            bpm = 60.0 * fps / coarse.period,
            anchorSec = anchor(env, coarse.period) / fps,
            confidence = coarse.confidence
        )
    }

    private fun estimateCoarse(rawEnergy: FloatArray, kickEnergy: FloatArray?, fps: Double): Coarse? {
        if (fps <= 0.0 || rawEnergy.size < 64) return null
        val n = rawEnergy.size
        val env = envelope(rawEnergy, fps)

        val minLag = max(2, (fps * 60.0 / MAX_BPM).roundToInt())
        val maxLag = min(n / 2, (fps * 60.0 / (MIN_BPM * 0.85)).roundToInt())
        if (maxLag <= minLag + 2) return null

        // Autocorrelation up to four beats of the slowest tempo.
        val top = min(n / 2, maxLag * 4 + 3)
        val acf = DoubleArray(top + 2)
        for (lag in minLag - 1..top) acf[lag] = correlation(env, lag)

        // A beat also repeats after 2, 3 and 4 beats (a bar). Each value counts
        // with its neighbours, since a beat rarely lasts a whole number of frames.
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

        // Not just the shortest lag: a syncopated bar can make a multiple look
        // stronger than the beat, and the octave may be either side of it. Every
        // candidate is folded into one octave, then the comb search says which
        // period really explains the onsets over the whole stretch.
        val folded = ArrayList<Double>()
        val used = BooleanArray(maxLag + 1)
        while (folded.size < CANDIDATES) {
            var pick = -1
            for (lag in minLag..maxLag) {
                if (!used[lag] && (pick < 0 || scores[lag] > scores[pick])) pick = lag
            }
            if (pick < 0) break
            val from = max(minLag, (pick * 0.85).toInt())
            val to = min(maxLag, (pick * 1.15).toInt() + 1)
            for (k in from..to) used[k] = true
            val rough = peak(env, pick)
            if (rough < 4.0) continue
            var bpm = 60.0 * fps / rough
            while (bpm < MIN_BPM) bpm *= 2.0
            while (bpm >= MAX_BPM) bpm /= 2.0
            if (folded.none { abs(it / bpm - 1.0) < 0.008 }) folded.add(bpm)
        }

        var bestPeriod = 0.0
        var bestComb = -1.0
        for (bpm in folded) {
            val fitted = fitPeriod(env, fps, 60.0 * fps / bpm)
            if (!(fitted >= 4.0)) continue
            val fittedBpm = 60.0 * fps / fitted
            if (fittedBpm < MIN_BPM * 0.98 || fittedBpm > MAX_BPM * 1.02) continue
            val score = combScore(env, fitted)
            if (score > bestComb) {
                bestComb = score
                bestPeriod = fitted
            }
        }
        if (bestPeriod <= 0.0) return null
        // The comb picks the octave; a few autocorrelation peaks over many beats then
        // place the period to a hundredth of a BPM, which one beat cannot tell.
        val period = refine(env, bestPeriod)
        return Coarse(period, if (confidence.isFinite()) confidence else 0.0)
    }

    /** The final analysis keeps the octave the preview published, unless the two are not the same tempo. */
    fun sameOctave(bpm: Double, reference: Double): Double {
        if (reference <= 0.0 || bpm <= 0.0) return bpm
        return listOf(bpm / 2.0, bpm, bpm * 2.0).firstOrNull { abs(it / reference - 1.0) < 0.04 } ?: bpm
    }

    /** Onset energy: normalized log-rise of the short-time energy, minus its slow average. */
    private fun envelope(rawEnergy: FloatArray, fps: Double): DoubleArray {
        val n = rawEnergy.size
        var maxE = 0.0
        for (i in 0 until n) if (rawEnergy[i] > maxE) maxE = rawEnergy[i].toDouble()
        val gain = if (maxE > 1e-9 && maxE < 0.5) 1.0 / maxE else 1.0
        val onset = DoubleArray(n)
        for (i in 1 until n) {
            onset[i] = max(0.0, ln(1.0 + gain * rawEnergy[i]) - ln(1.0 + gain * rawEnergy[i - 1]))
        }
        // Remove the slow envelope so the autocorrelation sees transients rather
        // than the overall loudness of the track.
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

    /** Mean product of the envelope with itself [lag] frames later. */
    private fun correlation(env: DoubleArray, lag: Int): Double {
        if (lag <= 0 || lag >= env.size) return 0.0
        var sum = 0.0
        for (i in lag until env.size) sum += env[i] * env[i - lag]
        return sum / (env.size - lag)
    }

    /** Position, finer than one frame, of the autocorrelation peak within two lags of [center]. */
    private fun peak(env: DoubleArray, center: Int): Double {
        var best = center
        var top = -1.0
        for (lag in center - 2..center + 2) {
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

    /** Wide, then fine: the comb peaks only when the period holds over the whole stretch. */
    private fun fitPeriod(env: DoubleArray, fps: Double, p0: Double): Double {
        var period = searchPeriod(env, p0, 0.035, 40)
        period = searchPeriod(env, period, 0.0018, 24)
        return period
    }

    private fun searchPeriod(env: DoubleArray, center: Double, reach: Double, steps: Int): Double {
        var best = center
        var bestScore = -1.0
        for (j in 0..steps) {
            val period = center * (1.0 + reach * (2.0 * j / steps - 1.0))
            val score = combScore(env, period)
            if (score > bestScore) {
                bestScore = score
                best = period
            }
        }
        return best
    }

    private fun combScore(env: DoubleArray, period: Double): Double {
        if (!(period > 1.0)) return 0.0
        val weight = DoubleArray(COMB_BINS)
        for (i in env.indices) {
            val phase = i - floor(i / period) * period
            weight[min((phase / period * COMB_BINS).toInt(), COMB_BINS - 1)] += env[i]
        }
        var best = -1.0
        for (bin in 0 until COMB_BINS) {
            val around = weight[(bin + COMB_BINS - 1) % COMB_BINS] + weight[bin] + weight[(bin + 1) % COMB_BINS]
            if (around > best) best = around
        }
        return best
    }

    /**
     * Follows the beat to 2, 4, 8 ... beats with a parabolic fit on the autocorrelation: a
     * fraction of a frame at a lag of minutes is a hundredth of a BPM, and the fit is
     * rejected if it moves the period by more than 1 %.
     */
    private fun refine(env: DoubleArray, period: Double): Double {
        var refined = period
        var beats = 2
        while (true) {
            val lag = (beats * refined).roundToInt()
            if (lag + 2 >= env.size) break
            val step = peak(env, lag) / beats
            // A wild peak belongs to something else: keep the last good period.
            if (step > 0.0 && abs(step / refined - 1.0) < 0.005) refined = step
            beats *= 2
        }
        return refined
    }

    /**
     * Refines [finePeriod0] (~1 ms resolution) by sweeping a narrow window around it and
     * maximizing the folded 2-ms kick onset concentration across salient peaks over the
     * whole track, preventing multi-minute phase drift that smears kick anchors.
     */
    private fun refineFinePeriod(fineFull: FloatArray, fineFps: Double, finePeriod0: Double): Double {
        val env = envelope(fineFull, fineFps)
        val n = env.size
        // Pick top salient onset peaks in every ~0.5 s chunk so work stays < 0.2 ms even on 10 min tracks.
        val chunk = max(32, (fineFps * 0.45).roundToInt())
        val peakIdx = IntArray(n / chunk + 2)
        val peakVal = DoubleArray(n / chunk + 2)
        var count = 0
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
                peakIdx[count] = bestAt
                peakVal[count] = bestV
                count++
            }
            i = end
        }
        if (count < 8) return finePeriod0

        fun phasePeakScore(period: Double): Double {
            val buckets = max(16, ceil(period).toInt())
            val bins = DoubleArray(buckets)
            for (p in 0 until count) {
                val ph = peakIdx[p] - floor(peakIdx[p] / period) * period
                val b = min(ph.toInt(), buckets - 1)
                bins[b] += peakVal[p]
            }
            var best = 0.0
            for (b in 0 until buckets) {
                val s = bins[(b + buckets - 1) % buckets] + bins[b] + bins[(b + 1) % buckets]
                if (s > best) best = s
            }
            return best
        }

        var bestP = finePeriod0
        var bestS = phasePeakScore(finePeriod0)
        // Broad local sweep +-0.12% then ultra-fine +-0.015%.
        val sweeps = arrayOf(0.0012 to 48, 0.00015 to 32)
        for ((reach, steps) in sweeps) {
            val center = bestP
            for (s in 0..steps) {
                val p = center * (1.0 + reach * (2.0 * s / steps - 1.0))
                val sc = phasePeakScore(p)
                if (sc > bestS) {
                    bestS = sc
                    bestP = p
                }
            }
        }
        return bestP
    }

    /**
     * Folds ~1 ms energy curves across one beat: [fineKick] isolates the low-frequency kick
     * beats (never offbeat hats), while [fineFull] locates the exact full-band leading transient
     * rise (`t_0`) preceding the sub body so kick attacks lock cleanly to < 1 ms.
     */
    private fun anchorFineTransient(
        fineFull: FloatArray,
        fineKick: FloatArray,
        fineFps: Double,
        period: Double
    ): Double {
        val buckets = ceil(period).toInt()
        if (buckets <= 4 || fineFull.size < 16) return 0.0
        val kickEnv = envelope(fineKick, fineFps)
        val attackEnv = envelope(fineFull, fineFps)

        val foldKick = DoubleArray(buckets)
        val foldAttack = DoubleArray(buckets)
        val foldAmp = DoubleArray(buckets)
        val counts = IntArray(buckets)

        for (i in fineFull.indices) {
            val ph = i - floor(i / period) * period
            val b = min(ph.toInt(), buckets - 1)
            foldKick[b] += kickEnv[i]
            foldAttack[b] += attackEnv[i]
            foldAmp[b] += kotlin.math.sqrt(fineFull[i].toDouble().coerceAtLeast(0.0))
            counts[b]++
        }
        for (b in 0 until buckets) {
            if (counts[b] > 0) foldAmp[b] /= counts[b]
        }

        // 1. Find unmistakable low-frequency kick beat cluster (~17 ms smoothing window).
        val smoothR = max(2, (fineFps * 0.008).roundToInt())
        var kickPeakBin = 0
        var bestKick = -1.0
        for (b in 0 until buckets) {
            var sum = 0.0
            for (d in -smoothR..smoothR) {
                val idx = (b + d + buckets) % buckets
                sum += foldKick[idx]
            }
            if (sum > bestKick) {
                bestKick = sum
                kickPeakBin = b
            }
        }

        // 2. Measure pre-kick quiet trough ~[kickPeak - 45ms .. kickPeak - 20ms].
        val backFar = (fineFps * 0.045).roundToInt()
        val backNear = (fineFps * 0.020).roundToInt()
        var preFloor = Double.MAX_VALUE
        for (d in -backFar..-backNear) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            if (foldAmp[idx] < preFloor) preFloor = foldAmp[idx]
        }
        if (preFloor == Double.MAX_VALUE) preFloor = 0.0

        // 3. Locate the initial full-band attack peak in [-36 ms .. +4 ms] around the kick peak.
        val searchBack = (fineFps * 0.036).roundToInt()
        val searchFwd = (fineFps * 0.004).roundToInt()
        var maxAtk = 0.0
        var atkPeakOffset = 0
        for (d in -searchBack..searchFwd) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            if (foldAttack[idx] > maxAtk) {
                maxAtk = foldAttack[idx]
                atkPeakOffset = d
            }
        }
        if (maxAtk <= 0.0) return kickPeakBin.toDouble()

        // Prefer an earlier sharp click transient immediately preceding the sub swell (up to -14 ms before maxAtk).
        val clickLookback = (fineFps * 0.014).roundToInt()
        var initialAtkOffset = atkPeakOffset
        for (d in max(-searchBack, atkPeakOffset - clickLookback)..atkPeakOffset) {
            val idx = ((kickPeakBin + d) % buckets + buckets) % buckets
            val prev = ((kickPeakBin + d - 1) % buckets + buckets) % buckets
            val next = ((kickPeakBin + d + 1) % buckets + buckets) % buckets
            if (foldAttack[idx] >= maxAtk * 0.25 && foldAttack[idx] >= foldAttack[prev] && foldAttack[idx] >= foldAttack[next]) {
                initialAtkOffset = d
                break
            }
        }

        // 4. Step backward up to 18 ms from the attack peak to the 20% foot of the rising front.
        val atkIdx = ((kickPeakBin + initialAtkOffset) % buckets + buckets) % buckets
        val peakAmp = max(foldAmp[atkIdx], foldAmp[(atkIdx + 1) % buckets])
        val thresh = preFloor + 0.20 * max(0.0, peakAmp - preFloor)
        var footOffset = initialAtkOffset.toDouble()
        val maxStepBack = min((fineFps * 0.018).roundToInt(), searchBack + initialAtkOffset + 2)
        for (step in 0..maxStepBack) {
            val o = initialAtkOffset - step
            val b0 = ((kickPeakBin + o - 1) % buckets + buckets) % buckets
            val b1 = ((kickPeakBin + o) % buckets + buckets) % buckets
            val a0 = foldAmp[b0]
            val a1 = foldAmp[b1]
            if (a1 >= thresh && a0 <= thresh && a1 > a0) {
                val frac = ((thresh - a0) / (a1 - a0)).coerceIn(0.0, 1.0)
                // Bin midpoints sit at (o - 0.5) and (o + 0.5); map a crisp bin-0 edge directly to sample 0.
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
        // Step onto the leading edge within the attack window when energy ramps over multiple bins.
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

    private const val CANDIDATES = 4
    private const val COMB_BINS = 64
    private const val KICK_HZ = 120.0
}
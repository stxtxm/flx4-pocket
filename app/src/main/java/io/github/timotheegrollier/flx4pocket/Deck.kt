package io.github.timotheegrollier.flx4pocket

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * One deck of the mixer: transport, tempo, sync, loops, cues, scratching, EQ,
 * filter and pad effects.
 *
 * Mutating operations are synchronized on the deck, so the audio thread
 * renders a block without seeing a half-applied seek or load. Plain mixer
 * parameters are volatile and read once per block. Android-free.
 */
class Deck(val index: Int) {

    @Volatile
    var source: PcmSource? = null
        private set

    @Volatile
    var title: String = ""
        private set
    @Volatile
    var artist: String = ""
        private set

    /** The key of the loaded track, from the library's analysis; null until it is known. */
    @Volatile
    var key: MusicalKey? = null
        private set
    @Volatile
    var durationSec: Double = 0.0
        private set

    /** Filled progressively by the track analysis; null until it starts. */
    @Volatile
    var waveform: Waveform? = null

    @Volatile
    var playing: Boolean = false
        private set
    @Volatile
    var positionSec: Double = 0.0
        private set

    /** Audible playback speed of the last block (0 when stopped); lets the UI interpolate. */
    @Volatile
    var speed: Double = 0.0
        private set

    @Volatile
    var tempoRate: Double = 1.0
        private set
    @Volatile
    var tempoRange: Double = 0.10
        private set
    @Volatile
    var syncEnabled: Boolean = false
        private set
    @Volatile
    var syncFactor: Double = 1.0
        private set
    @Volatile
    var grid: BeatGrid = BeatGrid()
        private set
    @Volatile
    var gridConfidence: Double = 0.0
        private set

    @Volatile
    var volume: Float = 1f
    @Volatile
    var trim: Float = 0.5f
    @Volatile
    var eqHigh: Float = 0.5f
    @Volatile
    var eqMid: Float = 0.5f
    @Volatile
    var eqLow: Float = 0.5f
    @Volatile
    var filter: Float = 0.5f

    /** Smart CFX: the filter knob gets a resonant sweep plus a synced echo. */
    @Volatile
    var smartCfx: Boolean = false
    @Volatile
    var cueEnabled: Boolean = false
    @Volatile
    var quantize: Boolean = true

    /** Keylock (master tempo): the tempo fader, sync and nudges change the speed, not the pitch. */
    @Volatile
    var keyLock: Boolean = false

    /**
     * Key shift in semitones (-12..+12): the track plays in another key at its own tempo.
     * Done by the keylock time-stretch, so the playhead keeps the tempo while the grains read
     * faster or slower by 2^(shift/12). Reset on load.
     */
    @Volatile
    var keyShift: Int = 0
        set(value) {
            field = value.coerceIn(-12, 12)
        }

    /** Low-band gain from the engine's Smart Fader bass swap (1 = untouched). */
    @Volatile
    var bassScale: Float = 1f

    /** Pitch bend held from the touch UI, as a fraction of speed (e.g. 0.04). */
    @Volatile
    var nudge: Double = 0.0
        set(value) {
            if (value != 0.0 && field != value) manualOps.incrementAndGet()
            field = value
        }

    /**
     * Counts changes to this deck's transport and playhead that the mixer must notice: the DJ's
     * play/pause, cue, seek, hot cue, beat jump, memory cue, jog, scratch and nudge, plus the
     * track reaching its natural end. The mixer uses it to hand the sync master role to the deck
     * that keeps playing, as Pioneer players do, so touching the master never drags the synced
     * deck. Atomic: the nudge setter, deck methods and the audio thread all reach it unlocked.
     */
    internal val manualOps = AtomicLong()

    @Volatile
    var cuePointSec: Double = 0.0
        private set
    @Volatile
    var loopInSec: Double = -1.0
        private set
    @Volatile
    var loopOutSec: Double = -1.0
        private set
    @Volatile
    var loopActive: Boolean = false
        private set

    /** Loop point the jog (or a drag on the waveform) moves: [ADJUST_IN], [ADJUST_OUT] or 0. */
    @Volatile
    var loopAdjust: Int = 0
        private set
    @Volatile
    var padMode: Int = PAD_HOT_CUE
    @Volatile
    var hotCues: Array<Double?> = arrayOfNulls(8)
        private set

    /** rekordbox memory cues, in track order: points and loops called with CUE/LOOP CALL. */
    @Volatile
    var memoryCues: List<MemoryCue> = emptyList()
        private set
    private var calledMemory: MemoryCue? = null

    /** Pad currently held in a Pad FX mode, or -1. */
    @Volatile
    var heldFxPad: Int = -1
        private set
    @Volatile
    var scratching: Boolean = false
        private set

    val padFx = FxUnit(SAMPLE_RATE)
    private val cfxEcho = FxUnit(SAMPLE_RATE).apply { beats = 0.75 }

    /** Rate the deck renders at: that of the output, which the engine opens at the device's own rate. */
    @Volatile
    var outputRate: Int = SAMPLE_RATE
        private set

    // State below is only touched while holding the deck lock.
    private var cursor = 0.0 // source frames
    private var tempoNormalized = 0.0
    private var jogBend = 0.0
    private var searchBend = 0.0 // SHIFT + jog: a much faster, temporary speed offset
    private var scratchPending = 0.0 // source frames still to travel
    private var scratchRate = 0.0 // the platter's speed as followed so far, in source frames per block
    private var rolling = false
    private var rollStart = 0.0
    private var rollLength = 0.0
    private var slipCursor = 0.0
    private var cuePreview = false
    private var syncOctave = 1.0 // 0.5 or 2.0 when the master's tempo is nearer double or half this deck's
    private var syncGrids = Double.NaN // the grids' tempo ratio the octave was chosen for
    private var syncLaunchPending = false
    private var syncLaunchWaiting = false
    private var syncPrevWaitBeats = Double.MAX_VALUE
    private var syncPhaseOffset = 0.0 // DJ jog/scratch phase offset held while synced, in shared master beats
    private var jogAdjustingSync = false
    private var gridTapped = false
    private var misses = 0
    private val sample = FloatArray(2)

    // Keylock grains (WSOLA) and click-free jumps, in source frames.
    private var stretching = false // the last block played grains
    private var grainPos = 0.0 // next frame of the grain playing now
    private var grainLeft = 0 // output frames before the next grain starts
    private var landExact = false // the next grain starts on the playhead: a jump, not a continuation
    private var tailPos = 0.0 // next frame of the audio fading out (old grain, or before a jump)
    private var tailLeft = 0
    private var tailLength = 1
    private val reference = FloatArray(GRAIN_OVERLAP)
    private val candidates = FloatArray(2 * GRAIN_SEEK + GRAIN_OVERLAP)

    private val lowL = Biquad()
    private val lowR = Biquad()
    private val midL = Biquad()
    private val midR = Biquad()
    private val highL = Biquad()
    private val highR = Biquad()
    private val filterL = Biquad()
    private val filterR = Biquad()
    private val bassL = Biquad()
    private val bassR = Biquad()
    private var lastBassDb = Double.NaN
    private var lastLowDb = Double.NaN
    private var lastMidDb = Double.NaN
    private var lastHighDb = Double.NaN
    private var lastFilter = Float.NaN
    private var lastSmart = false
    private var filterBypass = true

    /** Called by the engine, with the output stopped, when the output's rate changes. */
    @Synchronized
    fun setOutputRate(rate: Int) {
        outputRate = rate
        padFx.sampleRate = rate
        cfxEcho.sampleRate = rate
        // Filter coefficients belong to a rate: have updateFilters work them out again.
        lastLowDb = Double.NaN
        lastMidDb = Double.NaN
        lastHighDb = Double.NaN
        lastFilter = Float.NaN
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    @Synchronized
    fun load(newSource: PcmSource, title: String, artist: String, duration: Double) {
        val old = source
        clearState()
        source = newSource
        this.title = title
        this.artist = artist
        durationSec = if (duration > 0.0) duration else newSource.durationSec
        old?.let(::retire)
    }

    @Synchronized
    fun clear() {
        val old = source
        clearState()
        old?.let(::retire)
    }

    @Synchronized
    fun close() {
        source?.close()
        source = null
        playing = false
    }

    private fun clearState() {
        source = null
        title = ""
        artist = ""
        durationSec = 0.0
        key = null
        waveform = null
        playing = false
        keyShift = 0
        bassScale = 1f
        cursor = 0.0
        positionSec = 0.0
        grid = BeatGrid()
        gridConfidence = 0.0
        hotCues = arrayOfNulls(8)
        memoryCues = emptyList()
        calledMemory = null
        cuePointSec = 0.0
        loopInSec = -1.0
        loopOutSec = -1.0
        loopActive = false
        loopAdjust = 0
        rolling = false
        scratching = false
        scratchPending = 0.0
        scratchRate = 0.0
        jogBend = 0.0
        searchBend = 0.0
        cuePreview = false
        heldFxPad = -1
        padFx.enabled = false
        gridTapped = false
        gridPhaseChecked = Double.NaN
        gridPhaseCheckedSize = -1
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        releaseSyncInternal()
        resetFilters()
    }

    private fun retire(old: PcmSource) {
        // The audio thread may still be inside a block that reads the old source.
        Thread {
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
            }
            old.close()
        }.start()
    }

    // ------------------------------------------------------------------
    // Transport
    // ------------------------------------------------------------------

    fun hasTrack(): Boolean = source != null

    @Synchronized
    fun togglePlay() {
        if (source == null) return
        manualOps.incrementAndGet()
        if (playing) {
            // PLAY while CUE is held: the deck keeps playing once CUE is released, as on CDJs.
            if (!cuePreview) playing = false
            cuePreview = false
            syncLaunchPending = false
            syncLaunchWaiting = false
            syncPrevWaitBeats = Double.MAX_VALUE
            return
        }
        if (durationSec > 0 && positionSec >= durationSec - 0.05) seekToInternal(0.0)
        // When launching a paused synced deck with Quantize (and no manual jog offset),
        // snap off any silent lead-in so Kick 1 lands sample-accurately on the master's beat.
        if (syncEnabled && quantize && grid.valid && syncPhaseOffset == 0.0) {
            if (abs(BeatGrid.phaseError(phase(), 0.0)) > 0.02) {
                seekToInternal(snap(positionSec), 0)
            }
        }
        syncLaunchPending = syncEnabled
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        playing = true
    }

    /** SHIFT + PLAY/PAUSE (stutter): jumps to the cue point and plays immediately. */
    @Synchronized
    fun playFromCue() {
        if (source == null) return
        manualOps.incrementAndGet()
        cuePreview = false
        seekToInternal(cuePointSec)
        syncLaunchPending = syncEnabled
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        playing = true
    }

    @Synchronized
    fun pause() {
        manualOps.incrementAndGet()
        playing = false
        cuePreview = false
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
    }

    /**
     * CDJ-style CUE press. Playing: back to the cue point and stop. Paused on
     * the cue point: play for as long as the button is held. Paused elsewhere:
     * set the cue point here.
     */
    @Synchronized
    fun cueDown() {
        if (source == null) return
        manualOps.incrementAndGet()
        when {
            playing -> {
                playing = false
                syncLaunchPending = false
                syncLaunchWaiting = false
                syncPrevWaitBeats = Double.MAX_VALUE
                seekToInternal(cuePointSec)
            }
            abs(positionSec - cuePointSec) < 0.03 -> {
                cuePreview = true
                syncLaunchPending = false
                syncLaunchWaiting = false
                syncPrevWaitBeats = Double.MAX_VALUE
                playing = true
            }
            else -> {
                cuePointSec = snap(positionSec)
                seekToInternal(cuePointSec)
            }
        }
    }

    @Synchronized
    fun cueUp() {
        if (!cuePreview) return
        manualOps.incrementAndGet()
        cuePreview = false
        playing = false
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        seekToInternal(cuePointSec)
    }

    @Synchronized
    fun seekTo(seconds: Double) {
        manualOps.incrementAndGet()
        seekToInternal(seconds)
    }

    @Synchronized
    fun seekBy(seconds: Double) {
        manualOps.incrementAndGet()
        seekToInternal(positionSec + seconds)
    }

    // ------------------------------------------------------------------
    // Tempo, bend, scratch
    // ------------------------------------------------------------------

    /** [normalized] is -1 (slowest) .. +1 (fastest) across the tempo range. */
    @Synchronized
    fun setTempoNormalized(normalized: Double) {
        tempoNormalized = normalized.coerceIn(-1.0, 1.0)
        tempoRate = 1.0 + tempoNormalized * tempoRange
        releaseSyncInternal()
    }

    /**
     * Where a tempo fader (-1..1) must sit to give the speed the deck plays at
     * now, sync included: the point where a fader can take over without a jump.
     */
    val tempoPosition: Double get() = if (tempoRange > 0.0) (tempoRate * syncFactor - 1.0) / tempoRange else 0.0

    /** The tempo fader's own setting (-1..1), without the sync factor: what a restart restores. */
    val tempoSetting: Double get() = tempoNormalized

    @Synchronized
    fun cycleTempoRange() {
        tempoRange = TEMPO_RANGES[(TEMPO_RANGES.indexOfFirst { it >= tempoRange - 1e-9 } + 1) % TEMPO_RANGES.size]
        tempoRate = 1.0 + tempoNormalized * tempoRange
        releaseSyncInternal()
    }

    /** Jog-wheel pitch bend: each tick adds a short-lived speed offset. */
    @Synchronized
    fun bend(ticks: Int) {
        if (adjusting) return adjustLoop(ticks * JOG_TICK_SECONDS)
        manualOps.incrementAndGet()
        if (playing) {
            // About 1 ms of travel per tick at 128 frames, half of it within 20 ms; the time
            // constant keeps that feel when the mixer's block size changes.
            jogBend = (jogBend + ticks * JOG_BEND_PER_TICK).coerceIn(-JOG_BEND_MAX, JOG_BEND_MAX)
        } else {
            // Paused: the platter moves the playhead itself, 2.5 ms per tick.
            seekToInternal(positionSec + ticks * JOG_TICK_SECONDS)
            updatePausedSyncOffset()
        }
    }

    /**
     * SHIFT + jog. Paused, it steps the playhead 20 ms per tick (fine enough to place a kick,
     * ten times faster than the plain jog); playing, it is a fast temporary pitch bend, as on
     * rekordbox, not a series of 0.2 s jumps.
     */
    @Synchronized
    fun search(ticks: Int) {
        if (adjusting) return adjustLoop(ticks * JOG_TICK_SECONDS)
        manualOps.incrementAndGet()
        if (!playing) {
            seekToInternal(positionSec + ticks * SEARCH_TICK_SECONDS)
            updatePausedSyncOffset()
            return
        }
        searchBend = (searchBend + ticks * SEARCH_BEND_PER_TICK).coerceIn(-SEARCH_BEND_MAX, SEARCH_BEND_MAX)
    }

    @Synchronized
    fun scratchBegin() {
        if (source == null || adjusting || scratching) return
        manualOps.incrementAndGet()
        scratching = true
        scratchPending = 0.0
        scratchRate = 0.0
        jogBend = 0.0
        searchBend = 0.0
    }

    /**
     * Moves the "record" by [seconds] of track time; the audio follows within a few ms.
     * A top-jog tick starts the scratch itself, so a touch note that arrives after the first
     * tick cannot turn that first movement into a pitch bend or lose it.
     */
    @Synchronized
    fun scratchMove(seconds: Double) {
        val src = source ?: return
        // While a loop point is selected, a drag on the waveform moves it with the finger.
        if (adjusting) return adjustLoop(-seconds)
        if (!scratching) scratchBegin()
        if (!scratching) return
        scratchPending += seconds * src.sampleRate
    }

    /**
     * Ends the scratch where the hand left the platter, not where the smoothed audio had
     * caught up: the remaining travel is applied at once, crossfaded when the deck is playing.
     * Without this a release left the playhead 1 to 4 ms behind, enough to miss a kick.
     */
    @Synchronized
    fun scratchEnd() {
        val src = source
        if (src != null && scratchPending != 0.0) {
            val rate = src.sampleRate.toDouble()
            val lastFrame = if (durationSec > 0.0) durationSec * rate else Double.MAX_VALUE
            val target = (cursor + scratchPending).coerceIn(0.0, lastFrame)
            if (playing && target != cursor) {
                if (stretching) landOnCursor() else if (tailLeft == 0) startTail(cursor, JUMP_FADE)
            }
            cursor = target
            positionSec = cursor / rate
        }
        scratching = false
        scratchPending = 0.0
        scratchRate = 0.0
        if (!playing) updatePausedSyncOffset()
    }

    /** Preserves fine manual kick cueing on a paused synced deck within ±0.20 beats of a grid beat. */
    private fun updatePausedSyncOffset() {
        if (!syncEnabled || !grid.valid) return
        val own = max(1.0 / syncOctave, 1.0)
        val offset = BeatGrid.phaseError(phase() * own, 0.0)
        syncPhaseOffset = if (abs(offset) <= 0.20) offset else 0.0
    }

    // ------------------------------------------------------------------
    // Beat grid and sync
    // ------------------------------------------------------------------

    @Synchronized
    fun setKey(key: MusicalKey?) {
        this.key = key
    }

    /** Anchor and waveform length the grid-phase check was last run for. */
    private var gridPhaseChecked = Double.NaN
    private var gridPhaseCheckedSize = -1

    @Synchronized
    fun setGrid(bpm: Double, anchorSec: Double, confidence: Double, fromAnalysis: Boolean = false) {
        if (fromAnalysis && gridTapped) return
        val clampedBpm = bpm.coerceIn(0.0, 300.0)
        val previous = grid
        if (fromAnalysis && syncEnabled && previous.valid && clampedBpm > 0.0) {
            val ratio = clampedBpm / previous.bpm
            val sameTempo = abs(ratio - 1.0) < 0.06 || abs(ratio * 0.5 - 1.0) < 0.06 || abs(ratio * 2.0 - 1.0) < 0.06
            if (!sameTempo) {
                // Late background analysis disagreed with the tempo: keep the playing speed free
                // rather than jumping BPM mid-set.
                releaseSync()
            }
            grid = BeatGrid(bpm = clampedBpm, anchorSec = anchorSec)
            gridConfidence = confidence
            gridPhaseChecked = Double.NaN
            gridPhaseCheckedSize = -1
            return
        }
        grid = BeatGrid(bpm = clampedBpm, anchorSec = anchorSec)
        gridConfidence = confidence
        gridPhaseChecked = Double.NaN
        gridPhaseCheckedSize = -1
        syncPhaseOffset = 0.0
        jogAdjustingSync = false
    }

    /** Moves the grid and its grid-derived loop points together, so a wrap cannot undo the correction. */
    private fun moveGrid(delta: Double) {
        grid = grid.copy(anchorSec = grid.anchorSec + delta)
        if (loopInSec >= 0.0) loopInSec += delta
        if (loopOutSec >= 0.0) loopOutSec += delta
        gridPhaseChecked = grid.anchorSec
        gridPhaseCheckedSize = waveform?.size ?: -1
    }

    /**
     * Checks evenly across the whole loaded waveform whether the grid landed half a beat off:
     * scanning all sections avoids being fooled by a 30 s kickless intro or a sustained
     * offbeat bassline. Waits until the waveform is complete (or >= 45 s decoded) and never
     * runs after a manual TAP.
     */
    @Synchronized
    fun alignGridToKick() {
        val g = grid
        if (gridTapped || !g.valid) return
        val w = waveform ?: return
        if (g.anchorSec == gridPhaseChecked && (w.complete || w.size - gridPhaseCheckedSize < (30.0 * w.pointsPerSecond).toInt())) {
            return
        }
        val beat = g.secondsPerBeat()
        val seconds = w.size / w.pointsPerSecond
        val totalBeats = (seconds / beat).toInt()
        if (w.size < 2 || totalBeats < 8) return
        if (!w.complete && seconds < 45.0) return
        gridPhaseChecked = g.anchorSec
        gridPhaseCheckedSize = w.size

        val radius = min(0.035, beat * 0.07)
        val lookback = max(1, (0.020 * w.pointsPerSecond).toInt())
        fun attackEnergy(timeSec: Double): Double {
            val center = (timeSec * w.pointsPerSecond).toInt()
            val span = max(1, (radius * w.pointsPerSecond).toInt())
            var bestRise = 0.0
            for (i in max(0, center - span)..min(w.size - 1, center + span)) {
                val cur = (w.low[i].toInt() and 0xFF).toDouble()
                var floor = cur
                for (b in max(0, i - lookback) until i) {
                    val prev = (w.low[b].toInt() and 0xFF).toDouble()
                    if (prev < floor) floor = prev
                }
                val rise = max(0.0, cur - floor)
                // Also fold 15% of peak low amplitude so pure steady-level pulses work cleanly.
                val score = rise * 0.85 + cur * 0.15
                if (score > bestRise) bestRise = score
            }
            return bestRise
        }

        val step = max(1, totalBeats / 128)
        var onBeat = 0.0
        var offBeat = 0.0
        var count = 0
        var k = 0
        while (k < totalBeats) {
            val at = g.anchorSec + k * beat
            if (at + beat * 0.5 + radius < seconds && at - radius >= 0.0) {
                onBeat += attackEnergy(at)
                offBeat += attackEnergy(at + beat * 0.5)
                count++
            }
            k += step
        }
        if (count >= 8 && offBeat > onBeat * 1.50 && offBeat > count * 20.0) moveGrid(beat * 0.5)
    }

    /**
     * TAP: the DJ taps the beat, the last tap now. The analysed tempo is far finer than a
     * finger, so when the taps agree with it (or with its half or double) it is kept, and the
     * grid only moves by half a beat if the taps fall between its beats. Otherwise the
     * analysis was wrong and the grid is rebuilt from the taps.
     */
    @Synchronized
    fun tapGrid(tappedBpm: Double, latencySec: Double = 0.0) {
        val heard = positionSec - latencySec * speed // the taps follow the speaker, which lags the mixer
        val known = doubleArrayOf(1.0, 2.0, 0.5).map { grid.bpm * it }
            .firstOrNull { grid.valid && abs(it / tappedBpm - 1.0) < 0.04 }
        gridTapped = true
        if (known == null) {
            setGrid(tappedBpm, heard, 2.0)
            gridPhaseChecked = grid.anchorSec // the DJ tapped the phase: never move it
            return
        }
        val beat = 60.0 / known
        val into = BeatGrid(known, grid.anchorSec).phase(heard)
        setGrid(known, if (into >= 0.25 && into < 0.75) grid.anchorSec + beat / 2.0 else grid.anchorSec, gridConfidence)
        gridPhaseChecked = grid.anchorSec
    }

    fun phase(): Double = if (grid.valid) grid.phase(positionSec) else 0.0

    fun effectiveBpm(): Double = if (grid.valid) grid.bpm * tempoRate * syncFactor else 0.0

    /**
     * Moves beat 1 of the grid to the playhead, keeping the tempo. Use it on a track whose
     * grid locks to a hat or to a lead-in: the DJ parks the deck on a real beat and calls this.
     */
    @Synchronized
    fun anchorGridHere(): Boolean {
        if (!grid.valid) return false
        grid = grid.copy(anchorSec = positionSec)
        gridConfidence = max(gridConfidence, 1.3)
        gridTapped = true
        gridPhaseChecked = grid.anchorSec
        syncPhaseOffset = 0.0
        return true
    }

    /**
     * Fits the tempo from beat 1 to the playhead: the DJ anchors a beat near the start with
     * [anchorGridHere], then parks the deck on a later beat (say 32 beats on) and calls this.
     * The average beat length between the two points replaces the analysed BPM, so a grid that
     * drifted and wandered off the kick is re-fitted from two real beats. Returns the new BPM,
     * or 0 when the move is too small or the result out of range.
     */
    @Synchronized
    fun fitGridToHere(): Double {
        if (!grid.valid) return 0.0
        val beat = grid.secondsPerBeat()
        val beats = (positionSec - grid.anchorSec) / beat
        val count = beats.roundToLong()
        if (count < 4 || abs(beats - count) > 0.45) return 0.0 // not on a beat, or too close to be accurate
        val span = positionSec - grid.anchorSec
        if (span <= 0.0) return 0.0
        val fitted = count * 60.0 / span
        if (fitted < 40.0 || fitted > 300.0) return 0.0
        if (abs(fitted - grid.bpm) < 0.01) return 0.0
        grid = BeatGrid(fitted, grid.anchorSec)
        gridConfidence = max(gridConfidence, 2.0)
        gridTapped = true
        gridPhaseChecked = grid.anchorSec
        syncPhaseOffset = 0.0
        return fitted
    }

    /** Position in beats from the grid anchor, 0 without a grid. */
    fun beatPosition(): Double =
        if (grid.valid) (positionSec - grid.anchorSec) / grid.secondsPerBeat() else 0.0

    /** Track seconds per beat; assumes 120 BPM until the grid is known. */
    private fun beatSeconds(): Double = if (grid.valid) grid.secondsPerBeat() else 0.5

    /** Nearest beat when quantize is on and a grid exists, otherwise [seconds] itself. */
    private fun snap(seconds: Double): Double {
        if (!quantize || !grid.valid) return seconds
        val beat = grid.secondsPerBeat()
        val snapped = grid.anchorSec + ((seconds - grid.anchorSec) / beat).roundToLong() * beat
        return if (snapped < 0.0) snapped + beat else snapped // in a lead-in: the first beat, not a time before the track
    }

    /** Aligns this deck's beat on [master]'s once, with a longer crossfade than a simple seek. */
    private fun alignToMasterPhase(master: Deck, fade: Int) {
        val src = source ?: return
        if (!grid.valid || !master.grid.valid) return
        val rate = src.sampleRate.toDouble()
        val shift = beatShift(master) * rate
        val before = cursor
        if (stretching) landOnCursor() else if (tailLeft == 0) startTail(cursor, fade)
        cursor += shift
        if (loopActive && loopOutSec > loopInSec &&
            before >= loopInSec * rate && before < loopOutSec * rate
        ) {
            val start = loopInSec * rate
            val length = (loopOutSec - loopInSec) * rate
            while (cursor < start) cursor += length
            while (cursor >= start + length) cursor -= length
        }
        positionSec = cursor / rate
        if (!src.hasFrame(cursor)) src.seek(positionSec)
    }

    /**
     * SYNC: this deck takes [master]'s tempo, keeps it as the master's speed moves, and stays
     * on its beats (see [render]): from here it is locked, whether it plays, starts, is cued or
     * is jumped, as on rekordbox. A jog or a scratch is followed while it is held, and the deck
     * is back on the beat once it is released.
     */
    fun engageSync(master: Deck): Boolean {
        if (master === this) return false
        // Canonical lock order prevents AB-BA deadlock when both decks press SYNC at once.
        val first = if (index <= master.index) this else master
        val second = if (index <= master.index) master else this
        synchronized(first) {
            synchronized(second) {
                return engageSyncLocked(master)
            }
        }
    }

    private fun engageSyncLocked(master: Deck): Boolean {
        if (!grid.valid || !master.grid.valid || source == null) return false
        // Both decks must be on their kick, not on a hat the analyser caught: otherwise the
        // phase lock would faithfully put the follower in the master's countertime.
        alignGridToKick()
        master.alignGridToKick()
        syncGrids = Double.NaN // choose the octave again
        followTempo(master)
        syncEnabled = true
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        syncPhaseOffset = 0.0
        jogAdjustingSync = false
        jogBend = 0.0 // a push just before SYNC must not be kept as a nudge
        searchBend = 0.0
        nudge = 0.0 // neither must a held tempo-nudge button from just before SYNC
        if (quantize && !rolling && loopActive && loopOutSec > loopInSec && grid.valid) {
            // A loop made before the grid was known can sit offbeat: snap its points too, so its
            // first kick is a beat on the grid the phase lock uses.
            val beat = grid.secondsPerBeat()
            val start = grid.anchorSec + ((loopInSec - grid.anchorSec) / beat).roundToLong() * beat
            val beats = max(1.0, ((loopOutSec - loopInSec) / beat).roundToLong().toDouble())
            val end = start + beats * beat
            if (start >= 0.0) {
                loopInSec = start
                loopOutSec = end
                if (positionSec >= end) seekToInternal(start + (positionSec - start) % (end - start), 0)
            }
        }
        when {
            playing -> {
                // Playing deck: align phase directly along the shortest path onto master's beat
                // instead of snapping to own grid first (which can double-jump backwards).
                alignToMasterPhase(master, SYNC_FADE)
            }
            !master.playing -> {
                // Both stopped: park cleanly on this deck's own beat/kick instead of shifting
                // onto a stopped master's silent lead-in; syncLaunchPending aligns Kick 1 on PLAY.
                if (quantize) seekToInternal(snap(positionSec), 0)
            }
            else -> {
                // Follower paused while master plays: snap cue cleanly onto own beat ready for quantized launch.
                if (quantize) seekToInternal(snap(positionSec), 0)
            }
        }
        return true
    }

    /**
     * Follows [master] from now on without moving: the tempo is matched, and the phase lock
     * starts on the next block from where this deck stands. Used when the sync master role moves
     * to the other deck because the DJ took hold of this one (jog, scratch, cue, seek, play or
     * pause), so the deck that keeps playing never chases the master's hand.
     */
    @Synchronized
    fun followSync(master: Deck): Boolean {
        if (!grid.valid || !master.grid.valid || source == null) return false
        syncGrids = Double.NaN // choose the octave again
        followTempo(master)
        syncEnabled = true
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        syncPhaseOffset = 0.0
        jogAdjustingSync = false
        return true
    }

    /**
     * Takes [master]'s tempo. 87 against 174 BPM is the same tempo: the nearer of half, same and
     * double speed, chosen at SYNC or when a grid changes, never because the master's fader moved.
     */
    private fun followTempo(master: Deck) {
        val ratio = master.effectiveBpm() / (grid.bpm * tempoRate)
        val grids = master.grid.bpm / grid.bpm
        if (grids != syncGrids) {
            syncGrids = grids
            syncOctave = if (ratio > 1.42) 0.5 else if (ratio < 0.705) 2.0 else 1.0
        }
        syncFactor = ratio * syncOctave
    }

    /**
     * SYNC off: the deck keeps the tempo it plays at, and the tempo fader takes over from there.
     * Beyond the fader's range the range widens, as rekordbox does, or the fader could never get there.
     */
    @Synchronized
    fun releaseSync() {
        tempoRate *= syncFactor
        tempoRange = TEMPO_RANGES.firstOrNull { it >= tempoRange - 1e-9 && it >= abs(tempoRate - 1.0) } ?: TEMPO_RANGES.last()
        setTempoNormalized((tempoRate - 1.0) / tempoRange)
        nudge = 0.0
        jogBend = 0.0
        searchBend = 0.0
    }

    private fun releaseSyncInternal() {
        syncEnabled = false
        syncFactor = 1.0
        syncLaunchPending = false
        syncLaunchWaiting = false
        syncPrevWaitBeats = Double.MAX_VALUE
        syncPhaseOffset = 0.0
        jogAdjustingSync = false
    }

    /** Beats this deck is behind [master]; at half or double tempo, on the beats both grids share. */
    private fun beatError(master: Deck, includeOffset: Boolean = true): Double {
        val own = max(1.0 / syncOctave, 1.0)
        val offset = if (includeOffset) syncPhaseOffset else 0.0
        return BeatGrid.phaseError(master.phase() * max(syncOctave, 1.0) + offset, phase() * own) / own
    }

    /** Current DJ phase offset (slave minus master in shared beats) stored when a jog nudge settles. */
    private fun currentSharedOffset(master: Deck): Double {
        val own = max(1.0 / syncOctave, 1.0)
        return BeatGrid.phaseError(phase() * own, master.phase() * max(syncOctave, 1.0))
    }

    /** Seconds to move for this deck's beats to fall on [master]'s; never before the track start. */
    private fun beatShift(master: Deck): Double {
        val beat = grid.secondsPerBeat()
        val shift = BeatGrid.phaseError(beatError(master), 0.0) * beat
        return if (positionSec + shift < 0.0) -positionSec else shift
    }

    // ------------------------------------------------------------------
    // Loops, played like rekordbox with the FLX4: points snap to the grid
    // when quantize is on, a loop never throws the deck off the beat, and
    // the seam crossfades instead of clicking.
    // ------------------------------------------------------------------

    /** IN: sets the loop in point. During a loop: the jog moves it, until IN again. */
    @Synchronized
    fun setLoopIn() {
        if (source == null) return
        if (loopActive) return toggleAdjust(ADJUST_IN)
        loopInSec = snap(positionSec)
        loopOutSec = -1.0
    }

    /** OUT: sets the loop out point and loops. During a loop: the jog moves it, until OUT again. */
    @Synchronized
    fun setLoopOut() {
        if (source == null || loopInSec < 0.0) return
        if (loopActive) return toggleAdjust(ADJUST_OUT)
        val out = snap(positionSec)
        if (out > loopInSec + MIN_LOOP_SECONDS) setLoop(loopInSec, out)
    }

    /** 4 BEAT/EXIT: a 4-beat loop from here, or out of the loop playing. */
    @Synchronized
    fun fourBeatLoopOrExit() = if (loopActive) exitLoop() else toggleBeatLoop(4.0)

    /** SHIFT + 4 BEAT/EXIT (active loop): turns the last loop on or off, without leaving the beat. */
    @Synchronized
    fun toggleLoop() {
        if (loopActive) {
            exitLoop()
        } else if (loopInSec >= 0.0 && loopOutSec > loopInSec) {
            setLoop(loopInSec, loopOutSec)
        }
    }

    @Synchronized
    fun exitLoop() {
        loopActive = false
        loopAdjust = 0
    }

    /** Loop of [beats] from the nearest beat (or step, for loops under a beat); the same size again exits it. */
    @Synchronized
    fun toggleBeatLoop(beats: Double) {
        if (source == null) return
        if (loopActive && abs(loopBeats() - beats) < 1e-3) return exitLoop()
        val length = beats * beatSeconds()
        val start = loopStart(length)
        setLoop(start, start + length)
    }

    /** Where a loop or roll of [length] s starts: with quantize, on the grid step nearest the playhead. */
    private fun loopStart(length: Double): Double {
        if (!grid.valid || !quantize) return positionSec
        // Nearest, not last: pressed just before the beat, the loop starts on it.
        val step = min(length, beatSeconds())
        val nearest = grid.anchorSec + ((positionSec - grid.anchorSec) / step).roundToLong() * step
        return if (nearest < 0.0) nearest + step else nearest // before the track starts: the next step, so the loop keeps its length
    }

    /**
     * CUE/LOOP CALL ◁ ▷: during a loop, halves or doubles it; otherwise calls the
     * previous or next memory cue as rekordbox does: the deck waits on it, a point
     * as the cue point, a loop ready to play.
     */
    @Synchronized
    fun cueLoopCall(direction: Int) {
        if (loopActive) return scaleLoop(if (direction < 0) 0.5 else 2.0)
        val here = positionSec
        val cue = if (direction < 0) {
            memoryCues.lastOrNull { it.inSec < here - CALL_TOLERANCE }
        } else {
            memoryCues.firstOrNull { it.inSec > here + CALL_TOLERANCE }
        } ?: return
        calledMemory = cue
        cuePointSec = cue.inSec
        manualOps.incrementAndGet()
        playing = false
        cuePreview = false
        seekToInternal(cue.inSec)
        if (cue.isLoop) setLoop(cue.inSec, cue.outSec)
    }

    /** SHIFT + CUE/LOOP CALL ▷: saves the loop playing, or else the cue point, as a memory cue. */
    @Synchronized
    fun saveMemoryCue() {
        if (source == null) return
        val cue = if (loopActive) MemoryCue(loopInSec, loopOutSec) else MemoryCue(cuePointSec)
        if (memoryCues.any { abs(it.inSec - cue.inSec) < 0.01 && it.isLoop == cue.isLoop }) return
        memoryCues = (memoryCues + cue).sortedBy { it.inSec }
        calledMemory = cue
    }

    /** SHIFT + CUE/LOOP CALL ◁: deletes the memory cue called last, or the one at the playhead. */
    @Synchronized
    fun deleteMemoryCue() {
        val cue = calledMemory?.takeIf { it in memoryCues }
            ?: memoryCues.firstOrNull { abs(it.inSec - positionSec) < CALL_TOLERANCE }
            ?: return
        memoryCues = memoryCues - cue
        calledMemory = null
    }

    /** Restores saved memory cues after a track load. */
    @Synchronized
    fun setMemoryCues(cues: List<MemoryCue>) {
        memoryCues = cues.sortedBy { it.inSec }
        calledMemory = null
    }

    /** Instant doubles: plays along with [other], which has the same track, at its speed and position. */
    @Synchronized
    fun playAlong(other: Deck) {
        val targetRate = other.tempoRate * other.syncFactor
        keyLock = other.keyLock
        keyShift = other.keyShift
        tempoRange = TEMPO_RANGES.firstOrNull { it >= other.tempoRange - 1e-9 && it >= abs(targetRate - 1.0) }
            ?: TEMPO_RANGES.last()
        setTempoNormalized((targetRate - 1.0) / tempoRange)
        seekToInternal(other.positionSec)
        playing = other.playing
    }

    /** Halves ([factor] 0.5) or doubles (2.0) the active loop. */
    @Synchronized
    fun scaleLoop(factor: Double) {
        if (!loopActive) return
        val length = (loopOutSec - loopInSec) * factor
        if (length < MIN_LOOP_SECONDS || length > 120.0) return
        setLoop(loopInSec, loopInSec + length)
    }

    /** Length of the active loop in beats, 0 when no loop is active; a pad size comes back exact, so its pad can light. */
    fun loopBeats(): Double {
        if (!loopActive) return 0.0
        val beats = (loopOutSec - loopInSec) / beatSeconds()
        return LOOP_BEATS.firstOrNull { abs(beats - it) < it * 1e-6 } ?: beats
    }

    /** Before the loop the deck plays into it; past its end it wraps now, at the same place in the beat. */
    private fun setLoop(start: Double, end: Double) {
        loopInSec = start.coerceAtLeast(0.0)
        loopOutSec = end
        loopActive = true
        val length = loopOutSec - loopInSec
        if (positionSec >= loopOutSec && length > 0.0) {
            seekToInternal(loopInSec + (positionSec - loopInSec) % length)
        }
    }

    private val adjusting: Boolean get() = loopActive && loopAdjust != 0

    private fun toggleAdjust(point: Int) {
        loopAdjust = if (loopAdjust == point) 0 else point
        scratching = false // from now on the jog moves the loop point, not the record
        scratchPending = 0.0
        scratchRate = 0.0
    }

    /** Moves the selected loop point by [seconds] (later when positive), never closer than [MIN_LOOP_SECONDS]. */
    private fun adjustLoop(seconds: Double) {
        if (loopAdjust == ADJUST_IN) {
            loopInSec = max(0.0, min(loopInSec + seconds, loopOutSec - MIN_LOOP_SECONDS))
        } else {
            val end = if (durationSec > 0.0) durationSec else Double.MAX_VALUE
            loopOutSec = min(end, max(loopOutSec + seconds, loopInSec + MIN_LOOP_SECONDS))
        }
    }

    @Synchronized
    fun beatJump(beats: Double) {
        if (source == null) return
        manualOps.incrementAndGet()
        var shift = beats * beatSeconds()
        if (loopActive) {
            // rekordbox's loop move: during a loop, the loop jumps with the deck.
            shift = max(shift, -loopInSec)
            loopInSec += shift
            loopOutSec += shift
        }
        seekToInternal(positionSec + shift)
    }

    // ------------------------------------------------------------------
    // Pads
    // ------------------------------------------------------------------

    /** Restores saved hot cues after a track load. */
    @Synchronized
    fun setHotCues(cues: Array<Double?>) {
        hotCues = cues.copyOf(8)
    }

    /**
     * A performance pad was pressed. The touch UI passes the deck's own
     * [padMode]; the controller passes the mode its pad note belongs to.
     */
    @Synchronized
    fun padDown(mode: Int, pad: Int, shift: Boolean = false) {
        if (pad !in 0..7 || source == null) return
        when (mode) {
            PAD_HOT_CUE -> {
                val existing = hotCues[pad]
                when {
                    shift -> hotCues = hotCues.copyOf().also { it[pad] = null }
                    existing == null -> hotCues = hotCues.copyOf().also { it[pad] = snap(positionSec) }
                    // Quantize, as in rekordbox: a playing deck jumps at once but stays as far into its beat.
                    quantize && playing && grid.valid -> {
                        manualOps.incrementAndGet()
                        val beat = grid.secondsPerBeat()
                        val target = existing + BeatGrid.phaseError(phase(), grid.phase(existing)) * beat
                        seekToInternal(if (target < 0.0) target + beat else target)
                    }
                    else -> {
                        manualOps.incrementAndGet()
                        seekToInternal(existing)
                    }
                }
            }
            PAD_BEAT_LOOP -> toggleBeatLoop(LOOP_BEATS[pad])
            PAD_BEAT_JUMP -> beatJump(JUMP_BEATS[pad])
            PAD_KEY_SHIFT -> {
                val target = KEY_SHIFT_SEMITONES[pad]
                keyShift = if (shift || keyShift == target) 0 else target
            }
            PAD_FX1, PAD_FX2 -> {
                releaseFxPad()
                val fx = (if (mode == PAD_FX1) PAD_FX1_SLOTS else PAD_FX2_SLOTS)[pad]
                heldFxPad = pad
                if (fx.type == null) {
                    startRoll(fx.beats)
                } else {
                    padFx.type = fx.type
                    padFx.beats = fx.beats
                    padFx.depth = 0.65f
                    padFx.enabled = true
                }
            }
        }
    }

    @Synchronized
    fun padUp(mode: Int, pad: Int) {
        if ((mode == PAD_FX1 || mode == PAD_FX2) && pad == heldFxPad) releaseFxPad()
    }

    private fun releaseFxPad() {
        heldFxPad = -1
        padFx.enabled = false
        if (rolling) {
            // Slip: resume where the track would be had the roll never happened (inside the loop, if one plays).
            rolling = false
            val resume = slipCursor / (source?.sampleRate ?: SAMPLE_RATE)
            val length = loopOutSec - loopInSec
            seekToInternal(if (loopActive && resume >= loopOutSec) loopInSec + (resume - loopInSec) % length else resume)
        }
    }

    private fun startRoll(beats: Double) {
        val src = source ?: return
        val length = max(beats * beatSeconds(), MIN_LOOP_SECONDS)
        // On the grid like a beat loop: a press that reaches the deck late still repeats from the beat.
        rollStart = loopStart(length) * src.sampleRate
        rollLength = length * src.sampleRate
        slipCursor = cursor
        rolling = true
    }

    // ------------------------------------------------------------------
    // Audio thread
    // ------------------------------------------------------------------

    /**
     * Renders [frames] at [outputRate]. The result is post-trim, post-EQ,
     * post-filter and post-pad-FX, but pre-fader, so the engine can build both
     * the master and the cue bus from it.
     */
    @Synchronized
    fun render(frames: Int, outL: FloatArray, outR: FloatArray, syncMaster: Deck?) {
        val src = source
        if (src == null || (!playing && !scratching)) {
            java.util.Arrays.fill(outL, 0, frames, 0f)
            java.util.Arrays.fill(outR, 0, frames, 0f)
            speed = 0.0
            jogBend = 0.0
            searchBend = 0.0
            stretching = false
            tailLeft = 0
            syncLaunchPending = false
            syncLaunchWaiting = false
            syncPrevWaitBeats = Double.MAX_VALUE
            renderFx(outL, outR, frames) // let echo and reverb tails ring out
            return
        }

        val rate = src.sampleRate.toDouble()
        val ratio = rate / outputRate
        // Loop bounds are needed by both the sync jump and the seam below.
        val wrap = rolling || loopActive
        val wrapStart = if (rolling) rollStart else loopInSec * rate
        val wrapLength = if (rolling) rollLength else (loopOutSec - loopInSec) * rate
        if (abs(jogBend) < 1e-5) jogBend = 0.0
        if (abs(searchBend) < 1e-5) searchBend = 0.0
        var launchDelay = 0
        val playStep = if (playing) {
            val sync = if (syncEnabled && grid.valid && syncMaster != null && syncMaster.grid.valid && syncMaster.playing) {
                if (waveform != null && grid.anchorSec != gridPhaseChecked) alignGridToKick()
                // Follow the master's tempo as it moves, and lock phase (including any DJ jog offset).
                followTempo(syncMaster)
                val jogActive = scratching || nudge != 0.0 || abs(jogBend) > JOG_HOLD_EPS || abs(searchBend) > JOG_HOLD_EPS
                val holding = cuePreview || jogActive || adjusting || rolling
                var preserveKick = false
                if (syncLaunchPending) {
                    if (!quantize || holding) {
                        syncLaunchPending = false
                        syncLaunchWaiting = false
                        syncPrevWaitBeats = Double.MAX_VALUE
                    } else {
                        val own = max(1.0 / syncOctave, 1.0)
                        val periodInSlaveBeats = 1.0 / own
                        val err = beatError(syncMaster)
                        if (!syncLaunchWaiting && err > 0.0 && err <= 0.006 / own) {
                            // Tight 3 ms (~0.006 beat) immediate launch tolerance: launch from sample 0
                            // without chopping Beat 1's kick transient.
                            syncLaunchPending = false
                            syncLaunchWaiting = false
                            syncPrevWaitBeats = Double.MAX_VALUE
                            preserveKick = true
                        } else if (syncLaunchWaiting && syncPrevWaitBeats < 0.15 / own && err > 0.0 && err < 0.10 / own) {
                            // Master just stepped across beat 0 between blocks while waiting: launch at once.
                            syncLaunchPending = false
                            syncLaunchWaiting = false
                            syncPrevWaitBeats = Double.MAX_VALUE
                        } else {
                            syncLaunchWaiting = true
                            val waitBeats = if (err <= 0.0) -err else periodInSlaveBeats - err
                            val slaveEffectiveBpm = grid.bpm * tempoRate * syncFactor
                            val waitFrames = if (slaveEffectiveBpm > 0.0) {
                                ((waitBeats * 60.0 / slaveEffectiveBpm) * outputRate).roundToLong().toInt()
                            } else 0
                            if (waitFrames >= frames) {
                                syncPrevWaitBeats = waitBeats
                                java.util.Arrays.fill(outL, 0, frames, 0f)
                                java.util.Arrays.fill(outR, 0, frames, 0f)
                                speed = 0.0
                                jogBend = 0.0
                                searchBend = 0.0
                                stretching = false
                                tailLeft = 0
                                renderFx(outL, outR, frames)
                                return
                            }
                            launchDelay = waitFrames.coerceAtLeast(0)
                            syncLaunchPending = false
                            syncLaunchWaiting = false
                            syncPrevWaitBeats = Double.MAX_VALUE
                        }
                    }
                }
                if (jogActive) {
                    // Track DJ's manual kick alignment on the fly so sync never fights or undoes it.
                    jogAdjustingSync = true
                } else if (jogAdjustingSync) {
                    syncPhaseOffset = currentSharedOffset(syncMaster)
                    jogAdjustingSync = false
                }
                var error = when {
                    holding || launchDelay > 0 -> 0.0
                    else -> BeatGrid.phaseError(beatError(syncMaster), 0.0)
                }
                val alignBeats = ALIGN_BEATS
                if (!holding && !preserveKick && launchDelay == 0 && abs(error) > alignBeats) {
                    // Too far to bring back with the tempo: onto the master's beat at once,
                    // crossfaded like any jump. Closer than that the tempo holds it, without a click.
                    val shift = beatShift(syncMaster) * rate
                    if (abs(shift) >= 64.0) {
                        if (stretching) landOnCursor() else if (tailLeft == 0) startTail(cursor, SYNC_FADE)
                    }
                    val before = cursor
                    cursor += shift
                    // A half-beat correction can cross a loop point. Wrap back into the loop so the
                    // deck keeps playing it; its points are on the grid, so the phase is unchanged.
                    if (wrap && wrapLength > 0.0 && before >= wrapStart && before < wrapStart + wrapLength) {
                        while (cursor < wrapStart) cursor += wrapLength
                        while (cursor >= wrapStart + wrapLength) cursor -= wrapLength
                    }
                    positionSec = cursor / rate
                    if (!src.hasFrame(cursor)) src.seek(positionSec)
                    error = 0.0
                }
                val maxBend = if (abs(error) <= 0.045) 0.04 else 0.02
                val bend = if (holding) 0.0 else (error * 2.2).coerceIn(-maxBend, maxBend)
                syncFactor * (1.0 + bend)
            } else {
                syncLaunchPending = false
                syncLaunchWaiting = false
                syncPrevWaitBeats = Double.MAX_VALUE
                syncFactor
            }
            // Time constants, not per-block gains: the feel stays the same if the mixer's block
            // size or output rate changes. The bend keeps the 256-frame 0.8 it was tuned with.
            val blockSec = frames.toDouble() / outputRate
            val bendDecay = exp(-blockSec / JOG_BEND_TAU)
            jogBend *= bendDecay
            searchBend *= bendDecay
            ratio * tempoRate * sync * (1.0 + nudge + jogBend + searchBend)
        } else {
            0.0
        }
        val step = if (scratching) {
            // Follow the platter's speed and take up part of what is left to travel: at a steady
            // speed the sound no longer trails the hand, and the jog's coarse ticks stay smoothed.
            val blockSec = frames.toDouble() / outputRate
            val behind = scratchPending - scratchRate
            val move = scratchRate + (1.0 - exp(-blockSec / SCRATCH_CATCH_TAU)) * behind
            scratchRate += (1.0 - exp(-blockSec / SCRATCH_FOLLOW_TAU)) * behind
            scratchPending -= move
            move / frames
        } else {
            playStep
        }
        speed = step / ratio

        val durationFrames = durationSec * rate

        // Keylock: grains read at the track's own pitch while the playhead moves at `step`.
        // Key shift changes that pitch: the grains read 2^(semitones/12) faster or slower.
        val pitchFactor = if (keyShift != 0) 2.0.pow(keyShift / 12.0) else 1.0
        val stretch = (keyLock || keyShift != 0) && playing && !scratching
        if (stretch != stretching) {
            if (stretch) {
                grainPos = Math.rint(cursor)
                grainLeft = GRAIN_HOP
            } else {
                startTail(grainPos, GRAIN_OVERLAP) // back to reading at the playhead, without a click
            }
            stretching = stretch
        }
        // Source frames per output frame of the grains and of the fading tail.
        val grainRate = ratio * pitchFactor

        updateFilters()
        val gain = MixerMath.trimGain(trim)
        var i = 0
        while (i < frames) {
            if (i < launchDelay) {
                outL[i] = 0f
                outR[i] = 0f
                i++
                continue
            }
            if (wrap && wrapLength > 1.0 && cursor >= wrapStart + wrapLength) {
                // Seamless: what follows the loop end fades out while the loop start fades
                // in; with KEY, through a grain started on the loop start itself.
                if (stretching) {
                    grainLeft = 0
                    landExact = true
                } else {
                    startTail(cursor, JUMP_FADE)
                }
                cursor = wrapStart + (cursor - wrapStart) % wrapLength
                if (!src.hasFrame(cursor)) src.seek(cursor / rate)
            }
            if (stretching && grainLeft <= 0) startGrain(src, grainRate)
            if (!src.sampleFrame(if (stretching) grainPos else cursor, sample)) {
                // Not decoded yet: output silence and hold the position.
                outL[i] = 0f
                outR[i] = 0f
                i++
                if (++misses > outputRate / 4) {
                    misses = 0
                    if (durationFrames > 0.0 && cursor > durationFrames - rate) {
                        playing = false // metadata duration was longer than the audio
                        manualOps.incrementAndGet()
                    } else {
                        src.seek((cursor / rate - if (step < 0) 2.0 else 0.0).coerceAtLeast(0.0))
                    }
                }
                continue
            }
            misses = 0
            var l = sample[0].toDouble()
            var r = sample[1].toDouble()
            if (tailLeft > 0) {
                // Crossfade from the audio fading out: the previous grain, or where a jump left.
                val w = tailLeft.toDouble() / tailLength
                val heard = src.sampleFrame(tailPos, sample)
                l = l * (1.0 - w) + if (heard) sample[0] * w else 0.0
                r = r * (1.0 - w) + if (heard) sample[1] * w else 0.0
                tailPos += if (stretching) grainRate else ratio
                tailLeft--
            }

            var left = highL.process(midL.process(lowL.process(l)))
            var right = highR.process(midR.process(lowR.process(r)))
            // Smart Fader bass swap: a low shelf ducks the bass, leaving mids and highs alone.
            if (bassScale != 1f) {
                left = bassL.process(left)
                right = bassR.process(right)
            }
            if (!filterBypass) {
                left = filterL.process(left)
                right = filterR.process(right)
            }
            outL[i] = (left * gain).toFloat()
            outR[i] = (right * gain).toFloat()
            i++

            if (stretching) {
                grainPos += grainRate
                grainLeft--
            }
            cursor += step
            if (rolling) slipCursor += playStep
            if (cursor < 0.0) cursor = 0.0
            if (durationFrames > 0.0 && cursor >= durationFrames) {
                cursor = durationFrames
                if (!scratching) {
                    playing = false
                    manualOps.incrementAndGet() // end of track: a transport change the sync handover must see
                    java.util.Arrays.fill(outL, i, frames, 0f)
                    java.util.Arrays.fill(outR, i, frames, 0f)
                    break
                }
            }
        }
        positionSec = cursor / rate
        renderFx(outL, outR, frames)
    }

    private fun renderFx(outL: FloatArray, outR: FloatArray, frames: Int) {
        val bpm = effectiveBpm()
        val beatPosition = beatPosition()
        val amount = abs(MixerMath.filterAmount(filter))
        cfxEcho.enabled = smartCfx && amount >= FILTER_DEAD_ZONE
        // Keep the last depth once the knob is back at centre, so the echo fades out naturally.
        if (cfxEcho.enabled) cfxEcho.depth = amount * 0.6f
        cfxEcho.process(outL, outR, frames, bpm, beatPosition)
        padFx.process(outL, outR, frames, bpm, beatPosition)
    }

    private fun seekToInternal(seconds: Double, fade: Int = JUMP_FADE) {
        val src = source ?: return
        val clamped = seconds.coerceIn(0.0, max(0.0, durationSec))
        if (!playing) {
            syncLaunchPending = false
            syncLaunchWaiting = false
            syncPrevWaitBeats = Double.MAX_VALUE
        }
        // A jump past the loop (hot cue, needle, search) leaves it: it would fall straight back in.
        if (loopActive && clamped >= loopOutSec) exitLoop()
        if (playing || scratching) {
            // Fade the old position out over a few ms rather than cutting it. A grain
            // already fading out finishes first, then the next grain starts at the target.
            if (stretching) landOnCursor() else startTail(cursor, fade)
        }
        cursor = clamped * src.sampleRate
        positionSec = clamped
        misses = 0
        if (!src.hasFrame(cursor)) src.seek(clamped)
    }

    /** With KEY: the next grain starts at the new playhead once the one fading out is done. */
    private fun landOnCursor() {
        grainLeft = min(grainLeft, tailLeft)
        landExact = true
    }

    private fun startTail(position: Double, length: Int) {
        tailPos = position
        tailLeft = length
        tailLength = length
    }

    /**
     * Keylock (WSOLA): the grain that played so far fades out while the next one
     * starts at the playhead, shifted to where its waveform best continues the old one.
     */
    private fun startGrain(src: PcmSource, ratio: Double) {
        startTail(grainPos, GRAIN_OVERLAP)
        if (landExact) {
            // After a jump the old grain says nothing about where the new one fits: land on the target,
            // the crossfade hides the seam. Searching would put a hot cue or a loop up to 12 ms off.
            landExact = false
            grainPos = Math.rint(cursor)
            grainLeft = GRAIN_HOP
            return
        }
        for (j in reference.indices) reference[j] = mono(src, tailPos + j * ratio)
        for (k in candidates.indices) candidates[k] = mono(src, cursor + (k - GRAIN_SEEK) * ratio)
        var best = 0
        var bestScore = match(0)
        for (pass in 0..1) { // every 8th offset, then the ones around the best
            val from = if (pass == 0) -GRAIN_SEEK else max(-GRAIN_SEEK, best - 7)
            val to = if (pass == 0) GRAIN_SEEK else min(GRAIN_SEEK, best + 7)
            val stride = if (pass == 0) 8 else 1
            for (offset in from..to step stride) {
                val score = match(offset)
                if (score > bestScore) {
                    bestScore = score
                    best = offset
                }
            }
        }
        // On a whole frame: at the track's own rate a grain then reads its samples as they are.
        grainPos = Math.rint(max(0.0, cursor + best * ratio)) // before the track nothing can be read: the deck would freeze
        grainLeft = GRAIN_HOP
    }

    /** How well the candidate grain starting [offset] frames from the playhead continues the old one. */
    private fun match(offset: Int): Float {
        val start = offset + GRAIN_SEEK
        var dot = 0f
        var energy = 1e-9f
        for (j in reference.indices) {
            val c = candidates[start + j]
            dot += reference[j] * c
            energy += c * c
        }
        return dot / sqrt(energy)
    }

    /** On the nearest whole frame: the grain search needs no sinc, and a grain block stays light. */
    private fun mono(src: PcmSource, position: Double): Float =
        if (src.sampleFrame(Math.rint(position), sample)) (sample[0] + sample[1]) * 0.5f else 0f

    private fun resetFilters() {
        lowL.reset(); lowR.reset()
        midL.reset(); midR.reset()
        highL.reset(); highR.reset()
        filterL.reset(); filterR.reset()
        bassL.reset(); bassR.reset()
    }

    private fun updateFilters() {
        val fs = outputRate.toDouble()
        val bassDb = if (bassScale < 1f) 20.0 * kotlin.math.log10(bassScale.coerceAtLeast(0.001f).toDouble()) else 0.0
        if (bassDb != lastBassDb) {
            lastBassDb = bassDb
            bassL.setLowShelf(fs, BASS_SWAP_CUTOFF_HZ, bassDb)
            bassR.setLowShelf(fs, BASS_SWAP_CUTOFF_HZ, bassDb)
        }
        val lowDb = MixerMath.eqDecibels(eqLow)
        if (lowDb != lastLowDb) {
            lowL.setLowShelf(fs, 120.0, lowDb)
            lowR.setLowShelf(fs, 120.0, lowDb)
            lastLowDb = lowDb
        }
        val midDb = MixerMath.eqDecibels(eqMid)
        if (midDb != lastMidDb) {
            midL.setPeaking(fs, 1000.0, midDb)
            midR.setPeaking(fs, 1000.0, midDb)
            lastMidDb = midDb
        }
        val highDb = MixerMath.eqDecibels(eqHigh)
        if (highDb != lastHighDb) {
            highL.setHighShelf(fs, 8000.0, highDb)
            highR.setHighShelf(fs, 8000.0, highDb)
            lastHighDb = highDb
        }

        val amount = MixerMath.filterAmount(filter)
        val smart = smartCfx
        val bypass = abs(amount) < FILTER_DEAD_ZONE
        if (bypass == filterBypass && (bypass || (amount == lastFilter && smart == lastSmart))) return
        if (filterBypass && !bypass) {
            filterL.reset()
            filterR.reset()
        }
        filterBypass = bypass
        lastFilter = amount
        lastSmart = smart
        if (bypass) return
        val q = if (smart) 2.5 else 0.9
        if (amount < 0f) {
            val cutoff = (20000.0 * (1.0 + amount).toDouble().pow(3.0)).coerceIn(60.0, 20000.0)
            filterL.setLowPass(fs, cutoff, q)
            filterR.setLowPass(fs, cutoff, q)
        } else {
            val cutoff = (20.0 + 12000.0 * amount.toDouble().pow(3.0)).coerceIn(20.0, 12000.0)
            filterL.setHighPass(fs, cutoff, q)
            filterR.setHighPass(fs, cutoff, q)
        }
    }

    /** A saved cue point, or a loop when [outSec] is after [inSec] (rekordbox memory cue). */
    data class MemoryCue(val inSec: Double, val outSec: Double = -1.0) {
        val isLoop: Boolean get() = outSec > inSec
    }

    /** A Pad FX slot; a null [type] is a slip loop roll. */
    class PadFx(val label: String, val type: FxType?, val beats: Double)

    companion object {
        /** The usual rate of music files, and the output rate until the engine sets another. */
        const val SAMPLE_RATE = 44100

        // Pad modes, numbered like the high nibble of the FLX4 pad notes.
        const val PAD_HOT_CUE = 0
        const val PAD_FX1 = 1
        const val PAD_BEAT_JUMP = 2
        const val PAD_SAMPLER = 3
        const val PAD_KEYBOARD = 4
        const val PAD_FX2 = 5
        const val PAD_BEAT_LOOP = 6
        const val PAD_KEY_SHIFT = 7

        // Loop point the jog adjusts after IN or OUT is pressed during a loop.
        const val ADJUST_IN = 1
        const val ADJUST_OUT = 2

        val TEMPO_RANGES = doubleArrayOf(0.06, 0.10, 0.16, 0.50)
        val LOOP_BEATS = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 32.0)
        val JUMP_BEATS = doubleArrayOf(-1.0, 1.0, -2.0, 2.0, -4.0, 4.0, -8.0, 8.0)
        val KEY_SHIFT_SEMITONES = intArrayOf(-4, -3, -2, -1, 1, 2, 3, 4)

        val PAD_FX1_SLOTS = arrayOf(
            PadFx("ECHO 1/4", FxType.ECHO, 0.25),
            PadFx("ECHO 1/2", FxType.ECHO, 0.5),
            PadFx("ECHO 3/4", FxType.ECHO, 0.75),
            PadFx("ECHO 1", FxType.ECHO, 1.0),
            PadFx("ROLL 1/8", null, 0.125),
            PadFx("ROLL 1/4", null, 0.25),
            PadFx("ROLL 1/2", null, 0.5),
            PadFx("ROLL 1", null, 1.0)
        )
        val PAD_FX2_SLOTS = arrayOf(
            PadFx("LC ECHO 1/2", FxType.LOW_CUT_ECHO, 0.5),
            PadFx("LC ECHO 1", FxType.LOW_CUT_ECHO, 1.0),
            PadFx("REVERB", FxType.REVERB, 1.0),
            PadFx("FLANGER", FxType.FLANGER, 1.0),
            PadFx("PHASER", FxType.PHASER, 1.0),
            PadFx("TRANS 1/8", FxType.TRANS, 0.125),
            PadFx("TRANS 1/4", FxType.TRANS, 0.25),
            PadFx("TRANS 1/2", FxType.TRANS, 0.5)
        )

        /** One jog tick: the platter is 720 ticks per turn at 33 1/3 rpm. */
        const val JOG_TICK_SECONDS = 1.8 / 720.0
        private const val MIN_LOOP_SECONDS = 0.02

        /** How far past a memory cue the playhead must be for CUE/LOOP CALL ◁ to go to an earlier one. */
        private const val CALL_TOLERANCE = 0.05
        private const val FILTER_DEAD_ZONE = 0.02f

        // Keylock grains, in 44.1 kHz frames: a new grain every 70 ms, crossfaded over
        // 12 ms, placed up to 12 ms either side of the playhead (SoundTouch's music settings).
        private const val GRAIN_HOP = 3072
        private const val GRAIN_OVERLAP = 512
        private const val GRAIN_SEEK = 512

        // Scratch tracking (an alpha-beta filter): the time constant of the remaining travel
        // taken each block, and of how fast the followed speed adapts. At 128 frames / 48 kHz
        // these give the 0.5 / 0.05 per-block gains the filter was tuned with: at a steady speed
        // the sound trails the platter by 1 to 2 ms; strokes of 2 to 10 per second travel within
        // 5 % of the hand; a dead stop is overshot by under 5 ms; a slow drag is a little
        // rougher. Shortcut: tuned by simulation, not by ear on the FLX4.
        private const val SCRATCH_CATCH_TAU = 0.004
        private const val SCRATCH_FOLLOW_TAU = 0.055

        /**
         * Jog bend decay: 26 ms, the 0.8 per block the bend was tuned with at 256 frames.
         * 0.7.6 halved the block size, which had silently halved the nudge per tick; the time
         * constant keeps the pre-0.7.6 strength at any block size.
         */
        private const val JOG_BEND_TAU = 0.045
        private const val JOG_BEND_PER_TICK = 0.048
        private const val JOG_BEND_MAX = 0.65
        private const val JOG_HOLD_EPS = 5e-4

        /**
         * SHIFT + jog: 20 ms of track per tick when paused (one turn searches 14.4 s, ten times
         * faster than the plain jog); playing, a fast bend that reaches 3x speed on a quick turn.
         */
        const val SEARCH_TICK_SECONDS = 0.02
        private const val SEARCH_BEND_PER_TICK = 0.16
        private const val SEARCH_BEND_MAX = 2.0

        /** Smart Fader bass swap splits the deck at this frequency. */
        private const val BASS_SWAP_CUTOFF_HZ = 140.0

        /** Crossfade on a jump (hot cue, loop, seek): 3 ms, enough to avoid a click. */
        private const val JUMP_FADE = 128

        /** A beat alignment moves much further than a cue jump: crossfade long enough not to click. */
        private const val SYNC_FADE = 512

        /**
         * Beats a synced deck may be off the master's beat before it lands on it: 2 % of a beat
         * is 7 ms at 174 BPM and 15 ms at 80 BPM, under the 3 ms crossfade's own smear, so the
         * jump is heard as the deck settling rather than as a skip. A smaller offset the tempo
         * correction (at most 0.4 %) takes back within about a second, without moving the playhead.
         */
        private const val ALIGN_BEATS = 0.02
    }
}

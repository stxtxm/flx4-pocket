package io.github.timotheegrollier.flx4pocket

import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A sample-clock mixer: both decks are rendered into one output stream, so beat
 * sync never depends on two independent players staying aligned.
 *
 * Output backend order:
 *  - Native AAudio (API 27+, exclusive/shared low-latency callback at SCHED_FIFO priority);
 *  - Java AudioTrack fallback (API 26 / unit tests).
 *
 * Output layouts:
 *  - stereo: the master bus;
 *  - split cue: master (mono) on the left, headphones (mono) on the right,
 *    for a splitter cable on a stereo output;
 *  - four channels: master on 1-2 and headphones on 3-4, used automatically
 *    when a USB interface such as the DDJ-FLX4 exposes four delivered outputs.
 */
class AudioEngine(context: Context) {

    val decks = arrayOf(Deck(0), Deck(1))

    /** The Beat FX section; [fxTarget] selects what it processes. */
    val beatFx = FxUnit(Deck.SAMPLE_RATE)

    /** Rate of the output stream, and of everything rendered into it: the output's own rate. */
    @Volatile
    var sampleRate: Int = Deck.SAMPLE_RATE
        private set

    /** True when Android gave the stream its low-latency path. */
    @Volatile
    var lowLatency: Boolean = false
        private set

    @Volatile
    var fxTarget: Int = FX_MASTER
    @Volatile
    var crossfader: Float = 0.5f

    /**
     * Master and headphones each in mono over two channels: left master, right headphones.
     * What the FLX4 takes with its rear Android MONO/STEREO switch on MONO, the way round many
     * phones (the Pixel 9 family among them) that only deliver the first two USB channels and
     * leave the headphones silent; or a splitter cable on a phone's own jack. The output reopens.
     */
    @Volatile
    var splitCue: Boolean = false
        set(split) {
            if (field == split) return
            field = split
            if (running) selectOutput(device)
        }

    /**
     * Swaps the two sides of the split layout: cue on the left, master on the right. Some
     * units route the other way round; with this the cue still reaches the headphones.
     */
    @Volatile
    var splitCueSwap: Boolean = false

    /** True when the open output is a 2-channel one that carries the split layout. */
    @Volatile
    private var splitActive = false
    @Volatile
    var masterGain: Float = 0.8f
    @Volatile
    var headphoneGain: Float = 0.8f

    /** 0 = cue bus only, 1 = master only. */
    @Volatile
    var headphoneMix: Float = 0.5f
    @Volatile
    var masterCue: Boolean = false
    @Volatile
    var masterDeckIndex: Int = 0
        private set

    @Volatile
    var error: String? = null
        private set
    @Volatile
    var meterL: Float = 0f
        private set
    @Volatile
    var meterR: Float = 0f
        private set
    @Volatile
    var outputName: String? = null
        private set

    /** 2 or 4; four means the headphones have their own output pair. */
    @Volatile
    var outputChannels: Int = 2
        private set

    /** Measured delay from the mixer to the output, in ms; 0 until Android reports it. */
    @Volatile
    var latencyMs: Int = 0
        private set

    /**
     * Extra delay of a Bluetooth speaker, in ms: the codec, the radio and the speaker's own
     * processing, which Android does not report. Set by the DJ in AUDIO to line the waveforms
     * and TAP up with the sound. Only counted while the output is Bluetooth.
     */
    @Volatile
    var bluetoothOffsetMs: Int = 0

    /** True while the mix goes to a Bluetooth output (speaker or headphones). */
    val outputIsBluetooth: Boolean get() = isBluetoothSink(device)

    /** Delay from the mixer to the ears, in ms: what the waveforms draw ahead by and TAP removes. */
    val heardLatencyMs: Int get() = heardLatencyMs(latencyMs, outputIsBluetooth, bluetoothOffsetMs)

    /** Fader curves: 0 smooth (v²), 1 linear, 2 sharp (v³). */
    @Volatile
    var channelCurve: Int = 0
    /** Crossfader curves: 0 blend (equal power), 1 sharp cut, 2 linear. */
    @Volatile
    var crossfaderCurve: Int = 0
    /** Smart Fader: the crossfader also swaps the bass between the decks. */
    @Volatile
    var smartFader: Boolean = false

    /** True while calibration bursts are being mixed into the master, one every [BluetoothCalibrator.CLICK_INTERVAL_MS]. */
    @Volatile
    private var calibrationActive = false
    private val calLock = Any()
    private val calTimes = LongArray(BluetoothCalibrator.CLICKS)
    private var calCount = 0
    // Audio thread only.
    private var calToneFrames = 0
    private var calRampFrames = 1
    private var calIntervalFrames = 0
    private var calNextClickFrame = 0
    private var calTonePos = 0
    private var calToneLeft = 0
    private var calClicksLeft = 0

    /** Dropouts (underruns) since this output was opened: each one was heard as a click or a gap. */
    @Volatile
    var dropouts: Int = 0
        private set

    /** Longest wait between two AAudio callbacks while playing, in ms: what a freeze leaves behind. */
    @Volatile
    var audioMaxGapMs: Int = 0
        private set

    /** Longest time spent rendering one AAudio callback, in µs: a stalled block shows here. */
    @Volatile
    var audioMaxRenderUs: Int = 0
        private set

    /** The recording in progress, or null. */
    @Volatile
    var recorder: Recorder? = null
        private set

    private val levels = FloatArray(2)
    private val appContext: Context = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var track: AudioTrack? = null
    private var aaudio: AAudioOutput? = null
    private var worker: Thread? = null
    private var device: AudioDeviceInfo? = null
    private var plainDefault = false

    // Shared zero-allocation working buffers used strictly by the single active output stream.
    private val aL = FloatArray(BLOCK)
    private val aR = FloatArray(BLOCK)
    private val bL = FloatArray(BLOCK)
    private val bR = FloatArray(BLOCK)
    private val cueL = FloatArray(BLOCK)
    private val cueR = FloatArray(BLOCK)
    private val mixOutput = FloatArray(BLOCK * 4)
    private val mixPcm16 = ShortArray(BLOCK * 4)
    private val recStaging = FloatArray(BLOCK * 2)
    private var recStagingFrames = 0
    private var limiter = Limiter(Deck.SAMPLE_RATE)
    private var meterFall = 0.99f
    private var lastGainA = 0f
    private var lastGainB = 0f
    private val aaudioStats = IntArray(6)
    private var cachedDirectBuffer: ByteBuffer? = null
    private var floatView: FloatBuffer? = null
    private var shortView: ShortBuffer? = null
    private var statsThread: Thread? = null

    @Volatile
    private var running = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
            // Plugging in a USB interface is a clear request to use it.
            added.firstOrNull { isUsbSink(it) }?.let { selectOutput(it) }
        }

        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
            val current = device ?: return
            if (removed.any { it.id == current.id }) {
                // Never fall back to the phone speaker at full volume mid-set.
                decks.forEach { it.pause() }
                selectOutput(null)
            }
        }
    }

    fun start() {
        // The callback fires once with the devices already present, which
        // routes to a controller that was plugged in before the app started.
        selectOutput(null)
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
    }

    /** Records the master output, as it is sent out, into WAV files obtained from [newFile]. */
    fun startRecording(newFile: (part: Int) -> FileChannel) {
        if (recorder == null) recorder = Recorder(sampleRate, BLOCK, newFile = newFile)
    }

    /**
     * Starts the calibration bursts on the live output. They are mixed into the master (not
     * recorded, not in the headphones) and their render times are kept for [stopCalibration].
     */
    fun startCalibration(): Boolean {
        if (!running) return false
        val rate = sampleRate.coerceAtLeast(8000)
        synchronized(calLock) { calCount = 0 }
        calToneFrames = max(1, rate * BluetoothCalibrator.TONE_MS / 1000)
        calRampFrames = max(1, rate * BluetoothCalibrator.RAMP_MS / 1000)
        calIntervalFrames = rate * BluetoothCalibrator.CLICK_INTERVAL_MS / 1000
        calToneLeft = 0
        calTonePos = 0
        calClicksLeft = BluetoothCalibrator.CLICKS
        calNextClickFrame = rate * CALIBRATION_LEAD_MS / 1000
        calibrationActive = true
        return true
    }

    /** Stops the bursts and returns the render time (nanoTime) of each one that was actually played. */
    fun stopCalibration(): LongArray {
        calibrationActive = false
        synchronized(calLock) { return calTimes.copyOf(calCount) }
    }

    /** True while a calibration run still sends bursts. */
    val calibrating: Boolean get() = calibrationActive

    /** Ends the recording and completes its file; returns it for its length and any error. */
    fun stopRecording(): Recorder? = recorder?.also {
        recorder = null
        it.stop()
    }

    fun close() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        stopRecording()
        stopOutput()
        clearUsbPreferences(device)
        decks.forEach { it.close() }
    }

    fun outputs(): List<AudioDeviceInfo> = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
    } catch (_: Exception) {
        emptyList()
    }

    /** A meter reading: up to a new peak at once, else down by [factor]; flushed to 0 before floats get denormal and slow. */
    private fun fall(peak: Float, shown: Float, factor: Float): Float =
        max(peak, shown * factor).let { if (it < 1e-6f) 0f else it }

    /** Peak level of a deck before its fader (after trim, EQ and filter), for the channel meters. */
    fun level(deck: Int): Float = levels[deck]

    /**
     * Serialises every master-role decision (MIDI/UI calls and the audio thread's handover) so
     * the index always changes under one lock.
     */
    private val masterLock = Any()

    fun setMasterDeck(index: Int) = synchronized(masterLock) {
        setMasterDeckLocked(index.coerceIn(0, 1))
    }

    private fun setMasterDeckLocked(index: Int) {
        masterDeckIndex = index
        masterWasPlaying = decks[index].playing
        decks[index].releaseSync()
    }

    /** Whether the master was playing since it took the role: a parked master stays the reference. */
    private var masterWasPlaying = false

    /**
     * Settles the master role once per block under [masterLock]. Touching a deck never moves the
     * role, so the track that keeps playing is never disturbed. When the master stops while the
     * other deck plays, that deck takes the role and its sync is released, keeping its exact
     * playing BPM. A master that was already stopped when the pair was armed (SYNC on either
     * deck, in either start order) stays the reference until it plays.
     */
    private fun settleMaster(): Int = synchronized(masterLock) {
        val master = decks[masterDeckIndex]
        val other = decks[1 - masterDeckIndex]
        if (master.playing) {
            masterWasPlaying = true
        } else if (other.playing && (!other.syncEnabled || masterWasPlaying)) {
            setMasterDeckLocked(1 - masterDeckIndex)
        }
        masterDeckIndex
    }

    /** Test hooks: one mixer block without an audio device, and its output samples. */
    internal fun mixForTest(frames: Int, channels: Int, split: Boolean) = mixOneBlock(frames, channels, split)
    internal fun outputAt(index: Int): Float = mixOutput[index]

    /** Routes the mix to [target], or to the system default output when null. */
    @Synchronized
    fun selectOutput(target: AudioDeviceInfo?) {
        val prevDevice = device
        stopOutput()
        if (prevDevice != null && prevDevice != target) {
            clearUsbPreferences(prevDevice)
        }
        // On Pixel 9 family or devices where USB only delivers stereo, 4-channel output drops
        // channels 3-4 and forces software downmixing (~60 ms penalty). Use stereo directly.
        val quad = target != null && hasFourChannels(target) && !splitCue && !isPixel9Family()
        try {
            // AAudio's exclusive DIRECT path is for the controller and Bluetooth, where the
            // low-latency MMAP stream matters. On a phone's own speaker it can open but stay
            // silent (Pixel 9a), so the built-in output keeps the proven AudioTrack path.
            val aaudioTarget = target != null && (isUsbSink(target) || isBluetoothSink(target))
            if (aaudioTarget && AAudioOutput.isSupported && tryStartAAudio(if (quad) 4 else 2, target)) {
                return
            }

            // Java AudioTrack fallback (API 26, unit tests, or if native AAudio refused all configs).
            var out = try {
                openTrack(if (quad) 4 else 2, target)
            } catch (e: Exception) {
                if (!quad) throw e
                Log.w(TAG, "4-channel output refused, using stereo", e)
                openTrack(2, target)
            }
            if (out.channelCount == 4 && out.performanceMode != AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                val stereo = runCatching { openTrack(2, target) }.getOrNull()
                if (stereo != null && stereo.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                    Log.i(TAG, "4 channels missed the fast path, stereo got it: using stereo")
                    out.release()
                    out = stereo
                } else {
                    stereo?.release()
                }
            }
            val routed = if (target == null) out.routedDevice else null
            if (routed != null && isBluetoothSink(routed) && !plainDefault) {
                out.release()
                selectOutput(routed)
                if (error != null) {
                    plainDefault = true
                    try { selectOutput(null) } finally { plainDefault = false }
                }
                return
            }
            device = target
            track = out
            outputChannels = out.channelCount
            outputName = target?.productName?.toString()
            lowLatency = out.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            splitActive = splitCue && out.channelCount == 2 && !isBuiltInSpeaker(out.routedDevice ?: target)
            applySampleRate(out.sampleRate)
            resetMixState(out.sampleRate)
            error = null
            running = true
            worker = Thread({
                try {
                    mixLoop(out)
                } catch (e: Throwable) {
                    Log.e(TAG, "Mixer stopped", e)
                    if (running) error = "Audio engine stopped (${e.javaClass.simpleName}): choose the output again in AUDIO"
                }
            }, "flx4-mixer").apply { start() }
        } catch (e: Exception) {
            error = "Audio output failed: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, "Could not start audio output", e)
        }
    }

    private fun tryStartAAudio(wantedChannels: Int, target: AudioDeviceInfo?): Boolean {
        val usbDevice = target?.takeIf { isUsbSink(it) }
        val bt = target != null && isBluetoothSink(target)
        val profile = when {
            usbDevice != null -> AAudioOutput.PROFILE_USB
            bt -> AAudioOutput.PROFILE_BLUETOOTH
            else -> AAudioOutput.PROFILE_DIRECT
        }
        if (usbDevice != null) {
            // Reset any prior preferred mixer override before probing raw low-latency paths.
            clearUsbPreferences(usbDevice)
        }
        val sink = AAudioOutput(::renderAAudioChunk, ::onAAudioDisconnect)
        val devId = target?.id ?: 0

        var best: AAudioOutput.Metrics? = null
        fun consider(ch: Int, rate: Int, isFloat: Boolean, sharing: Int, usage: Int): Boolean {
            val cand = sink.openCandidate(devId, ch, rate, isFloat, sharing, usage, profile) ?: return false
            if (best == null || cand.score() > best!!.score()) {
                best?.let(sink::closeCandidate)
                best = cand
            } else {
                sink.closeCandidate(cand)
            }
            // Stop probing immediately once an exclusive low-latency stream with low buffer/burst is secured.
            return best!!.lowLatency && best!!.exclusive && best!!.burstMs <= 10.5 && best!!.bufferMs <= 16.0
        }

        val nativeRate = if (target != null) {
            target.sampleRates.filter { it in RATES }.maxOrNull()
        } else {
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in RATES }
        } ?: RATES[0]

        val channelPlans = if (wantedChannels == 4) intArrayOf(4, 2) else intArrayOf(wantedChannels)
        for (ch in channelPlans) {
            var optimal = false
            when {
                usbDevice != null -> {
                    optimal = consider(ch, 0, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, 0, true, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_MEDIA) ||
                        consider(ch, nativeRate, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA)

                    // On Android 14+, if USB missed LOW_LATENCY, try matching explicit USB mixer attributes
                    // with USAGE_MEDIA (including 44.1 kHz / BIT_PERFECT where hardware exposes it).
                    if (!optimal && !(best?.lowLatency == true) && Build.VERSION.SDK_INT >= 34) {
                        probeUsbPreferredMixer(usbDevice, ch, ::consider) { best }
                    }
                }
                bt -> {
                    // Bluetooth: the first stream that opens is kept, so only one stream is ever open
                    // on the link at a time (two open streams make the HAL share and resample them).
                    // An unspecified rate comes first: it runs at the active A2DP / LE Audio codec's
                    // own rate, while an explicit rate can move the stream to a resampled, deeper
                    // buffer. USAGE_GAME asks Android 13+ for the low-latency link mode; explicit
                    // rates are only a last resort.
                    for (p in bluetoothProbes()) {
                        val cand = sink.openCandidate(devId, ch, p.rate, p.isFloat, p.sharing, p.usage, profile)
                            ?: continue
                        best = cand
                        optimal = true
                        break
                    }
                }
                else -> {
                    // Phone speaker / wired headphones: try UNSPECIFIED (0) first so MMAP/HAL picks its exact
                    // native rate & exclusive path without mixer resampling, then explicit native rate & MEDIA fallback.
                    optimal = consider(ch, 0, true, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, 0, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, true, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME) ||
                        consider(ch, 0, true, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_MEDIA) ||
                        consider(ch, 0, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_MEDIA) ||
                        consider(ch, 0, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, 0, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, nativeRate, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME) ||
                        consider(ch, 0, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA)
                }
            }
            if (optimal || (ch == 4 && best?.lowLatency == true)) break
        }

        val chosen = best ?: return false

        // "Phone default" that routed to Bluetooth: re-select that device explicitly so disconnects pause.
        if (target == null && chosen.deviceId != 0 && !plainDefault) {
            val routed = outputs().firstOrNull { it.id == chosen.deviceId }
            if (routed != null && isBluetoothSink(routed)) {
                sink.closeCandidate(chosen)
                selectOutput(routed)
                if (error != null) {
                    plainDefault = true
                    try { selectOutput(null) } finally { plainDefault = false }
                }
                return true
            }
        }

        device = target
        aaudio = sink
        outputChannels = chosen.channels
        outputName = target?.productName?.toString()
        lowLatency = chosen.lowLatency
        splitActive = splitCue && chosen.channels == 2 && !isBuiltInSpeaker(
            target ?: outputs().firstOrNull { it.id == chosen.deviceId }
        )
        applySampleRate(chosen.sampleRate)
        resetMixState(chosen.sampleRate)
        error = null
        running = true
        if (!sink.start(chosen)) {
            aaudio = null
            running = false
            return false
        }
        statsThread = Thread({ pollAAudioStats(sink) }, "flx4-aaudio-stats").apply {
            isDaemon = true
            start()
        }
        Log.i(
            TAG,
            "AAudio active: ${chosen.sampleRate} Hz, ${chosen.channels} ch, float=${chosen.isFloat}, " +
                "lowLatency=${chosen.lowLatency}, exclusive=${chosen.exclusive}, " +
                "burst=${chosen.framesPerBurst}, buf=${chosen.bufferFrames}/${chosen.capacityFrames}"
        )
        return true
    }

    @TargetApi(34)
    private fun probeUsbPreferredMixer(
        target: AudioDeviceInfo,
        channels: Int,
        consider: (ch: Int, rate: Int, isFloat: Boolean, sharing: Int, usage: Int) -> Boolean,
        currentBest: () -> AAudioOutput.Metrics?
    ) {
        if (Build.VERSION.SDK_INT < 34) return
        val supported = runCatching { audioManager.getSupportedMixerAttributes(target) }.getOrNull().orEmpty()
            .filter { it.format.channelCount == channels && it.format.sampleRate in RATES }
            .sortedWith(
                compareByDescending<AudioMixerAttributes> {
                    it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT
                }.thenByDescending { it.format.sampleRate == Deck.SAMPLE_RATE }
                    .thenByDescending { MIXER_ENCODINGS.indexOf(it.format.encoding) }
            )
        for (attr in supported) {
            // Note: Android's setPreferredMixerAttributes only permits USAGE_MEDIA.
            val applied = runCatching { audioManager.setPreferredMixerAttributes(MEDIA_ATTRS, target, attr) }
                .getOrDefault(false)
            if (!applied) continue
            val prev = currentBest()
            val isFloat = attr.format.encoding == AudioFormat.ENCODING_PCM_FLOAT
            val optimal = consider(channels, attr.format.sampleRate, isFloat, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_MEDIA) ||
                consider(channels, attr.format.sampleRate, isFloat, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA)
            val now = currentBest()
            if (optimal || (now !== prev && now?.lowLatency == true)) return
            if (now === prev) clearUsbPreferences(target)
        }
    }

    private fun onAAudioDisconnect() {
        if (!running) return
        val dev = device
        Thread {
            try {
                Thread.sleep(40)
            } catch (_: InterruptedException) {
            }
            if (!running) return@Thread
            val active = if (dev != null && outputs().any { it.id == dev.id }) dev else null
            selectOutput(active)
        }.apply {
            name = "flx4-reopen"
            start()
        }
    }

    private fun applySampleRate(newRate: Int) {
        if (newRate != sampleRate) {
            sampleRate = newRate
            decks.forEach { it.setOutputRate(sampleRate) }
            beatFx.sampleRate = sampleRate
            recorder?.stop("the output changed to $sampleRate Hz")
        }
    }

    private fun resetMixState(rate: Int) {
        limiter = Limiter(rate)
        meterFall = Math.pow(10.0, -METER_FALL_DB * BLOCK / rate / 20.0).toFloat()
        lastGainA = 0f
        lastGainB = 0f
        recStagingFrames = 0
        dropouts = 0
        latencyMs = 0
        audioMaxGapMs = 0
        audioMaxRenderUs = 0
    }

    private fun clearUsbPreferences(target: AudioDeviceInfo?) {
        if (target != null && Build.VERSION.SDK_INT >= 34 && isUsbSink(target)) {
            runCatching { audioManager.clearPreferredMixerAttributes(MEDIA_ATTRS, target) }
        }
    }

    /**
     * Opens and starts a Java [AudioTrack] fallback stream. On Android 14+ USB,
     * preferred mixer attributes are applied using [MEDIA_ATTRS] (`USAGE_MEDIA`,
     * the only usage Android accepts for preferred USB mixer configuration).
     */
    private fun openTrack(channels: Int, target: AudioDeviceInfo?): AudioTrack {
        var failure: Exception? = null
        if (target != null && isUsbSink(target)) {
            if (Build.VERSION.SDK_INT >= 34) {
                for (encoding in ENCODINGS) {
                    if (mixAtMusicRate(target, channels, encoding)) {
                        try {
                            val out = buildTrack(channels, target, Deck.SAMPLE_RATE, encoding, MEDIA_ATTRS)
                            out.play()
                            return out
                        } catch (e: Exception) {
                            failure = e
                            clearUsbPreferences(target)
                        }
                    }
                }
            }
            val nativeRate = target.sampleRates.filter { it in RATES }.maxOrNull()
                ?: audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in RATES }
                ?: RATES[0]
            for (encoding in listOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT)) {
                try {
                    val out = buildTrack(channels, target, nativeRate, encoding, AUDIO_ATTRS)
                    out.play()
                    return out
                } catch (e: Exception) {
                    failure = e
                }
            }
            throw failure ?: IllegalStateException("Could not open USB audio output")
        }

        val nativeRate = if (target != null) {
            target.sampleRates.filter { it in RATES }.maxOrNull()
        } else {
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in RATES }
        } ?: RATES[0]
        val rates = listOf(nativeRate) + RATES.filter { it != nativeRate }

        var kept: AudioTrack? = null
        for (encoding in ENCODINGS) {
            for (rate in rates) {
                val out = try {
                    buildTrack(channels, target, rate, encoding, AUDIO_ATTRS)
                } catch (e: Exception) {
                    failure = e
                    continue
                }
                try {
                    out.play()
                } catch (e: Exception) {
                    failure = e
                    out.release()
                    continue
                }
                if (out.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                    kept?.release()
                    return out
                }
                if (kept == null) kept = out else out.release()
            }
        }
        return kept ?: throw failure ?: IllegalStateException("no output")
    }

    @TargetApi(34)
    private fun mixAtMusicRate(target: AudioDeviceInfo, channels: Int, encoding: Int): Boolean {
        if (Build.VERSION.SDK_INT < 34 || !isUsbSink(target)) return false
        return try {
            val mixer = audioManager.getSupportedMixerAttributes(target).filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT &&
                    it.format.sampleRate == Deck.SAMPLE_RATE && it.format.channelCount == channels &&
                    it.format.encoding == encoding
            }.maxByOrNull { MIXER_ENCODINGS.indexOf(it.format.encoding) } ?: return false
            audioManager.setPreferredMixerAttributes(MEDIA_ATTRS, target, mixer)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot choose the mixer rate", e)
            false
        }
    }

    private fun buildTrack(
        channels: Int,
        target: AudioDeviceInfo?,
        rate: Int,
        encoding: Int,
        attrs: AudioAttributes
    ): AudioTrack {
        val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(rate)
            .apply {
                if (channels == 4) setChannelIndexMask(0xF)
                else setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            }
            .build()
        val channelMask = if (channels == 4) AudioFormat.CHANNEL_OUT_QUAD else AudioFormat.CHANNEL_OUT_STEREO
        val minFrames = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
            .takeIf { it > 0 }?.div(bytes * channels) ?: startFrames(rate, target)
        val capacityFrames = max(minFrames, BLOCK * MAX_BUFFER_BLOCKS)
        val out = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(capacityFrames * bytes * channels)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (target != null && !out.setPreferredDevice(target)) {
            out.release()
            throw IllegalStateException("${target.productName} refused the stream")
        }
        val wanted = startFrames(rate, target)
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { out.setStartThresholdInFrames(wanted.coerceAtLeast(BLOCK)) }
        }
        val tuned = out.setBufferSizeInFrames(wanted)
        Log.i(
            TAG,
            "AudioTrack $rate Hz, $channels ch: ${if (tuned > 0) tuned else out.bufferSizeInFrames} of $capacityFrames frames"
        )
        return out
    }

    private fun stopOutput() {
        running = false
        statsThread?.let {
            it.interrupt()
            statsThread = null
        }
        aaudio?.let { sink ->
            aaudio = null
            sink.close()
        }
        worker?.let {
            try {
                it.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    /** Callback entry from native AAudio (runs on C++ SCHED_FIFO real-time thread). */
    private fun renderAAudioChunk(frames: Int, channels: Int, isFloat: Boolean, buffer: ByteBuffer) {
        if (cachedDirectBuffer !== buffer) {
            cachedDirectBuffer = buffer
            floatView = buffer.asFloatBuffer()
            shortView = buffer.asShortBuffer()
        }
        val split = splitActive && channels == 2
        if (isFloat) floatView!!.position(0) else shortView!!.position(0)

        var done = 0
        while (done < frames) {
            val chunk = min(BLOCK, frames - done)
            mixOneBlock(chunk, channels, split)
            val count = chunk * channels
            if (isFloat) {
                floatView!!.put(mixOutput, 0, count)
            } else {
                for (i in 0 until count) {
                    mixPcm16[i] = (mixOutput[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                }
                shortView!!.put(mixPcm16, 0, count)
            }
            done += chunk
        }
        // Nothing else here: the AAudio stats are read by [pollAAudioStats] on its
        // own thread. A JNI call or a lock on this thread is heard as a glitch.
    }

    /**
     * Reads the AAudio stream's stats a few times a second off the audio thread: dropouts,
     * measured latency and the buffer resize that follows them are not real-time safe.
     */
    private fun pollAAudioStats(sink: AAudioOutput) {
        while (true) {
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                return
            }
            if (!running || aaudio !== sink) return
            if (sink.pollStats(decks[0].playing || decks[1].playing, aaudioStats)) {
                dropouts = aaudioStats[1]
                val ms = aaudioStats[2]
                if (ms > 0) latencyMs = ms
                lowLatency = (sink.metrics?.lowLatency == true) || (latencyMs in 1..25)
                val gap = aaudioStats[4]
                if (gap > audioMaxGapMs) {
                    audioMaxGapMs = gap
                    Log.w(TAG, "AAudio callback gap $gap ms (worst so far), render ${aaudioStats[5]} µs")
                }
                if (aaudioStats[5] > audioMaxRenderUs) {
                    audioMaxRenderUs = aaudioStats[5]
                    Log.w(TAG, "AAudio render took ${audioMaxRenderUs} µs (worst so far)")
                }
            }
        }
    }

    private fun mixOneBlock(frames: Int, channels: Int, split: Boolean) {
        val deckA = decks[0]
        val deckB = decks[1]
        val cross = crossfader
        // Smart Fader swaps the bass with the crossfader: the deck leaving ducks its low band
        // while the incoming one opens its own, so two kicks never pile up in the middle.
        if (smartFader) {
            deckA.bassScale = kotlin.math.cos(cross.coerceIn(0f, 1f) * (Math.PI / 2.0)).toFloat()
            deckB.bassScale = kotlin.math.sin(cross.coerceIn(0f, 1f) * (Math.PI / 2.0)).toFloat()
        } else {
            deckA.bassScale = 1f
            deckB.bassScale = 1f
        }
        val blockStartNs = System.nanoTime()
        val masterIndex = settleMaster()

        if (masterIndex == 0) {
            deckB.render(frames, bL, bR, if (deckB.syncEnabled) deckA else null)
            deckA.render(frames, aL, aR, null)
        } else {
            deckA.render(frames, aL, aR, if (deckA.syncEnabled) deckB else null)
            deckB.render(frames, bL, bR, null)
        }

        val channel = channelCurve
        val xfade = crossfaderCurve
        val gainA = MixerMath.faderGain(deckA.volume, channel) * MixerMath.crossGain(cross, 0, xfade)
        val gainB = MixerMath.faderGain(deckB.volume, channel) * MixerMath.crossGain(cross, 1, xfade)
        val stepA = (gainA - lastGainA) / frames
        val stepB = (gainB - lastGainB) / frames
        val needCue = channels >= 4 || split
        val pflA = if (deckA.cueEnabled) 1f else 0f
        val pflB = if (deckB.cueEnabled) 1f else 0f
        var peakA = 0f
        var peakB = 0f
        for (i in 0 until frames) {
            if (needCue) {
                cueL[i] = aL[i] * pflA + bL[i] * pflB
                cueR[i] = aR[i] * pflA + bR[i] * pflB
            }
            peakA = max(peakA, max(abs(aL[i]), abs(aR[i])))
            peakB = max(peakB, max(abs(bL[i]), abs(bR[i])))
            val gA = lastGainA + stepA * (i + 1)
            val gB = lastGainB + stepB * (i + 1)
            aL[i] *= gA
            aR[i] *= gA
            bL[i] *= gB
            bR[i] *= gB
        }
        lastGainA = gainA
        lastGainB = gainB
        levels[0] = fall(peakA, levels[0], meterFall)
        levels[1] = fall(peakB, levels[1], meterFall)

        val target = fxTarget
        if (target == FX_DECK_A) beatFx.process(aL, aR, frames, deckA.effectiveBpm(), deckA.beatPosition())
        if (target == FX_DECK_B) beatFx.process(bL, bR, frames, deckB.effectiveBpm(), deckB.beatPosition())
        for (i in 0 until frames) {
            aL[i] += bL[i]
            aR[i] += bR[i]
        }
        if (target == FX_MASTER) {
            val master = decks[masterIndex]
            beatFx.process(aL, aR, frames, master.effectiveBpm(), master.beatPosition())
        }

        val master = masterGain.coerceIn(0f, 1f)
        val phones = headphoneGain.coerceIn(0f, 1f)
        val mix = headphoneMix.coerceIn(0f, 1f)
        val masterToCue = if (masterCue) 1f else 0f
        var peakL = 0f
        var peakR = 0f
        val activeRecorder = recorder
        val directTape = if (activeRecorder != null && frames == BLOCK && recStagingFrames == 0) {
            activeRecorder.take()
        } else {
            null
        }
        for (i in 0 until frames) {
            val l = aL[i] * master
            val r = aR[i] * master
            val g = limiter.gainFor(max(abs(l), abs(r)))
            val left = l * g
            val right = r * g
            peakL = max(peakL, abs(l))
            peakR = max(peakR, abs(r))
            if (directTape != null) {
                directTape[i * 2] = left
                directTape[i * 2 + 1] = right
            } else if (activeRecorder != null) {
                recStaging[recStagingFrames * 2] = left
                recStaging[recStagingFrames * 2 + 1] = right
                recStagingFrames++
                if (recStagingFrames == BLOCK) {
                    activeRecorder.take()?.let { block ->
                        System.arraycopy(recStaging, 0, block, 0, BLOCK * 2)
                        activeRecorder.put(block)
                    }
                    recStagingFrames = 0
                }
            }
            // Calibration: short tone bursts added to the master only, after the recorder tap,
            // so the microphone hears exactly this signal through the Bluetooth speaker.
            var burst = 0f
            if (calibrationActive) {
                if (calToneLeft == 0) {
                    if (calNextClickFrame <= 0 && calClicksLeft > 0) {
                        calClicksLeft--
                        calToneLeft = calToneFrames
                        calTonePos = 0
                        calNextClickFrame = calIntervalFrames
                        val whenNs = blockStartNs + i * 1_000_000_000L / sampleRate.coerceAtLeast(1)
                        synchronized(calLock) { if (calCount < calTimes.size) calTimes[calCount++] = whenNs }
                    }
                }
                if (calNextClickFrame > 0) calNextClickFrame--
                if (calToneLeft > 0) {
                    val ramp = min(calTonePos, calToneFrames - calTonePos).coerceAtMost(calRampFrames)
                    val env = ramp.toFloat() / calRampFrames
                    val phase = 2.0 * Math.PI * BluetoothCalibrator.TONE_HZ * calTonePos / sampleRate.coerceAtLeast(1)
                    burst = (kotlin.math.sin(phase) * BluetoothCalibrator.AMPLITUDE * env).toFloat()
                    calTonePos++
                    calToneLeft--
                }
                if (calClicksLeft == 0 && calToneLeft == 0) calibrationActive = false
            }
            val o = i * channels
            if (channels == 2 && !split) {
                mixOutput[o] = left + burst
                mixOutput[o + 1] = right + burst
                continue
            }
            val phonesL = ((cueL[i] + aL[i] * masterToCue) * (1f - mix) + aL[i] * mix) * phones
            val phonesR = ((cueR[i] + aR[i] * masterToCue) * (1f - mix) + aR[i] * mix) * phones
            if (split) {
                val masterMono = (left + right) * 0.5f + burst
                val cueMono = MixerMath.softClip((phonesL + phonesR) * 0.5f)
                if (splitCueSwap) {
                    mixOutput[o] = cueMono
                    mixOutput[o + 1] = masterMono
                } else {
                    mixOutput[o] = masterMono
                    mixOutput[o + 1] = cueMono
                }
            } else {
                mixOutput[o] = left + burst
                mixOutput[o + 1] = right + burst
                mixOutput[o + 2] = MixerMath.softClip(phonesL)
                mixOutput[o + 3] = MixerMath.softClip(phonesR)
            }
        }
        meterL = fall(peakL, meterL, meterFall)
        meterR = fall(peakR, meterR, meterFall)
        if (directTape != null) activeRecorder?.put(directTape)
    }

    private fun mixLoop(out: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val channels = out.channelCount
        val isPcm16 = out.audioFormat == AudioFormat.ENCODING_PCM_16BIT
        val rate = out.sampleRate
        val deckA = decks[0]
        val deckB = decks[1]

        var bufferFrames = out.setBufferSizeInFrames(startFrames(rate, device)).takeIf { it > 0 }
            ?: out.bufferSizeInFrames
        val maxBufferFrames = minOf(out.bufferCapacityInFrames, BLOCK * MAX_BUFFER_BLOCKS)
        Log.i(
            TAG,
            "AudioTrack loop $rate Hz, $channels ch, lowLatency $lowLatency, buf $bufferFrames/$maxBufferFrames"
        )
        var underruns = out.underrunCount
        val underrunsAtStart = underruns
        dropouts = 0
        var floorFrames = bufferFrames
        var shrunk = false
        var calm = 0
        val calmBlocks = rate * SHRINK_AFTER_S / BLOCK
        val playCalmBlocks = rate * PLAY_SHRINK_AFTER_S / BLOCK
        val stamp = AudioTimestamp()
        var framesWritten = 0L
        latencyMs = 0
        val hint = if (Build.VERSION.SDK_INT >= 31) MixHint(appContext, HINT_TARGET_NS) else null

        while (running) {
            val began = System.nanoTime()
            mixOneBlock(BLOCK, channels, splitActive && channels == 2)
            hint?.report(System.nanoTime() - began)
            val samples = BLOCK * channels
            val written = try {
                if (isPcm16) {
                    for (i in 0 until samples) {
                        mixPcm16[i] = (mixOutput[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    out.write(mixPcm16, 0, samples, AudioTrack.WRITE_BLOCKING)
                } else {
                    out.write(mixOutput, 0, samples, AudioTrack.WRITE_BLOCKING)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Audio write failed", e)
                -1
            }
            if (written < 0) {
                if (running) error = "Audio output stopped (error $written)"
                break
            }
            framesWritten += BLOCK
            if (out.underrunCount > underruns) {
                underruns = out.underrunCount
                dropouts = underruns - underrunsAtStart
                calm = 0
                if (bufferFrames < maxBufferFrames) {
                    val grown = minOf(maxBufferFrames, bufferFrames + BLOCK)
                    bufferFrames = out.setBufferSizeInFrames(grown).takeIf { it > 0 } ?: bufferFrames
                    Log.w(TAG, "Underrun: buffer grown to $bufferFrames frames")
                }
                // A size that underran is needed: the calm shrink never goes below it again,
                // so the buffer cannot drop back and glitch every few seconds.
                floorFrames = maxOf(floorFrames, bufferFrames)
                shrunk = false
            } else if (++calm >= calmBlocks && bufferFrames > floorFrames &&
                (!deckA.playing && !deckB.playing || calm >= playCalmBlocks)
            ) {
                calm = 0
                shrunk = true
                bufferFrames = out.setBufferSizeInFrames(maxOf(floorFrames, bufferFrames - BLOCK)).takeIf { it > 0 } ?: bufferFrames
                Log.i(TAG, "Calm: buffer back down to $bufferFrames frames")
            }
            if (framesWritten % (BLOCK * 128) == 0L) {
                if (out.bufferSizeInFrames != bufferFrames) {
                    bufferFrames = out.setBufferSizeInFrames(bufferFrames).takeIf { it > 0 } ?: bufferFrames
                }
                if (out.getTimestamp(stamp)) {
                    val heard = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * rate / 1_000_000_000L
                    val ms = (framesWritten - heard) * 1000 / rate
                    if (ms in 1..999) latencyMs = ms.toInt()
                }
                lowLatency = out.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY ||
                    latencyMs in 1..25
            }
        }
        hint?.close()
    }

    companion object {
        const val FX_DECK_A = 0
        const val FX_DECK_B = 1
        const val FX_MASTER = 2
        private const val BLOCK = 64
        private const val MAX_BUFFER_BLOCKS = 24
        /** First calibration burst this long after the output stream starts rendering. */
        private const val CALIBRATION_LEAD_MS = 120

        private fun startFrames(rate: Int, target: AudioDeviceInfo?) =
            if (target != null && isUsbSink(target)) 2 * ((rate / 200 + 15) and 15.inv())
            else max(256, 2 * BLOCK)

        /** Delay to the ears: the measured output delay, plus the Bluetooth offset on a Bluetooth link. */
        internal fun heardLatencyMs(measuredMs: Int, bluetooth: Boolean, bluetoothOffsetMs: Int): Int =
            measuredMs + if (bluetooth) bluetoothOffsetMs.coerceAtLeast(0) else 0

        /** One AAudio stream to try: rate 0 = unspecified (the link's own rate). */
        internal data class Probe(val rate: Int, val isFloat: Boolean, val sharing: Int, val usage: Int)

        /**
         * Bluetooth AAudio probe order, best first. Rate 0 keeps the active codec path and
         * USAGE_GAME asks for the low-latency link; explicit rates come last because they can
         * add resampling and a deeper buffer.
         */
        internal fun bluetoothProbes(): List<Probe> = listOf(
            Probe(0, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(0, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(0, false, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME),
            Probe(0, true, AAudioOutput.SHARING_EXCLUSIVE, AAudioOutput.USAGE_GAME),
            Probe(0, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA),
            Probe(0, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA),
            Probe(44100, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(44100, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(48000, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(48000, true, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_GAME),
            Probe(44100, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA),
            Probe(48000, false, AAudioOutput.SHARING_SHARED, AAudioOutput.USAGE_MEDIA)
        )

        private const val HINT_TARGET_NS = 1_000_000L
        private const val SHRINK_AFTER_S = 10
        private const val PLAY_SHRINK_AFTER_S = 30
        private const val METER_FALL_DB = 24.0
        private val RATES = listOf(48000, 44100)
        private val ENCODINGS = listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)

        /** Game usage asks Android AudioPolicy for its low-latency fast path without spatialization. */
        private val AUDIO_ATTRS = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .apply {
                if (Build.VERSION.SDK_INT >= 32) {
                    setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                }
            }
            .build()

        /** Media usage required by Android 14+ `AudioManager.setPreferredMixerAttributes`. */
        private val MEDIA_ATTRS = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .apply {
                if (Build.VERSION.SDK_INT >= 32) {
                    setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                }
            }
            .build()

        private val BLUETOOTH_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST
        )

        private val MIXER_ENCODINGS = intArrayOf(
            AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT
        )
        private const val TAG = "Flx4Audio"

        fun isBluetoothSink(info: AudioDeviceInfo?): Boolean = info != null && info.isSink && info.type in BLUETOOTH_TYPES

        fun isUsbSink(info: AudioDeviceInfo?): Boolean = info != null && info.isSink &&
            (info.type == AudioDeviceInfo.TYPE_USB_DEVICE || info.type == AudioDeviceInfo.TYPE_USB_HEADSET)

        /** The phone's own speaker: a split layout there would leak the cue into the room. */
        fun isBuiltInSpeaker(info: AudioDeviceInfo?): Boolean = info != null &&
            (info.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || info.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)

        fun hasFourChannels(info: AudioDeviceInfo?): Boolean = info != null && (
            info.channelCounts.any { it >= 4 } ||
                info.channelIndexMasks.any { Integer.bitCount(it) >= 4 } ||
                info.channelMasks.any { Integer.bitCount(it) >= 4 })

        /**
         * True for Google Pixel 9 family (Pixel 9, 9 Pro, 9 Pro XL, 9 Pro Fold, 9a).
         * Under Android 15, USB audio output drops channels 3 and 4 (Oboe issue #2204),
         * so 4-channel audio output must be bypassed in favor of stereo / split cue.
         */
        fun isPixel9Family(): Boolean {
            val model = Build.MODEL.orEmpty()
            val device = Build.DEVICE.orEmpty()
            return model.contains("Pixel 9", ignoreCase = true) ||
                device.equals("tokay", ignoreCase = true) ||
                device.equals("caiman", ignoreCase = true) ||
                device.equals("komodo", ignoreCase = true) ||
                device.equals("comet", ignoreCase = true) ||
                device.equals("tegu", ignoreCase = true)
        }
    }
}

@TargetApi(31)
private class MixHint(context: Context, targetNanos: Long) {
    private val session = runCatching {
        context.getSystemService(PerformanceHintManager::class.java)
            ?.createHintSession(intArrayOf(Process.myTid()), targetNanos)
    }.getOrNull()

    fun report(nanos: Long) {
        if (nanos > 0) runCatching { session?.reportActualWorkDuration(nanos) }
    }

    fun close() {
        runCatching { session?.close() }
    }
}

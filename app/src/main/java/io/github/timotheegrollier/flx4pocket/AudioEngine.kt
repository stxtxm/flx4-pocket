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
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max

/**
 * A sample-clock mixer: both decks are rendered into one AudioTrack, so beat
 * sync never depends on two independent players staying aligned.
 *
 * Output layouts:
 *  - stereo: the master bus;
 *  - split cue: master (mono) on the left, headphones (mono) on the right,
 *    for a splitter cable on a stereo output;
 *  - four channels: master on 1-2 and headphones on 3-4, used automatically
 *    when a USB interface such as the DDJ-FLX4 exposes four outputs.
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

    /** Dropouts (underruns) since this output was opened: each one was heard as a click or a gap. */
    @Volatile
    var dropouts: Int = 0
        private set

    /** The recording in progress, or null. */
    @Volatile
    var recorder: Recorder? = null
        private set

    private val levels = FloatArray(2)
    private val appContext: Context = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var track: AudioTrack? = null
    private var worker: Thread? = null
    private var device: AudioDeviceInfo? = null
    private var plainDefault = false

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

    /** Ends the recording and completes its file; returns it for its length and any error. */
    fun stopRecording(): Recorder? = recorder?.also {
        recorder = null
        it.stop()
    }

    fun close() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        stopRecording()
        stopOutput()
        device?.let {
            if (Build.VERSION.SDK_INT >= 34 && isUsbSink(it)) {
                runCatching { audioManager.clearPreferredMixerAttributes(AUDIO_ATTRS, it) }
            }
        }
        decks.forEach { it.close() }
    }

    fun outputs(): List<AudioDeviceInfo> = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
    } catch (_: Exception) {
        emptyList()
    }

    /** A meter reading: up to a new peak at once, else down by [factor]; flushed to 0 before floats get denormal and slow. */
    private fun fall(peak: Float, shown: Float, factor: Float): Float = max(peak, shown * factor).let { if (it < 1e-6f) 0f else it }

    /** Peak level of a deck before its fader (after trim, EQ and filter), for the channel meters. */
    fun level(deck: Int): Float = levels[deck]

    fun setMasterDeck(index: Int) {
        masterDeckIndex = index.coerceIn(0, 1)
        decks[masterDeckIndex].releaseSync()
    }

    /** Routes the mix to [target], or to the system default output when null. */
    @Synchronized
    fun selectOutput(target: AudioDeviceInfo?) {
        val prevDevice = device
        stopOutput()
        if (prevDevice != null && prevDevice != target && Build.VERSION.SDK_INT >= 34 && isUsbSink(prevDevice)) {
            runCatching { audioManager.clearPreferredMixerAttributes(AUDIO_ATTRS, prevDevice) }
        }
        // On Pixel 9 family or devices where USB only delivers stereo, 4-channel output drops
        // channels 3-4 and forces software downmixing (~60 ms penalty). Use stereo directly.
        val quad = target != null && hasFourChannels(target) && !splitCue && !isPixel9Family()
        try {
            var out = try {
                openTrack(if (quad) 4 else 2, target)
            } catch (e: Exception) {
                if (!quad) throw e
                Log.w(TAG, "4-channel output refused, using stereo", e)
                openTrack(2, target)
            }
            if (out.channelCount == 4 && out.performanceMode != AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                // If 4 channels missed the fast path, try stereo: on USB or outputs that mix in stereo,
                // channels 3-4 never reach the controller, so stereo avoids downmixing and is ~40-60 ms sooner.
                val stereo = runCatching { openTrack(2, target) }.getOrNull()
                if (stereo != null && (stereo.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY || isUsbSink(target))) {
                    Log.i(TAG, "4 channels missed the fast path: using stereo for lower latency")
                    out.release()
                    out = stereo
                } else {
                    stereo?.release()
                }
            }
            // "Phone default" on a Bluetooth headset or speaker: chosen outright, for its low-latency request
            // (see AUDIO_ATTRS), and so that it dropping out pauses the decks instead of moving the set to the speaker.
            val routed = if (target == null) out.routedDevice else null
            if (routed != null && isBluetoothSink(routed) && !plainDefault) {
                out.release()
                selectOutput(routed)
                if (error != null) {
                    // The headset refused the stream opened for it: back to plain default routing, which played.
                    plainDefault = true
                    try { selectOutput(null) } finally { plainDefault = false }
                }
                return
            }
            device = target
            track = out
            outputChannels = out.channelCount
            outputName = target?.productName?.toString()
            lowLatency = out.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY ||
                (target != null && isUsbSink(target))
            if (out.sampleRate != sampleRate) {
                sampleRate = out.sampleRate
                decks.forEach { it.setOutputRate(sampleRate) }
                beatFx.sampleRate = sampleRate
                // A WAV file has one rate: what was recorded is kept, and the screen says why it ended.
                recorder?.stop("the output changed to $sampleRate Hz")
            }
            error = null
            running = true
            worker = Thread({
                try {
                    mixLoop(out)
                } catch (e: Throwable) {
                    // A fault in the mixer must stop the sound, not the app: the screen says so and AUDIO restarts it.
                    Log.e(TAG, "Mixer stopped", e)
                    if (running) error = "Audio engine stopped (${e.javaClass.simpleName}): choose the output again in AUDIO"
                }
            }, "flx4-mixer").apply { start() }
        } catch (e: Exception) {
            error = "Audio output failed: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, "Could not start audio output", e)
        }
    }

    /**
     * Opens and starts the stream at the output's own rate: Android only gives its low-latency
     * path (some 40-60 ms less) to a stream it does not have to resample or downmix.
     *
     * On USB:
     * - From Android 14, asks the USB mixer to run at the music rate (44.1 kHz) and keeps it.
     * - If not available, matches the USB output's native rate (48 kHz).
     * In both cases, AudioFlinger resampler overhead (~30 ms) is completely avoided.
     *
     * On non-USB (speaker/headphones/Bluetooth):
     * - Android's fast mixer is tried with the output's native rate, float first then 16-bit.
     */
    private fun openTrack(channels: Int, target: AudioDeviceInfo?): AudioTrack {
        var failure: Exception? = null

        // 1. USB sink:
        if (target != null && isUsbSink(target)) {
            // From Android 14, ask the USB mixer for the music rate (44.1 kHz) so tracks
            // reach the controller bit-exact without software resampling.
            if (Build.VERSION.SDK_INT >= 34) {
                for (encoding in ENCODINGS) {
                    if (mixAtMusicRate(target, channels, encoding)) {
                        try {
                            val out = buildTrack(channels, target, Deck.SAMPLE_RATE, encoding)
                            out.play()
                            Log.i(TAG, "USB opened at music rate ${Deck.SAMPLE_RATE} Hz, encoding $encoding, $channels ch")
                            return out
                        } catch (e: Exception) {
                            failure = e
                            Log.w(TAG, "Could not open USB track at music rate", e)
                            runCatching { audioManager.clearPreferredMixerAttributes(AUDIO_ATTRS, target) }
                        }
                    }
                }
            }

            // Fallback: match the USB output's native rate (almost always 48 kHz).
            // Crucial: matching the hardware mixer rate prevents Android from inserting
            // a resampler buffer, reducing latency by 30-40 ms.
            val nativeRate = target.sampleRates.filter { it in RATES }.maxOrNull()
                ?: audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in RATES }
                ?: RATES[0] // 48000
            for (encoding in listOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT)) {
                try {
                    val out = buildTrack(channels, target, nativeRate, encoding)
                    out.play()
                    Log.i(TAG, "USB opened at native rate $nativeRate Hz, encoding $encoding, $channels ch")
                    return out
                } catch (e: Exception) {
                    failure = e
                }
            }
            throw failure ?: IllegalStateException("Could not open USB audio output")
        }

        // 2. Non-USB sink (phone speaker, wired headphones, Bluetooth):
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
                    buildTrack(channels, target, rate, encoding)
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

    /**
     * Left alone, Android mixes a USB output at 48 kHz when the interface offers it (the FLX4
     * does) and resamples the music into it. From Android 14 an app may ask for that mixer to
     * run at the rate of the music instead: 44.1 kHz tracks then reach the output untouched.
     */
    private fun mixAtMusicRate(target: AudioDeviceInfo, channels: Int, encoding: Int): Boolean {
        if (Build.VERSION.SDK_INT < 34 || !isUsbSink(target)) return false
        return try {
            val mixer = audioManager.getSupportedMixerAttributes(target).filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT &&
                    it.format.sampleRate == Deck.SAMPLE_RATE && it.format.channelCount == channels &&
                    it.format.encoding == encoding
            }.maxByOrNull { MIXER_ENCODINGS.indexOf(it.format.encoding) } ?: return false
            audioManager.setPreferredMixerAttributes(AUDIO_ATTRS, target, mixer)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot choose the mixer rate", e)
            false
        }
    }

    private fun buildTrack(channels: Int, target: AudioDeviceInfo?, rate: Int, encoding: Int): AudioTrack {
        val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(rate)
            .apply {
                // An index mask addresses the interface's outputs 1-4 directly,
                // without the surround-sound meaning of a position mask.
                if (channels == 4) setChannelIndexMask(0xF)
                else setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            }
            .build()
        // The minimum is a recommendation for a glitch-free stream, not a floor: a streaming
        // track may run on the one block the mixer writes at a time. The capacity leaves room
        // to grow after an underrun. (It was multiplied by the channel count twice, so a
        // four-channel output started on a buffer several times the minimum.)
        val channelMask = if (channels == 4) AudioFormat.CHANNEL_OUT_QUAD else AudioFormat.CHANNEL_OUT_STEREO
        val minFrames = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
            .takeIf { it > 0 }?.div(bytes * channels) ?: startFrames(rate, target)
        val capacityFrames = max(minFrames, BLOCK * MAX_BUFFER_BLOCKS)
        val out = AudioTrack.Builder()
            .setAudioAttributes(AUDIO_ATTRS)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(capacityFrames * bytes * channels)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (target != null && !out.setPreferredDevice(target)) {
            out.release()
            throw IllegalStateException("${target.productName} refused the stream")
        }
        // Before play(), never after: a resize can be refused on a running track, which used
        // to leave its whole (large) capacity in the path and made the mix sound far too late.
        val wanted = startFrames(rate, target)
        val tuned = out.setBufferSizeInFrames(wanted)
        Log.i(
            TAG,
            "Stream $rate Hz, $channels ch: ${if (tuned > 0) tuned else out.bufferSizeInFrames} of $capacityFrames frames"
        )
        return out
    }

    private fun stopOutput() {
        running = false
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

    private fun mixLoop(out: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val channels = out.channelCount
        val aL = FloatArray(BLOCK)
        val aR = FloatArray(BLOCK)
        val bL = FloatArray(BLOCK)
        val bR = FloatArray(BLOCK)
        val cueL = FloatArray(BLOCK)
        val cueR = FloatArray(BLOCK)
        val output = FloatArray(BLOCK * channels)
        // A device that only grants its fast mixer to 16-bit uses an all-int path: convert once
        // per block, after the limiter, instead of letting Android resample a float stream.
        val pcm16 = if (out.audioFormat == AudioFormat.ENCODING_PCM_16BIT) ShortArray(BLOCK * channels) else null
        val deckA = decks[0]
        val deckB = decks[1]
        val rate = out.sampleRate
        val limiter = Limiter(rate)
        // Meters jump to a peak at once and fall back at METER_FALL_DB dB a second.
        val meterFall = Math.pow(10.0, -METER_FALL_DB * BLOCK / rate / 20.0).toFloat()
        var lastGainA = 0f
        var lastGainB = 0f

        // Latency tuning (as in Oboe): play on one burst of buffer and add a block after each
        // underrun, so the mix plays as soon after a move as this output allows. The stream was
        // already tuned before play(); setting it again here covers an output that reset it when
        // the track started. Growth stops at MAX_BUFFER_BLOCKS: a bad stretch must not turn the
        // mixer into a delayed echo for the rest of the set.
        var bufferFrames = out.setBufferSizeInFrames(startFrames(rate, device)).takeIf { it > 0 }
            ?: out.bufferSizeInFrames
        val maxBufferFrames = minOf(out.bufferCapacityInFrames, BLOCK * MAX_BUFFER_BLOCKS)
        Log.i(
            TAG,
            "Output $rate Hz, $channels ch, low latency $lowLatency, buffer $bufferFrames of $maxBufferFrames frames"
        )
        var underruns = out.underrunCount
        val underrunsAtStart = underruns
        dropouts = 0
        // The buffer steps back down after a quiet stretch: one stall (the first PLAY, before the JIT has
        // compiled the mixer) must not cost the rest of the set. A size that underruns again once reached by
        // stepping down is too small on this phone, and the buffer stays above it from then on.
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
            // As in rekordbox, a master deck that stops hands the role to the one still playing: the
            // deck on air never follows a track being loaded, cued or started under it. A deck the DJ
            // has synced is the exception: it follows the master the DJ picked, playing or not, so
            // starting it before the master does not break the pair.
            if (!decks[masterDeckIndex].playing && decks[1 - masterDeckIndex].playing &&
                !decks[1 - masterDeckIndex].syncEnabled
            ) setMasterDeck(1 - masterDeckIndex)
            // The follower renders first, while the master still stands where this block starts.
            if (masterDeckIndex == 0) {
                deckB.render(BLOCK, bL, bR, if (deckB.syncEnabled) deckA else null)
                deckA.render(BLOCK, aL, aR, null)
            } else {
                deckA.render(BLOCK, aL, aR, if (deckA.syncEnabled) deckB else null)
                deckB.render(BLOCK, bL, bR, null)
            }

            val cross = crossfader
            val gainA = MixerMath.faderGain(deckA.volume) * MixerMath.crossGain(cross, 0)
            val gainB = MixerMath.faderGain(deckB.volume) * MixerMath.crossGain(cross, 1)
            // Faders glide across the block: a gain stepping every 5.8 ms buzzes and clicks on cuts.
            val stepA = (gainA - lastGainA) / BLOCK
            val stepB = (gainB - lastGainB) / BLOCK
            // The cue bus is tapped before the faders, like the FLX4's own: a deck closed on the
            // crossfader still shows, and cues, its level. Compute it only if a headphones bus exists.
            val split = splitCue && channels == 2
            val needCue = channels == 4 || split
            val pflA = if (deckA.cueEnabled) 1f else 0f
            val pflB = if (deckB.cueEnabled) 1f else 0f
            var peakA = 0f
            var peakB = 0f
            for (i in 0 until BLOCK) {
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

            // Beat FX sit after the faders so an echo keeps ringing when a fader closes.
            val target = fxTarget
            if (target == FX_DECK_A) beatFx.process(aL, aR, BLOCK, deckA.effectiveBpm(), deckA.beatPosition())
            if (target == FX_DECK_B) beatFx.process(bL, bR, BLOCK, deckB.effectiveBpm(), deckB.beatPosition())
            for (i in 0 until BLOCK) {
                aL[i] += bL[i]
                aR[i] += bR[i]
            }
            if (target == FX_MASTER) {
                val master = decks[masterDeckIndex]
                beatFx.process(aL, aR, BLOCK, master.effectiveBpm(), master.beatPosition())
            }

            val master = masterGain.coerceIn(0f, 1f)
            val phones = headphoneGain.coerceIn(0f, 1f)
            val mix = headphoneMix.coerceIn(0f, 1f)
            val masterToCue = if (masterCue) 1f else 0f
            var peakL = 0f
            var peakR = 0f
            val tape = recorder?.take()
            for (i in 0 until BLOCK) {
                val l = aL[i] * master
                val r = aR[i] * master
                val g = limiter.gainFor(max(abs(l), abs(r)))
                val left = l * g
                val right = r * g
                // Read before the limiter, so red shows that it is at work: the master is too hot.
                peakL = max(peakL, abs(l))
                peakR = max(peakR, abs(r))
                if (tape != null) {
                    tape[i * 2] = left
                    tape[i * 2 + 1] = right
                }
                val o = i * channels
                if (channels == 2 && !split) {
                    output[o] = left
                    output[o + 1] = right
                    continue
                }
                val phonesL = ((cueL[i] + aL[i] * masterToCue) * (1f - mix) + aL[i] * mix) * phones
                val phonesR = ((cueR[i] + aR[i] * masterToCue) * (1f - mix) + aR[i] * mix) * phones
                if (split) {
                    output[o] = (left + right) * 0.5f
                    output[o + 1] = MixerMath.softClip((phonesL + phonesR) * 0.5f)
                } else {
                    output[o] = left
                    output[o + 1] = right
                    output[o + 2] = MixerMath.softClip(phonesL)
                    output[o + 3] = MixerMath.softClip(phonesR)
                }
            }
            meterL = fall(peakL, meterL, meterFall)
            meterR = fall(peakR, meterR, meterFall)
            if (tape != null) recorder?.put(tape)

            hint?.report(System.nanoTime() - began) // the mixing only: the write mostly waits
            val written = try {
                if (pcm16 != null) {
                    for (i in output.indices) {
                        pcm16[i] = (output[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    out.write(pcm16, 0, pcm16.size, AudioTrack.WRITE_BLOCKING)
                } else {
                    out.write(output, 0, output.size, AudioTrack.WRITE_BLOCKING)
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
                if (shrunk) floorFrames = minOf(maxBufferFrames, bufferFrames + BLOCK)
                shrunk = false
                if (bufferFrames < maxBufferFrames) {
                    val grown = minOf(maxBufferFrames, bufferFrames + BLOCK)
                    bufferFrames = out.setBufferSizeInFrames(grown).takeIf { it > 0 } ?: bufferFrames
                    Log.w(TAG, "Underrun: buffer grown to $bufferFrames frames")
                }
            } else if (++calm >= calmBlocks && bufferFrames > floorFrames &&
                (!deckA.playing && !deckB.playing || calm >= playCalmBlocks)
            ) {
                // Give back one block after a clean stretch. Between tracks it is safe after 10 s;
                // on air we wait 30 s, and an underrun immediately restores the old size and pins it
                // as the floor, so this can only recover buffer a past glitch left behind.
                calm = 0
                shrunk = true
                bufferFrames = out.setBufferSizeInFrames(maxOf(floorFrames, bufferFrames - BLOCK)).takeIf { it > 0 } ?: bufferFrames
                Log.i(TAG, "Calm: buffer back down to $bufferFrames frames")
            }
            if (framesWritten % (BLOCK * 128) == 0L) {
                // A track Android re-creates (the output reopened under it) comes back on its whole capacity.
                if (out.bufferSizeInFrames != bufferFrames) {
                    bufferFrames = out.setBufferSizeInFrames(bufferFrames).takeIf { it > 0 } ?: bufferFrames
                }
                lowLatency = out.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY ||
                    (device != null && isUsbSink(device) && latencyMs in 1..40)
                if (out.getTimestamp(stamp)) {
                    val heard = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * rate / 1_000_000_000L
                    val ms = (framesWritten - heard) * 1000 / rate
                    if (ms in 1..999) latencyMs = ms.toInt() // some outputs report stale timestamps
                }
            }
        }
        hint?.close()
    }

    companion object {
        const val FX_DECK_A = 0
        const val FX_DECK_B = 1
        const val FX_MASTER = 2
        private const val BLOCK = 64

        /** Blocks of buffer the mixer may grow to after underruns. Kept the same total as BLOCK = 256 x 6. */
        private const val MAX_BUFFER_BLOCKS = 24

        /**
         * Buffer the stream starts on. USB: two of the bursts Android's USB output pulls at a time (a 5 ms
         * period rounded to 16 frames: 224 at 44.1 kHz, 240 at 48). Any other output: two blocks.
         * Unlike 0.7.4 this keeps two-burst safety; only the smaller blocks are tighter.
         * shortcut: the 5 ms is AOSP's USB HAL, not read from the phone; an output that pulls more at a
         * time underruns once, and the buffer then grows by a block as before.
         */
        private fun startFrames(rate: Int, target: AudioDeviceInfo?) =
            if (target != null && isUsbSink(target)) 2 * ((rate / 200 + 15) and 15.inv())
            else max(256, 2 * BLOCK) // one burst of the phone's own output is not a safe guess

        /** What mixing a block should take: about 0.3 ms at full clock, so 1 ms leaves most of a block spare. */
        private const val HINT_TARGET_NS = 1_000_000L

        /** Seconds without an underrun before the buffer gives a block back. */
        private const val SHRINK_AFTER_S = 10

        /** Same, while a deck is on air: a probe that fails leaves the floor where it was. */
        private const val PLAY_SHRINK_AFTER_S = 30

        /**
         * How fast the meters fall after a peak. It used to be about 160 dB/s: between two
         * updates of the FLX4's LEDs (50 ms) a peak had already dropped 8 dB.
         */
        private const val METER_FALL_DB = 24.0

        /** Rates the engine runs at: what phones and USB sound cards mix at. */
        private val RATES = listOf(48000, 44100)

        /** Stream encodings to try for a fast path: float keeps precision, 16-bit is universal. */
        private val ENCODINGS = listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)

        /**
         * Low-latency audio attributes: interactive game usage tells Android AudioPolicy
         * to use the low-latency fast path and bypass deep buffers, while never spatializing
         * (head tracking and virtualizer filters add 30-50 ms delay, especially on Pixel 9).
         */
        private val AUDIO_ATTRS = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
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

        /** Sample formats a USB mixer may offer, worst to best. */
        private val MIXER_ENCODINGS = intArrayOf(
            AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT
        )
        private const val TAG = "Flx4Audio"

        fun isBluetoothSink(info: AudioDeviceInfo?): Boolean = info != null && info.isSink && info.type in BLUETOOTH_TYPES

        fun isUsbSink(info: AudioDeviceInfo?): Boolean = info != null && info.isSink &&
            (info.type == AudioDeviceInfo.TYPE_USB_DEVICE || info.type == AudioDeviceInfo.TYPE_USB_HEADSET)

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

/**
 * ADPF (Android 12+): tells the scheduler how long mixing a block may take, so it raises the clock or
 * moves the mixer to a bigger core before a block runs late, not after an underrun. Created on the mixer.
 * A class of its own so that no method of the engine refers to an API older phones lack.
 */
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

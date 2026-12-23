package io.github.timotheegrollier.flx4pocket

import kotlin.math.abs

/** Buttons of the DDJ-FLX4. Global ones are reported with deck `-1`. */
enum class Flx4Button {
    PLAY, PLAY_STUTTER, CUE, TO_START, SHIFT, SYNC, MASTER, TEMPO_RANGE,
    LOOP_IN, LOOP_OUT, FOUR_BEAT_EXIT, ACTIVE_LOOP, CUE_LOOP_CALL_PREV, CUE_LOOP_CALL_NEXT,
    MEMORY_DELETE, MEMORY_SAVE, PFL, TAP, JOG_TOUCH, LOAD, SHIFT_LOAD,

    /** Beat FX channel selector: `deck` is the channel, `down` its state. */
    FX_CHANNEL,

    /** Beat FX channel selector set to MASTER (note 0x14). */
    FX_MASTER,

    // Global.
    BROWSE_PRESS, BROWSE_SHIFT_PRESS, SMART_CFX, SMART_FADER, MASTER_CUE,
    FX_SELECT, FX_SELECT_PREV, FX_BEAT_LEFT, FX_BEAT_RIGHT, FX_ON, FX_CLEAR
}

/**
 * Maps the DDJ-FLX4's 14-bit tempo fader (0..1 normalised MIDI value, where 0 is the
 * physical top / "-" end and 1 is the physical bottom / "+" end) to deck tempo (-1..1).
 *
 * By default ([standardPioneer] = false), moving the fader up raises the pitch (+1) and
 * pulling it down lowers it (-1), matching the on-screen fader. When [standardPioneer]
 * is true, it follows the hardware's silkscreen markings (- at the top, + at the bottom).
 */
object TempoFader {
    private const val CENTER_CODE = 8192
    private const val CENTER_DEADBAND = 12

    fun toNormalized(value: Float, standardPioneer: Boolean = false): Double {
        val code = Math.round(value.coerceIn(0f, 1f).toDouble() * 16383.0).toInt().coerceIn(0, 16383)
        if (abs(code - CENTER_CODE) <= CENTER_DEADBAND) return 0.0
        val raw = if (code >= CENTER_CODE) {
            (code - CENTER_CODE) / 8191.0
        } else {
            (code - CENTER_CODE) / 8192.0
        }
        return if (standardPioneer) raw else -raw
    }

    /**
     * Direction the physical fader must move to reach [current] for soft takeover:
     * -1 = move up (▲), +1 = move down (▼), 0 = in control or unknown.
     */
    fun takeoverDirection(
        hardware: Double,
        current: Double,
        threshold: Double,
        standardPioneer: Boolean = false
    ): Int {
        if (hardware.isNaN() || abs(hardware - current) < threshold) return 0
        val moveUp = if (standardPioneer) hardware > current else hardware < current
        return if (moveUp) -1 else 1
    }
}

/** Absolute controls, delivered as 0..1. Global ones use deck `-1`. */
enum class Flx4Knob {
    TEMPO, TRIM, EQ_HIGH, EQ_MID, EQ_LOW, VOLUME, FILTER,
    CROSSFADER, HEADPHONE_MIX, HEADPHONE_LEVEL, MASTER_LEVEL, FX_DEPTH
}

enum class Flx4Jog { SCRATCH, BEND, SEARCH }

/**
 * [Flx4Midi] calls these on its MIDI thread, [onMidiStatus] on the main thread.
 * Whatever touches a View, the LEDs or main-thread state must get there itself.
 */
interface Flx4Listener {
    fun onMidiStatus(name: String?) {}
    fun onButton(deck: Int, button: Flx4Button, down: Boolean) {}
    fun onKnob(deck: Int, knob: Flx4Knob, value: Float) {}
    fun onJog(deck: Int, jog: Flx4Jog, delta: Int) {}
    fun onPadMode(deck: Int, mode: Int) {}
    fun onPad(deck: Int, mode: Int, pad: Int, shift: Boolean, down: Boolean) {}
    fun onBrowse(delta: Int, shift: Boolean) {}
    /** The FLX4's rear Android MONO/STEREO switch: true on MONO, false on STEREO. */
    fun onMonoSwitch(mono: Boolean) {}
    /** Called for recognised-channel MIDI messages that the decoder does not map. */
    fun onUnmappedMessage(status: Int, data1: Int, data2: Int) {}
}

/**
 * Turns the FLX4's raw MIDI byte stream into [Flx4Listener] calls.
 *
 * Android-free so the official address table is unit tested on the JVM; the
 * USB transport lives in [Flx4Midi]. Not thread-safe: feed it from one thread.
 */
class Flx4Decoder(private val listener: Flx4Listener) {

    // 14-bit controller halves, keyed by channel and MSB controller number.
    private val msb = IntArray(16 * 32) { -1 }
    private val lsb = IntArray(16 * 32)
    private val pendingMsb = IntArray(16 * 32) { -1 }
    private val seenLsb = BooleanArray(16 * 32)
    private val pendingDeck = IntArray(16 * 32) { -1 }
    private val pendingKnob = arrayOfNulls<Flx4Knob>(16 * 32)

    // Last position reported per absolute control. The FLX4 answers the
    // keep-alive query with every position; only changes may move the mixer,
    // or a touch-screen change would be undone a moment later.
    private val reported = IntArray(16 * 32) { -1 }

    private var status = 0
    private var data1 = -1
    private var inSysex = false

    // Last state of the Android MONO/STEREO switch (-1 unknown, 0 STEREO, 1 MONO).
    private var monoSwitch = -1

    /** Forgets everything heard so far: a reconnected controller reports its positions afresh. */
    fun reset() {
        msb.fill(-1)
        lsb.fill(0)
        pendingMsb.fill(-1)
        seenLsb.fill(false)
        pendingDeck.fill(-1)
        pendingKnob.fill(null)
        reported.fill(-1)
        status = 0
        data1 = -1
        inSysex = false
        monoSwitch = -1
    }

    /** True when an MSB is waiting for its matching LSB. */
    fun hasPending(): Boolean {
        for (v in pendingMsb) if (v >= 0) return true
        return false
    }

    /**
     * Emits any MSB still waiting for an LSB (fallback when a USB packet drops the LSB).
     * Under normal operation every 14-bit pair sends MSB followed immediately by LSB.
     */
    fun flushPending() {
        for (key in pendingMsb.indices) {
            val value = pendingMsb[key]
            if (value < 0) continue
            val knob = pendingKnob[key]
            val deck = pendingDeck[key]
            pendingMsb[key] = -1
            pendingKnob[key] = null
            pendingDeck[key] = -1
            msb[key] = value
            if (knob != null) {
                val position = (value shl 7) or lsb[key]
                if (reported[key] != position) {
                    reported[key] = position
                    listener.onKnob(deck, knob, position / 16383f)
                }
            }
        }
    }

    private fun changed(channel: Int, control: Int, value: Int): Boolean {
        val key = channel * 32 + (control and 0x1F)
        if (reported[key] == value) return false
        reported[key] = value
        return true
    }

    fun feed(data: ByteArray, offset: Int = 0, count: Int = data.size) {
        val end = (offset + count).coerceAtMost(data.size)
        for (i in offset until end) {
            val byte = data[i].toInt() and 0xFF
            when {
                byte >= 0xF8 -> Unit // real-time bytes may interleave anywhere
                byte == 0xF0 -> inSysex = true
                byte == 0xF7 -> {
                    inSysex = false
                    status = 0
                }
                byte and 0x80 != 0 -> if (!inSysex) {
                    status = byte
                    data1 = -1
                }
                inSysex || status == 0 -> Unit
                data1 < 0 -> data1 = byte
                else -> {
                    message(status, data1, byte)
                    data1 = -1 // running status: keep the status byte
                }
            }
        }
    }

    private fun message(status: Int, d1: Int, d2: Int) {
        val channel = status and 0x0F
        when (status and 0xF0) {
            0x90 -> note(channel, d1, d2 > 0)
            0x80 -> note(channel, d1, false)
            0xB0 -> control(channel, d1, d2)
        }
    }

    private fun note(channel: Int, note: Int, down: Boolean) {
        when (channel) {
            MidiMap.CH_DECK_A, MidiMap.CH_DECK_B -> deckNote(channel, note, down)
            MidiMap.CH_MIXER -> when (note) {
                MidiMap.NOTE_SMART_CFX -> listener.onButton(-1, Flx4Button.SMART_CFX, down)
                MidiMap.NOTE_SMART_FADER -> listener.onButton(-1, Flx4Button.SMART_FADER, down)
                MidiMap.NOTE_MASTER_CUE -> listener.onButton(-1, Flx4Button.MASTER_CUE, down)
                MidiMap.NOTE_BROWSE_PRESS -> listener.onButton(-1, Flx4Button.BROWSE_PRESS, down)
                MidiMap.NOTE_BROWSE_SHIFT_PRESS -> listener.onButton(-1, Flx4Button.BROWSE_SHIFT_PRESS, down)
                MidiMap.NOTE_LOAD_A -> listener.onButton(0, Flx4Button.LOAD, down)
                MidiMap.NOTE_LOAD_B -> listener.onButton(1, Flx4Button.LOAD, down)
                MidiMap.NOTE_SHIFT_LOAD_A -> listener.onButton(0, Flx4Button.SHIFT_LOAD, down)
                MidiMap.NOTE_SHIFT_LOAD_B -> listener.onButton(1, Flx4Button.SHIFT_LOAD, down)
                MidiMap.NOTE_ANDROID_MONO -> {
                    // Velocity carries the switch state: 0x7F MONO, 0x00 STEREO. The keep-alive
                    // may report it repeatedly: only real changes reach the app.
                    val state = if (down) 1 else 0
                    if (monoSwitch != state) {
                        monoSwitch = state
                        listener.onMonoSwitch(down)
                    }
                }
                else -> listener.onUnmappedMessage(0x90 or channel, note, if (down) 0x7F else 0x00)
            }
            MidiMap.CH_FX, MidiMap.CH_FX_2 -> when (note) {
                // The channel selector is a switch: report position changes only,
                // deduplicated across CH_FX and CH_FX_2.
                MidiMap.NOTE_FX_CH1 -> if (changed(MidiMap.CH_FX, note, if (down) 1 else 0)) {
                    listener.onButton(0, Flx4Button.FX_CHANNEL, down)
                }
                MidiMap.NOTE_FX_CH2 -> if (changed(MidiMap.CH_FX, note, if (down) 1 else 0)) {
                    listener.onButton(1, Flx4Button.FX_CHANNEL, down)
                }
                MidiMap.NOTE_FX_MASTER -> if (changed(MidiMap.CH_FX, note, if (down) 1 else 0)) {
                    listener.onButton(-1, Flx4Button.FX_MASTER, down)
                }
                MidiMap.NOTE_FX_ON -> listener.onButton(-1, Flx4Button.FX_ON, down)
                MidiMap.NOTE_FX_CLEAR -> listener.onButton(-1, Flx4Button.FX_CLEAR, down)
                MidiMap.NOTE_FX_BEAT_LEFT -> listener.onButton(-1, Flx4Button.FX_BEAT_LEFT, down)
                MidiMap.NOTE_FX_BEAT_RIGHT -> listener.onButton(-1, Flx4Button.FX_BEAT_RIGHT, down)
                MidiMap.NOTE_FX_SELECT -> listener.onButton(-1, Flx4Button.FX_SELECT, down)
                MidiMap.NOTE_FX_SELECT_SHIFT ->
                    listener.onButton(-1, Flx4Button.FX_SELECT_PREV, down)
                else -> listener.onUnmappedMessage(0x90 or channel, note, if (down) 0x7F else 0x00)
            }
            MidiMap.CH_PAD_A -> pad(0, note, false, down)
            MidiMap.CH_PAD_SHIFT_A -> pad(0, note, true, down)
            MidiMap.CH_PAD_B -> pad(1, note, false, down)
            MidiMap.CH_PAD_SHIFT_B -> pad(1, note, true, down)
        }
    }

    private fun deckNote(deck: Int, note: Int, down: Boolean) {
        val button = when (note) {
            MidiMap.NOTE_PLAY -> Flx4Button.PLAY
            MidiMap.NOTE_PLAY_STUTTER -> Flx4Button.PLAY_STUTTER
            MidiMap.NOTE_CUE -> Flx4Button.CUE
            MidiMap.NOTE_TO_START -> Flx4Button.TO_START
            MidiMap.NOTE_SHIFT -> Flx4Button.SHIFT
            MidiMap.NOTE_SYNC -> Flx4Button.SYNC
            MidiMap.NOTE_SYNC_LONG -> Flx4Button.MASTER
            MidiMap.NOTE_TEMPO_RANGE -> Flx4Button.TEMPO_RANGE
            MidiMap.NOTE_LOOP_IN -> Flx4Button.LOOP_IN
            MidiMap.NOTE_LOOP_OUT -> Flx4Button.LOOP_OUT
            MidiMap.NOTE_FOUR_BEAT_EXIT -> Flx4Button.FOUR_BEAT_EXIT
            MidiMap.NOTE_ACTIVE_LOOP -> Flx4Button.ACTIVE_LOOP
            MidiMap.NOTE_CUE_LOOP_CALL_PREV -> Flx4Button.CUE_LOOP_CALL_PREV
            MidiMap.NOTE_CUE_LOOP_CALL_NEXT -> Flx4Button.CUE_LOOP_CALL_NEXT
            MidiMap.NOTE_MEMORY_DELETE -> Flx4Button.MEMORY_DELETE
            MidiMap.NOTE_MEMORY_SAVE -> Flx4Button.MEMORY_SAVE
            MidiMap.NOTE_CUE_CHANNEL -> Flx4Button.PFL
            MidiMap.NOTE_TAP -> Flx4Button.TAP
            MidiMap.NOTE_JOG_TOUCH, MidiMap.NOTE_JOG_SHIFT_TOUCH -> Flx4Button.JOG_TOUCH
            else -> {
                val mode = when (note) {
                    MidiMap.NOTE_HOT_CUE_MODE -> Deck.PAD_HOT_CUE
                    MidiMap.NOTE_PAD_FX1_MODE -> Deck.PAD_FX1
                    MidiMap.NOTE_BEAT_JUMP_MODE -> Deck.PAD_BEAT_JUMP
                    MidiMap.NOTE_SAMPLER_MODE -> Deck.PAD_SAMPLER
                    MidiMap.NOTE_KEYBOARD_MODE -> Deck.PAD_KEYBOARD
                    MidiMap.NOTE_PAD_FX2_MODE -> Deck.PAD_FX2
                    MidiMap.NOTE_BEAT_LOOP_MODE -> Deck.PAD_BEAT_LOOP
                    MidiMap.NOTE_KEY_SHIFT_MODE -> Deck.PAD_KEY_SHIFT
                    else -> {
                        listener.onUnmappedMessage(0x90 or deck, note, if (down) 0x7F else 0x00)
                        return
                    }
                }
                if (down) listener.onPadMode(deck, mode)
                return
            }
        }
        listener.onButton(deck, button, down)
    }

    /** The pad mode is the note's high nibble, so a missed mode button cannot desync it. */
    private fun pad(deck: Int, note: Int, shift: Boolean, down: Boolean) {
        if (note and 0x0F > 7) return
        listener.onPad(deck, note shr 4, note and 0x07, shift, down)
    }

    private fun control(channel: Int, cc: Int, value: Int) {
        when (channel) {
            MidiMap.CH_DECK_A, MidiMap.CH_DECK_B -> when (cc) {
                MidiMap.CC_JOG_VINYL -> jog(channel, Flx4Jog.SCRATCH, value)
                MidiMap.CC_JOG_SIDE, MidiMap.CC_JOG_BEND -> jog(channel, Flx4Jog.BEND, value)
                MidiMap.CC_JOG_SHIFT -> jog(channel, Flx4Jog.SEARCH, value)
                else -> {
                    val knob = when (cc and 0x1F) {
                        MidiMap.CC_TEMPO -> Flx4Knob.TEMPO
                        MidiMap.CC_TRIM -> Flx4Knob.TRIM
                        MidiMap.CC_EQ_HIGH -> Flx4Knob.EQ_HIGH
                        MidiMap.CC_EQ_MID -> Flx4Knob.EQ_MID
                        MidiMap.CC_EQ_LOW -> Flx4Knob.EQ_LOW
                        MidiMap.CC_VOLUME -> Flx4Knob.VOLUME
                        else -> {
                            listener.onUnmappedMessage(0xB0 or channel, cc, value)
                            return
                        }
                    }
                    knob14(channel, cc, value, channel, knob)?.let { listener.onKnob(channel, knob, it) }
                }
            }

            MidiMap.CH_MIXER -> when (cc) {
                MidiMap.CC_BROWSE -> relative(value).let {
                    if (it != 0) listener.onBrowse(it, false)
                }
                MidiMap.CC_BROWSE_SHIFT -> relative(value).let {
                    if (it != 0) listener.onBrowse(it, true)
                }
                else -> {
                    val (deck, knob) = when (cc and 0x1F) {
                        MidiMap.CC_MASTER_LEVEL -> -1 to Flx4Knob.MASTER_LEVEL
                        MidiMap.CC_HEADPHONE_MIX -> -1 to Flx4Knob.HEADPHONE_MIX
                        MidiMap.CC_HEADPHONE_LEVEL -> -1 to Flx4Knob.HEADPHONE_LEVEL
                        MidiMap.CC_FILTER_A -> 0 to Flx4Knob.FILTER
                        MidiMap.CC_FILTER_B -> 1 to Flx4Knob.FILTER
                        MidiMap.CC_CROSSFADER -> -1 to Flx4Knob.CROSSFADER
                        else -> {
                            listener.onUnmappedMessage(0xB0 or channel, cc, value)
                            return
                        }
                    }
                    knob14(channel, cc, value, deck, knob)?.let { listener.onKnob(deck, knob, it) }
                }
            }

            MidiMap.CH_FX, MidiMap.CH_FX_2 ->
                if (cc == MidiMap.CC_FX_DEPTH || cc == MidiMap.CC_FX_DEPTH + MidiMap.LSB_OFFSET) {
                    knob14(MidiMap.CH_FX, cc, value, -1, Flx4Knob.FX_DEPTH)?.let {
                        listener.onKnob(-1, Flx4Knob.FX_DEPTH, it)
                    }
                } else {
                    listener.onUnmappedMessage(0xB0 or channel, cc, value)
                }
        }
    }

    private fun jog(deck: Int, kind: Flx4Jog, value: Int) {
        val delta = value - 64 // 0x40 is "no movement", clockwise counts up
        if (delta != 0) listener.onJog(deck, kind, delta)
    }

    /** Browse encoder: two's complement steps, 0x01 = +1 and 0x7F = -1. */
    private fun relative(value: Int): Int = if (value >= 64) value - 128 else value

    /**
     * Combines MSB (cc 0..31) and LSB (cc + 0x20) into 0..1.
     *
     * Returns null until the first MSB has been seen (so a stray LSB cannot make a
     * control jump) and when the position has not changed. Once a control has both
     * an established MSB and sent an LSB, subsequent MSBs are held in [pendingMsb]
     * until their paired LSB arrives, preventing ±128-step spikes when crossing a
     * multiple of 128 (such as the tempo fader's center detent at 8192).
     */
    private fun knob14(channel: Int, cc: Int, value: Int, deck: Int, knob: Flx4Knob): Float? {
        if (cc >= 0x40) return null
        val key = channel * 32 + (cc and 0x1F)
        if (cc >= MidiMap.LSB_OFFSET) {
            seenLsb[key] = true
            lsb[key] = value
            val waiting = pendingMsb[key]
            if (waiting >= 0) {
                msb[key] = waiting
                pendingMsb[key] = -1
                pendingKnob[key] = null
                pendingDeck[key] = -1
            }
            if (msb[key] < 0) return null
        } else {
            if (seenLsb[key] && msb[key] >= 0) {
                pendingMsb[key] = value
                pendingDeck[key] = deck
                pendingKnob[key] = knob
                return null
            }
            msb[key] = value
            pendingMsb[key] = -1
            pendingKnob[key] = null
            pendingDeck[key] = -1
        }
        val position = (msb[key] shl 7) or lsb[key]
        return if (changed(channel, cc, position)) position / 16383f else null
    }
}

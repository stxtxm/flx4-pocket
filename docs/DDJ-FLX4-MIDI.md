# DDJ-FLX4 MIDI mapping

The app uses the DDJ-FLX4's native USB MIDI map. Addresses come from Pioneer
DJ's **DDJ-FLX4 MIDI message list** and the **Mixxx Pioneer-DDJ-FLX4** mapping;
the Smart CFX, master cue, master / headphone level and Pad FX pad addresses,
which Mixxx does not use, come from the official list as documented (with
hardware captures) by the pajoniiir project. The loop section behaves as
Pioneer's rekordbox hardware diagram and manual describe it (IN, OUT,
4 BEAT/EXIT, CUE/LOOP CALL), not as the Mixxx mapping, which reuses the
DDJ-400's RELOOP/EXIT layout. `Flx4DecoderTest` asserts every row marked
"yes" below.

Channels are shown 1-based (the code stores them 0-based). Buttons are Note On
with velocity `0x7F` for press and `0x00` for release. Faders and knobs are
14-bit: MSB on controller `n`, LSB on `n + 0x20`, value = `(MSB << 7) | LSB`.

Status bytes: deck 1 `0x90`/`0xB0`, deck 2 `0x91`/`0xB1`, Beat FX
`0x94`/`0x95`/`0xB4`, mixer and browser `0x96`/`0xB6`, deck 1 pads `0x97`
(SHIFT layer `0x98`), deck 2 pads `0x99` (SHIFT layer `0x9A`).

## Deck (channel 1 / 2)

| Control | Type | Address | App behaviour | Mapped |
| --- | --- | --- | --- | --- |
| PLAY/PAUSE | Note | `0x0B` | Play / pause; empty deck: open the library for it | yes |
| SHIFT + PLAY/PAUSE | Note | `0x0E` | Stutter: jump to the cue point and play immediately | yes |
| CUE | Note | `0x0C` | CDJ cue: set / preview while held / return and stop | yes |
| SHIFT + CUE | Note | `0x48` | Jump to track start | yes |
| SHIFT | Note | `0x3F` | Modifier only: shifted controls send their own notes | yes |
| BEAT SYNC | Note | `0x58` | Take the other deck's tempo and land on its beats, or release. The controller sends it when the button is let go | yes |
| BEAT SYNC long press | Note | `0x5C` | Make this deck the sync master | yes |
| SHIFT + BEAT SYNC | Note | `0x60` | Cycle tempo range ±6 / ±10 / ±16 % / WIDE | yes |
| IN | Note | `0x10` | Loop in (on the beat with quantize). During a loop: the jog moves the loop in point until IN again | yes |
| OUT | Note | `0x11` | Loop out, the loop plays without leaving the beat. During a loop: the jog moves the loop out point until OUT again | yes |
| 4 BEAT/EXIT | Note | `0x4D` | 4-beat loop from the nearest beat / exit the loop | yes |
| SHIFT + 4 BEAT/EXIT | Note | `0x50` | Active loop: the last loop on or off, in phase | yes |
| SHIFT + IN / OUT | Note | `0x4C` / `0x4E` | None in rekordbox; ignored | no |
| CUE/LOOP CALL ◄ / ► | Note | `0x51` / `0x53` | During a loop: halve / double it from the loop in point. Otherwise, as in rekordbox: jump to the previous / next memory cue and wait there (a point becomes the cue point, a memory loop is ready to play) | yes |
| SHIFT + CUE/LOOP CALL ◄ | Note | `0x3E` | Delete the memory cue called last | yes |
| SHIFT + CUE/LOOP CALL ► | Note | `0x3D` | Save the loop playing, or else the cue point, as a memory cue | yes |
| Headphones CUE | Note | `0x54` | Deck in the headphone cue bus | yes |
| SHIFT + headphones CUE | Note | `0x68` | Tap the tempo, as in rekordbox (three taps or more; see "Tap" below). Up to 0.5 it toggled quantize, which is the Q button on screen | yes |
| Jog touch (also with SHIFT) | Note | `0x36` (`0x67`) | Scratch mode while touched; vinyl mode is forced ON at connect (`0x17` = `0x7F`) | yes |
| Jog platter, touched | CC | `0x22` | Scratch: relative, `0x40` = still, 720 ticks per turn; the first tick starts the scratch even if the touch note is late | yes |
| Jog side / vinyl off | CC | `0x21` / `0x23` | Pitch bend while playing; fine positioning, 2.5 ms per tick, when paused | yes |
| SHIFT + jog | CC | `0x29` | Search: 20 ms per tick when paused, a fast temporary bend while playing (not jumps) | yes |
| TEMPO | CC | `0x00` + `0x20` | Pitch fader. The physical FLX4 sends `0` at the top ("−") and `16383` at the bottom ("+"). By default the app maps up to faster (`+`) and down to slower (`−`), matching the on-screen fader and takeover arrows; `SETTINGS → Mixage → Fader pitch façon Pioneer` restores the hardware silkscreen direction. Includes a tiny centre detent deadband around `8192` and spike-free 14-bit MSB/LSB pairing | yes |
| TRIM | CC | `0x04` + `0x24` | Trim, unity at centre | yes |
| EQ HI / MID / LOW | CC | `0x07` / `0x0B` / `0x0F` (+ `0x20`) | −26 / +6 dB shelf / peak / shelf, like a DJM | yes |
| Channel fader | CC | `0x13` + `0x33` | Channel volume | yes |

## Pad modes (channel 1 / 2) and pads (channel 8 / 10, SHIFT layer 9 / 11)

Pad notes are `mode base + pad (0..7)`: the high nibble of a pad note is its
mode. The app decodes pads from the note itself, so they act correctly even
if a mode-button message was missed.

| Mode | Mode button | Pad notes | App behaviour | Mapped |
| --- | --- | --- | --- | --- |
| HOT CUE | `0x1B` | `0x00`–`0x07` | Set / jump; SHIFT + pad deletes | yes |
| PAD FX 1 | `0x1E` | `0x10`–`0x17` | Hold: echo 1/4, 1/2, 3/4, 1; slip roll 1/8, 1/4, 1/2, 1 | yes |
| BEAT JUMP | `0x20` | `0x20`–`0x27` | −1, +1, −2, +2, −4, +4, −8, +8 beats; during a loop the loop moves with the deck (rekordbox's loop move) | yes |
| SAMPLER | `0x22` | `0x30`–`0x37` | Not supported (message shown) | decoded |
| KEYBOARD (SHIFT + HOT CUE) | `0x69` | `0x40`–`0x47` | Not supported | decoded |
| PAD FX 2 (SHIFT + PAD FX 1) | `0x6B` | `0x50`–`0x57` | Hold: low-cut echo 1/2, 1; reverb; flanger; phaser; trans 1/8, 1/4, 1/2 | yes |
| BEAT LOOP (SHIFT + BEAT JUMP) | `0x6D` | `0x60`–`0x67` | 1/4, 1/2, 1, 2, 4, 8, 16, 32 beats; same pad again exits | yes |
| KEY SHIFT (SHIFT + SAMPLER) | `0x6F` | `0x70`–`0x77` | −4, −3, −2, −1, +1, +2, +3, +4 semitones; press active pad or SHIFT + pad to reset to 0 | yes |

## Mixer and browser (channel 7)

| Control | Type | Address | App behaviour | Mapped |
| --- | --- | --- | --- | --- |
| Crossfader | CC | `0x1F` + `0x3F` | Equal-power crossfade | yes |
| CFX (filter) CH1 / CH2 | CC | `0x17` / `0x18` (+ `0x20`) | Low-pass left, high-pass right | yes |
| SMART CFX | Note | `0x00` | Resonant filter + synced echo on both CFX knobs | yes |
| SMART FADER | Note | `0x01` | Toggle Smart Fader bass swap (persisted; also `S.F` button on screen) | yes |
| MASTER LEVEL | CC | `0x08` + `0x28` | Master gain | yes |
| HEADPHONES MIXING | CC | `0x0C` + `0x2C` | Cue ↔ master blend in the headphones | yes |
| HEADPHONES LEVEL | CC | `0x0D` + `0x2D` | Headphones gain | yes |
| MASTER CUE | Note | `0x63` | Master into the cue bus | yes |
| BROWSE turn | CC | `0x40` | Move in the folders or the tracks, whichever has the cursor; `0x01` = +1, `0x7F` = −1. With the library closed, the first click only opens it | yes |
| SHIFT + BROWSE turn | CC | `0x64` | Move ten rows at a time | yes |
| BROWSE press | Note | `0x41` | As in rekordbox: move the cursor between the folders and the tracks (opens a closed library) | yes |
| SHIFT + BROWSE press | Note | `0x42` | Open / close the library (rekordbox: open a folder, which BROWSE press does here) | yes |
| LOAD 1 / 2 | Note | `0x46` / `0x47` | Load the selected track and close the library; with the library closed, open it for that deck instead. Pressed twice: instant doubles (the other deck's track, at its place and speed) | yes |
| SHIFT + LOAD 1 | Note | `0x68` | Library sorted by BPM, on the master deck's tempo (rekordbox for Android: related tracks) | yes |
| SHIFT + LOAD 2 | Note | `0x7A` | Open / close the library (rekordbox for Android: browse window) | yes |
| Android MONO/STEREO switch | Note | `0x6D` (velocity: `0x7F` = MONO, `0x00` = STEREO) | Switch state only (deduplicated; same note number as BEAT LOOP on decks 1/2, but on channel 7). MONO turns **Headphones over 2 channels** on (master mono left, cue mono right), STEREO turns it off; remembered, and undone on disconnect when the switch turned it on | yes |

The headphone controls act on the app's headphone bus, which is only audible
on a four-channel USB output or with "Headphones over 2 channels" (the FLX4's
rear switch on MONO): see `docs/ANDROID-LIMITS.md`, section 2. The MONO/STEREO
switch itself is decoded on this channel.

## Beat FX (channel 5; ON/OFF and CH2 select also on channel 6)

| Control | Type | Address | App behaviour | Mapped |
| --- | --- | --- | --- | --- |
| BEAT FX SELECT | Note | `0x63` | Next effect | yes |
| SHIFT + BEAT FX SELECT | Note | `0x64` | Previous effect | yes |
| BEAT ◄ / ► | Note | `0x4A` / `0x4B` | Effect time 1/8 … 8 beats | yes |
| CH SELECT 1 / 2 / MASTER | Note | ch 5 `0x10` / `0x11` / `0x14` (also ch 6) | Switch state; `0x14` or both 1 & 2 on = master; deduplicated across ch 5 and ch 6 | yes |
| LEVEL/DEPTH | CC | ch 5 `0x02` + `0x22` | Effect depth (14-bit with 7-bit fallback) | yes |
| ON/OFF | Note | `0x47` | Toggle the effect | yes |
| SHIFT + ON/OFF | Note | `0x43` | Effect off | yes |

Effects in selection order: ECHO, LC ECHO, REVERB, FLANGER, PHASER, TRANS.

## Output: LEDs and meters

Note On to the same address as the control, `0x7F` on and `0x00` off.

| LED | Address | Lit when |
| --- | --- | --- |
| PLAY | ch 1/2 `0x0B` | Deck playing |
| CUE | ch 1/2 `0x0C` | Track loaded and paused |
| BEAT SYNC | ch 1/2 `0x58` | Sync engaged |
| Headphones CUE | ch 1/2 `0x54` | Deck in the cue bus |
| IN / OUT | ch 1/2 `0x10` / `0x11` | Loop-in set / loop active; blinking while the jog moves that point |
| Pad mode buttons | ch 1/2 `0x1B` `0x1E` `0x20` `0x6B` `0x6D` | Mode selected |
| Hot-cue pads | pad ch `0x00`–`0x07` | Cue stored |
| Pad FX pads | pad ch `0x10`–`0x17`, `0x50`–`0x57` | Pad held |
| BEAT JUMP pads | pad ch `0x20`–`0x27` | Mode selected and a track is loaded |
| BEAT LOOP pads | pad ch `0x60`–`0x67` | That loop length is active (also after 4 BEAT, halving or doubling) |
| KEY SHIFT pads | pad ch `0x70`–`0x77` | That semitone shift is active |
| BEAT FX ON/OFF | ch 5 `0x47` | Blinks on `0x7F` (effect on), steady on `0x00` |
| SMART CFX | ch 7 `0x00` | Smart CFX on |
| SMART FADER | ch 7 `0x01` | Smart Fader on |
| MASTER CUE | ch 7 `0x63` | Master cue on |
| Channel level meter | CC ch 1/2 `0x02` | Level before the channel fader. Pioneer's bands light 2 green, 2 orange and 1 red LED from 38, 65, 87, 101 and 119; the app sends 51, 76, 94, 110 or 127 for peaks from -24, -12, -6, -3 and 0 dBFS (`MixerMath.ledLevel`) |
| Jog "track loaded" | ch 16 note `0x00` / `0x01` | A track is loaded; `0x00` then `0x7F` on each load replays the jog animation |

Pad LEDs are also written to the SHIFT layer so they stay lit while SHIFT is
held. Sent values are cached and only changes are transmitted.

## Keep-alive and control positions

Every 200 ms while connected the app sends
`F0 00 40 05 00 00 04 05 00 50 02 F7`, the keep-alive the Mixxx mapping sends
at the same rate (captured from DJ software with Wireshark). Mixxx also relies
on the controller answering it with the position of its faders and knobs, so
the app's mixer matches the hardware from the moment it is plugged in. `Flx4Decoder` reports a control only
when its position changes: a repeated answer can never undo a change made on
the touch screen. The decoder is reset on each connection, so the first answer
always applies. The app also saves the positions when it leaves and restores
them at launch, so the screen opens where the controller was even before the
first answer arrives. Not yet verified on hardware.

## Sync, loops and tap

- **BEAT SYNC** matches the tempo (87 against 174 BPM counts as the same
  tempo, and so do 80 and 160) and locks the deck to the other deck's grid, as
  on rekordbox: at once, playing or stopped, at PLAY, and again after a seek or
  a hot cue. A jog or a scratch bends it while it is held; the beat comes back
  on release. The button is lit on both decks while one follows the other. SYNC
  off keeps the tempo.
- **Sync master**: the deck the other one follows. A deck the DJ synced keeps
  following the master the DJ picked, so the pair can be armed in either start
  order; when the master stops by itself, the deck still playing takes the
  role. The long press hands it over by hand.
- **Quantize** (Q on screen): loop points and new hot cues snap to the grid,
  and a hot cue played on a running deck lands as far into the beat as the
  deck was, so the rhythm goes on.
- **Loops**: the loop length shows on the 4 BEAT / EXIT button on screen and
  on the BEAT LOOP pads. A jump past the end of a loop leaves the loop.
- **Tap** (SHIFT + headphones CUE, or TAP on screen): when the taps agree with
  the analysed tempo, or with its half or double, that tempo is kept (it is
  far finer than a finger) and the grid only moves half a beat if the taps
  fall between its beats. Otherwise the grid is rebuilt from the taps.

## Tempo fader direction history

- On the physical DDJ-FLX4, the tempo fader sends `0` at the top ("−" mark) and
  `16383` at the bottom ("+" mark).
- 0.9.0 and 0.10.0 mistakenly switched to `value / 8192 − 1`, which made pushing
  the fader up *lower* the pitch and pulling it down *raise* the pitch (and
  flipped the takeover arrows).
- Now the default maps physical up → faster (`+1`) and physical down → slower
  (`−1`), with symmetric endpoints, a centre detent deadband at `8192 ± 12`,
  matching on-screen fader and takeover arrows. A `SETTINGS → Mixage` toggle
  lets DJs choose the Pioneer silkscreen direction (`−` top / `+` bottom) instead.
- **Browse knob** is decoded as a two's-complement step (`0x01` / `0x7F`)
  instead of an offset from 64, which scrolled backwards.
- 14-bit halves are stored per channel; once a control has both an MSB and an
  LSB, subsequent MSBs wait for their paired LSB (with a 4 ms fallback flush)
  to eliminate ±128-step spikes across multiples of 128.

## Sources

- Pioneer DJ DDJ-FLX4 product page and manual:
  <https://www.pioneerdj.com/product/dj-controllers/ddj-flx4>
- DDJ-FLX4 MIDI message list and capture notes:
  <https://github.com/magtomm/pajoniiir/blob/master/docs/DDJ_FLX4_MIDI_MAP.md>
- rekordbox hardware diagram for the DDJ-FLX4 (loop section, pad modes):
  <https://cdn.rekordbox.com/files/20221108163821/DDJ-FLX4_Hardware_Diagram_en.pdf>
- Mixxx mapping and script:
  <https://github.com/mixxxdj/mixxx/blob/main/res/controllers/Pioneer-DDJ-FLX4.midi.xml>,
  <https://github.com/mixxxdj/mixxx/blob/main/res/controllers/Pioneer-DDJ-FLX4-script.js>

If a firmware changes an address, update `MidiMap.kt`, `Flx4DecoderTest.kt`
and this table together.

# Architecture

FLX4 Pocket is an Android-only app with no external third-party runtime
dependencies: it uses the platform MIDI, MediaCodec, AAudio (`libaaudio.so`
via a small C++17 JNI shim on API 27+, with an `AudioTrack` fallback), SAF and
PackageInstaller APIs directly.

## Data flow

```text
music folder (SAF) ─► Library.scan ─► track list
                                         │ load
                    ┌────────────────────┴───────────────────┐
                    ▼                                        ▼
      AudioSource (streaming decode)            TrackAnalyzer (one full decode)
      PcmRing, a few seconds ahead              Waveform + BpmAnalyzer -> cache
                    │                                        │
touch UI ──┐        ▼                                        ▼
           ├─► MainActivity ─► AudioEngine ── Deck A / Deck B ── waveform, grid
FLX4 MIDI ─┘   (wiring)        │  trim, EQ, filter, pad FX per deck
 Flx4Midi ─► Flx4Decoder       │  faders, crossfader, Beat FX, cue bus, limiter
                               ▼
                  AAudio / AudioTrack: stereo, split cue or 4 ch
                               │ master output, sample for sample
                               ▼
                    Recorder ─► 24-bit WAV in Music/FLX4 Pocket
```

## Layers

| Layer | Files | Android-free |
| --- | --- | --- |
| DSP and deck logic | `Deck`, `Fx`, `Dsp`, `MixerMath`, `BeatGrid`, `BpmAnalyzer`, `MusicalKey` (`ChromaAccumulator`), `Waveform`, `PcmRing`, `Recorder` | yes |
| Controller protocol | `Flx4Protocol` (`Flx4Decoder`), `MidiMap` | yes |
| Platform I/O | `AudioEngine`, `AAudioOutput`, `AudioSource`, `PcmDecoder`, `Flx4Midi`, `Library`, `TrackInfo`, `Update*` | no |
| Native audio shim | `aaudio_output.cpp` (`dlopen("libaaudio.so")` real-time callback) | no |
| Screen | `MainActivity`, `DeckPanel`, `WaveformView`, `Controls`, `UpdateUi` | no |

The first two layers hold all the behaviour and are what the JVM tests
exercise. `Deck` reads audio through the small `PcmSource` interface, so tests
drive it with an in-memory source.

## Audio engine

`AudioEngine` mixes both decks into unified 64-frame blocks (1.4 ms at 44.1 kHz,
1.3 ms at 48 kHz), so there is no second player clock to drift against. On Android
8.1+ (API 27+), it prefers native **AAudio** (`AAudioOutput` +
`aaudio_output.cpp`, statically STL-free with `dlopen("libaaudio.so")`) on
explicitly selected USB and Bluetooth outputs, falling back to a high-priority
`AudioTrack` thread for the phone's own speaker and "Phone default" (where an
exclusive DIRECT stream could open but stay silent on the Pixel 9a), on API 26,
or if AAudio fails to open.

**Output rate and low-latency path.** Android routes a stream through its
fast low-latency path (`PERFORMANCE_MODE_LOW_LATENCY`, `MMAP`/`EXCLUSIVE` or
fast `SHARED`, and `SCHED_FIFO` callback priority) only when the stream format
and rate match the HAL without software resampling or spatial processing.
`tryStartAAudio` uses profile-aware probing (`PROFILE_USB`,
`PROFILE_BLUETOOTH`) for those two output families only: on USB interfaces such
as the DDJ-FLX4 it probes `EXCLUSIVE` and `SHARED` modes across native/unspecified rates and formats and
falls back to Android 14+ `getSupportedMixerAttributes` /
`setPreferredMixerAttributes` with `USAGE_MEDIA`; on Bluetooth it keeps the
first stream that opens (one stream on the link at a time) and tries the
unspecified rate with `USAGE_GAME` first, so the stream runs at the active
A2DP / LE Audio codec's own rate without resampling and asks Android 13+ for
its BT Low-Latency / LE Audio Game Mode. Explicit 44.1/48 kHz rates are only
tried when every unspecified-rate probe is refused. The phone's built-in speaker and "Phone
default" keep the `AudioTrack` path. Both AAudio candidate selection and
`AudioTrack` fallback avoid 4-channel streams where the HAL does not mix them
natively (such as the Pixel 9 family). The status line shows `AAudio` / `fast`
when low-latency is active, sample rate, and measured output delay.

**Bluetooth offset.** `AudioEngine.heardLatencyMs` is the measured delay plus
`bluetoothOffsetMs` while the output is a Bluetooth sink (`outputIsBluetooth`).
The AUDIO settings slider (0-600 ms, saved as `bt_offset_ms`) sets it. The
waveforms draw ahead by it (`WaveformView.latency`), TAP removes it, and the
status line shows the total; other outputs ignore it.

**Automatic Bluetooth calibration.** AUDIO also has **Calibrer avec le micro…**.
`AudioEngine.startCalibration` mixes three 12 ms 2.5 kHz bursts one second apart
into the master (not into the recording or the headphones) and stores the
`nanoTime` of each rendered burst; `BluetoothCalibration.measure` records the
phone microphone for 3.6 s in mono 16-bit at 44.1 kHz, and
`BluetoothCalibrator.estimateOffsetMs` finds each burst arrival with a 4 ms
Goertzel window at the tone frequency, subtracts the delay Android reports and
returns the median clamped to 0-600 ms. The interval is longer than the whole
search window, so a burst always belongs to the click just before it. Fewer than
two bursts heard leaves the slider untouched. The microphone permission is asked
only when the button is tapped.

**Mixer curves and Smart Fader.** `MixerMath.faderGain(value, curve)` offers the
smooth squared curve, linear and sharp (cubic); `crossGain(cross, deck, curve)`
offers equal power, a sharp cut (each deck full on its half) and linear.
`AudioEngine.smartFader` feeds each deck's `bassScale` from the crossfader
(equal-power cosine / sine): the deck ducks its bass through an extra 140 Hz
low-shelf biquad in `Deck.render` (gain 20·log10(bassScale)), leaving mids and
highs untouched. All three are saved in SETTINGS → Mixage.

**Key Shift.** `Deck.keyShift` (semitones, long-press KEY on screen). The keylock
grains advance at `ratio * 2^(shift/12)` source frames per output frame while the
playhead cursor still advances at the tempo, so the key changes and the tempo
stays. It uses the same WSOLA path as keylock even when KEY is off, and resets
when a track loads.

**Manual grid fit.** Long-pressing a loaded track offers **Grille: beat 1 ici**
(`Deck.anchorGridHere`: moves beat 1 to the playhead) and **Grille: caler le BPM
sur ce playhead** (`Deck.fitGridToHere`: counts the whole beats since beat 1,
within 0.45 beat of the current grid, and refits the BPM from the span). The new
grid is saved in the analysis cache and marks the grid as tapped so background
analysis does not overwrite it. A track whose grid drifted more than about half
a beat needs a nearer anchor; multi-tempo tracks still need TAP or Halve /
Double BPM.

**Buffer.** USB AAudio streams start near two hardware bursts (~8–10 ms when
bursts are 4–5 ms, floored around ~6 ms on tiny USB periods); Bluetooth and
low-latency direct phone/wired streams start at 1 burst (~4 ms floor on
low-latency speaker HALs, avoiding doubling large BT bursts), and the first
stats poll immediately trims the stream buffer if Android pre-allocated larger
headroom. When the Bluetooth HAL refuses a size, the app steps up one burst at
a time and takes the smallest size it accepts. Both native and `AudioTrack`
backends monitor underruns (`AAudioStream_getXRunCount` /
`AudioTrack.getUnderrunCount`), growing by one burst/64-frame block after a
glitch (up to a ~40 ms direct/USB or ~69 ms / 3-burst BT ceiling) and shrinking
back toward the active floor after 10 s idle or 30 s of glitch-free playback.
The floor is pinned at the size that needed growing after any underrun, so the
buffer cannot drop back and glitch again every calm period, and one stall never
inflates latency for the rest of the set. In the native backend every AAudio
query and the resizing run on `flx4-aaudio-stats`, never in the data callback;
the callback records the worst wait between two callbacks and the worst render
time (both cheap clock reads), shown in AUDIO: after a freeze, those numbers
say whether the callback was late or the block itself ran long.

**Controller input.** MIDI bytes are decoded on the MIDI port's own reader
thread, raised to audio priority. Performance controls (knobs and faders except
TEMPO, jogs, `CUE`, `PLAY`, `SYNC`, `MASTER`, `JOG` touch, pads) are
applied there at once, through the decks' locks and volatile fields, unless an
earlier press still waits for the main thread (order is kept); the rest,
the LEDs and every View go to the main thread as asynchronous messages, which
a pending layout does not hold back.

**Scheduling.** On Android 12+ the mixer thread opens an ADPF hint session and
reports how long each block took to mix (not the blocking write), against a
1 ms target, so the CPU governor raises the clock before a block runs late.

**Bluetooth.** A Bluetooth output (chosen in AUDIO, or reached by "Phone
default") gets the game usage and no spatializing: from Android 14 a fast
stream with that usage asks the link for its low-latency mode, where the
headset and codec offer one. It also keeps the link's own sample rate (no
resampling mixer in the path) and a single stream on the link. Wired outputs
keep the media usage.

Per block:

0. A master deck that stops hands the sync master role to the deck still
   playing. The follower renders first, while the master still stands where
   the block starts.
1. `Deck.render()` produces each deck post-trim, EQ, filter and pad FX, but
   pre-fader.
2. The **cue bus** (decks whose CUE button is on) and the **channel meters**
   are tapped there, before the faders, as on the FLX4: a deck closed on its
   fader or the crossfader still shows its level and can be cued. Then the
   channel faders and the equal-power crossfader are applied in place, ramped
   across the block so fast moves and cuts do not click.
3. **Beat FX** process deck A, deck B or the summed master. They sit after the
   faders so an echo keeps ringing when a fader closes.
4. The master passes a stereo-linked peak limiter (`Limiter`): the gain drops
   at once to keep peaks under -0.45 dBFS and recovers over about 100 ms. The
   headphones keep the gentler `MixerMath.softClip` curve.
5. Headphones = cue bus (plus the master if MASTER CUE is on), blended with
   the master by the headphones mix knob.
6. While REC is on, the master output of the block (after the master level and
   the limiter: what is sent out) is copied into a pooled block for the
   `Recorder`.

**Meters.** Each meter reads the block's sample peak (both channels), jumps
to a new peak at once and falls back at 24 dB a second: between two updates
of the FLX4's LEDs (every 50 ms) a peak loses 1.2 dB. The channel meters read
before the faders, the master meter before the limiter, so its red segment
shows the limiter at work. On screen, 12 segments of 3 dB from -36 dBFS,
amber from -6, red at 0. On the FLX4, `MixerMath.ledLevel` turns the peak
into a value inside one of Pioneer's documented bands (its middle, 127 for
the red one), so its five LEDs light
from -24, -12, -6, -3 and 0 dBFS, the screen's segments 4, 8, 10, 11 and 12.

**Headphones over 2 channels** (`splitCue`) wins over a four-channel output
and reopens it: master mono on the left, headphones mono on the right, the
layout the FLX4 takes with its rear switch on MONO. **Cue on the left channel**
swaps the two sides for units that route the other way round, and the split is
never used on the phone's own speaker (the cue would only leak into the room).

A fault in the mix loop stops the sound, not the app: the status line says so
and AUDIO restarts the output.

## Recording

`Recorder` is Android-free. The mixer thread only fills pooled blocks
(`take` / `put` never wait and never allocate); a writer thread converts them
to 24-bit PCM and writes them with positional `FileChannel` writes. The WAV
header is rewritten every five seconds, so a recording is still valid if the
app is killed; a file that would pass the 4 GB WAV limit is completed and the
next part begins. A write error ends the recording and is shown. A WAV has one
rate: if the output changes to another rate, the recording is completed and
the screen says why. `MainActivity` supplies the files: from Android 10 a
MediaStore audio entry under `Music/FLX4 Pocket` (no permission), before that
the app's own music folder.

Output layouts:

| Layout | Channels | When |
| --- | --- | --- |
| Stereo | master L/R | default |
| Headphones over 2 channels (`splitCue`) | master mono left, headphones mono right (swappable) | user option (AUDIO), on any output but the phone's own speaker, four-channel ones included |
| Four channels | master on 1-2, headphones on 3-4 | the selected device reports four or more channels and Headphones over 2 channels is off |

`AudioEngine` registers an `AudioDeviceCallback`: a USB audio sink that appears
is selected automatically; if the current output disappears, both decks are
paused before falling back to the phone, so the speaker never takes over a
set at full volume. The four-channel track uses a channel *index* mask
(`0xF`), which addresses the interface's outputs directly.

## Decoding and buffering

`AudioSource` runs a MediaCodec decoder on its own thread and writes PCM into
a `PcmRing` at the absolute frame given by each buffer's timestamp. The mixer
reads a fractional cursor through the band-limited interpolation described
below. The ring is circular, so evicting old audio costs nothing.

A file decodes far faster than it plays, and the ring evicts its oldest audio
when full. The decoder is therefore **throttled**: it only writes while less
than six seconds are buffered ahead of the last frame the mixer asked for
(`PcmRing.wantsData`). The ring holds 24 seconds, so about 18 seconds behind
the playhead stay available for loops, rolls and backward scratching without
touching the codec.

A seek asks the extractor for the previous sync sample, flushes the codec and
resets the ring to the target frame; decoded audio before the target is
dropped, so there is no silent gap. If the mixer finds a frame missing for
250 ms (for example scratching far backwards), it requests a seek itself.

A second thread (`flx4-fill`) decodes the whole track at full speed into a
`TrackBuffer`: 16-bit stereo, about 10 MB a minute, stored in small chunks
(2048 frames each) allocated as decoding progresses, so no giant contiguous
allocation ever lands on the heap mid-set. Its capacity is the track, capped
at a fifth of the heap (and at 15 minutes): two decks take at most two fifths,
the rest stays for the ring, the analysis and the codecs, and the collector is
never pushed into a long pause by the buffers. If a buffer still does not fit,
that deck only streams. Reads prefer it, so within
seconds of loading every jump (hot cue, loop, beat jump, needle) finds its
audio already decoded, and the streaming decoder stops. Longer files only
stream.

Without keylock, tempo is a resampling read (`sourceRate / outputRate ×
speed`): pitch follows speed. Between two frames the read is band-limited
(`Sinc`: sixteen frames weighed by a Kaiser-windowed sinc, 128 phases,
interpolated between them), flat within 0.1 dB to 17 kHz; on a whole frame it
returns the sample itself, so a track at 0 % on an output at its rate, read
from its start, is played sample for sample (a jump, a loop or a sync
correction lands between frames). Keylock grains start on whole frames for
the same reason.

## Deck

- **Transport**: play/pause, CDJ cue (set, preview while held, return).
- **Speed** = tempo fader × sync factor × (1 + nudge + jog bend + search
  bend). While scratching, the cursor instead follows the pending jog/finger
  movement, spread over a few blocks.
- **Jog**: the platter (CC `0x22`) scratches, and its first tick starts the
  scratch itself; the side ring bends while playing and steps the playhead
  2.5 ms per tick when paused. SHIFT + jog searches 20 ms per tick when
  paused and is a fast temporary bend while playing, not a jump per tick.
  Releasing a scratch applies the remaining travel at once, so the playhead
  lands where the hand stopped instead of a few ms behind it.
- **Keylock** (WSOLA): the cursor still moves at that speed, but the audio is
  read in grains at the track's own pitch: a new grain every 70 ms, started
  at the cursor and shifted by up to 12 ms to where its waveform best
  continues the previous grain (normalised cross-correlation, coarse then
  fine), crossfaded over 12 ms. Scratching bypasses it.
- **Jumps** (hot cues, loops, seeks) crossfade from the old position over
  3 ms instead of cutting; with keylock the next grain starts at the target.
- **Sync**: the follower's factor is `masterBpm / ownBpm`, folded to the
  nearer of half, same and double speed (87 against 174 BPM is one tempo, and
  so is 80 against 160), recomputed every block so it follows the master's
  tempo; the octave it picked holds while the master's grid stays the same.
  A synced deck locks to the master's grid as on rekordbox: `BpmAnalyzer.Onsets`
  tracks both ~5.8 ms coarse and ~1 ms fine multi-band energy (`|grid6`
  analysis cache) using dual 2nd-order Butterworth filters (`125 Hz` sub-kick
  and `360 Hz` punch, isolating the `125–360 Hz` kick beater/sweep band away
  from offbeat hats and pre-shifted claps), fits tempo cleanly across
  progressive horizons, refines over core + full-track sweeps, and anchors on
  the 30% rising punch front into the kick crest. Manual `TAP` grids (`tapGrid`)
  are guarded against late background analysis completion. In `AudioSource`,
  initial streaming writes use sequential decoded frame indices and compensate
  initial container PTS offsets on seeks so `PcmRing`, `TrackBuffer`, and
  `BpmAnalyzer` align sample-for-sample. When launching a paused synced deck
  via `PLAY` with Quantize enabled, `Deck` jumps the playhead onto the
  master's shared beat before the first sample (`syncLaunchPending`), so the
  sound starts at once, on the beat, instead of waiting silently up to one
  beat for it; the jump is made from silence, so it is inaudible. Pressing
  `SYNC` while a deck is already playing aligns directly along the shortest
  phase path (`alignToMasterPhase`) without pre-snapping to the follower's own
  grid, avoiding double jumps near half-beat. Before locking (and when a refined
  grid arrives while synced), `alignGridToKick` scans evenly across the entire
  loaded waveform comparing sharp low-band attack rise on beat vs half-beat so
  30 s kickless intros or offbeat basslines do not corrupt a valid grid. For
  jumps or already-playing decks more than 2 % of a beat off, the playhead
  lands on the master's beat crossfaded over 3 ms (12 ms on initial engage);
  under 2 %, smooth speed bend holds phase without moving the playhead.
  When the DJ turns the jog wheel, searches, holds pitch nudge, or scratches /
  drags the waveform on a synced deck, Sync yields while the platter moves and
  stores the resulting phase delta (`syncPhaseOffset`) upon release instead of
  pulling the kick back onto a slightly misaligned grid (including paused
  micro-jog kick placement within `±0.20` beats); pressing `SYNC` afresh or
  `TAP` resets the offset to zero beat-to-beat lock. A beat roll or loop point
  held under the jog is likewise left alone, and a settled loop aligns like
  the rest of the deck so its first kick stays on the master's kick as it wraps.
  The same hold applies the other way round: when the DJ takes hold of a deck
  (play/pause, cue, seek, hot cue, beat jump, memory cue, jog, scratch, nudge),
  nothing moves: the master keeps its role and the synced deck is never
  disturbed. Only when the master stops while the other deck plays does
  `AudioEngine.settleMaster` hand the role over: the playing deck's sync is
  released (it keeps its exact playing BPM) and it becomes the master. A master
  that was already parked when the pair was armed (SYNC on either deck, in
  either start order) stays the reference until it plays, so a pair can still
  be started in either order.
  `moveGrid` carries the loop points with an anchor correction, so a wrap does
  not put the deck back on the old phase. The initial snap and the running
  correction crossfade over 12 ms; a parked master gives one alignment at the
  press and then only drives the tempo. SYNC off folds the factor into the deck's
  own tempo, so nothing jumps, and
  `tempoPosition` is where a fader must sit for that speed: the FLX4 tempo
  fader, ignored while synced, takes over there (soft takeover). The first
  report after a connection is the physical position and is adopted, so the
  deck starts at the speed the controller shows.
- **Loops**: manual in/out (quantized to the grid when Q is on), beat loops,
  halve/double, reloop. `loopBeats()` gives the length in beats, exact for
  the pad sizes so the pads and the screen can show it. A jump past the loop
  end leaves the loop. A **loop roll** is a second, temporary loop with a
  slip cursor that keeps advancing; releasing the pad jumps to it.
- **Scratch**: an alpha-beta filter follows the platter's speed and takes up
  part of the remaining travel each block, so the sound does not trail a
  steady hand while the jog's coarse ticks stay smoothed. Its gains come from
  time constants, so a change of block size or output rate keeps the feel;
  release flushes the remaining travel to the hand's exact position.
- **Pads**: `padDown(mode, pad, shift)` / `padUp(mode, pad)` implement every
  mode. The touch UI passes the deck's selected mode; the controller passes
  the mode encoded in the pad note.
- **Smart CFX**: the filter becomes resonant and feeds a 3/4-beat echo whose
  level follows the knob.

## Effects

`FxUnit` is one tempo-synced stereo insert with a type, a beat length and a
depth. There are five instances: the Beat FX unit in the engine and, per
deck, one for pad FX and one for the Smart CFX echo. Echo and reverb keep
rendering their tail for a few seconds after switch-off without taking new
input. TRANS is phase-locked to the deck's beat position.

## Waveforms

`MATCH` in the library header keeps only tracks whose key matches the master deck
on the Camelot wheel (`MusicalKeys.harmonic`: same key, ±1 step, or relative
major/minor) and whose tempo is within 6 % or half / double
(`MusicalKeys.tempoMatch`); an unknown key still matches on tempo alone.

`TrackAnalyzer` decodes each track once: `WaveformBuilder` reduces it to 150
points per second of three peak bands (split at about 200 Hz and 4 kHz), and
`BpmAnalyzer.Onsets` collects the energy the beat grid is estimated from: a
first grid after one minute, so a deck can sync at once, then the final one
from the whole track (up to ten minutes). The waveform is handed to the deck
immediately and fills in while it is drawn. Results are cached: grid and hot
cues in SharedPreferences, waveforms as files in the cache directory, keyed by
document URI and modification time. Only the current analyser's grid is used:
an older one is dropped and the track analysed again.

The library also fills the BPM column by itself: after a scan, a background
pass (`library-bpm`, lowest priority) decodes every track without a grid for
its tempo only (`TrackAnalyzer.bpmOnly`, no waveform), one at a time, and
pauses while a deck plays or a loaded track is analysed. The ↻ button in the
library header rescans the folders and starts it for the missing tracks; a long
press re-analyses every track.

## Beat grid

Sync, quantize, loops and the drawn grid all rest on one tempo and the time
of one beat. A grid that is 0.05 BPM off drifts 115 ms after five minutes, so
`BpmAnalyzer` works at dual resolution (5.8 ms coarse + ~1 ms fine, persisted
under `|grid6`) down to sub-millihertz kick locking:

1. Multi-band filtering and envelopes: dual 2nd-order Butterworth low-pass
   biquads split sub-kick (`< 125 Hz`) and kick punch (`< 360 Hz`) from full-band
   audio, isolating a `125–360 Hz` kick beater/sweep band (`punch - kick`). Each
   energy curve uses a scale-invariant normalized log-flux minus its local
   background, and coarse frames blend normalized punch (45 %), kick (35 %) and
   full-band (20 %) onset curves.
2. Tempo: autocorrelation up to four beats of the slowest tempo. Each lag
   scores with its 2, 3 and 4 multiples summed with neighbours. The eight
   strongest lag peaks are extracted and folded alongside their half/double
   octaves into 70–180 BPM (80 stays 80; 174 is not halved to 87).
3. Octave disambiguation & progressive comb fitting: to prevent aliasing narrow
   multi-minute comb peaks, `fitPeriod` first sweeps ±3.5 % over the most active
   26 s slice (`COMB_WIDE_BINS = 32`), zooms to ±0.45 % over 95 s, and refines
   over the entire track (up to ten minutes) with a 64-bin comb. Half/double
   candidates are checked with `hasAlternatingBeatPulse` in kick-dominant bands
   plus ACF ratio so 140–178 BPM techno tracks never collapse to half-tempo while
   true 80 BPM rhythms stay at 80 BPM.
4. Fine ~1 ms sweep (`refineFinePeriod`): salient local maxima of the
   kick/punch/beater onset mix sweep ±0.50 % on the densest 45 s core, then
   narrow full-track triangular fold kernels down to ±2 ms, holding tempo drift
   within ~1 ms across five-to-ten-minute sets.
5. Kick-crest anchor (`anchorFineTransient`): diode peak-hold envelopes remove
   50–120 Hz zero-crossing ripples without pre-attack delay, and linear amplitude
   flux selects the true kick beat (immune to silence-to-bass ratio distortion on
   thick offbeat basslines). Inside `[-30 ms .. +12 ms]`, the `< 360 Hz` punch +
   `125–360 Hz` beater curve pinpoints the kick impact away from `> 1 kHz`
   pre-shifted claps and open hats, locking `anchorSec` to the 30 % steep rising
   front into the kick crest.
6. Octave stability: the final analysis keeps the one-minute preview's octave
   (`sameOctave`) only when the preview itself exceeded `MIN_PREVIEW_OCTAVE_CONFIDENCE`
   (1.45), preventing a 45 s kickless intro from locking a wrong half/double
   octave.

Known limits: rubato, live drummers without click tracks, or major mid-track BPM
edits remain outside a single-BPM grid; TAP (three taps or more, protected from
background analysis overwrites via `gridTapped`) aligns phase or tempo cleanly,
and the track menu's **Halve the BPM** / **Double the BPM** rewrites octaves in
place.

## Waveform drawing

`WaveformView` redraws on every display frame only while its picture moves
(playing, scratching, a jog cueing, an analysis filling in); a still deck is
redrawn about fifteen times a second, enough to pick up a new cue, loop or grid, and
the overviews always are. The mixer reports its position one audio buffer at
a time, so the view runs its own clock at the deck's current speed and only
steers it towards the reported position, less the output delay Android
reports: the playhead shows what is heard, not what is being mixed. Bars are
anchored to track time rather than to screen pixels, so they do not shimmer
while scrolling. The horizontal scale is heard time: two decks at the same BPM
show the same beat spacing.

## Screen

One layout, inflated once. The activity owns the audio engine, so the
manifest declares every configuration change as handled: a rotation, the dark
theme switching or a keyboard being plugged in never recreates it.
`MainActivity.applyOrientation` restacks the same views when the phone is
held upright (`fullSensor`): the three panels become a column, the library
puts its folders above its tracks, and the control bar and the library header
take two rows. Folded panels and the waveform height are remembered per
orientation. From Android 12 `fitDisplayShape` pads the screen away from the
camera cutout and, at both ends of its long sides, from the rounded corners.
Upright, the version button moves to the status row, where an update's
longer label fits. Two changes still restart the screen, and so stop the
music: a wallpaper or system colour change from Android 12 (it cannot be
declared as handled), and a display size or font size change only applies
after a restart.

## MIDI

`Flx4Midi` finds a USB MIDI device whose name contains `FLX`, forwards its
bytes to `Flx4Decoder` on the main thread and sends LED / meter messages,
de-duplicated so the periodic refresh only transmits changes. Every 200 ms it
sends the controller's keep-alive (from the Mixxx mapping), which the FLX4
answers with its control positions (see `docs/DDJ-FLX4-MIDI.md`).

`Flx4Decoder` handles running status, real-time bytes, SysEx, 14-bit
controller pairs (kept per channel) and relative encoders, reports absolute
controls only when their position changes, and emits
`Flx4Listener` events: `onButton`, `onKnob`, `onJog`, `onPad`, `onPadMode`,
`onBrowse`. `MainActivity` maps those to the same engine calls as the touch
controls.

## Screen refresh

`MainActivity` is a `Choreographer.FrameCallback`. Every frame it mirrors
control positions and meters; every sixth frame it updates texts and button
states. Views only invalidate when a value changed. Controller LEDs are
refreshed by a 50 ms handler loop instead, so they keep following the app with
the screen off.

## Background playback

While a deck plays or REC is on and the app is in front, `MainActivity` starts
`PlaybackService`, a `mediaPlayback` foreground service that only holds a
notification: it keeps the process from being frozen or killed when the screen
goes off or another app opens. The engine stays in the activity. The service
stops after ten minutes without playback or recording, or when the activity is
destroyed.

## Threads

| Thread | Work |
| --- | --- |
| main | UI, MIDI LED/toast updates, non-performance controls |
| MIDI reader | decodes FLX4 bytes at audio priority, dispatches transport/jog/pads directly when unblocked |
| AAudio callback (`SCHED_FIFO`) | real-time native `onData` callback calling `AudioEngine.renderAAudioChunk` |
| `flx4-mixer` (urgent audio) | mix loop + `AudioTrack` writes (API 26 / fallback when AAudio unavailable) |
| `flx4-decode`, one per deck | MediaExtractor + MediaCodec + ring writes, until the track buffer is complete |
| `flx4-fill`, one per deck (background priority) | whole-track decode into the `TrackBuffer` |
| `flx4-aaudio-stats` | polls the AAudio stream's xruns, latency and buffer size off the audio thread, 5 times a second |
| `flx4-recorder`, while REC is on | PCM conversion and file writes |
| worker pool (4) | folder scan, track load, update check / download |
| `track-analysis` (min priority) | one at a time: beat grid + waveform analysis |
| `library-bpm` (min priority) | background BPM pass over the library, paused during a set |

Deck transport methods and `Deck.render()` are synchronized on the deck; plain
mixer parameters are volatile.

## Updates

`UpdateChecker` reads `update.json` from the latest GitHub release and
compares its `versionCode`. `UpdateUi` drives the whole flow from one button.
`UpdateInstaller` verifies package name, version and signing certificate
before creating a PackageInstaller session; `InstallResultReceiver` forwards
the system confirmation.

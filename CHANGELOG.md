# Changelog

## 0.11.4

### Added

- **Automatic BPM of the library:** after a scan, a background pass decodes
  every track that has no grid yet for its tempo only (no waveform), one track
  at a time at the lowest priority, and the BPM shows up in the list by itself.
  It pauses while a deck plays or a loaded track is being analysed, so a set
  never shares its CPU with it.
- **Quick rescan:** the ↻ button in the library header rescans the folders and
  starts the BPM pass for the missing tracks; a long press re-analyses every
  track (with a confirmation). The header also shows the progress
  (`BPM 12/340`).
- **.mp4 / .m4b files:** they are listed and played like any other file (only
  their audio track), and the file picker shows them. `.m4a` was already
  accepted.

### Changed

- A track's BPM row refreshes as soon as its grid arrives, from a load or from
  the background pass.

## 0.11.3

### Fixed

- **Cue heard on the speakers instead of the headphones:** the split layout is
  no longer used on the phone's own speaker (after an output fallback it only
  leaked the cue into the room), and a new AUDIO option, **Cue on the left
  channel**, swaps the two sides for units that route the other way round.
  Remember: with two channels the FLX4 only sends the cue to its headphones
  with the rear switch on MONO; on STEREO both channels feed the master.
- **Stale BPM labels:** the library and the decks no longer use beat grids from
  older analysers (a 130 BPM track could still show 95), only the current one.
  A track long-press menu offers **Tempo ×4/3 / ×3/4** (a misread that is not an
  octave, 95 → 127) and **Re-analyser cette piste** (drops its cached grid and
  waveform and decodes it again, at once when it is on a deck).
- **Freeze diagnostics:** the AUDIO menu shows the worst wait between two
  audio callbacks and the worst render time of a callback, recorded by the
  native callback with two cheap clock reads. After a freeze these numbers say
  whether the callback came late (system stall) or a block ran long (app work).

## 0.11.2

### Fixed

- **Freeze mid-set that sounded like a roll stuck at 1/16 or 1/32:** the AAudio
  data callback is now render-only. Every AAudio query it used to make
  (`getXRunCount`, `setBufferSizeInFrames`, `getTimestamp`, `getFramesWritten`)
  moved to `nativePollStats`, run by a new `flx4-aaudio-stats` thread five times a
  second, and the per-block JNI stats call left the callback. The real-time thread
  no longer touches anything that can take a lock or wait on the HAL.
- **Memory pressure during long sets:** `TrackBuffer` stores a track in 8 KB
  chunks allocated as decoding progresses, instead of one contiguous array of up
  to ~160 MB per deck (whose allocation could trigger a long GC pause mid-set);
  a chunk that cannot be allocated stops that deck's buffering and keeps
  streaming instead of failing. Its capacity is now capped at a fifth of the
  heap per deck (and 15 min), so two decks never hold more than two fifths and
  the collector stays away from the audio path. `PcmRing` writes walk the ring
  instead of taking a modulo per frame.
- **Analysis no longer competes with the mixer:** grid + waveform analysis runs
  on its own single `track-analysis` thread at the lowest priority, one track at
  a time, instead of a four-thread pool shared with track loads and updates. The
  onset collector is pre-sized from the track duration and the estimator reuses
  its arrays instead of copying them.
- **PLAY on the FLX4 starts at once:** a synced deck used to wait silently up to
  one beat for the master's beat before sounding. It now jumps onto the master's
  beat from silence (inaudible) and plays immediately, as SHIFT + PLAY does.
- **Beat Sync:** touching, jogging, cueing or seeking either deck no longer moves
  the master role, so the synced deck is never disturbed. Only when the master
  stops while the other deck plays does the playing deck become master, with its
  sync released at its exact BPM. A pair armed on a parked master (SYNC on
  either deck) still starts in either order.
- **Stuck roll / pad FX:** a roll or pad FX now ends when another pad is pressed,
  or when the deck is cued or paused, so a lost USB note-off can no longer leave
  a short loop running.

## 0.11.1

### Fixed

- **FLX4 pre-cue (headphones) on Android:** the app now decodes the controller's
  rear **Android MONO/STEREO** switch (official MIDI list: Note `0x6D` on channel 7,
  velocity `0x7F` = MONO, `0x00` = STEREO). Switching to MONO automatically turns
  **Headphones over 2 channels** on (split cue: master mono left, pre-cue mono right
  over the two channels Android phones deliver to the FLX4, fixing the silent
  headphones on Pixel 9 family devices), persists it and reports the switch state in
  the MIDI diagnostics. STEREO turns split cue back off; unplugging the FLX4 undoes a
  split cue that the switch itself enabled. The manual AUDIO checkbox remains for a
  switch already set before plugging in. Added unit tests for decoding the switch
  (deduplicated and reset on reconnect), pre-fader PFL / CUE preview routing in split
  mode and the automatic switch handling on the activity.
- **Beat Sync master role race:** every master-role change (`setMasterDeck`, handover
  when touching the master, automatic switch to a solo playing deck) is now serialised
  under one engine lock and `Deck.manualOps` is an `AtomicLong`. The audio thread can
  no longer see a freshly written master index before its touch counter and undo a
  SYNC or long-press MASTER press (or hand the role the wrong way).
- **Beat Sync at the natural end of the master track:** when the master reaches the
  end of its track, the playing synced follower now becomes master and is released
  at its exact playing BPM instead of staying stuck synced to a stopped deck at a
  frozen tempo.

## 0.11.0

### Fixed

- **DDJ-FLX4 tempo fader direction:** corrected the inverted mapping from 0.9.0/0.10.0.
  On the physical FLX4, `0` is the top ("−") end and `16383` is the bottom ("+") end:
  pushing the fader up now raises the pitch and pulling it down lowers it by default,
  matching the on-screen fader and takeover arrows. A tiny centre detent deadband around
  `8192 ± 12` keeps `0.0%` rock solid. An optional **Fader pitch façon Pioneer** toggle
  in `SETTINGS → Mixage` restores the hardware silkscreen direction live.
- **14-bit MSB/LSB spikes eliminated:** once a control has an MSB and an LSB, subsequent
  MSBs wait for their paired LSB (with a 4 ms fallback flush in `Flx4Midi`), preventing
  ±128-step jumps when crossing multiples of 128 (such as the tempo fader centre detent).
- **Beat Sync disabled on track change & no mid-set BPM jumps:**
  - Loading a new track now releases Beat Sync on the other deck (keeping its exact
    playing BPM) and moves master to the deck on air, while the loaded deck always starts
    with Beat Sync off.
  - Pausing/stopping the sync master frees the playing follower at its exact BPM instead
    of secretly arming Beat Sync on the stopped deck.
  - A late background BPM re-analysis that disagrees drastically (> 6 %) releases sync at
    the playing speed instead of jumping BPM mid-set.
- **Beat Sync first-kick lock:**
  - Launching a paused synced deck with Quantize (and no manual jog offset) snaps off any
    silent lead-in straight onto Beat 1 / the nearest beat before waiting sample-accurately
    for the master's beat.
  - `engageSync` uses canonical lock ordering to avoid AB-BA deadlock when both decks
    press SYNC concurrently, and keeps stopped decks parked on their own beat/kick instead
    of shifting onto a stopped master's silent lead-in.
  - `alignGridToKick()` waits until the waveform is complete (or ≥ 45 s decoded), never
    runs after a manual TAP, and uses a stricter off-beat margin so hats/bass cannot flip
    a valid `|grid6` kick anchor.
- **FLX4 transport & reliability fixes:**
  - `Flx4Midi` only caches sent LED bytes after a successful USB write (retries dropped
    writes), guards late `openDevice` callbacks after `close()`, and cancels pending MSB
    flushes on disconnect.
  - `BEAT_JUMP` pad LEDs stay off on empty decks; `tempoFaders` clear on both connect
    and disconnect; `instantDouble` (`playAlong`) widens tempo range and copies key shift.
  - Smoother library browsing with the FLX4 encoder.

### Added

- **Complete DDJ-FLX4 bindings:**
  - **SHIFT + PLAY/PAUSE** (`0x0E`): stutter / play from cue point.
  - **SMART FADER** (`0x96 0x01`): toggles Smart Fader bass swap with LED feedback and
    a compact **S.F** button in the mixer row.
  - **KEY SHIFT pads** (`0x6F`, `0x70–0x77`): −4..+4 semitones (press active pad or
    SHIFT + pad to reset), with LED feedback and matching pad labels on screen.
  - **BEAT FX CH SELECT MASTER** (`0x94 0x14`) and 14-bit **LEVEL/DEPTH** (`0x02`+`0x22`),
    deduplicated across channels 5 and 6.
- **Settings & MIDI diagnostics:** discrete curve selectors in `SETTINGS → Mixage`,
  live **Contrôleur DDJ-FLX4 (diagnostic)** panel showing connection state, last decoded
  or unmapped MIDI message, and raw tempo fader code; double-tap the pitch `%` label to
  reset tempo and key shift.

## 0.10.0

### Added

- **Automatic Bluetooth offset calibration** (AUDIO → Calibrer avec le micro…): the engine
  mixes 3 short 2.5 kHz tone bursts (1 s apart) into the master without recording them;
  `BluetoothCalibration` records the phone microphone for 3.6 s and
  `BluetoothCalibrator.estimateOffsetMs` finds each burst arrival with a Goertzel detector,
  subtracts the delay Android reports and sets the slider (0–600 ms) to the median. Manual
  slider kept as fallback. RECORD_AUDIO permission asked only on tap.
- **Key Shift**: `Deck.keyShift` (-12..+12 semitones, UI -6..+6 on long-press KEY). The WSOLA
  grains read at `ratio * 2^(shift/12)` while the cursor keeps the tempo, so the key changes
  without changing speed; shown in the header and next to the pitch; reset on load.
- **Smart Fader and curves** (SETTINGS → Mixage): `AudioEngine.smartFader` swaps the bass
  with the crossfader through a 140 Hz split per deck (`Deck.bassScale`); `channelCurve`
  (0 smooth v², 1 linear, 2 sharp v³) and `crossfaderCurve` (0 equal power, 1 sharp cut,
  2 linear) in `MixerMath`; persisted.
- **Harmonic match** (`MATCH` in the library): `MusicalKeys.harmonic` (same key, ±1 Camelot
  step, relative major/minor) and `MusicalKeys.tempoMatch` (±6 %, half or double) filter the
  list against the master deck's key and tempo.
- **Manual grid anchor and tempo fit** (long-press a loaded track): `Deck.anchorGridHere()`
  moves beat 1 to the playhead; `Deck.fitGridToHere()` refits the BPM from beat 1 to a later
  beat and saves it in the analysis cache.

### Changed

- **Release workflow**: a manual run on `main` reads `versionName` from `app/build.gradle`
  and creates the `v<version>` tag if missing before building and publishing, so one click
  publishes the in-app update.

## 0.9.0

### Added

- **Bluetooth offset (AUDIO settings):** a 0-600 ms slider that draws the waveforms and TAP
  ahead by the speaker's delay (codec, radio, speaker processing), so the beat on screen lines
  up with the sound heard. It applies only on a Bluetooth output, is saved across launches and
  is added to the delay Android reports. Start around 200 ms and adjust by ear.

### Fixed

- **Beat sync: touching one deck no longer drags the other.** With SYNC on, touching the sync
  master (play/pause, cue, seek, hot cue, beat jump, memory cue, jog, scratch, nudge) hands the
  master role to the deck that keeps playing, as on Pioneer players: the playing deck folds its
  sync factor into its own tempo and plays free without moving, and the touched deck follows it,
  keeping the DJ's manual kick offset. Before, the synced deck chased the master's hand and
  jumped or bent out of its beat. Also fixed in the reverse direction: touching the other deck
  gives the reference back the same way.
- **Bluetooth latency (Pixel 9a + Sony speaker):** the Bluetooth AAudio stream now uses the
  link's own sample rate with a single open stream (no resampling mixer, no second stream
  sharing the link), requests `USAGE_GAME` low-latency mode first, and keeps the smallest
  buffer the Bluetooth HAL accepts. The adaptive buffer no longer shrinks back below a size
  that underran, so it cannot glitch and re-grow every calm period. Explicit 44.1/48 kHz
  rates are a last resort only.
- **Tempo fader direction:** pulling the FLX4 tempo fader up now speeds the track up, and
  lowering it slows the track down (`rate = value / 8192 − 1`). The same goes for the on-screen
  fader and the takeover arrow.

## 0.8.6

### Fixed

- **Silence on the Pixel 9a speaker with no controller:** native AAudio's exclusive DIRECT stream
  could open and stay silent on the phone's built-in output. AAudio is now reserved for explicitly
  selected USB and Bluetooth outputs; "Phone default" and built-in speakers use the stable
  AudioTrack path again. Controller and Bluetooth latency are unchanged.

## 0.8.5

- Multi-band techno/house beat grid engine (`|grid6` cache key): replaced the single leaky 120 Hz 1-pole low-pass with twin 2nd-order Butterworth filters (`125 Hz` sub-kick and `360 Hz` kick punch, yielding a `125–360 Hz` beater/sweep band that rejects offbeat hi-hats, rides, and `> 1 kHz` pre-shifted claps while distinguishing kick attacks from sustained offbeat basslines).
- Drift-free tempo & progressive comb search: scale-invariant log-flux (`envelope`), 8-candidate ACF folding with half/double kick-pulse disambiguation (preventing `140–155 BPM` techno tracks from halving to `70–77 BPM`), progressive-horizon comb fitting (`fitPeriod`) so long tracks never alias narrow peaks, and core + full-track fine ~1 ms triangular sweeps down to a `±2 ms` kernel (`refineFinePeriod`).
- Sub-millisecond kick-crest anchoring: causal diode peak-hold envelopes eliminate `50–120 Hz` zero-crossing ripples, linear amplitude flux prevents offbeat silence-to-bass ratio distortion, and `anchorFineTransient` locks cleanly onto the `30%` steep rising edge climbing into the kick punch crest.
- Persistent DJ jog/scratch phase offset on synced decks: nudging the outer jog ring (`bend`), `SHIFT + jog`, touch pitch bend, or scratching/dragging the waveform while synced (`syncPhaseOffset`) holds the DJ's kick alignment across tempo changes, cues, and loops instead of snapping back on release; fine paused jog cues within `±0.20` beats launch at that offset too, while a fresh `SYNC` press or `TAP` resets beat-to-beat lock.
- Dynamic live-tracked quantized `PLAY` wait (`syncLaunchWaiting`), whole-track peak-rise `alignGridToKick()` scan (immune to intro-only offbeat bass), `previewConfidence >= 1.45` octave-lock guard in `TrackAnalyzer`, and protection of manual `TAP` grids (`gridTapped`) against late background analysis callbacks.

## 0.8.4

- Sub-millisecond kick-precision beat grid: `BpmAnalyzer` now tracks ~1 ms fine-resolution full-band and kick-band onsets (`|grid5` cache key), sweeps to refine tempo against multi-minute drift, and locks the beat anchor onto the initial 20% rising transient edge preceding the sub-bass swell.
- Fixed MediaCodec container/encoder initial PTS offset in `AudioSource` (`sequentialFrame` + `basePtsUs`) so `PcmRing` matches `TrackBuffer` and `BpmAnalyzer` frame-for-frame on MP3/AAC files.
- Lower Bluetooth and phone speaker/wired latency: profile-aware native AAudio probing (`PROFILE_DIRECT`, `PROFILE_USB`, `PROFILE_BLUETOOTH`) uses MMAP/HAL unspecified native rate, Android 13+ BT Low-Latency `USAGE_GAME`, 1-burst initial sizing on BT and low-latency direct outputs, and callback-8 early buffer shrinking.
- More responsive jog wheel (`JOG_BEND_TAU = 0.045`, `JOG_BEND_PER_TICK = 0.048`, `JOG_BEND_MAX = 0.65`) and UI-only MIDI LED/toast dispatch (`onMainUi`) that never stalls `direct{}` jog or cue events.
- Tightened quantized sync launch immediate tolerance to `0.006` beats (~3 ms at 120 BPM) to eliminate post-beat double-kick flams.

## 0.8.3

- Native AAudio low-latency output (`libaaudio.so` + `SCHED_FIFO` callback) bypassing Java `AudioTrack` ~60 ms USB buffering on Android 8.1+ (including Pixel 9a + DDJ-FLX4), with API 34+ USB `USAGE_MEDIA` mixer attribute probing and zero-regression `AudioTrack` fallback.
- Rekordbox-accurate Quantize + Beat Sync: paused synced launch waits sample-accurately for the master beat without chopping Beat 1's kick attack, `BpmAnalyzer.anchor()` targets the leading kick transient (`|grid4` re-analysis), live `SYNC` aligns via shortest phase path without double jumps, and FLX4 `SYNC`/`MASTER` buttons dispatch directly on the MIDI thread.

## 0.8.2

Kick-precise beat sync: the first kick drops exactly on the master's beat, as on rekordbox.

### Fixed

- **First-kick skip removed:** `beatShift` no longer adds a whole beat when the shift would go
  before the track start; it clamps to position zero instead, so the first kick is never skipped.
- **Cross-track grid corruption removed:** `phaseLockToKick` has been removed. It cross-correlated
  waveforms of *different* tracks and produced random grid offsets; `alignGridToKick` (which works
  within each track's own waveform) is kept.
- **Smooth phase tracking:** the render loop now uses proportional pitch bend (±2 %, gain 1.5×)
  instead of hard cursor jumps every block. Small crossfade jumps only fire for shifts ≥ 64 frames.
  The `quantize → 0.0` deadband that forced a hard seek every block is removed.
- **Quantized first-kick launch:** pressing PLAY or CUE on a synced deck near the master's kick
  (phase ≥ 0.92 or ≤ 0.08) lets the deck start from its transient instead of jumping half a beat.
- **SYNC on a playing deck aligns immediately:** `engageSync` now calls `alignToMasterPhase` when
  the deck is already playing, not only when the master is stopped.

## 0.8.1

Three gaps reported on real sets: a parked master, the click at the press, and a loop losing phase.

### Fixed

- **Parked master:** `engageSync` now aligns the follower once to the master's standing grid phase.
  `render` still only holds phase while the master plays, so a static deck cannot snap the follower
  every block.
- **Sync click:** the alignment and its initial snap use a 512-frame crossfade (about 12 ms) instead
  of the 128-frame one used for cue jumps and loop seams.
- **Grid correction with a loop:** moving a grid (half-beat kick correction or waveform phase lock)
  now moves its grid-derived IN/OUT points too. Without this, each loop wrap put the playhead back
  on the old phase and undid the lock, heard as a half-beat offset.

## 0.8.0

Kick-accurate beat sync: the last milliseconds are taken from the music, not from the grid rounding.

### Added

- **Waveform phase lock:** at SYNC the attack of the low band of both decks is cross-correlated
  around the playheads. The resulting offset (capped at a quarter beat, and only applied when the
  correlation has a clear peak) moves the follower's grid, so the kick the DJ hears is the kick the
  phase lock holds. Corrections that the analyser placed half a beat off are still handled.

## 0.7.9

Responsiveness and latency without giving up dropout safety.

### Changed

- **64-frame render blocks** (was 128), with the same total buffer capacity and the same two-burst
  USB / 256-frame other-output starting sizes: a jog, CUE or PLAY order reaches the audio up to
  1.4 ms sooner.
- **Buffer recovery on air:** after an underrun the buffer no longer stays inflated until the deck
  stops. It gives one block back after 30 s clean while playing (10 s between tracks), and an
  underrun immediately restores the previous size and pins it as a floor, so a size that glitches
  is never tried again.

### Fixed

- **Fast path on 16-bit-only outputs:** the USB mixer is asked for the music rate in float, then
  retried in PCM 16-bit when only that encoding gets Android's low-latency path (see 0.7.8).

## 0.7.8

Precise jog cueing: the playhead lands where the hand stops, and SHIFT + jog is a real search.

### Fixed

- **Scratch release:** the remaining smoothed travel is applied when the platter is released, so
  the playhead lands exactly where the hand stopped instead of 1 to 4 ms behind it (enough to miss
  a kick). The release is crossfaded while playing.
- **First jog tick:** a platter tick starts the scratch itself. A touch note that arrives after
  the first tick no longer turns that movement into a pitch bend or loses it.
- **Vinyl mode:** the app forces vinyl mode ON on both decks at connect (`0x17`), so the platter
  sends scratch (CC `0x22`) and not bend (CC `0x23`) after another app left it in CDJ mode.
- **SHIFT + jog:** was 0.2 s per tick (one turn searched 144 s); now 20 ms per tick when paused,
  and a fast temporary pitch bend while playing instead of a series of jumps.
- **Jog bend:** the 0.7.6 block-size change had silently halved the nudge per tick; the decay is
  now a time constant, restoring the 256-frame strength at 128 frames and at any output rate.
- **Scratch filter:** gains are time constants too, so the feel no longer changes with the block
  size or output rate.

### Added

- **Mixer state at startup:** knob, channel fader, crossfader and tempo fader positions are saved
  when the app leaves and restored at launch, so the screen opens where the controller was even
  before MIDI answers. The FLX4's first position report after a connection is adopted as the
  physical position, tempo faders included; later moves keep the soft takeover, and a playing deck
  is not restarted at a new speed by a reconnection.

### Fixed

- **SYNC with an active loop:** a settled loop no longer blocks phase alignment. Its grid points
  stay on the master's beat — the first kick of the loop lands on the master's kick and stays there
  across wraps. Holding a loop point with the jog still keeps the deck in the DJ's hands.
- **Countertime:** the analyser can place a grid on a hat instead of the kick. At SYNC both decks'
  grids are compared with the low band of their waveform and moved half a beat when the drum is on
  the other half; with Q on, an offbeat loop is snapped to whole beats at the same time.
- **Latency:** when a USB output only grants the fast mixer to 16-bit streams, retry the stream in
  PCM 16-bit rather than losing ~60 ms to Android's normal mixer. Float stays the first choice.

## 0.7.7

Library browse cursor fix and a first, tighter `SYNC` + quantize pass.

### Fixed

- **Library browse:** the controller selection no longer jumps back to the top when the library
  auto-refreshes (periodic scan, tag/key analysis, folder refresh). The cursor stays on the same
  track (matched by URI), rows have stable IDs, and the browse knob uses `setSelection` before
  `smoothScrollToPosition` so the highlighted row is always visible. Changing folder still starts
  at the first track.

### Changed

- **SYNC + Q:** when quantize is on, `SYNC` first snaps the deck onto its own beat, then locks
  phase to the master; the 2 % soft-correction deadband is removed so the deck lands on the
  kick instead of easing into it. More sync work to follow.

## 0.7.6

Lower block granularity **without** reverting dropout safety.

### Changed

- **128-frame blocks** (2.7 ms at 48 kHz) instead of 256, **keeping two-burst start on USB** (unlike dropout-prone 0.7.4).
- `MAX_BUFFER_BLOCKS=12` on 128 keeps same total underrun safety margin as 256 x 6.
- Periodic library scans no-op when folder contents are unchanged: no restarting tag/key analysis, less CPU stealing.

## 0.7.5

Stable audio under load, vivid loops, colour settings, and rekordbox-style loop LEDs.

### Fixed

- **Dropouts:** revert 0.7.4's aggressive audio shrink (128-frame blocks + one-burst start) back to
  stable 256-frame blocks and two-burst start on USB / two blocks elsewhere; growth/shrink safeguards stay.
- **CPU / dropouts:** do not compute the headphones cue bus when no headphones output exists;
  library folder scans run on a `MIN_PRIORITY` worker instead of the general pool; screen-rate callbacks
  stay removed while paused; `scanWorker` shuts down.
- **Controller LEDs:** an active loop now blinks **IN** and **OUT**, as rekordbox on the official app.
- **Library auto-refresh:** register `ContentObserver`s on shared audio + added SAF trees; debounce callbacks;
  poll while library is open (1.5 s) for providers without callbacks; `.pending` download files are ignored
  until complete; no app switch needed. `scanWorker` already min-priority.
- **Beat sync:** `SYNC` clears held `nudge` and `jogBend` before locking; `releaseSync` clears both;
  `setGrid` is synchronized. Existing rekordbox-style tempo octave + phase lock retained.

### Changed

- **Waveform loops:** loop region in a vivid `WaveColors.LOOP` (`#FFF000` default) with thicker, brighter
  edges on scrolling waveforms and overview; active loops more opaque.
- **Settings → Couleurs waveform:** `#RRGGBB` / `#AARRGGBB` fields for loop, bass, mids, highs; persisted.

## 0.7.4

Lower app-side audio latency and a persistent settings menu.

### Changed

- The mixer runs on 128-frame blocks instead of 256 (2.7 ms at 48 kHz, 2.9 ms
  at 44.1 kHz per block).
- USB output starts on one burst of buffer instead of two; non-USB outputs
  start on one block instead of two. Underrun growth and shrink-back safeguards
  stay, with the same total maximum buffered time.
- `MAX_BUFFER_BLOCKS` is 12 on a 128-frame block, keeping the previous
  worst-case capacity.

### Added

- **SETTINGS** menu, persisted:
  - disable vertical/upright mode and lock landscape across app switches;
  - waveform size and zoom;
  - keep screen on;
  - deck / mixer panel folding;
  - audio output shortcut and headphones-over-2-channels;
  - choose the recording folder for REC WAV files with Android's document
    picker, persisted, or reset to `Music/FLX4 Pocket`.
- Recording can write to any writable folder chosen through Android's SAF tree
  picker, not only `Music/FLX4 Pocket`.

## 0.7.3

Fixes for what a review of 0.7.1 and 0.7.2 found.

### Added

- The status line counts the output's dropouts since it was opened
  (`3 dropouts`), next to `fast` and the ms: what to report when the sound
  clicks or lags.

### Fixed

- The output buffer only steps back down while no deck plays, and never below
  the size it started on: a size that proves too small again fails in silence,
  not on air. (0.7.1 could cause a second dropout mid-track, and after a bad
  stretch step under its starting size.)
- Outputs other than USB start on two blocks of buffer again, as in 0.7.0.
- With KEY on, nudges keep the key again, as in 0.7.0 (0.7.2 bent the pitch).
- Controller presses act in the order they were made: PLAY, CUE, the pads and
  the jogs wait their turn when an earlier press (SYNC, LOAD, LOOP IN, the
  TEMPO fader) has not been handled yet.
- "Phone default" on a Bluetooth device that refuses its own stream falls back
  to the default routing instead of going silent.

## 0.7.2

The last of the small latency gains, and Bluetooth's low-latency mode.

### Changed

- Controller input is decoded on the MIDI thread at audio priority: knobs,
  faders, jogs, CUE, PLAY and the pads reach the decks without passing
  through the screen's thread, so loading a track or browsing the library no
  longer delays them. The LEDs and the screen still answer at once.
- The output starts on two of the USB output's bursts instead of two blocks,
  about 1 ms less at 44.1 kHz.
- On Android 12+ the mixer tells the CPU governor how long its blocks take
  (ADPF), so the clock goes up before a heavy block runs late.
- On Android 13+ the waveforms are drawn ahead by the time a frame takes to
  reach the screen (17 ms at 120 Hz), so the beat under the playhead is the
  one being heard.
- Pad rolls start on the grid, like beat loops: a press that reaches the deck
  a little late still repeats from the beat.
- With KEY on, a jog nudge is heard at once, as a short pitch bend while it
  lasts, instead of only after some 11 ms of offset.

### Added

- Bluetooth: the app asks the link for its low-latency mode (Android 14+;
  LE Audio and some A2DP headsets have one) and turns spatial audio off for
  its stream. Wired outputs are unchanged. "Phone default" on a Bluetooth
  device now selects it outright, so it dropping out pauses the decks instead
  of moving the set to the phone speaker.

## 0.7.1

Less delay between the FLX4 and the sound.

### Fixed

- Audio latency on the FLX4: when Android refuses the four-channel stream its
  low-latency path but gives it to a stereo one (the Pixel 9 family, which
  never delivers channels 3-4 anyway), the app now plays stereo on the fast
  path, some 60 ms sooner, instead of the slow four-channel stream. The status
  line then reads `stereo` and `fast`; the FLX4's headphones need its MONO
  switch and "Headphones over 2 channels", as before.
- The output buffer gives back the room an underrun took after 10 s without
  another one. A single stall, such as the first PLAY after launch, used to
  add up to 23 ms for the rest of the set. A track Android re-creates no
  longer stays on its whole buffer.
- Controller messages no longer wait up to a screen frame (8 to 17 ms) behind
  a pending redraw: they reach the decks at once, with less jitter.
- Jog nudges land sooner and stop when the hand stops: half the shift within
  20 ms instead of 35, no 150 ms coast.
- Holding CUE and pressing PLAY keeps the deck playing once CUE is released,
  as on CDJs; it used to stop it.
- A synced deck nudged slightly off the beat is back on it within about a
  second, not ten.
- With KEY on, hot cues, beat jumps, loops and sync land exactly on their
  target instead of up to 12 ms off; the keylock costs the mixer less.
- The screen answers the controller on its next frame: a paused deck's
  waveform follows the jog, and the deck buttons change at once.
- The pad LEDs follow the pad mode the FLX4 is in, also after the app
  restarts.

## 0.7.0

Track keys and tags in the library, and SYNC that follows the other deck
whether it plays or not.

### Added

- Track key: each analysed track shows its key in Camelot notation (`8A` for
  A minor, `11B` for B major) beside its tempo in the list, and on the deck
  next to its title. The key is estimated from the track's pitch content
  (chroma against the Krumhansl-Kessler profiles), in the background while the
  library is read; the analysis pauses while a deck plays, and it is kept per
  track. Check it against rekordbox or your ear: it is an estimate.
- Track tags: the list shows each track's title, artist, album and codec from
  the file. The format line (sample rate, channels, bitrate, for example
  `MP3 · 44.1 kHz · stereo · 320 kbps`) is read from the file and kept per track.
- SEARCH matches a track's artist, album and genre, not only its file name.

### Changed

- SYNC follows the other deck, playing or stopped, so the pair can be armed in
  either start order. The SYNC button lights on the synced deck at once, and
  on the master while the other deck follows it, as on rekordbox; a long press
  still makes that deck the master by hand. The "nothing to sync to" refusal
  is gone.

### Fixed

- Pressing SYNC on the deck on air no longer leaves it as master with its SYNC
  LED off: SYNC now engages sync on the pressed deck and makes the other deck
  master, so the LED lights and the pair stays in time.
- Audio output: the output buffer no longer starts oversized, and the app falls
  back when a forced 44.1 kHz USB mixer does not get Android's fast path, instead
  of keeping a resampled, high-latency stream. Check the status line for `fast`
  and the reported ms.

## 0.6.3

SYNC keeps a deck on the master's beat by itself, as rekordbox does, whichever
deck is started first; a loop or a jog in the DJ's hands is left alone.

### Changed

- A synced deck is locked to the master's grid instead of keeping the place it
  happened to play at: SYNC pressed on a stopped deck lands on the beat at
  PLAY, a deck started before the master lands on the beat when the master
  starts, and a seek, a hot cue or a grid analysed again is followed. Up to
  2 % of a beat the ±0.4 % tempo correction holds the phase without moving the
  playhead; past that the deck lands on the beat in its next block, crossfaded
  like any jump. A jog, a scratch, a loop or a beat roll keeps its own place,
  and the beat comes back once it is released.
- SYNC can be armed on the deck on air: it holds the tempo and the other deck
  follows it, playing or not, so the pair can be started in either order. The
  button is lit on both decks while one follows the other, and the "nothing to
  sync to" refusal is gone.
- A deck the DJ synced is not taken by the master handover when the master
  stops: it keeps following the master the DJ picked.

### Fixed

- SYNC did not put a deck on the beat when it was started before the master,
  or when the two decks were armed in the other order: the follower then slid
  into phase over minutes, if at all.

## 0.6.2
SYNC lands on the beat when a deck starts, an 80 BPM track is read as 80, and
a track deleted from the phone leaves the library.

### Changed

- A synced deck lands on the master's beat at PLAY, as rekordbox does, so the
  second SYNC press a DJ had to make is gone. SYNC pressed while both decks
  play still lands it at once; after that, a cue or a jump keeps its place
  against the beat as in 0.6.1.
- Beat grid: one octave of 70 to 180 BPM instead of 89.5 to 179, the four
  strongest autocorrelation peaks instead of the shortest, and a comb search
  over the whole track to settle the octave: an 80 BPM track reads 80 and
  syncs to a 160 BPM master at its own speed. The phase is measured on the
  kick band (below 120 Hz) alone, so an offbeat hat no longer pulls the grid.
- The final grid keeps the octave of the one-minute preview, so a grid can no
  longer slide to half or double tempo while the track plays.
- **Halve the BPM** and **Double the BPM** in the track menu fix a wrong
  octave by hand, tab and playing deck included.
- Grids are cached under a new key: tracks analysed by an earlier version are
  analysed again the next time they are loaded, and show their old grid until
  then.

### Fixed

- A track deleted from the phone no longer stays in the library: the library
  is rescanned when the app comes back to the front, and a long press offers
  **Remove from the library** for any track (the file stays).

## 0.6.1

SYNC leaves the start to the DJ, the level meters read as on the FLX4, and the
FLX4's headphones work on phones that only send it two channels.

### Changed

- SYNC no longer moves a deck by itself. A synced deck that is started, cued
  or jumped (PLAY, CUE, hot cue, memory cue, search, beat jump) plays from
  where it was put; sync keeps the master's tempo and holds that place against
  the beat, also when TAP or the analysis changes either deck's grid. Only
  SYNC pressed while both decks play lands it on the master's beat. (0.6.0
  moved a synced deck onto the master's beat at every start and jump.)
- Channel level meters, on screen and on the FLX4, read before the channel
  fader and the crossfader, as the FLX4's own indicators do: a deck closed on
  the crossfader still shows its level while it is cued. They read both
  channels (only the left was read).
- Meters in decibels, falling at 24 dB a second (it was about 160: between
  two updates of the FLX4's LEDs a peak had already dropped 8 dB, so TRIM had
  to be pushed). On the FLX4 the five LEDs light from -24, -12, -6, -3 and
  0 dBFS, after Pioneer's MIDI message list: a track at TRIM centre lights
  orange on its loudest parts, as the manual asks. On screen, 3 dB a segment,
  amber from -6 dBFS, red at 0.
- The master meter reads before the limiter: red shows it at work.
- **Headphones over 2 channels** (AUDIO, formerly Split cue) now takes over a
  four-channel output and reopens it at once (it was ignored on the FLX4).
  With the FLX4's rear Android MONO/STEREO switch on MONO, master and
  headphones come out each in mono, over the two channels that phones such as
  the Pixel 9 family deliver; they leave the four-channel headphones silent
  (a known Android bug). It starts unticked: the Split cue box of earlier
  versions, which did nothing on the FLX4 and may have been left ticked, is
  not carried over, or it would now send the cue to a speaker.

### Fixed

- Meters falling towards zero went through denormal floats, slow on some
  processors.

## 0.6.0

Sync and loops as rekordbox plays them, a beat grid that holds for a whole
track, less delay between the FLX4 and the sound, the set recorded to WAV, and
a bigger screen that also works upright.

### Added

- **REC** (bar under the waveforms) records the mix to a 24-bit WAV file in
  `Music/FLX4 Pocket`: the master output as it is sent out, at the output's
  own rate, with no lossy step. The button shows the elapsed time; the file
  stays valid if the app is killed, and continues in a second file past 4 GB.
- **Upright view.** Turn the phone and the same screen restacks, without
  restarting anything: the panels in a column, each the full width, the
  status line on its own row, the library with its folders above its tracks.
  Each orientation remembers its own folded panels and waveform height;
  upright, the mixer starts folded. Either way up, also on its side.
- The loop length shows on the 4 BEAT / EXIT button (4, then the size and
  EXIT while a loop plays), so halving and doubling are no longer blind.
- The status line ends with the output's rate, `fast` when Android granted its
  low-latency path, and the delay it reports.

### Changed

- **Bigger.** Larger text and taller buttons throughout; each deck's tempo is
  a solid block in the deck's colour at the top left of its waveform, with the
  deck letter (they used to sit small at the top right, in the screen's
  corner); the remaining time and the MASTER mark have a dark backing; the
  track list has a tempo column.
- **Nothing under the corners.** From Android 12 the screen reads the shape of
  the display and keeps clear of the camera and, along its long sides, of the
  rounded corners.
- **Beat grid.** The analysis finds the tempo to a few thousandths of a BPM
  (it was 0.01 to 0.05 off, which is up to 115 ms after five minutes), from
  the whole track instead of its first twelve seconds, so a long intro no
  longer spoils it, and 174 BPM is no longer read as 87. Tempos read between
  89.5 and 179 BPM. A first grid shows after a minute of the track is decoded,
  the final one a few seconds later. Tracks analysed by an earlier version are
  analysed again the first time they are loaded.
- **Beat sync, as in rekordbox.** A synced deck lands on the master's beat
  when it starts and after a hot cue, a memory cue or a search (it used to be
  aligned only at the moment SYNC was pressed, then crept back over up to a
  minute); a paused deck stays on its cue point. A jog nudge on a synced deck
  is kept. SYNC off, or SYNC pressed on the other deck, keeps the tempo the
  deck plays at (it jumped back to the fader's), widening the tempo range if
  the fader could not reach it, as rekordbox switches to WIDE. 87 against 174 BPM syncs at
  the same speed instead of doubling it. A master deck that stops hands the
  role to the deck still playing, so the deck on air never follows a track
  being loaded, cued or started under it. SYNC on the deck on air while the
  other is stopped is refused. A synced deck ignores the FLX4 tempo fader, as
  Pioneer players do.
- **Less delay.** The output is opened at its own rate, which is what lets
  Android give it its low-latency path; on Android 14 and later the FLX4's
  sound card is asked to run at 44.1 kHz, so tracks reach it without being
  resampled. Expected with the FLX4: 20 to 35 ms instead of 70 to 100 ms (see
  `docs/ANDROID-LIMITS.md`). While scratching, the sound no longer trails a
  steady hand by 10 ms. The waveforms show what is heard, not what is being
  mixed.
- **Sound.** Audio read between two samples (another speed, an output at
  another rate, after a jump or in a loop) goes through a windowed sinc: flat
  to 17 kHz, where the cubic read lost 1.7 dB at 15 kHz. With KEY, on an
  output at the track's rate, the samples are played as they are.
- With quantize, a hot cue played on a running deck lands as far into the beat
  as the deck was, so the rhythm goes on (rekordbox's quantize).
- CUE/LOOP CALL ◄ ► with no loop playing jump to the memory cue and wait
  there, as in rekordbox (the deck used to play on).
- BEAT JUMP during a loop moves the loop with the deck (rekordbox's loop
  move).
- SHIFT + headphones CUE on the FLX4 taps the tempo, as in rekordbox (it
  toggled quantize, which stays on the Q button). TAP keeps the analysed tempo
  when the taps agree with it, or with its half or double, and only moves the
  grid half a beat if the taps fall between its beats.
- The app no longer restarts, stopping the music, when the dark theme
  switches, the font size changes or a keyboard is plugged in.
- Waveforms are redrawn at full rate only while they move; a still deck costs
  a fraction of what it did.

### Fixed

- In BEAT LOOP pad mode the pad of the current loop length almost never lit,
  on screen and on the FLX4 (the length was compared exactly).
- A 4 BEAT loop asked for at the very start of a track could be up to half a
  beat short.
- A hot cue or a search past the end of a playing loop fell back into the
  loop: it now leaves it.
- A deck synced to deck A ran 5.8 ms ahead when it was deck B.
- Tapping the tempo with taps in the same millisecond could hang the app.
- With KEY, a jump to the very start of a track (SHIFT + CUE, a hot cue at
  0:00) could leave the deck silent until pause and play.
- CUE, IN or a new hot cue set before the first beat of a track got a time
  before 0:00: CUE stopped previewing and OUT was ignored. They now land on
  the first beat.
- A fault in the audio thread stopped the app: it now stops the sound and says
  so; AUDIO restarts the output.

### Documentation

- `docs/ANDROID-LIMITS.md`: powering the FLX4 from the phone's USB-C port,
  what the delay is made of, the limits of the beat grid, the recording.
- `docs/TESTING.md`: the hardware checklist for all of the above.

## 0.5.0

A library you can fill and browse from the phone and from the FLX4.

### Added

- **+ FOLDER** adds a music folder with its subfolders, as many as you like
  (it used to replace the one folder); **+ TRACKS** adds single audio files,
  several at once, shown under "Added tracks".
- A folder column next to the track list: every folder as a tree with its
  track count; a folder shows its tracks and those of its subfolders, and the
  search works inside it.
- Long-press a top folder or an added track to take it out of the library,
  after a confirmation; the files stay on the phone.
- With nothing added yet, the track list explains how to add music.
- Playlists: + PLAYLIST creates one, a long-press on a track adds it (or
  removes it from the playlist shown); they keep their order, show in the
  folder column and are browsed like folders. Long-press deletes one.
- BPM ↑ sorts the tracks by tempo (unanalysed ones last).
- Memory cues, mapped as in rekordbox: SHIFT + CUE/LOOP CALL ► saves the cue
  point or the loop playing, CUE/LOOP CALL ◄ ► call them in track order (a
  memory loop plays), SHIFT + ◄ deletes the one called. Red marks on the
  waveform and the overview; saved with the track. On screen, ½ / 2× call
  them when no loop plays.
- Instant doubles: LOAD pressed twice loads the other deck's track at the
  same place, speed and keylock, playing if it plays, and realigns once the
  audio is decoded.
- SHIFT + LOAD 1 opens the library sorted by BPM on the master deck's tempo;
  SHIFT + LOAD 2 opens and closes it (rekordbox for Android).
- Drag the bar under the waveforms to resize them against the panels; kept.

### Changed

- FLX4 browser as in rekordbox: BROWSE press moves the cursor between the
  folders and the tracks, BROWSE turn moves in the one that has it; SHIFT +
  BROWSE press opens and closes the library (BROWSE press used to).
- The folder from 0.4 and earlier becomes the first folder of the library.
- SHIFT + CUE/LOOP CALL ◄ ► no longer jump 16 beats: they delete and save
  memory cues, as in rekordbox. Beat jumps stay on the BEAT JUMP pads.

### Fixed

- With KEY, a loop kept playing past its end for up to 70 ms at each seam (a
  grain ran on) and clicked where a grain read across the end; the seam now
  starts a new grain at the loop start, crossfaded.

## 0.4.0

Waveforms first, loops that stay on the beat, and a shorter delay between a
move and the sound.

### Added

- DECK A, MIXER and DECK B, under the waveforms, fold their panel away; the
  others widen, and with all three folded the waveforms fill the screen. The
  library still opens where the panels were. The choice is remembered.
- Loop point adjust, as in rekordbox: IN or OUT during a loop selects that
  point (its LED and on-screen button blink) and the jog, or a drag on the
  waveform, moves it until the button is pressed again.
- The status line shows the output latency Android reports.

### Changed

- The bar above the waveforms is gone: its status, master meter, LIBRARY,
  AUDIO and version buttons moved to the bar under the waveforms, and the
  track information sits on the waveform without the dark band that hid it.
- FLX4 loop section mapped as in rekordbox: 4 BEAT/EXIT starts a 4-beat loop
  or exits the loop (it used to re-enter the last loop); SHIFT + 4 BEAT/EXIT
  turns the last loop back on (it used to exit and pause); holding IN no
  longer starts a 4-beat loop. The on-screen LOOP button became 4 BEAT / EXIT.
- Loops never leave the beat: OUT pressed a little late wraps back to the
  same place in the beat instead of the loop start; a 4-beat or beat loop
  pressed just before a beat starts on that beat; loops under a beat snap to
  the nearest step; halving under the playhead wraps in phase; turning a loop
  back on no longer jumps to its start.
- Latency: the audio buffer starts at two blocks (12 ms) and grows only after
  an underrun; it used to stay at twice Android's minimum. PLAY, IN, OUT,
  4 BEAT, halve / double, TAP and FX ON act when the finger lands, not when it
  lifts.
- The mixer shares the width with the decks instead of a fixed 300 dp, and
  the waveforms keep a third of the height on any screen.

### Fixed

- The loop seam clicked; it now crossfades over 3 ms, like jumps. A jump made
  at a loop end crossfades with what follows the loop instead of with itself.

### Documentation

- The FLX4 can run from the phone's USB-C port (bus power); its power port is
  optional (`docs/ANDROID-LIMITS.md`).

## 0.3.0

Faster loading, keylock, gap-free hot cues, background playback, a
better-behaved DDJ-FLX4 and a cleaner sound.

### Added

- KEY (keylock) per deck: the tempo changes, the pitch does not. WSOLA
  time-stretch read straight from the track at the playhead, so cues and hot
  cues stay instant. Scratching stays vinyl.
- The whole track is decoded into memory in the background (tracks up to
  15 min, about 10 MB a minute): within seconds of loading, hot cues, loops
  and jumps anywhere play without a gap. Jumps crossfade over 3 ms instead of
  clicking.
- Playback goes on with the screen off or another app in front (foreground
  service with a notification, stopped after ten idle minutes). Controller
  LEDs keep updating meanwhile.
- Load lock: a playing deck refuses a new track.
- FLX4 tempo fader soft takeover: after a sync, a touch change or a
  reconnection it only drives the tempo once it reaches the playing speed; an
  arrow next to the pitch shows which way to move it.
- Tap an empty deck, or press its PLAY, to open the library for that deck
  (the folder picker on first use); a tap on a track then loads it there.
- The library opens under the waveforms, which stay in sight with their
  remaining time. While it is open a finger on a waveform cannot grab a
  playing track.
- FLX4: the keep-alive from the Mixxx mapping is sent every 200 ms; the
  controller answers it with its fader and knob positions, so the app starts
  where the hardware is. Repeated positions are ignored, so they never undo a
  touch-screen change.
- FLX4: LOAD with the library closed opens it for that deck; LOAD then loads
  and closes it. The first browse click only opens the library. The jog ring
  plays its load animation on every load.

### Changed

- Master limiter instead of a clipping curve: loud overlaps are turned down,
  not distorted. Channel faders and the crossfader are ramped (no zipper
  noise or clicks on cuts).
- Pitched or non-44.1 kHz audio uses cubic interpolation (clearer highs).
- EQ range -26 / +6 dB, like a Pioneer mixer, instead of +/-24 dB.
- Notification sounds no longer duck the master.

### Fixed

- A synced deck now follows the master's tempo when it changes; before, it
  kept the tempo it had when SYNC was pressed and drifted.
- Once full, each deck's buffer shifted all 24 seconds of audio on every
  decoder write (about 300 MB/s) while the mixer waited; the buffer is now
  circular.

### Not verified

Still no phone or controller where this was built. The keep-alive and its
answer come from the Mixxx mapping; see `docs/TESTING.md`.

## 0.2.0

A rewrite of the screen and of most of the audio path.

### Fixed

- **No sound in 0.1.x.** The audio engine reset its own output during
  construction, so the mixer thread exited at once; and the track decoder ran
  unthrottled, overwriting the audio that was about to be played. Both are
  fixed, the second with a regression test.
- The FLX4 tempo fader was inverted and the browse knob scrolled backwards.
- 14-bit controls of deck 1 and deck 2 shared their LSB/MSB memory.
- Background update checks no longer show "No update found" toasts.

### Added

- Scrolling three-band waveforms with beat grid, loop, cue and hot-cue
  markers; drag to scratch, pinch to zoom; track overview with needle search.
- Touch mixer: knobs, faders, level meters, crossfader, pitch bend, CDJ cue.
- Pad modes Hot Cue, Beat Loop, Beat Jump, Pad FX 1 and Pad FX 2; slip loop
  roll; loop halve / double; hot cues saved per track.
- Beat FX (echo, low-cut echo, reverb, flanger, phaser, trans) on a deck or
  the master, Smart CFX, master limiter.
- FLX4: jog scratch / bend / search, Beat FX section, Smart CFX, master cue,
  master and headphone level, loop call buttons, pad FX pads, more LEDs and
  the channel level meters.
- USB audio: automatic routing to the controller, four-channel output
  (master 1-2, headphones 3-4) when Android exposes it.
- Library search and per-row load buttons; the app no longer requires USB
  host or MIDI support to install.
- Non-blocking in-app updater on a single button.
- Tests: MIDI address table, effects, waveform, deck behaviour, decoder
  throttling, and a Robolectric smoke test of the real screen.

### Removed

- The 32-band spectrum bars (replaced by the waveforms).

### Not verified

No phone or controller was available for this build. Controller power from
the phone and four-channel USB audio depend on the device; see
`docs/ANDROID-LIMITS.md` and the checklist in `docs/TESTING.md`.

## 0.1.2 — 2026-11-23

Standalone-first install: the in-app updater works on Pixel 9a again, play
works standalone, real-time spectra for both decks, bigger touch buttons,
in-app update checks every 30 minutes while the app is open.

- `PackageInstaller` result status is delivered through a mutable
  `PendingIntent` on Android 12+; the app used to report "No update found"
  on a Pixel 9a when the update had actually downloaded fine.
- PLAY button gives feedback when no track is loaded, and audio errors are
  shown in the status line.
- New `Spectrum` FFT/band-mapping DSP with unit tests; `Deck` publishes its
  real-time spectrum; `BeatBarView` shows it with a beat pulse.
- Bigger touch buttons and the version label now shows the installed build.
- `UpdateChecker.lastError` distinguishes "GitHub unreachable" from "No
  update found".
- Auto-update checks every 30 minutes while the app is open.

## 0.1.1 — 2026-11-23

In-app updater fix. This is the recommended first install.

- The `PackageInstaller` status `PendingIntent` is mutable on Android 12+, so
  the system can deliver `EXTRA_STATUS` and the install confirmation flow
  completes on a Pixel 9a.

## 0.1.0 — 2026-11-23

First public release.

- Two-deck Android mixer for the Pioneer DDJ-FLX4 using its exact USB MIDI map.
- Shared-clock audio engine with per-deck trim, 3-band EQ, filter, channel fader,
  equal-power crossfader and pre-fader cue bus.
- Beat sync with phase alignment and continuous drift correction.
- On-device BPM analysis, tap tempo, tempo-range cycling and a beat-phase bar.
- 8 hot cues per deck, beat loops (1/4–32 beats), beat jumps, manual loops and
  reloop.
- FLX4 LED feedback for transport, sync, channel cue and pads.
- SAF music library, no storage permission.
- Best-effort audio output selection (phone, wired, Bluetooth, USB).
- Split-cue mode (master left / cue right) for stereo splitter cables.
- In-app GitHub Releases updater with SHA-256, package, version and signature
  verification, plus Android's required confirmation.
- CI (tests + debug build) and a signed release workflow publishing the APK,
  checksum and `update.json`.
- Unit tests for DSP, ring buffer, beat math and BPM estimation.

Known limitations: Android does not provide a reliable FLX4 four-channel USB
audio path, the controller needs its own power supply, and keylock is not
implemented yet.

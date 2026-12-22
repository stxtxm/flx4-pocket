# FLX4 Pocket 0.11.0

## Fixed

- **DDJ-FLX4 tempo fader direction:** pushing the fader up now raises the pitch and
  pulling it down lowers it (fixing the inversion introduced in 0.9.0/0.10.0), with
  matching on-screen fader and takeover arrows plus a centre detent deadband at 0.0%.
  Toggle **Fader pitch façon Pioneer** in `SETTINGS → Mixage` to follow the hardware
  silkscreen (− top / + bottom).
- **14-bit MIDI spike fix:** MSB/LSB pairing now eliminates ±128-step jumps when crossing
  multiples of 128 on the tempo fader, EQs, filter, volume faders, crossfader and Beat FX depth.
- **Beat Sync track-change safety (no more sudden BPM jumps mid-set):**
  - Beat Sync is always disabled when loading/changing a track; if the deck on air was
    following, it is cleanly released at its exact playing BPM and becomes master.
  - Pausing the sync master frees the playing deck at its exact BPM instead of secretly
    arming sync on the stopped deck.
  - Late background BPM updates that disagree drastically (> 6%) disengage sync safely
    at the playing speed instead of jumping tempo.
- **Beat Sync first-kick lock:**
  - Launching a paused synced deck with Quantize snaps off silent lead-in straight onto
    the first kick/beat before waiting sample-accurately for the master's beat.
  - Stopped decks stay parked on their own beat instead of shifting onto a stopped master's
    lead-in.
  - Full-waveform guard prevents `alignGridToKick()` from flipping a valid kick grid on
    partial intro decodes, and prevents AB-BA deadlock on simultaneous SYNC presses.
- **MIDI reliability:** LED cache commits only after send succeeds, late `openDevice`
  callbacks are ignored after close, and `playAlong` (instant doubles) widens tempo range
  and copies key shift.

## Added

- **SHIFT + PLAY/PAUSE:** stutter / jump to cue point and play.
- **SMART FADER button (`0x96 0x01`) + mixer `S.F` button:** toggles Smart Fader bass
  swap with LED feedback.
- **KEY SHIFT pads (`SHIFT + SAMPLER`):** −4..+4 semitones with LED feedback and matching
  on-screen pads (tap active pad or SHIFT + pad to reset).
- **BEAT FX CH SELECT MASTER (`0x94 0x14`) & 14-bit LEVEL/DEPTH (`0x02`+`0x22`).**
- **Settings & MIDI diagnostics:** discrete fader/crossfader curve buttons, Pioneer tempo
  direction toggle, and a live **Contrôleur DDJ-FLX4 (diagnostic)** readout showing the
  last decoded/unmapped message and raw tempo code. Double-tap the `%` pitch readout to
  reset tempo and key shift.

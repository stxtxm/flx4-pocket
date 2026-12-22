# FLX4 Pocket 0.10.0

## Added

- **Automatic Bluetooth offset calibration.** In AUDIO, tap **Calibrer avec le micro…**:
  the app plays 3 short clicks through the Bluetooth speaker, listens with the phone
  microphone and sets the 0–600 ms offset by itself (it shows the measured value).
  Pause the decks and turn the speaker on first. The manual slider stays there when the
  room is too noisy.
- **Key Shift per deck.** Long-press **KEY** on a deck to pick a shift from -6 to +6
  semitones: the track changes key and keeps its tempo. The shift shows in the deck
  header and next to the pitch. It resets when a new track loads.
- **Smart Fader and fader curves** (SETTINGS → Mixage): Smart Fader swaps the bass with
  the crossfader so two kicks do not pile up in the middle; the channel faders and the
  crossfader can each use a smooth, linear or sharp curve.
- **Harmonic match in the library** (`MATCH`): shows only tracks in a compatible key
  (same key, one step around the Camelot wheel, or relative major/minor) and a tempo
  within 6 %, half or double of the master deck.
- **Beat grid tools** (long-press a track loaded on a deck): **Grille: beat 1 ici** moves
  beat 1 to the playhead; **Grille: caler le BPM sur ce playhead** refits the tempo
  between beat 1 and a later beat, for grids that locked to a hat or drifted.

## Changed

- **One-click release.** Running the Release workflow on `main` now reads the version
  from `app/build.gradle` and creates the `v<version>` tag itself when it is missing,
  then builds, tests and publishes the APK, its SHA-256 and `update.json`.
- The microphone permission is asked only when **Calibrer avec le micro…** is tapped.

## Not in this version

- Moving the audio engine into the background service (wallpaper / colour change).
- Sampler and the Keyboard / Key Shift pad modes on the FLX4.

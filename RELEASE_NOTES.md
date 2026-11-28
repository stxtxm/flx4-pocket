FLX4 Pocket 0.7.5

Stable audio under load, vivid loops, colour settings, rekordbox-style loop LEDs:

- Revert 0.7.4's aggressive one-burst/128-frame audio shrink to stable 256-frame blocks and two-burst start; underrun growth/shrink safeguards stay.
- Reduce audio-thread CPU: skip headphones cue computation when no headphones output exists.
- Library folder scans run on a min-priority worker; screen-rate callbacks stay removed while paused.
- Active loop blinks IN and OUT LEDs, as rekordbox on the official app.
- Library auto-refreshes downloads: ContentObserver + 1.5 s polling; `.pending` files ignored; no app switch.
- Beat sync clears held nudges before locking, and `setGrid` is synchronized.
- Loop regions are a vivid colour on scrolling waveforms and overview, with thicker brighter edges.
- Settings -> Couleurs waveform: persisted #RRGGBB / #AARRGGBB for loop, bass, mids, highs.

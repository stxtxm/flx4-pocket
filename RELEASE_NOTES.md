# FLX4 Pocket 0.11.2

## Fixed

- **Freeze during a long set (heard as a roll stuck at 1/16 or 1/32):** the
  real-time AAudio callback now only renders audio. All AAudio queries and the
  buffer resizing moved to a control thread (`flx4-aaudio-stats`) that polls the
  stream five times a second, and the per-block JNI stats call left the
  callback, so the audio thread can no longer wait on the HAL or on a lock.
- **Memory pressure in long sets:** the whole-track buffer is stored in small
  chunks allocated as decoding progresses, instead of one giant array per deck,
  and it is capped at a fifth of the heap per deck. No huge GC pause from the
  buffer allocation, and a deck that cannot buffer keeps streaming.
- **Track analysis no longer competes with the mixer:** one dedicated
  `track-analysis` thread at the lowest priority, with pre-sized onset arrays
  and no array copies when estimating.
- **PLAY starts at once:** a synced deck used to wait silently up to one beat
  for the master's beat. It now lands on it from silence and plays immediately,
  exactly like SHIFT + PLAY.
- **Beat Sync:** touching a deck (jog, cue, seek, play/pause) no longer hands the
  master role over and never disturbs the other deck. Stopping the master hands
  it to the deck that keeps playing, released at its exact BPM.
- **Stuck roll / pad FX:** a roll or pad FX ends when another pad is pressed or
  the deck is cued or paused, so a lost USB note-off cannot leave a short loop
  running.

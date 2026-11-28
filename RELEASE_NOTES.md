FLX4 Pocket 0.8.0

Beat sync now aligns the kicks you actually hear, not only the beat grids:

- On SYNC, the low-band attacks of both waveforms are cross-correlated around the two playheads.
  The few milliseconds the analyser missed are added to the grid, so the kick no longer needs a
  manual nudge after SYNC. A flat or noisy correlation is ignored, and the correction is capped at
  a quarter beat.
- Grids placed on a hi-hat by the analyser are still moved a half beat onto the drum, and Q snaps
  an offbeat loop to whole beats.
- A settled loop stays phase-locked to the master through its wraps; holding a loop point with the
  jog still suspends the lock.

Also in 0.7.9 :

- 64-frame render blocks, with the same buffer capacity and dropout margins: control orders reach
  the audio up to 1.4 ms sooner.
- The buffer gives back a block after a clean stretch even while playing, and never goes back down
  to a size that already caused a dropout.
- Packets are retried in PCM 16-bit when a USB output only grants Android's fast path to 16-bit.

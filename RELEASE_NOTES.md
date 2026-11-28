FLX4 Pocket 0.7.7

Library browse fix and a first, tighter SYNC + quantize pass:

- Library: the controller selection no longer jumps back to the top on auto-refresh; it stays on
  the same track (URI match), with stable row IDs and a visible highlighted row.
- Changing folder still starts on the first track.
- SYNC + Q: snaps the deck onto its own beat before locking to the master, and removes the 2 %
  soft-correction deadband so it lands on the kick.
- Audio buffering unchanged from 0.7.6 (128-frame blocks, dropout-safe two-burst start).

More beat-sync work is planned after this build is checked on hardware.

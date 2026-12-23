# FLX4 Pocket 0.11.3

## Fixed

- **Cue on the speakers instead of the headphones:** the split layout is no
  longer used on the phone's own speaker, and a new AUDIO option **Cue on the
  left channel** swaps master and cue for units that route the other way
  round. With two channels the FLX4 only sends the cue to its headphones with
  the rear switch on MONO; on STEREO both channels feed the master.
- **Stale BPM labels:** grids from older analysers are no longer used (a
  130 BPM track could still show 95). The track menu now has **Tempo ×4/3**
  and **×3/4** (95 → 127) and **Re-analyser cette piste**.
- **Freeze diagnostics:** the AUDIO menu shows the worst callback gap and the
  worst render time, so the next freeze tells whether it was a system stall or
  long app work.

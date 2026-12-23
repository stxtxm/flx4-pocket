# FLX4 Pocket 0.11.1

## Fixed

- **FLX4 pre-cue (headphones) on Android:** the app now reads the rear **Android
  MONO/STEREO** switch over MIDI (Note `0x6D`, channel 7). On **MONO** it
  automatically enables **Headphones over 2 channels** (split cue: master mono left,
  pre-cue mono right on the two channels phones deliver to the FLX4), so the track
  that is not on air can be heard in the headphones even with its fader down (pre-fader
  PFL), including on Pixel 9 family phones where USB channels 3-4 stay silent. STEREO
  turns split cue back off; unplugging undoes a split cue enabled by the switch. The
  switch state shows in the MIDI diagnostics and the manual AUDIO checkbox still works
  if the controller does not report its switch position on connect.
- **Beat Sync master role reliability:** master changes are now atomic with the
  touch counter (`AtomicLong`), so an audio-thread handover can no longer undo a SYNC
  press or a long-press MASTER and swap roles unexpectedly.
- **Beat Sync end of track:** when the master reaches the end of its track, the
  playing synced deck takes over as master and is released at the exact BPM it was
  playing instead of staying synced to a stopped deck with a frozen tempo.

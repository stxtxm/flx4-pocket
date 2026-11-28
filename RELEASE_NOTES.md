FLX4 Pocket 0.7.8

Precise jog cueing, closer to rekordbox/Serato:

- Releasing a scratch applies the remaining travel at once: the playhead lands where the hand
  stopped, not 1 to 4 ms behind it.
- The first platter tick starts the scratch itself, even if the touch note arrives late.
- Vinyl mode is forced ON at connect on both decks, so the top always sends scratch.
- SHIFT + jog searches 20 ms per tick when paused (was 200 ms), and is a fast temporary bend
  while playing instead of jumps.
- Jog bend keeps the pre-0.7.6 strength: the 0.7.6 smaller blocks had halved the nudge per tick.
- Scratch and bend gains are time-based, so block size and output rate no longer change the feel.

The mixer also opens on the controller's positions:

- Knobs, channel faders, crossfader and tempo faders are saved when the app leaves and restored
  at startup, before the FLX4 has answered.
- The FLX4's first position report after connecting is adopted as-is, tempo faders included, so
  the app and the hardware agree without moving anything.

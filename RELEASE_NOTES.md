FLX4 Pocket 0.7.6

Lower block granularity without reverting dropout safety:

- 128-frame blocks (2.7 ms at 48 kHz) instead of 256.
- Keep two-burst start on USB / two blocks elsewhere; do NOT reintroduce 0.7.4 one-burst dropouts.
- MAX_BUFFER_BLOCKS=12 on 128 keeps same total underrun safety margin.
- Underrun growth + shrink-back, min-priority scans, no headphones-cue work when no headphones output remain.
- Periodic library scans no-op when folder contents are unchanged.

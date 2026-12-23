# Android and DDJ-FLX4 limits

This document exists so nobody buys or plugs in hardware expecting something the
platform cannot deliver. The app is deliberately honest about the following.

## 1. Powering the FLX4 from the phone

Pioneer documents single-cable bus power (5 V, 500 mA) for a PC/Mac only. For
a phone or tablet its manual says to power the controller through its
**power** port: a USB adapter or power bank that delivers 9 V 3 A (24 V
maximum), a certified cable, no power-saving mode. If that supply is too weak,
IN and OUT flash on both decks and do not respond.

A phone can also power the FLX4 through the **device** port, but not
dependably. On a Pixel 9a a direct USB-C to USB-C cable lights it only some of
the time; through a USB hub it has lit every time (whether that hub had its
own power supply was not noted). A USB-C to USB-A adapter with a USB-A to
USB-C cable should behave like the hub, but has not been tried. A USB-A port
always carries 5 V; a USB-C port switches it on only after both ends have
agreed which one supplies power. Why that agreement sometimes fails between
this phone and the FLX4 is not established.

```text
Pixel 9a ──► USB hub (or C-to-A adapter) ──► FLX4 device port   (hub: lit every time; adapter: untried)
Pixel 9a ──────────── USB-C to USB-C ──────► FLX4 device port   (sometimes dark)
9 V 3 A adapter or power bank ─────────────► FLX4 power port    (Pioneer's setup)
```

If it stays dark on a direct cable: unlock the phone, use the cable supplied
with the FLX4, unplug for a few seconds, turn the plug over, or use the hub.
Pioneer also rules out bus power with headphones under 32 Ω or a mono plug in
the headphones output. The app cannot help: Android gives apps no control over
the port's power role, and a controller without power does not exist for
them. Powering the controller drains the phone's battery faster.

Sources: DDJ-FLX4 Instruction Manual, "Connections", "Troubleshooting" and
"Specifications"
(<https://www.pioneerdj.com/en/support/documents/controller/ddj-flx4/>);
<https://rekordbox.com/en/support/faq/connecting-to-dj-units-android>;
Android's public `UsbManager` ("only host mode is supported in the public
API", <https://developer.android.com/reference/android/hardware/usb/UsbManager>).

## 2. Headphones on the FLX4 depend on the phone

The FLX4 contains a class-compliant USB audio interface with four outputs:
1-2 feed MASTER, 3-4 feed PHONES. On a computer, rekordbox sends the master
to 1-2 and the headphone cue to 3-4. Many Android phones only deliver the
first two of the four: the master plays, the headphones stay silent. On the
Pixel 9 family under Android 15 this is a known Android bug, still open in
November 2026, that hits rekordbox and djay with this very controller too.

AlphaTheta's answer is the **Android MONO/STEREO** switch on the FLX4's rear
panel. On MONO, "the master and headphones will be output in mono": the FLX4
then takes the master and the headphones each in mono, over the two channels
every phone delivers.

What the app does:

- A USB audio output that appears is selected automatically.
- If Android reports four channels for it, the app opens a four-channel
  stream: master on 1-2, headphones on 3-4. The status line reads
  `master 1-2 + phones 3-4`. On a phone that delivers them all, that is the
  setup rekordbox uses on a computer.
- On phones where the USB HAL only delivers stereo (the Pixel 9 family under Android 15),
  channels 3-4 never reach the controller and 4-channel streams add ~40-60 ms of downmixing delay.
  The app detects this and selects stereo directly; with the FLX4's rear MONO switch,
  split cue delivers both master and cue at minimal latency (~15-20 ms).
- **Headphones over 2 channels** (AUDIO menu) sends master mono on the left
  and headphones mono on the right instead, and reopens the output at once.
  The status line reads `split cue`. Use it with the FLX4's switch on MONO
  when its headphones stay silent, and with a splitter cable on a phone's own
  jack. With two channels there is no other way to get the cue into the
  headphones: on STEREO the FLX4 sends both channels to the master, so the cue
  can only play on the speakers. A phone that delivers four channels gets the
  real stereo split (master 1-2, phones 3-4) without this option.
- **If the cue comes out of the speakers instead of the headphones**, tick
  **Cue on the left channel** in AUDIO: some units route the other way round
  (cue on the left, master on the right). The split layout is never used on the
  phone's own speaker, where it would only leak the cue into the room.
- **The app sees the rear Android MONO/STEREO switch.** The official DDJ-FLX4
  MIDI message list gives it as Note `0x6D` on channel 7 (velocity `0x7F` =
  MONO, `0x00` = STEREO). `Flx4Decoder` reports it to the app, which turns
  **Headphones over 2 channels** on when the switch goes to MONO and off when
  it goes to STEREO, persists the choice and shows the switch state in the
  controller diagnostics. Unplugging the FLX4 undoes a split cue that the switch
  itself turned on, so the phone returns to stereo. Pressing **PFL (headphones
  CUE)** on the deck that is not on air lets you listen to it in the headphones
  without the master speakers, even with its channel fader down (the cue bus is
  pre-fader). Check once: deck 2's fader down, its CUE on; deck 2 must be heard
  in the headphones only, never on the speakers. That the FLX4 puts the master
  on the left and the headphones on the right is what rekordbox's and djay's
  split outputs do, but AlphaTheta does not say it in so many words.
- **Never force the split layout with the FLX4 switch on STEREO**: the headphone
  cue would play on the right speaker. The app turns it off automatically when
  it hears the STEREO message. Because the controller may not report its switch
  position on connect (only on a change), the manual box remains for a switch
  already set before plugging in: set the switch with the FLX4 unplugged, plug
  it in, and tick **Headphones over 2 channels** if it did not follow by itself.
  (It starts unticked in 0.6.1: the Split cue box of earlier versions, which did
  nothing on the FLX4, is not carried over.)

Sources:

- AlphaTheta FAQ, DDJ-FLX4 on Android, "2-stereo outputs cannot be done on
  some Android devices" and the MONO switch:
  <https://support.alphatheta.com/en-US/articles/26320003885849>
- rekordbox FAQ, the same answer:
  <https://rekordbox.com/en/support/faq/troubleshooting-errors-android/#faq-q110088>
- The Pixel 9 bug (outputs 3 and 4 silent with the DDJ-FLX4, FLX2, GRV6):
  <https://github.com/google/oboe/issues/2204>
- djay on the same limit and its split output:
  <https://help.algoriddim.com/topic/first-steps/audio-setup?os=android>
- DDJ-FLX4 Instruction Manual, "Android MONO/STEREO switch" and "Monitoring
  with headphones".

## 3. The installer confirmation cannot be removed

The in-app updater downloads and verifies the APK, then creates a
`PackageInstaller` session. Android requires the user to confirm installation of
an app update from a non-system app. A normal APK cannot bypass this. The app:

1. checks `canRequestPackageInstalls()`;
2. opens the "install unknown apps" screen for its own package if needed;
3. resumes automatically when you come back;
4. hands the verified APK to PackageInstaller, which shows the system prompt.

On a Pixel 9a this is a one-time permission and one confirmation per update.
Any claim of "silent install" without device-owner/MDM privileges would be false.

## 4. Update signing

Android only replaces an installed app if the new APK is signed with the same
certificate. The repository's release workflow reads a stable keystore from
GitHub Actions secrets. If a release is built with a different key, Android
returns `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, and the app shows the clearer
message produced by its own signature pre-check. Never publish a release from a
different key under the same application id.

## 5. Audio quality and timing

- **Latency.** Java `AudioTrack` over USB cannot obtain `AUDIO_OUTPUT_FLAG_FAST`
  on stock AOSP audio policies and previously stayed on the normal ~60 ms
  `MixerThread` path (`setPreferredMixerAttributes` also rejected `USAGE_GAME`
  on Android 14+, where Android requires `USAGE_MEDIA`). From 0.8.3, Android 8.1+
  devices use a native **AAudio** output (`libaaudio.so` via a zero-STL JNI
  callback in `aaudio_output.cpp`) requesting `PERFORMANCE_MODE_LOW_LATENCY`,
  probing `EXCLUSIVE` / `SHARED` modes, `USAGE_MEDIA` USB mixer preferences on
  Android 14+, and stereo directly on Pixel 9 family devices where 4-ch HAL
  mixing adds delay. Buffers start near two hardware bursts (~8–10 ms) with a
  real-time `SCHED_FIFO` callback thread and XRun-adaptive growth/shrink.
  What remains is Android's fast mixer / USB isochronous transport plus the
  controller's DAC (~10–15 ms hardware floor), with `AudioTrack` used for the
  phone's own speaker and "Phone default" and as an automatic fallback on
  Android 8.0 (API 26) or if AAudio fails to open. An exclusive DIRECT AAudio
  stream on the Pixel 9a's built-in speaker could open but emit no sound, so
  it is no longer attempted there.
- **Bluetooth.** Classic Bluetooth audio (A2DP) adds 150 to 400 ms that no app
  can remove: it is the codec, the radio, the speaker's own buffer (and any
  sound processing in the speaker). From 0.8.6, `PROFILE_BLUETOOTH` opens a
  single AAudio stream on the link at its own rate (unspecified rate, no
  resampling), with `USAGE_GAME`, a 1-burst start, the smallest buffer the
  Bluetooth HAL accepts and a tight growth ceiling, so Android 13+ low-latency
  A2DP / LE Audio outputs get the lowest delay they offer (~30 to 60 ms on the
  Android side) and the app never adds resampling or a second stream in the
  path. The codec (SBC, AAC, LDAC...) and the speaker still set the rest; on a
  Sony speaker, prefer AAC or LDAC in the sound settings if offered. The status
  line shows the live measured result from Android to the HAL, which does not
  include the codec, the radio and the speaker. Even then Bluetooth is not
  usable for scratching or jog cueing; to mix, listen on the FLX4. From 0.9.0,
  the **Bluetooth offset** slider in AUDIO (0-600 ms) adds the speaker's delay
  to the waveforms and to TAP; it is only counted while the output is
  Bluetooth. From 0.10.0, **Calibrer avec le micro…** measures that delay by
  playing three clicks and listening with the phone microphone (RECORD_AUDIO
  asked on tap). The microphone adds its own capture delay of about 10-20 ms and
  room noise can hide a click, so the result is a good starting point, not a
  lab measurement: the manual slider remains the fallback.
- The waveforms are drawn that reported delay behind the mixer, and on
  Android 13+ ahead by the time a frame takes to reach the screen, so the beat
  under the playhead is the beat being heard when it is seen. On Bluetooth the
  drawn delay is the measured one plus the Bluetooth offset.
- **Sound.** A track at 0 % on an output at its own rate, read from its
  start, is played sample for sample. Between two samples (another speed, an
  output at another rate, and after a jump, a loop or a sync correction) it
  is read through a 16-tap windowed sinc: flat within 0.1 dB to 17 kHz, 0.3 dB down at
  18 kHz (the four-point cubic it replaces lost 1.7 dB at 15 kHz). With KEY
  the deck time-stretches (WSOLA): clean within the usual ±10 %, with audible
  grain artifacts at large changes. Scratching is always vinyl.
- Playback goes on with the screen off or another app in front through a
  foreground service started while the app is in front (Android refuses it
  from the background). On Android 13+ its notification only shows if
  notifications are allowed for the app; the service runs either way. It stops
  after ten minutes without playback or recording.
- **Beat grid.** From 0.10.0 a loaded track's long-press menu moves beat 1 to the
  playhead and refits the BPM between beat 1 and a later beat. The analysis
  assumes one tempo for the whole track and folds
  it into one octave between 70 and 180 BPM: a 185 BPM track shows 92.5, a
  60 BPM one 120, and an 80 BPM one stays 80. Sync treats half and double as
  one tempo, so an 80 BPM grid syncs to a 160 BPM master without changing the
  speed. The octave can still be wrong on a sparse or very syncopated track:
  the track menu's **Halve the BPM** and **Double the BPM** rewrite that grid
  in the cache, and the deck playing the track follows at once. On a track
  whose grid is at another octave than the DJ counts, 4 BEAT, BEAT JUMP and
  quantize count the grid's beats, and sync with a track read at its own
  tempo can lock half a beat off; three taps on TAP at the real tempo fold
  the grid to the nearest octave. It has been validated on 55 tracks of a
  music collection and on synthesised rhythms. It will be wrong on rubato,
  live drums or tempo changes, and a breakbeat whose off-beat kicks dominate
  can get a grid half a beat off: three taps on TAP move it onto the beat
  without changing the tempo (protected from background analysis overwrites),
  and any manual jog/scratch correction on a synced deck is held for that sync
  session instead of being pulled back to a misaligned grid. Beat sync locks
  to `|grid6` grids via smooth proportional speed tracking (up to ±4 % fine
  bend within ±0.045 beats, or crossfaded jump past ±2 % of a beat unless held
  by jog offset).
- **Recording.** REC writes the master output, after the master level and the
  limiter: the samples that are sent out, as 24-bit WAV at the output's rate,
  in `Music/FLX4 Pocket` (before Android 10, the app's own Music folder). Its
  level therefore follows MASTER LEVEL. About 950 MB an hour at 44.1 kHz;
  past 4 GB (four and a half hours at 44.1 kHz) it goes on in a second file. If the output changes to another rate mid-recording (the
  controller unplugged), the recording is completed and the screen says so:
  press REC again.
- **Do not change the wallpaper during a set.** From Android 12 a wallpaper or
  system colour change can restart the screen of apps, whatever they declare,
  and the mixer lives in this app's screen: the music stops (a recording is
  completed first). Rotating the phone, the dark theme switching
  or a keyboard being plugged in do not stop it.
- MediaCodec supports local files the platform can decode (MP3, AAC/M4A, FLAC,
  WAV, OGG/Opus, ...). DRM-protected or unsupported codecs fail with a clear
  message.

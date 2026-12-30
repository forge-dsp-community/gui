# Android volume and the Forge master (Android app)

Findings from a test on a head unit with LineageOS 24 (Android 17), Forge 96ELN with port firmware
2.11.0, app 1.9.0 as a privileged system app. Tested without playback: control values and logs only.

## Master at -127 dB / "-∞" after every start of the Forge

- The master is the event value of the volume block (MODC type 16, events 1 and 2 of the block).
  Event values live in RAM only (`event_set_value`, firmware `src/events.c`); `set event.N.value`
  (GUI fader, app, encoder) is never stored.
- At every start the firmware loads all event values from their start values in the EEPROM
  (`ctrl_events_init`, `src/events.c`: `events_field_value[i] = events_init_get(i)`). The defaults
  come from `events_field_init_values` of the flavour (events 23..32, 36..40, 45..96: 0; 97..128: 1).
- On the tested unit the volume block used **event 2**, the fixed field "TRUE" (`BAS_EVENTS_FIELD_TRUE`),
  start value 1. So the master started at 1 = -127 dB every time, which the GUI shows as -∞.
  Event 2 is meant as the constant "true" for conditions; using it as a fader also changes that
  constant for every block that uses event 2 as a condition.
- The app does not cause it: with the volume mode OFF it never writes the master.

Remedy (configuration, no code change):

1. Put the volume block on a free event (Control blocks page), not on 1/2 (FALSE/TRUE), 3..16
   (system and inputs), 25..32 (S/PDIF), 42/44, 58..61 (IR) or 97+ (block outputs).
2. Give that event a safe start value: `set event.N.init=V` (V = 255 + 2 × dB). About 30 % of the
   fader scale of the GUI and the app (-60..0 dB) is -42 dB = 171. Stored in the EEPROM; the master
   then starts there. No maximum is set: the full level stays reachable.
   Free events for this: the custom range 65..79 (`BAS_EVENTS_FIELD_CUSTOM_MIN`..`MAX`).

Remembering the last master across power cycles would need a firmware change (EEPROM writes with a
delay after the last change); not implemented.

## Volume mode "Absolute" did not give full level on Android 15+

What works: the app registers the USB output as an absolute volume device; `dumpsys audio` lists it
under `absolute volume devices=0x4000000`; the media index (keys, `cmd media_session volume`) arrives in
the listener and sets the master (index 4 of 30 → -52 dB, as expected for a 60 dB range).

What did not work:

- **Android still attenuated the USB output by the index.** With the unified absolute volume
  (aconfig `android.media.audio.unify_absolute_volume_management`, on in Android 17) AudioService
  applies the plain index to absolute devices (`applyDeviceVolume_syncVSS`: only HDMI and FULL
  devices get the maximum). Full level is done by the audio policy
  (`AudioPolicyManager::adjustDeviceAttenuationForAbsVolume`), but only for the devices AudioService
  names via `AudioSystem.setDeviceAbsoluteVolumeEnabled`, and that list is fixed to Bluetooth and
  hearing aids (`mCachedAbsVolDrivingStreams`). `dumpsys audio` shows it: "Absolute volume devices
  with their volume driving streams" has no 0x4000000. The USB output uses the HEADSET curve of the
  media volume (index 10 of 30 ≈ -32 dB), the master came on top.
- **The Android volume was pulled to 1 at every connect.** The start index came from the master;
  with the master at its start value (-127 dB, see above) Android went to index 1 of 30.
- With the master unknown the mode started at the maximum index.

Fix in the app (`AbsoluteVolume.kt`, `VolumeControl.kt`, `ForgeService.kt`):

- After the registration the app names the USB device to the audio policy itself
  (`AudioSystem.setDeviceAbsoluteVolumeEnabled(type, "", true, STREAM_MUSIC)`, needs
  MODIFY_AUDIO_SETTINGS and the hidden API exemption of `android/rom/`); on leaving the mode, on
  loss of the Forge and at the start of the service it takes it back first.
- Order: the master is written first, full level follows only when it is confirmed; without a known
  master the mode stays off.
- Start value: master of the last absolute session if the Forge kept it; after a start of the Forge
  with a start value at or below -range: Android's index, at most 30 % of the range (-42 dB at 60 dB,
  the same safe value as the recommended start value of the Forge; a start value only, no maximum);
  a start value of its own (`event.N.init`, read by the service): kept; switching the mode on while
  Android still attenuates: master plus that attenuation (`AudioManager.getStreamVolumeDb`), never louder.

Not yet tested on the device (needs the APK installed); test at low master, no playback first,
then `dumpsys audio` (driving streams list must show 0x4000000) and `dumpsys media.audio_policy`.

## No volume mode reached the master (Android 17, app 1.9.0 test build)

Found in the device log and the sources, fixed in the app (branch `fix/volume-modes`) and in the ROM:

- **Absolute: the mode switched itself off at once.** `AudioSystem.setDeviceAbsoluteVolumeEnabled`
  is reserved for system uids: `AudioPolicyService::onTransact` answers every other uid with
  `INVALID_OPERATION` (JNI log `Command failed … -38`, the app saw `audio policy: 1`). The app then
  took the registration back, so no index reached the master. Now the mode stays on when this call is
  refused: Android keeps attenuating by the index and the master comes on top (quieter, never
  louder). Full level needs the ROM: AudioService names a USB output registered as absolute device
  to the audio policy itself and takes it back when the registration ends (also when the app dies).
- **Remote: the volume keys never reached the session.** `MediaSessionStack.getDefaultVolumeSession`
  only takes sessions whose playback state is active; the session had no state. It now reports
  `STATE_PLAYING` without actions (no media buttons). Android still gives the keys to another app's
  playing session when that one is more recent: Remote fits head units where the Forge app is the only
  media session; Absolute or Mirror fixed otherwise.
- **Mirror: a switch or a connect set the master straight from the Android index**, e.g. 29 of 30
  left by Mirror fixed → master about 0 dB. Now the first sync is never louder: a higher index follows
  the master down instead. Leaving Mirror fixed puts Android back to the index of the master.
- **Mirror fixed / Remote with the master unknown started at the top** (0 dB): the first key up set
  the master to 0 dB. Now no step without a known master; steps start from the master the Forge has.
- **A volume key right after a change in the GUI stepped from the old master** (#54): the Forge confirms
  a `set` without its value, the service learned the new master only from the next poll of the GUI (5 s).
  -20 → -50 dB in the GUI, then one key up: -19 dB. Now the value of the confirmed line counts.
- **The service lost the master block** when `get modc.*` got no answer (master `null`, every mode
  silent), and counted unconfirmed master writes as done. It now keeps the known block, takes only
  confirmed writes and logs both (`ForgeVol`).

## Steps, range and limits of the volume modes

- **Every detent is heard** (#61): a master value goes out every 40 ms without waiting for the confirmation
  of the one before (at most three on their way). The confirmation only updates the display; if the last
  value gets none, it goes out once more. A poll answered in between does not pull the index back.
- **After a change in the GUI, Absolute and Mirror step from the master** (#76), not from Android's old
  index: as many steps as the index moved, at least one in its direction, never beyond the new index. The
  index follows once the fader rests for 400 ms; in Mirror only downwards, since Android attenuates there too.
- **Range**: 25 dB for new installations (#73; was 60 dB, lowest of 30 steps at -58 dB). A stored setting
  keeps its range, so an update changes no level. Another range in Absolute moves the index, not the master.
- **Way up**: a jump of more than 6 dB goes in steps of 3 dB (75 dB/s), e.g. when an app sets the Android
  volume to its maximum. The setting `maxDb` (0 = none, the default) limits the volume modes, not the GUI (#57).
- After `preset.loaded`, `system.boot` or a `system.uptime` that runs backwards the service reads the volume
  block and the master again (#57).

## Head units that serve the Forge themselves

For an app without the permission of the ROM's host service (#64):

- **The ROM sets the master** (#60): `Settings.System` key `avant4_forge_volume_state` is there and neither
  `off` nor `app`. The app's volume mode goes to `OFF`. Choosing a mode shows a warning; the same mode chosen
  again within a minute switches it on all the same (setting `forceVolume`, until the mode is `OFF` again).
- **The ROM holds the port** (#63): the provider `com.avin.avant4.car.forge` exists, or the ROM sets the master.
  Plugging in and boot then start nothing. Opening the GUI takes the port, 10 s after it is closed the port goes
  back. The app keeps it only for what the user switched on there: a volume mode or the GALA speed from GPS.
- While the app holds the port the ROM can set the master by intent, see [android-level-intent.md](android-level-intent.md).

## Other observations

- Volume keys without playback: the first press only opens the volume panel; with the panel open
  they change the media index, which then reaches the master.
- "Mirror, Android fixed" works on Android 17 as it is: Android parked at 29 of 30 (≈ -1.4 dB on the
  HEADSET curve), every key press one step on the master, Android jumps back.
- A car integration that caps the media index (e.g. a maximum below the top) conflicts with
  "Mirror, Android fixed": the app parks at max-1, the cap pulls the index down, the app reads that as
  key presses down, parks again; the master falls step by step to mute. With "Absolute" such a cap
  limits the master (80 % of 60 dB → at most -12 dB).

## Volume mode for other system apps

The service writes its volume mode to `Settings.System` key `forge_volume_mode` (`OFF`, `MIRROR`,
`MIRROR_FIXED`, `REMOTE`, `ABSOLUTE`) at its start and on every change. This needs WRITE_SETTINGS
(granted to preinstalled apps) and the app in priv-app (custom keys in Settings.System are refused
for other apps since Android 6); elsewhere the key is left out. Readers should treat a missing key
as `OFF`. A car integration with its own start volume on the media index applies it only with `OFF`:
in the other modes the media index is the Forge master (or parked near the top).

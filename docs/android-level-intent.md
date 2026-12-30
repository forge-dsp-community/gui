# External level controls by intent (Android app, #50)

Head units often have a second rotary knob that the system software can assign freely. The Forge DSP
app takes level steps for a configured target from another app, e.g. the car app of the head unit,
and applies them to the Forge.

## Intent contract

| | |
|---|---|
| Kind | broadcast, explicit to the package `io.github.psych0d0g.forgedsp` |
| Action | `io.github.psych0d0g.forgedsp.action.ADJUST_LEVEL` |
| Extra `target` | String, `"sub"` (the target "Subwoofer"; case and spaces are ignored) |
| Extra `step_db` | Int, signed dB, e.g. `1` = one dB up, `-1` = one dB down |
| Extra `steps` | Int, signed detents of the step configured in the app (alternative to `step_db`; `step_db` wins) |
| Permission | `io.github.psych0d0g.forgedsp.permission.ADJUST_LEVEL`, protectionLevel `signature\|privileged` |

The sender declares `<uses-permission android:name="io.github.psych0d0g.forgedsp.permission.ADJUST_LEVEL" />`.
Android grants it to privileged system apps (`priv-app`) and to apps signed with the key of the Forge
app; no other app can get it. A single intent moves at most 24 dB. There is no answer broadcast; the
result shows in the hint on screen and in the log (tag `ForgeLevel`).

Example (Kotlin, one detent up):

```kotlin
context.sendBroadcast(
    Intent("io.github.psych0d0g.forgedsp.action.ADJUST_LEVEL")
        .setPackage("io.github.psych0d0g.forgedsp")
        .putExtra("target", "sub")
        .putExtra("step_db", 1)
)
```

### Master

For a ROM that couples the Android volume to the master while the app holds the port (#60): `target` =
`"master"` and `value` (Int, 0..255: 0 = muted, 255 = 0 dB, 0.5 dB per step), an absolute value. Ignored while a
volume mode of the app is on.

Intents are dropped (and logged) when the service of the app is not running, no Forge is connected,
a firmware update is running, the target is unknown or the step is missing or 0.

## Behaviour

- **Target "sub":** outputs 7 + 8 by default, any outputs can be chosen (Settings › External controls).
  Step per detent 1 dB, range relative to the base level −20 … +3 dB (both adjustable).
- **Base level:** the level of the outputs in the Forge when the target is first used. The offset is
  added to it per output, so the balance between the outputs stays.
- **Upper limit:** no output goes above the top of its gain scale (`gain.out.scale` of the device, e.g.
  raw 255 = +16 dB, 235 = +6 dB on some models; without a scale never above 0 dB). Where the top cuts
  the range, further steps up do nothing and the next step down acts at once.
- **Writing:** with `set gain.out.N` like the mixer of the GUI. Every write ends in the EEPROM of the
  Forge (values frame of the preset), so the steps of a turn are collected and written once the knob
  rests for 250 ms, during a long turn at most once per second; all outputs of the target go in one
  write.
- **Stored:** the level itself in the Forge (as any gain write), base and offset per preset in the
  app. At every connect and after a preset change the app compares: the Forge has base + offset: kept;
  the Forge has the plain base (e.g. a preset loaded again): offset written again; anything else (the
  level was changed in the mixer, another preset with other levels): that becomes the new base,
  offset 0.
- **Hint:** "Sub +2 dB", "Sub +3 dB (max)", never focused and never touchable. As a text toast, which
  needs no right (Android shows at most about one every 0.7 s from the background, the app holds back
  the rest); with the right "display over other apps" (`SYSTEM_ALERT_WINDOW`, granted by the user or
  the ROM) a small overlay that follows every step.
- The GUI page shows offset, usable range and the level of each output and resets the offset to the
  base level.

Logic: `android/app/src/main/java/io/github/psych0d0g/forgedsp/service/ExtLevel.kt` (pure, unit tests
in `android/app/src/test/…/ExtLevelTest.kt`), `LevelControl.kt`, `LevelReceiver.kt`, `LevelOverlay.kt`;
the same arithmetic for the settings page in `src/lib/device/extlevel.ts` (`tests/extlevel.test.ts`).

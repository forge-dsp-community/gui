# Emulator test of the Android app

Runs the app in an Android emulator against the real firmware code, without a Forge and without a head unit.
The workflow `android-emulator` runs it for every pull request that touches `android/` (or by hand).

| Part | What it checks |
| --- | --- |
| `volume` | the volume modes, changes in the GUI against keys |
| `absolute` | the mode ABSOLUTE as a system app with USB audio |
| `rom` | a head unit whose ROM has its own Forge service (`fakerom/`, flavor rom, stands in for it) |
| `misc` | CamillaDSP, GPS speed (fixes from a test provider), unplugging and restarts |

How it fits together:

- `forge_sim.c` is the firmware, built for the PC by `build-sim.sh`; the audio is not simulated.
- `forge_usb.py` puts it on the USB of the emulator as a CP2102 (USB/IP, `vhci-hcd`).
- `emu.py` starts the emulator and adds what the image lacks (USB host feature, system app rights). It also
  patches the graphics mapper of this one image, which otherwise crashes `system_server`; another image needs
  a look at `mapper()`.
- `emu_test.py <part> …` runs the checks and prints `PASS`/`FAIL` lines.

It cannot show: levels as heard, the bootloader and the LEDs of a real Forge, the behaviour of a real ROM, GPS
while driving.

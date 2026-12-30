// External level controls (#50): offset bounds, the top of the output, steps, config limits (the
// arithmetic of android/…/service/ExtLevel.kt for the settings page).
import { describe as group, expect, it } from "vitest";
import { applyOffset, clampExtConfig, DEFAULT_EXT_LEVEL, describe, offsetBounds, stepOffset } from "../src/lib/device/extlevel";
import type { GainScale } from "../src/lib/device/model";

const sc: GainScale = { min: 0, max: 255, zero: 223, step: 0.5, minDb: -111.5 };
const top6: GainScale = { ...sc, max: 235 };

group("extlevel", () => {
  it("defaults: sub = outputs 7+8, 1 dB, -20 … +3 dB", () => {
    expect(DEFAULT_EXT_LEVEL).toEqual({ outputs: [7, 8], stepDb: 1, minDb: -20, maxDb: 3 });
  });

  it("bounds of the config in raw steps", () => {
    expect(offsetBounds([203, 203], DEFAULT_EXT_LEVEL, sc)).toEqual([-40, 6]);
  });

  it("never above the top of the output", () => {
    expect(offsetBounds([231, 225], DEFAULT_EXT_LEVEL, top6)[1]).toBe(4);
    expect(applyOffset([235, 240], 6, top6)).toEqual([235, 235]);
    expect(offsetBounds([10, 50], DEFAULT_EXT_LEVEL, sc)[0]).toBe(-10);
  });

  it("steps stay inside and turn back at once", () => {
    const b = offsetBounds([200, 200], DEFAULT_EXT_LEVEL, sc);
    let off = 0;
    for (let i = 0; i < 10; i++) off = stepOffset(off, 1, b, sc);
    expect(off).toBe(6);
    expect(stepOffset(off, -1, b, sc)).toBe(4);
    expect(stepOffset(off, -30, b, sc)).toBe(-40);
  });

  it("config limits as the service", () => {
    expect(clampExtConfig({ outputs: [8, 7, 7, 20], stepDb: 0.7, minDb: -80, maxDb: 30 })).toEqual({ outputs: [7, 8], stepDb: 0.5, minDb: -60, maxDb: 12 });
    expect(clampExtConfig({ outputs: [] }).outputs).toEqual([7, 8]);
  });

  it("describes the state of the service", () => {
    const d = describe({ target: "sub", preset: 1, synced: true, error: "", scale: { min: 0, max: 235, zero: 223, step: 0.5 },
      outputs: [7, 8], base: [227, 223], offset: 4 }, DEFAULT_EXT_LEVEL);
    expect(d).toMatchObject({ offsetDb: 2, minDb: -20, maxDb: 3, cappedByOutput: false });
    expect(d!.outputs).toEqual([{ out: 7, baseDb: 2, levelDb: 4 }, { out: 8, baseDb: 0, levelDb: 2 }]);
    const capped = describe({ target: "sub", preset: 1, synced: true, error: "", scale: { min: 0, max: 235, zero: 223, step: 0.5 },
      outputs: [7, 8], base: [233, 223] }, DEFAULT_EXT_LEVEL);
    expect(capped).toMatchObject({ maxDb: 1, cappedByOutput: true });
    expect(describe({ target: "sub", preset: 0, synced: false, error: "", scale: null }, DEFAULT_EXT_LEVEL)).toBeNull();
  });
});

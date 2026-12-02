// External level controls of the Android app (#50): another app (the car app of the head unit, a rotary
// knob) moves the level of the target "sub" relative to a stored base level. The service does it
// (android/…/service/ExtLevel.kt, LevelControl.kt); this is the same arithmetic for the settings page.
// Raw values in the scale of gain.out (0.5 dB per step), offsets in the same steps.
import type { GainScale } from "./model";

export interface ExtLevelConfig {
  /** outputs of the target, 1-based */
  outputs: number[];
  /** dB per detent (extra "steps" of the intent) */
  stepDb: number;
  /** range relative to the base level, dB */
  minDb: number;
  maxDb: number;
}

export const DEFAULT_EXT_LEVEL: ExtLevelConfig = { outputs: [7, 8], stepDb: 1, minDb: -20, maxDb: 3 };

/** without a scale from the device: never above 0 dB */
export const SAFE_SCALE: GainScale = { min: 0, max: 223, zero: 223, step: 0.5, minDb: -111.5 };

const clamp = (v: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, v));

/** the limits the service applies to a config (ExtLevelConfig.fromJson) */
export function clampExtConfig(c: Partial<ExtLevelConfig>, base: ExtLevelConfig = DEFAULT_EXT_LEVEL): ExtLevelConfig {
  const outs = [...new Set((c.outputs ?? base.outputs).filter((o) => Number.isInteger(o) && o >= 1 && o <= 16))].sort((a, b) => a - b);
  const step = Number.isFinite(c.stepDb) ? (c.stepDb as number) : base.stepDb;
  const int = (v: number | undefined, d: number) => (Number.isFinite(v) ? Math.trunc(v as number) : d);
  return {
    outputs: outs.length ? outs : base.outputs,
    stepDb: Math.round(clamp(step, 0.5, 6) * 2) / 2,
    minDb: clamp(int(c.minDb, base.minDb), -60, 0),
    maxDb: clamp(int(c.maxDb, base.maxDb), 0, 12),
  };
}

export const stepsOf = (db: number, s: GainScale) => Math.round(db / s.step);

/** allowed offsets [lo, hi]: the range of the config, no output above the top of its scale (no more gain
 *  than the output allows) or below its bottom */
export function offsetBounds(base: number[], cfg: ExtLevelConfig, s: GainScale): [number, number] {
  let lo = stepsOf(cfg.minDb, s), hi = stepsOf(cfg.maxDb, s);
  for (const b of base) {
    hi = Math.min(hi, s.max - b);
    lo = Math.max(lo, s.min - b);
  }
  if (hi < lo) lo = hi;
  return [lo, hi];
}

/** raw value of each output for an offset, never outside the scale */
export const applyOffset = (base: number[], offset: number, s: GainScale) => base.map((b) => clamp(b + offset, s.min, s.max));

/** one move by deltaDb, inside the bounds */
export const stepOffset = (offset: number, deltaDb: number, bounds: [number, number], s: GainScale) =>
  clamp(offset + Math.round(deltaDb / s.step), bounds[0], bounds[1]);

/** what the service reports (Bridge.settings → extLevelState) */
export interface ExtLevelState {
  target: string;
  preset: number;
  synced: boolean;
  error: string;
  scale: { min: number; max: number; zero: number; step: number } | null;
  outputs?: number[];
  base?: number[];
  offset?: number;
}

/** for the page: offset and the usable range in dB, the level of each output (dB) */
export function describe(st: ExtLevelState, cfg: ExtLevelConfig) {
  const s: GainScale = st.scale ? { ...st.scale, minDb: (st.scale.min - st.scale.zero) * st.scale.step } : SAFE_SCALE;
  if (!st.base || !st.outputs) return null;
  const [lo, hi] = offsetBounds(st.base, cfg, s);
  const off = st.offset ?? 0;
  const db = (raw: number) => (raw - s.zero) * s.step;
  return {
    offsetDb: off * s.step,
    minDb: lo * s.step,
    maxDb: hi * s.step,
    /** the top of an output cuts the range of the config */
    cappedByOutput: hi < stepsOf(cfg.maxDb, s),
    outputs: st.outputs.map((o, i) => ({ out: o, baseDb: db(st.base![i]), levelDb: db(applyOffset(st.base!, off, s)[i]) })),
  };
}

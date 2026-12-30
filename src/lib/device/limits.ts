import type { DeviceState } from "./model";

/**
 * Limits the pages work with. The defaults are those of the upstream BASCOM firmware 1.11.6000
 * (its range tables and constants); what the device reports replaces them: the port firmware
 * answers system.limits (forge-dsp-firmware#54), the original only the frequency range.
 */
export interface Limits {
  /** Hz, system.feature.attributes.fr */
  freq: [number, number];
  /** biquad gain in 0.1 dB (data_ranges_biquad_*) */
  bqGain: [number, number];
  /** biquad q in 1/1000 */
  bqQ: [number, number];
  /** biquad b (bandwidth in Hz, degrees for type 22) */
  bqB: [number, number];
  /** mixer value (percent), mixer.scale */
  mixer: [number, number];
  /** output delay: samples shared by the delay lines of one DSP, and channels per DSP. 2920: the DSP memory
   * holds 5840 words and the firmware stores every delay doubled; above 2920 the delay wrapped and acted as 0
   * (forge-dsp-firmware 2.8.0, Prüfung 19.11.2026). The original and ports before 2.8.0 report or assume 5840. */
  delayPool: number;
  delayPoolChannels: number;
  /** characters of a channel name */
  nameLength: number;
  /** biquad types the firmware computes; null = not reported (decided by port/original) */
  types: number[] | null;
}

/** samples one DSP can delay in the units of delay.N */
export const DELAY_POOL = 2920;

export const DEFAULT_LIMITS: Limits = {
  freq: [10, 22000],
  bqGain: [-120, 60],
  bqQ: [1, 10000],
  bqB: [0, 22000],
  mixer: [0, 100],
  delayPool: DELAY_POOL,
  delayPoolChannels: 4,
  nameLength: 16,
  types: null,
};

const pair = (v: unknown): [number, number] | null =>
  Array.isArray(v) && typeof v[0] === "number" && typeof v[1] === "number" ? [v[0], v[1]] : null;

/** defaults, replaced by what this device reports */
export function limitsOf(s: DeviceState): Limits {
  const l = { ...DEFAULT_LIMITS };
  l.freq = pair(s.features.fr) ?? l.freq;
  l.mixer = pair(s.scales.mixer) ?? l.mixer;
  const bq = s.limits.biquad;  // [f min, f max, gain min, gain max, q min, q max, b min, b max]
  if (bq?.length === 8) {
    l.freq = [bq[0], bq[1]];
    l.bqGain = [bq[2], bq[3]];
    l.bqQ = [bq[4], bq[5]];
    l.bqB = [bq[6], bq[7]];
  }
  // ports before 2.8.0 reported the DSP words (5840): never more than the memory takes
  if (s.limits.out?.length) l.delayPool = Math.min(s.limits.out[0], DELAY_POOL);
  if (s.limits.names?.length) l.nameLength = s.limits.names[0];
  if (s.limits.types?.length) l.types = s.limits.types;
  return l;
}

/** GALA: fixed limits of the firmware from 2.13.0 on, whatever the block says (forge-dsp-firmware#119) */
export const GALA_BOOST_MAX = 12;   // dB, volume and bass
export const GALA_RAMP_MAX = 3;     // dB/s

// GALA (forge-dsp-firmware#71): speed-dependent volume and loudness, MODC type 110. The fields with
// the defaults of the firmware (src/modc.c modc_gala, src/gala.c), and the boost at a speed.
import { GALA_BOOST_MAX, GALA_RAMP_MAX } from "./limits";
import { portAtLeast, type DeviceState, type Modc } from "./model";
import { wordGet } from "./modc";

export const GALA_TYPE = 110;
/** system.kmh: source when no GALA block is on */
export const GALA_NONE = 255;

/** the device has these limits; before 2.13.0 larger values act as they are set */
export const galaLimited = (s: DeviceState) => portAtLeast(s, 2, 13);

export interface GalaParams {
  /** outputs (bit 0 = output 1) */
  outs: number;
  /** sums A/B (bit 0/1, sets 4, firmware with GALA version 21) */
  sums: number;
  /** 0 = command, 1..3 = ground input Imp 1..3, 4..6 = switch 1..3 */
  source: number;
  start: number;
  /** dB per 10 km/h */
  volSlope: number;
  volMax: number;
  bassSlope: number;
  bassMax: number;
  /** dB/s */
  ramp: number;
  pulses: number;
  /** s */
  timeout: number;
}

/** the fields of the block as the firmware takes them; limited: with its fixed limits (galaLimited) */
export function galaParams(m: Modc, limited = true): GalaParams {
  const or = (v: number, d: number) => v || d;
  const cap = (v: number, max: number) => (limited ? Math.min(v, max) : v);
  return {
    outs: m.flags[0], sums: (m.sets[3] ?? 0) & 3, source: m.flags[1], start: m.flags[2],
    volSlope: or(m.events[0], 10) / 10, volMax: cap(or(m.flags[3], 12) / 2, GALA_BOOST_MAX),
    bassSlope: m.events[1] / 10, bassMax: cap(or(m.events[2], 12) / 2, GALA_BOOST_MAX),
    ramp: cap(or(m.events[3], 10) / 10, GALA_RAMP_MAX),
    pulses: or(wordGet(m.sets, 1), 4000), timeout: or(m.sets[2], 30) / 10,
  };
}

/** the boost the firmware settles at for a steady speed: volume in 0.5 dB steps (nearest), bass in
 * 0.1 dB (the loudness block's grid); vol is 0 without outputs and sums */
export function galaBoost(p: GalaParams, kmh: number): { vol: number; bass: number } {
  const over = Math.max(0, kmh - p.start);
  const vol = Math.min(over * p.volSlope / 10, p.volMax);
  const bass = Math.min(over * p.bassSlope / 10, p.bassMax);
  return { vol: p.outs || p.sums ? Math.round(vol * 2) / 2 : 0, bass: Math.round(bass * 10) / 10 };
}

/** speed (km/h) from which the volume boost is at its limit, null = never (slope 0) */
export function galaFullAt(p: GalaParams): number | null {
  return p.volSlope > 0 ? Math.round(p.start + p.volMax / p.volSlope * 10) : null;
}

/** what the GALA page shows about the speed of the Android app (#49): the feed sends only with a fix and a
 *  GALA block on the command source; the test speed of the page would fight with it */
export function gpsFeedView(f: { state: string; kmh: number | null; sentMs: number | null; galaCommand: boolean } | undefined, source: number):
  { sending: boolean; kmh: number | null; hint: "none" | "otherSource" | "noBlock" | "waiting" | "sending" } {
  if (!f || f.state === "OFF") return { sending: false, kmh: null, hint: "none" };
  if (source !== 0) return { sending: false, kmh: f.kmh, hint: "otherSource" };
  if (!f.galaCommand) return { sending: false, kmh: f.kmh, hint: "noBlock" };
  const sending = f.state === "FIX" && f.kmh !== null && f.sentMs !== null && f.sentMs < 3000;
  return { sending, kmh: f.kmh, hint: sending ? "sending" : "waiting" };
}

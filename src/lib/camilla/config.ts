// CamillaDSP configurations (#48): safety check (never louder: gains <= 0 dB, volume_limit <= 0 dB),
// bypass, the FIR phase correction per sample rate and merging a processing part onto the active
// devices. The devices section (rate, format, ALSA cards) belongs to the service of the ROM, which
// writes it for the rate the audio HAL opened; the GUI only replaces filters, mixers, processors and
// the pipeline.

import { tk, type Key } from "../i18n/index.svelte";

export type Json = null | boolean | number | string | Json[] | { [k: string]: Json };
export type Obj = { [k: string]: Json };
export interface CamillaConfig extends Obj {
  devices: Obj;
}

/** the rates the head unit plays without resampling (frameworks_av: up to 96 kHz) */
export const RATES = [44100, 48000, 88200, 96000];
/** a reason why a configuration is refused: key of the i18n text (camilla.bad…) and what it names */
export interface Problem { key: Key; at: string; value?: number }

/** a deep copy. Not structuredClone: it refuses the reactive proxies the page works with (DataCloneError), so
 *  no file, FIR or bypass was ever loaded */
const clone = <T extends Json | undefined>(v: T): T => JSON.parse(JSON.stringify(v)) as T;
const isObj = (v: Json | undefined): v is Obj => !!v && typeof v === "object" && !Array.isArray(v);
const num = (v: Json | undefined): number | null => (typeof v === "number" && isFinite(v) ? v : null);
const dbOf = (gain: number, scale: Json | undefined) => (scale === "linear" ? (gain === 0 ? -Infinity : 20 * Math.log10(Math.abs(gain))) : gain);

/**
 * Problems that make camilladsp louder than its input. Empty = safe. Rules:
 * - devices.volume_limit must be set and <= 0 dB (camilladsp's default is +50 dB);
 * - every gain (Gain, Biquad/shelf/peaking, mixer sources, GraphicEqualizer bands) <= 0 dB, linear |g| <= 1;
 * - no Loudness filter (it only boosts), Volume filters only with limit <= 0, no positive makeup gain;
 * - a mixer output sums its sources: the sum of their linear gains must stay <= 1 (0 dB).
 */
export function checkSafe(cfg: Json): Problem[] {
  const out: Problem[] = [];
  if (!isObj(cfg)) return [{ key: tk("camilla.badLimit"), at: "devices.volume_limit" }];
  const lim = isObj(cfg.devices) ? num(cfg.devices.volume_limit) : null;
  if (lim === null || lim > 0) out.push({ key: tk("camilla.badLimit"), at: "devices.volume_limit", value: lim ?? undefined });

  const walk = (v: Json, at: string) => {
    if (Array.isArray(v)) { v.forEach((x, i) => walk(x, `${at}[${i}]`)); return; }
    if (!isObj(v)) return;
    for (const [k, x] of Object.entries(v)) {
      const here = at ? `${at}.${k}` : k;
      const n = num(x);
      if (k === "gain" && n !== null && dbOf(n, v.scale) > 1e-9) out.push({ key: tk("camilla.badGain"), at: here, value: n });
      else if ((k === "gains" || k === "makeup_gain" || k === "low_boost" || k === "high_boost") && x !== null) {
        const xs = Array.isArray(x) ? x.map(num) : [n];
        xs.forEach((g, i) => { if (g !== null && g > 1e-9) out.push({ key: tk("camilla.badGain"), at: Array.isArray(x) ? `${here}[${i}]` : here, value: g }); });
      } else walk(x, here);
    }
  };
  for (const part of ["filters", "mixers", "processors"]) if (cfg[part] !== undefined) walk(cfg[part], part);

  if (isObj(cfg.filters))
    for (const [name, f] of Object.entries(cfg.filters)) {
      if (!isObj(f)) continue;
      const p = isObj(f.parameters) ? f.parameters : {};
      if (f.type === "Loudness") out.push({ key: tk("camilla.badFilter"), at: `filters.${name}` });
      if (f.type === "Volume") { const l = num(p.limit); if (l === null || l > 0) out.push({ key: tk("camilla.badFilter"), at: `filters.${name}.parameters.limit`, value: l ?? undefined }); }
    }
  if (isObj(cfg.mixers))
    for (const [name, m] of Object.entries(cfg.mixers)) {
      if (!isObj(m) || !Array.isArray(m.mapping)) continue;
      m.mapping.forEach((d, i) => {
        if (!isObj(d) || d.mute === true || !Array.isArray(d.sources)) return;
        let sum = 0;
        for (const s of d.sources) {
          if (!isObj(s) || s.mute === true) continue;
          const g = num(s.gain) ?? 0;
          sum += s.scale === "linear" ? Math.abs(g) : Math.pow(10, g / 20);
        }
        if (sum > 1 + 1e-6) out.push({ key: tk("camilla.badMixer"), at: `mixers.${name}.mapping[${i}]`, value: Math.round(2000 * Math.log10(sum)) / 100 });
      });
    }
  return out;
}

/** the filter steps of the pipeline (the steps the bypass switches) */
const filterSteps = (cfg: Obj): Obj[] => (Array.isArray(cfg.pipeline) ? cfg.pipeline.filter((s): s is Obj => isObj(s) && s.type === "Filter") : []);

/** null = no filters in the pipeline (nothing to bypass), else whether all of them are bypassed */
export function isBypassed(cfg: Obj): boolean | null {
  const st = filterSteps(cfg);
  return st.length ? st.every((s) => s.bypassed === true) : null;
}

/** a copy with every filter step of the pipeline bypassed (on) or active again (off); mixers stay,
 *  they route channels (a bypassed mixer that changes the channel count would not validate) */
export function withBypass(cfg: CamillaConfig, on: boolean): CamillaConfig {
  const c = clone(cfg);
  for (const s of filterSteps(c)) s.bypassed = on;
  return c;
}

/** a convolution filter with its coefficient file; the file name may hold $samplerate$ */
export interface ConvFile { name: string; filename: string; channel: number | null }
export function convFiles(cfg: Obj): ConvFile[] {
  if (!isObj(cfg.filters)) return [];
  const out: ConvFile[] = [];
  for (const [name, f] of Object.entries(cfg.filters)) {
    if (!isObj(f) || f.type !== "Conv" || !isObj(f.parameters)) continue;
    const p = f.parameters;
    if (typeof p.filename === "string") out.push({ name, filename: p.filename, channel: num(p.channel) });
  }
  return out;
}

/** the file name camilladsp opens at a rate ($samplerate$ and $channels$ as in config/utils.rs) */
export const resolveName = (pattern: string, rate: number, channels = 2) => pattern.replaceAll("$samplerate$", String(rate)).replaceAll("$channels$", String(channels));

/** the processing part of a configuration (what the GUI may replace) */
export const PROCESSING = ["filters", "mixers", "processors", "pipeline"] as const;
export function processingOf(cfg: Obj): Obj {
  const out: Obj = {};
  for (const k of PROCESSING) if (cfg[k] !== undefined && cfg[k] !== null) out[k] = clone(cfg[k]);
  return out;
}

/** the active devices with a new processing part; volume_limit is never raised above the active one or 0 dB */
export function mergeProcessing(active: CamillaConfig, proc: Obj): CamillaConfig {
  const c: CamillaConfig = { ...clone(active), devices: clone(active.devices) };
  for (const k of PROCESSING) delete c[k];
  for (const k of PROCESSING) if (proc[k] !== undefined) c[k] = clone(proc[k]);
  const lim = num(active.devices.volume_limit);
  c.devices.volume_limit = Math.min(lim ?? 0, 0);
  return c;
}

/** the FIR phase correction of the head unit: headroom gain, one convolution per side, limiter last */
export interface FirParams { left: string; right: string; headroom: number; limiter: boolean }
export const FIR_DEFAULT: FirParams = {
  left: "/data/vendor/camilladsp/coeffs/fir_$samplerate$_L.wav",
  right: "/data/vendor/camilladsp/coeffs/fir_$samplerate$_R.wav",
  headroom: -3,
  limiter: true,
};
export function firProcessing(p: FirParams): Obj {
  const filters: Obj = {
    headroom: { type: "Gain", parameters: { gain: Math.min(0, p.headroom), scale: "dB" } },
    fir_L: { type: "Conv", parameters: { type: "Wav", filename: p.left } },
    fir_R: { type: "Conv", parameters: { type: "Wav", filename: p.right } },
  };
  const pipeline: Json[] = [
    { type: "Filter", channels: [0, 1], names: ["headroom"] },
    { type: "Filter", channels: [0], names: ["fir_L"] },
    { type: "Filter", channels: [1], names: ["fir_R"] },
  ];
  if (p.limiter) {
    filters.clip = { type: "Limiter", parameters: { clip_limit: 0, soft_clip: false } };
    pipeline.push({ type: "Filter", channels: [0, 1], names: ["clip"] });
  }
  return { filters, pipeline };
}

/** the FIR parameters back from a processing part made by firProcessing, null if it is something else */
export function firParamsOf(cfg: Obj): FirParams | null {
  const f = isObj(cfg.filters) ? cfg.filters : null;
  const par = (n: string) => (f && isObj(f[n]) && isObj((f[n] as Obj).parameters) ? ((f[n] as Obj).parameters as Obj) : null);
  const l = par("fir_L"), r = par("fir_R"), h = par("headroom");
  if (!l || !r || typeof l.filename !== "string" || typeof r.filename !== "string") return null;
  return { left: l.filename, right: r.filename, headroom: num(h?.gain) ?? 0, limiter: !!par("clip") };
}

/** a copy for validating at another rate (the coefficient files of that rate are read) */
export function atRate(cfg: CamillaConfig, rate: number): CamillaConfig {
  const c = clone(cfg);
  c.devices.samplerate = rate;
  return c;
}

/** a configuration file of the user (JSON, e.g. from the DSP assistant): the processing part, or why not */
export function parseProcessing(text: string): { proc: Obj } | { error: string } {
  let v: Json;
  try { v = JSON.parse(text); } catch (e) { return { error: (e as Error).message }; }
  if (!isObj(v)) return { error: "no object" };
  const proc = processingOf(v);
  if (!Object.keys(proc).length) return { error: "no filters/mixers/pipeline" };
  return { proc };
}

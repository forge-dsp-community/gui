// Fast reconnect (gui#81): the port firmware from 2.13.0 counts the changes of its stored settings,
// system.cfg.version = [number, loaded preset] (forge-dsp-firmware#63). Number and preset as at the last
// complete read: the stored values are still the ones read then, and only what changes on its own is
// read. In every other case (other number, older firmware, no complete read so far) everything is read.
import type { ForgeClient } from "../protocol/client";
import { applyAnswer, emptyState, type DeviceState } from "./model";
import { readDevice, type ReadProgress } from "./read";

/** MODC "input switch": it changes mixer.P.1.10 on its own, without counting as a change */
const MODC_INPUT_SWITCH = 96;

export interface CacheEntry {
  /** system.cfg.version, asked before the values were read */
  number: number;
  preset: number;
  /** version of this interface: another one may keep other fields */
  gui: string;
  at: number;
  state: DeviceState;
}
export interface CacheStore { load(key: string): CacheEntry | null; save(key: string, e: CacheEntry): void; clear(): void }

const PREFIX = "forge-read:";
const KEEP = 4;   // devices, about 60 KB each
/** in this browser, the devices read last */
export const browserCache: CacheStore = {
  load(key) {
    try { return JSON.parse(localStorage.getItem(PREFIX + key) ?? "null") as CacheEntry | null; } catch { return null; }
  },
  save(key, e) {
    try {
      const others = cacheKeys().filter((k) => k !== PREFIX + key)
        .map((k) => ({ k, at: Number(/"at":(\d+)/.exec(localStorage.getItem(k) ?? "")?.[1] ?? 0) })).sort((a, b) => b.at - a.at);
      for (const { k } of others.slice(KEEP - 1)) localStorage.removeItem(k);
      localStorage.removeItem(PREFIX + key);   // full storage: rather nothing than an old entry
      localStorage.setItem(PREFIX + key, JSON.stringify(e));
    } catch { /* private mode or full: read everything next time */ }
  },
  clear() {
    try { for (const k of cacheKeys()) localStorage.removeItem(k); } catch { /* nothing kept */ }
  },
};
const cacheKeys = () => Array.from({ length: localStorage.length }, (_, i) => localStorage.key(i) ?? "").filter((k) => k.startsWith(PREFIX));

/** the device and its firmware; null when it does not say who it is */
export function cacheKey(s: DeviceState): string | null {
  return s.identity.port !== null && s.identity.keyInfo ? `${s.identity.keyInfo}|${s.identity.port}` : null;
}

/** the registers whose answer is not what a complete read must contain, measured against what the device says
 * about itself; [] = complete. Checked with the port firmware; the original answers some lists differently. */
export function readGaps(s: DeviceState): string[] {
  if (s.identity.port === null) return s.gain.out.length ? [] : ["gain.out"];
  const gaps: string[] = [], i = s.identity, outs = i.outPairs * 2;
  const need = (reg: string, ok: boolean) => { if (!ok) gaps.push(reg); };
  need("system.key.info", !!i.keyInfo);
  need("system.info", i.outPairs > 0 && i.modcBlocks > 0);
  need("gain.out", s.gain.out.length > 0 && s.gain.out.length >= outs);
  need("mute.out", s.mute.length === s.gain.out.length);
  need("phase.out", s.phase.length === s.gain.out.length);
  need("gain.in", s.gain.in.length > 0);
  need("delay", s.delay.out.length > 0);
  need("modc.*", !!s.modc[i.modcBlocks]);   // empty blocks are not listed; the last one is fixed and always there
  // the four positions have the same places
  const places = [1, 2, 3, 4].map((p) => Object.values(s.mixer.values[p] ?? {}).reduce((a, r) => a + Object.keys(r).length, 0));
  need("mixer.*", places[0] > 0 && places.every((n) => n === places[0]));
  const chans = Object.keys(s.biquads).length;
  need("biquad.*", chans > 0 && (s.pools ?? []).every((c) => Object.keys(s.biquads[c.ch] ?? {}).length >= c.len));
  return gaps;
}

async function one(c: ForgeClient, reg: string, s: DeviceState): Promise<boolean> {
  const r = await c.get(reg).catch(() => []);
  for (const a of r) applyAnswer(s, a);
  return r.some((a) => a.kind === "get");
}
async function cfgVersion(c: ForgeClient): Promise<[number, number] | null> {
  const a = (await c.get("system.cfg.version").catch(() => [])).find((x) => x.kind === "get");
  const v = Array.isArray(a?.value) ? a.value.map(Number) : [];
  return v.length === 2 && v.every(Number.isInteger) ? [v[0], v[1]] : null;
}

/**
 * Reads the device, from the store where its stored settings are still the same. fresh: everything is
 * read from the device in any case (and kept).
 */
export async function readDeviceCached(c: ForgeClient, store: CacheStore, gui: string,
  onProgress: (p: ReadProgress) => void = () => {}, fresh = false): Promise<DeviceState> {
  const id = emptyState();
  onProgress({ done: 0, total: 1, current: "system.cfg.version" });
  const known = (await one(c, "system.key.info", id)) && (await one(c, "system.firmware.port", id));
  const key = known ? cacheKey(id) : null;
  // asked before the values: a change while they are read raises the number, and the entry is out of date
  const v = key ? await cfgVersion(c) : null;
  // 0: the values of the preset are damaged, not the stored ones; 255: no preset loaded
  if (!key || !v || v[0] === 0 || v[1] === 255) return readDevice(c, onProgress);
  const [number, preset] = v;
  if (!fresh) {
    const e = store.load(key);
    if (e?.state && e.gui === gui && e.number === number && e.preset === preset) {
      const volatile = emptyState();
      const state: DeviceState = { ...volatile, ...e.state, vu: null, vuOut: null, vuSpdif: null, events: {}, speed: null,
        errors: [], temperature: null, supply: null, startup: null, uptime: null };
      const switched = Object.values(state.modc).some((m) => m.enable && m.type === MODC_INPUT_SWITCH);
      const lost: string[] = [];
      const s = await readDevice(c, onProgress, { base: state, also: switched ? ["mixer.*"] : [], lost });
      // the input of the active position as it is now: an input switch may have left it differently
      const row = s.mixer.values[s.mixer.position]?.[1];
      if (row && s.mixer.input) row[10] = s.mixer.input;
      if (!lost.length && s.preset.loaded === preset && cacheKey(s) === key) return s;
    }
  }
  const lost: string[] = [], garbled = c.garbled;
  const s = await readDevice(c, onProgress, { lost });
  if (!lost.length && c.garbled === garbled && s.preset.loaded === preset && cacheKey(s) === key && !readGaps(s).length)
    store.save(key, { number, preset, gui, at: Date.now(), state: s });
  return s;
}

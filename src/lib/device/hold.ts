// A comparison or a tuning file holds the whole Forge silent (system.cfg.change=on). When the connection or
// the page is lost meanwhile, the Forge stays silent, and it does not say so: there is no register for it.
// So this browser remembers that it did it, and tells on the next visit (gui#57).
import type { DeviceState } from "./model";

export interface Hold {
  /** the device: system.key.info, "" when it has none */
  key: string;
  what: "compare" | "restore";
  /** compare: the preset of before, and the one loaded for reading (0-based) */
  preset?: number;
  other?: number;
  at: number;
}
const KEY = "forge-hold";
let kept: Hold | null = null;   // only when localStorage refuses: until the page is closed

export function keepHold(h: Hold | null) {
  kept = null;
  try { if (h) localStorage.setItem(KEY, JSON.stringify(h)); else localStorage.removeItem(KEY); } catch { kept = h; }
}
export function keptHold(): Hold | null {
  try { return JSON.parse(localStorage.getItem(KEY) ?? "null") as Hold | null ?? kept; } catch { return kept; }
}

/** what this device was left in: "here" (still silent), "over" (it has restarted since, sound is back), "other" (another device) */
export function holdState(h: Hold, s: DeviceState): "here" | "over" | "other" {
  if ((s.identity.keyInfo ?? "") !== h.key) return "other";
  return s.uptime && s.uptime.at - s.uptime.ms > h.at + 5000 ? "over" : "here";   // started after it was silenced
}
/** the preset to go back to before the sound comes on; null = the right one is loaded */
export const holdPreset = (h: Hold, loaded: number | null): number | null =>
  h.what === "compare" && h.preset !== undefined && (loaded === null || loaded === h.other) ? h.preset : null;

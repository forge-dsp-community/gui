// The Android app (android/, #29): the same GUI in a WebView. Chrome on Android has no Web Serial for
// USB-serial adapters, so the app lends its USB host access through a JavaScript interface:
//   window.ForgeAndroid  (Kotlin, android/.../ui/Bridge.kt)
//     present(): boolean                  a Forge (CP2102) is plugged in
//     open(id, baud)                      permission + open; answer through settle(id, error)
//     write(base64) / writeRaw(base64) / setBaud(baud) / close()   (writeRaw: bootloader, the service keeps quiet)
//     settings(): JSON / setSettings(JSON): error / refreshMaster()    the background service (volume, autostart)
//     resetLevel()                        external level control (#50): offset of the target back to 0
//     save(id, base64, name, mime)        "save as" (Storage Access Framework); settle(id, error|"cancel")
//     update(): JSON / checkUpdate() / installUpdate()   self-update from the GitHub releases
//     keepScreenOn(on)                    screen stays on (firmware update, #41)
//     debuggable(): boolean               debug build (android/test-rig drives the GUI through window.__forgeRig)
//     host(): boolean                     through the host service of the head unit ROM (gui#64), not the USB port
//     portDone()                          firmware update through: the port goes back to the host service
//   window.__forgeAndroid  (this file)
//     data(base64)                        received bytes
//     gone()                              the Forge was unplugged
//     settle(id, error)                   end of an asynchronous call ("" = ok)
import { ByteQueue, LineSplitter, type Transport } from "./transport/types";
import type { ExtLevelConfig, ExtLevelState } from "./device/extlevel";
import { t } from "./i18n/index.svelte";

interface Bridge {
  present(): boolean;
  open(id: number, baud: number): void;
  write(b64: string): void;
  writeRaw(b64: string): void;
  settings(): string;
  setSettings(json: string): string;
  refreshMaster(): void;
  setBaud(baud: number): void;
  close(): void;
  save(id: number, b64: string, name: string, mime: string): void;
  update?(): string;
  checkUpdate?(): void;
  installUpdate?(): void;
  debuggable?(): boolean;
  keepScreenOn?(on: boolean): void;
  recover?(): void;
  poll?(): string;
  pollEvents?(): string;
  resetLevel?(): void;
  host?(): boolean;
  portDone?(): void;
}

const bridge = (): Bridge | null => (typeof window !== "undefined" ? ((window as unknown as { ForgeAndroid?: Bridge }).ForgeAndroid ?? null) : null);

/** running inside the Android app */
export const isAndroid = () => bridge() !== null;
/** debug build of the app: the test rig (android/test-rig, #33) may drive the GUI */
export const androidDebuggable = () => !!bridge()?.debuggable?.();
/** screen stays on while true (no-op outside the app and with older apps) */
export const androidKeepScreenOn = (on: boolean) => bridge()?.keepScreenOn?.(on);
/** the service of the app looks for the rate of the Forge again (#42); false with older apps */
/** the app talks through the host service of the head unit ROM (gui#64); false with older apps */
export const androidHost = () => !!bridge()?.host?.();
/** gui#64: the firmware update is through, the app gives the port back to the host service (no-op without it) */
export const androidPortDone = () => bridge()?.portDone?.();
export const androidRecover = () => { const b = bridge(); if (!b?.recover) return false; b.recover(); return true; };

const waiting = new Map<number, (err: string) => void>();
let nextId = 1;
let onData: ((b: Uint8Array) => void) | null = null;
let lastGot = 0;
let hurry = () => {};
let attached: (() => void) | null = null;
/** the Forge was plugged in (USB_DEVICE_ATTACHED) */
export function onAndroidAttached(fn: () => void) { attached = fn; }
/** listeners of the open transport for "the Forge was unplugged" (#34) */
const goneFns: ((why: string) => void)[] = [];

/** #42: fetch what the app holds for the page; runs on the bridge thread of the app, not its UI thread */
function pump(): boolean {
  const b = bridge();
  if (!b?.poll) return false;
  const fa = (window as unknown as { __forgeAndroid: Record<string, (...a: unknown[]) => void> }).__forgeAndroid;
  const s = b.poll();
  if (s) fa.data(s);
  const ev = b.pollEvents?.();
  if (ev && ev !== "[]") for (const [name, ...args] of JSON.parse(ev) as [string, ...unknown[]][]) if (name !== "kick") fa[name]?.(...args);
  return !!s;
}

const toB64 = (b: Uint8Array) => { let s = ""; for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode(...b.subarray(i, i + 0x8000)); return btoa(s); };
const fromB64 = (s: string) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));

if (typeof window !== "undefined")
  (window as unknown as { __forgeAndroid: unknown }).__forgeAndroid = {
    kick: () => pump(),
    data: (b64: string) => {
      // debug build: raw arrival for the test rig (#42)
      const tr = (globalThis as unknown as { __forgeTrace?: unknown[] }).__forgeTrace;
      if (tr) tr.push([Math.round(performance.now()), "data", `${b64.length} b64${onData ? "" : " (kein Empfänger)"}`]);
      onData?.(fromB64(b64));
    },
    attached: () => attached?.(),
    gone: () => { const f = [...goneFns]; goneFns.length = 0; f.forEach((x) => x("Forge unplugged")); },   // #34
    settle: (id: number, err: string) => { waiting.get(id)?.(err); waiting.delete(id); },
  };

function call(fn: (id: number) => void): Promise<string> {
  const id = nextId++;
  return new Promise((resolve) => { waiting.set(id, resolve); fn(id); });
}

export const androidPresent = () => bridge()?.present() ?? false;

/** the Forge at the USB port of the head unit; the line protocol and the bootloader's raw bytes */
export async function openAndroidSerial(baud = 38400): Promise<Transport> {
  const b = bridge();
  if (!b) throw new Error("no Android bridge");
  const err = await call((id) => b.open(id, baud));
  if (err) throw new Error(err);
  const listeners: ((l: string) => void)[] = [];
  const split = new LineSplitter((l) => listeners.forEach((f) => f(l)));
  const queue = new ByteQueue();
  const dec = new TextDecoder();
  onData = (bytes) => { queue.push(bytes); split.push(dec.decode(bytes, { stream: true })); };
  return {
    name: b.host?.() ? t("android.transportHost") : "USB (Android)",
    write: async (line) => { b.write(toB64(new TextEncoder().encode(line))); hurry(); },
    onLine: (fn) => listeners.push(fn),
    onClose: (fn) => goneFns.push(fn),
    bytes: { write: async (d) => { b.writeRaw(toB64(d)); hurry(); }, read: (ms) => queue.read(ms), flush: () => queue.flush() },
    async setBaud(r) { queue.flush(); b.setBaud(r); },
    async close() { onData = null; b.close(); },
  };
}

/** how the Android volume acts on the Forge (android/…/service/VolumeControl.kt) */
export type VolumeMode = "OFF" | "MIRROR" | "MIRROR_FIXED" | "REMOTE" | "ABSOLUTE";
/** where the service takes the speed for GALA from (#49): OFF, GPS (LocationManager); a vehicle source of
 *  the system may follow later */
export type SpeedSource = "OFF" | "GPS";
/** the GPS feed of the service (read only): OFF, NO_PERMISSION (asked when switched on), DENIED, DISABLED
 *  (location off in Android), BACKGROUND (the service may not use the location before the app was opened),
 *  NO_FIX, FIX; kmh: the smoothed speed (null without valid fix); sentMs: ms since the last set system.kmh;
 *  galaCommand: a GALA block with the command source is on */
export interface GpsFeed { state: "OFF" | "NO_PERMISSION" | "DENIED" | "DISABLED" | "BACKGROUND" | "NO_FIX" | "FIX"; kmh: number | null; sentMs: number | null; galaCommand: boolean }
export interface AndroidSettings {
  volumeMode: VolumeMode;
  rangeDb: number;
  /** upper limit of the volume modes in dB, -60..0, 0 = none (#57); missing with older apps */
  maxDb?: number;
  stepDb: number;
  autostart: boolean;
  /** gui#64: through the host service of the ROM: volume and external levels are the system's (read only) */
  host?: boolean;
  /** state of the service (read only) */
  status?: string;
  master?: number[] | null;
  masterValue?: number | null;
  /** absolute volume on the USB device (#31): possible (system app), on, last error */
  absoluteAvailable?: boolean;
  absoluteActive?: boolean;
  absoluteError?: string;
  /** GALA speed from GPS (#49); older apps leave it out */
  speedSource?: SpeedSource;
  gps?: GpsFeed;
  /** external level controls (#50): the target "sub"; older apps leave it out */
  extLevel?: ExtLevelConfig;
  extLevelState?: ExtLevelState | null;
  /** the app may show the hint as an overlay (else a toast) */
  overlayAllowed?: boolean;
}
export function androidSettings(): AndroidSettings | null {
  const b = bridge();
  if (!b) return null;
  try { return JSON.parse(b.settings()) as AndroidSettings; } catch { return null; }
}
/** "" = taken, else why not */
export function setAndroidSettings(s: Partial<AndroidSettings>): string {
  const b = bridge();
  if (!b) return "no Android bridge";
  return b.setSettings(JSON.stringify(s));
}
/** the control blocks changed: the service looks for the volume block again */
export function androidRefreshMaster() { bridge()?.refreshMaster(); }

/** external level control (#50): the offset of the target back to the base level */
export const androidResetLevel = () => bridge()?.resetLevel?.();

/** "save as" in the app; false if cancelled */
export async function androidSave(data: Uint8Array, name: string, mime = "application/octet-stream"): Promise<boolean> {
  const b = bridge();
  if (!b) return false;
  const err = await call((id) => b.save(id, toB64(data), name, mime));
  if (err === "cancel") return false;
  if (err) throw new Error(err);
  return true;
}

/** self-update of the app (android/…/update/Updater.kt) */
export type UpdateState = "IDLE" | "CHECKING" | "CURRENT" | "AVAILABLE" | "DOWNLOADING" | "INSTALLING" | "PERMISSION" | "ERROR";
export interface AndroidUpdate { current: string; code: number; state: UpdateState; latest: string | null; progress: number; error: string }
export function androidUpdate(): AndroidUpdate | null {
  const b = bridge();
  if (!b?.update) return null;
  try { return JSON.parse(b.update()) as AndroidUpdate; } catch { return null; }
}
export const checkAndroidUpdate = () => bridge()?.checkUpdate?.();
export const installAndroidUpdate = () => bridge()?.installUpdate?.();

// #42: the page fetches bytes and events itself (the UI thread of the app may hang in a slow frame)
// every 15 ms while a transport is open and bytes came in the last second, else every 250 ms (an emulated
// device spent noticeable time in the bridge calls)
if (typeof window !== "undefined" && bridge()?.poll) {
  const tick = () => { const got = pump(); if (got) lastGot = Date.now(); timer = setTimeout(tick, onData && Date.now() - lastGot < 1000 ? 15 : 250); };
  // a write expects an answer: fetch quickly from now on
  hurry = () => { lastGot = Date.now(); if (timer) clearTimeout(timer); timer = setTimeout(tick, 15); };
  let timer: ReturnType<typeof setTimeout> | null = null;
  tick();
}

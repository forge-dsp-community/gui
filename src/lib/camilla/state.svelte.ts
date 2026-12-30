// CamillaDSP on the head unit (#48): found only in the Android app, when its websocket on localhost
// answers (the ROM runs camilladsp as a system service, off by default, websocket only on request).
// The watch looks for it every 15 s until it answers once; from then on the menu item stays for the
// session. camilladsp restarts on every rate change (the service writes the devices for the new rate
// from its template), so the GUI connects again and puts the processing part the user chose back on
// ("keep", stored in localStorage), always through the safety check.
import { isAndroid } from "../android";
import { CamillaClient, camillaUrl, CAMILLA_PORT, readStatus, type CamillaStatus, type WsFactory } from "./client";
import { checkSafe, mergeProcessing, processingOf, type CamillaConfig, type Obj, type Problem } from "./config";

const KEY_PORT = "forge.camilla.port";
const KEY_PROC = "forge.camilla.proc";

const store = {
  get(k: string): string | null { try { return localStorage.getItem(k); } catch { return null; } },
  set(k: string, v: string | null) { try { if (v === null) localStorage.removeItem(k); else localStorage.setItem(k, v); } catch { /* private mode */ } },
};

export const camilla = $state({
  /** answered at least once in this session: the menu item shows */
  seen: false,
  connected: false,
  port: Number(store.get(KEY_PORT)) || CAMILLA_PORT,
  status: null as CamillaStatus | null,
  config: null as CamillaConfig | null,
  /** what the GUI put on and keeps after restarts (null = the service's configuration) */
  kept: ((): Obj | null => { try { return JSON.parse(store.get(KEY_PROC) ?? "null"); } catch { return null; } })(),
  error: "",
});

let client: CamillaClient | null = null;
let factory: WsFactory | undefined;
let watchTimer: ReturnType<typeof setTimeout> | null = null;
let pollTimer: ReturnType<typeof setInterval> | null = null;
let viewers = 0;
let version = "";

/** tests: another websocket */
export function setCamillaFactory(f: WsFactory | undefined) { factory = f; }

export function setCamillaPort(p: number) {
  const port = Math.round(p);
  if (!(port > 0 && port < 65536)) return;
  camilla.port = port;
  store.set(KEY_PORT, port === CAMILLA_PORT ? null : String(port));
  client?.close();
}

let connecting: Promise<boolean> | null = null;
function connect(): Promise<boolean> {
  if (client?.open) return Promise.resolve(true);
  connecting ??= doConnect().finally(() => { connecting = null; });
  return connecting;
}

async function doConnect(): Promise<boolean> {
  const c = new CamillaClient(camillaUrl(camilla.port), factory);
  try {
    await c.connect();
  } catch {
    camilla.connected = false;
    return false;
  }
  client = c;
  camilla.seen = true;
  camilla.connected = true;
  camilla.error = "";
  c.onClose(() => { if (client === c) { client = null; camilla.connected = false; camilla.status = null; schedule(300); } });
  version = await c.request<string>("GetVersion").catch(() => "");
  await refreshConfig();
  await reapply();
  return true;
}

/** reads the active configuration */
export async function refreshConfig() {
  if (!client?.open) return;
  try {
    const s = await client.request<string>("GetConfigJson");
    camilla.config = s ? (JSON.parse(s) as CamillaConfig) : null;
  } catch (e) { camilla.error = (e as Error).message; }
}

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

/** after a restart of camilladsp: the kept processing part again, if the active one differs */
async function reapply() {
  const cfg = camilla.config;
  if (!camilla.kept || !cfg?.devices) return;
  if (same(processingOf(cfg), camilla.kept)) return;
  const err = await apply(camilla.kept, true);
  if (err) camilla.error = err;
}

/** puts a processing part on the active devices: checked, validated by camilladsp, then set.
 *  "" = done, else the reason (the problems of the check as text). keep: put it back after restarts. */
export async function apply(proc: Obj, keep: boolean): Promise<string> {
  if (!client?.open || !camilla.config) return "not connected";
  const next = mergeProcessing(camilla.config, proc);
  const bad = checkSafe(next);
  if (bad.length) return problemsText(bad);
  try {
    await client.request("SetConfigJson", JSON.stringify(next));
  } catch (e) { return (e as Error).message; }
  setKept(keep ? processingOf(next) : null);
  await refreshConfig();
  return "";
}

/** validates a whole configuration in camilladsp without applying it (reads the coefficient files); "" = valid */
export async function validate(cfg: CamillaConfig): Promise<string> {
  if (!client?.open) return "not connected";
  const bad = checkSafe(cfg);
  if (bad.length) return problemsText(bad);
  try { await client.request("ValidateConfigJson", JSON.stringify(cfg)); return ""; } catch (e) { return (e as Error).message; }
}

export function setKept(p: Obj | null) {
  camilla.kept = p;
  store.set(KEY_PROC, p ? JSON.stringify(p) : null);
}

export async function resetClipped() { await client?.request("ResetClippedSamples").catch(() => {}); }

let problemsText = (p: Problem[]) => p.map((x) => `${x.key} ${x.at}${x.value !== undefined ? ` (${x.value})` : ""}`).join("; ");
/** the page sets the translated text of the problems */
export function setProblemsText(f: (p: Problem[]) => string) { problemsText = f; }

let polling = false;
let lastTry = 0;
async function poll() {
  if (polling) return;
  polling = true;
  try {
    // camilladsp restarts on a rate change (the socket closes): connect again, at most once a second;
    // connect() reads the configuration of the new start
    if (!client?.open) { if (Date.now() - lastTry > 1000) { lastTry = Date.now(); await connect(); } return; }
    const s = await readStatus(client, version);
    camilla.status = { ...s, configRate: Number(camilla.config?.devices?.samplerate) || 0 };
  } catch (e) { camilla.error = (e as Error).message; } finally { polling = false; }
}

/** the page shows status and levels: poll 4 times a second while it is open */
export function viewCamilla(on: boolean) {
  viewers += on ? 1 : -1;
  if (viewers > 0 && !pollTimer) { void poll(); pollTimer = setInterval(() => void poll(), 250); }
  if (viewers <= 0 && pollTimer) { clearInterval(pollTimer); pollTimer = null; viewers = 0; }
}

/** looks for camilladsp (Android app only); afterwards checks the connection every 5 s (restarts) */
let watching = false;
function schedule(ms: number) {
  if (!watching) return;
  if (watchTimer) clearTimeout(watchTimer);
  watchTimer = setTimeout(async () => {
    watchTimer = null;
    const ok = client?.open || (await connect());
    // seen before and gone: camilladsp restarts (rate change, ~0.5 s): try every second
    if (!watchTimer) schedule(ok ? 5000 : camilla.seen ? 1000 : 15000);
  }, ms);
}

export function startCamillaWatch(force = false) {
  if (watching || (!force && !isAndroid())) return;
  watching = true;
  schedule(0);
}

export function stopCamillaWatch() {
  watching = false;
  if (watchTimer) clearTimeout(watchTimer);
  watchTimer = null;
  viewCamilla(false);
  client?.close();
  client = null;
  camilla.connected = false;
}

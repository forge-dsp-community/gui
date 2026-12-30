// Application state (Svelte 5 runes): connection, device model, log, navigation.
import { ForgeClient, parseValue, type Answer, type Value } from "./protocol";
import type { ByteLink, Transport } from "./transport/types";
import { grantedPort, openWebSerial } from "./transport/webserial";
import { APP_SIZE, Bootloader, EEPROM_SIZE } from "./boot/client";
import { identifyFlash, type FlashId } from "./boot/identify";
import { deviceError, explain } from "./errors";
import { autoPort, openNativeSerial, portsNative, type PortInfo } from "./transport/native";
import { isNative } from "./native";
import { androidDebuggable, androidPortDone, androidPresent, androidRecover, androidRefreshMaster, isAndroid, openAndroidSerial } from "./android";
import { openSim, simFlavours } from "./transport/sim";
import { openWebSocket } from "./transport/websocket";
import { t } from "./i18n/index.svelte";
import { history, historyAttach, historyReset, historyTouch, redo, undo, type HistoryIo } from "./history.svelte";
import { applyAnswer, emptyModc, emptyState, forwarded, planForward, inputDefaultName, inputShortName, isPort, parseKeyInfo, masterOf, browserCache, readDevice, readGaps, readRegister, readDeviceCached, STATUS_REGS, type DeviceState, type ReadProgress,
  type SdLink, modcWrites, type Modc } from "./device";
import { DemoTransport, demoPreset, demoState } from "./device/demo";
import { restoreOrder, stateToEntries, toCfg, type Entry } from "./device/tuning";
import { saveFile } from "./saveFile";
import { holdPreset, holdState, keepHold, keptHold, type Hold } from "./device/hold";

/** in the bootloader (#17): the flash and EEPROM are read once on connecting (backup and identification) */
export interface BootState {
  version: string;
  /** reading: bytes done of total; null when finished */
  read: { done: number; total: number } | null;
  flash: Uint8Array | null;
  eeprom: Uint8Array | null;
  id: FlashId | null;
  error: string;
  /** "MODEL-PCB" to check after the update: from the firmware before, or from an original image;
   *  "" for a port image (its EEPROM keeps the identity it took) */
  identity: string;
}

export type PageId = "overview" | "car" | "device" | "mixer" | "filters" | "delay" | "modc" | "presets" | "biquads"
  | "diagnose" | "firmware" | "console" | "sdcard" | "settings" | "camilla";

export const app = $state({
  page: "overview" as PageId,
  /** the navigation as a drawer is open (narrow screens, touch skin) */
  navOpen: false,
  status: "offline" as "offline" | "connecting" | "reading" | "online",
  transportName: "",
  demo: false,
  error: "",
  progress: null as ReadProgress | null,
  /** what is known of each Forge of the chain by its number, 1 = the one at this port (#30) */
  devices: { 1: emptyState() } as Record<number, DeviceState>,
  /** the one shown (target): the pages work on it */
  get device(): DeviceState { return this.devices[this.target]; },
  set device(d: DeviceState) { this.devices[this.target] = d; },
  log: [] as { dir: "rx" | "tx"; text: string }[],
  /** registers with a write on its way */
  writing: 0,
  /** the port is in use for something else (firmware update): no status reads */
  exclusive: false,
  /** connected to the bootloader instead of a firmware (#17): only the firmware page works */
  bootloader: null as null | BootState,
  /** waiting for the Forge to come back in its bootloader (first update from the original firmware) */
  bootWait: false,
  /** another Forge of the chain is being read for the first time */
  readingChain: 0,
  /** the devices of the RS485 chain (#15): 1 = the one at this port, which is the target of everything without a device */
  chain: [] as { n: number; model: string }[],
  target: 1,
  /** the Forge whose part of a page was opened last from the overview (#30) */
  focus: 1,
  /** the Forge was left silent: a comparison or a tuning file did not get to its end (gui#57) */
  silent: null as Hold | null,
});

type Dev = 1 | 2 | 3 | 4 | 5 | 6;
/** every Forge there is a state of, the one at this port first (#30) */
export const allDevices = (): number[] => (app.chain.length ? app.chain.map((c) => c.n).filter((n) => app.devices[n]) : [app.target]);
/** "Gerät 2: " in front of a message when there is more than one */
const devPrefix = (dev: number) => (app.chain.length > 1 ? `${t("app.chainName", { n: dev })}: ` : "");

/**
 * Takes the port for something else: no status reads, and the values of the controls wait (sendNext).
 * May be nested; the port is free again when every holder has let go. Returns the release, which may be
 * called more than once. restarts: the Forge restarts meanwhile and the holder copes with a port that
 * drops out (#41); otherwise a lost connection ends it.
 */
let holds = 0, restarts = 0;
export function holdPort(o: { restarts?: boolean } = {}): () => void {
  holds++;
  if (o.restarts) restarts++;
  app.exclusive = true;
  let mine = true;
  return () => {
    if (!mine) return;
    mine = false;
    if (o.restarts) restarts--;
    if (--holds > 0) return;
    app.exclusive = false;
    for (const [reg, s] of [...slots]) advance(reg, s);   // what was moved meanwhile
  };
}

let transport: Transport | null = null;
let client: ForgeClient | null = null;

function attach(t: Transport) {
  dropWrites();
  transport = t;
  // the Android app talks through its service (WebView bridge, USB of the head unit): answers take up to
  // about a second there, sometimes longer while the Forge works through a long command; the 1.5 s of
  // the browser made the read lose answers and shift the following ones (#42)
  client = new ForgeClient(t, isAndroid() ? 4000 : 1500, isAndroid() ? 400 : 200);
  usbBaud = 38400;
  // two requests in a row without any line: page and Forge may be at different rates
  client.onMiss((n) => { if (n >= 2 && app.status !== "connecting") void recoverRate(); });
  // debug build of the app: every line with a time stamp for the test rig (#33/#42), bounded
  const trace = androidDebuggable() ? ((globalThis as unknown as { __forgeTrace?: unknown[] }).__forgeTrace ??= []) : null;
  client.onRaw((text, dir) => {
    if (trace) { trace.push([Math.round(performance.now()), dir, text.trimEnd().slice(0, 80)]); if (trace.length > 20000) trace.splice(0, 5000); }
    if (dir === "tx") lastTx = Date.now();
    if (sdBusy || isPollLine(text)) return;  // status reads and file blocks would flood the console
    app.log.push({ dir, text: text.trimEnd() });
    if (app.log.length > 400) app.log.splice(0, app.log.length - 400);
  });
  // events, lines without a request; those of other devices in the chain belong to them
  client.onAnswer((a) => {
    const d = app.devices[a.device];
    if (!d) return;
    applyAnswer(d, a);
    keepWritten(a.device);
    if (a.kind === "event" && a.register === "preset.loaded") presetLoaded(a.device);
  });
  app.transportName = t.name;
  // #34: unplugged, switched off, bridge restarted: offline instead of a frozen "online"
  t.onClose?.((why) => { if (transport === t) void connectionLost(why); });
}

let lastKind: "usb" | "esp" | "demo" | "sim" | null = null;
async function connectionLost(why: string) {
  // #41: a firmware update resets the Forge into its bootloader; the USB adapter may drop out for a
  // moment (Android: the service opens it again by itself). The update handles that and reports its
  // own errors; disconnecting here broke it and started the reading of a Forge in its bootloader.
  if (restarts > 0 || app.bootloader) {
    app.log.push({ dir: "rx", text: `(connection dropped during the update: ${why})` });
    return;
  }
  const kind = lastKind;
  dropWrites();
  await disconnect();
  app.error = t("app.connectionLost", { why });
  // the ESP32 bridge comes back by itself after a restart: try again for a minute
  // (USB: the Android app connects on the attach event, the browser on the next click)
  if (kind === "esp")
    for (let i = 0; i < 12 && app.status === "offline" && !transport; i++) {
      await sleep(5000);
      if (app.status === "offline" && !transport) await connect("esp");
    }
}

// --- USB: Web Serial in the browser, the app's own serial port in the desktop app ----------------------
/** port choice of the desktop app, shown by App.svelte (PortPicker) */
export const portChoice = $state<{ ports: PortInfo[] | null; resolve: ((p: PortInfo | null) => void) | null }>({ ports: null, resolve: null });
export async function refreshPorts() { if (portChoice.resolve) portChoice.ports = await portsNative(); }
async function openUsb() {
  if (isAndroid()) return openAndroidSerial();   // the Android app (#29)
  if (!isNative()) return openWebSerial();
  const ports = await portsNative();
  let p = autoPort(ports);
  if (!p) {
    p = await new Promise<PortInfo | null>((resolve) => { portChoice.ports = ports; portChoice.resolve = resolve; });
    portChoice.ports = null; portChoice.resolve = null;
  }
  if (!p) throw new Error(t("common.noPortChosen"));
  return openNativeSerial(p.name);
}
/** USB is possible: Web Serial in the browser, always in the desktop app */
export const usbAvailable = () => isNative() || isAndroid() || (typeof navigator !== "undefined" && "serial" in navigator);

/** flavours of the simulator next to the page (tools/sim of the firmware), see App.svelte */
export const sim = $state<{ flavours: string[]; flavour: string }>({ flavours: [], flavour: "" });
export async function findSim() {
  sim.flavours = await simFlavours();
  sim.flavour = sim.flavours.includes(sim.flavour) ? sim.flavour : (sim.flavours.find((f) => f === "V40-96ELN") ?? sim.flavours[0] ?? "");
}

/** counts connects and disconnects: what is still running for an earlier one stops (gui#57) */
let session = 0;
class Outdated extends Error {}

export async function connect(kind: "usb" | "esp" | "demo" | "sim") {
  if (app.status !== "offline") return;   // a second click while it connects
  const my = ++session;
  const still = () => { if (my !== session) throw new Outdated(); };
  app.error = "";
  lastKind = kind;
  app.status = "connecting";
  try {
    if (kind === "demo") {
      attach(new DemoTransport());
      app.device = demoState();
      app.demo = true;
    } else {
      const tr = kind === "usb" ? await openUsb() : kind === "sim" ? await openSim(sim.flavour) : await openWebSocket();
      if (my !== session) { await tr.close().catch(() => undefined); return; }
      attach(tr);
      app.demo = false;
      if (kind === "usb") {
        // the bootloader instead of a firmware: still talking to it from before, or waiting at its start
        let bl = await findBootloader(tr, 0);
        still();
        if (!bl) {
          await tr.write("\r\n");                       // end what the probe left in the line buffer
          // still at the fast rate of a page that was closed or reloaded (the Forge falls back to
          // 38400 only after 30 s without a line): ask there before looking for the bootloader
          if (!(await firmwareAnswers(1)) && !(await atFastRate(tr))) bl = await findBootloader(tr, 3000);
          if (!bl && !(await firmwareAnswers())) throw new Error(t("app.noForgeAnswers"));
        }
        still();
        if (bl) {
          await bootloaderMode(bl);
          return;
        }
        await usbFast();
        still();
      }
      app.status = "reading";
      const d = await readAll();
      still();
      app.device = d;
      await ensureIdentity();
      await readMaster();
      still();
      app.progress = null;
      if (!app.device.identity.keyInfo && !app.device.identity.firmware) throw new Error(t("app.noForgeAnswers"));
    }
    loadInNames();
    app.status = "online";
    findSilent();
    historyReset();
    await findChain();
  } catch (e) {
    if (e instanceof Outdated || my !== session) return;   // disconnected meanwhile, which has cleaned up
    app.error = explain(e);
    await disconnect();
  }
}

/** the whole device with the reading screen; stored settings that have not changed since the last visit come
 * from this browser (gui#81). fresh: all of it from the device. The simulator is fast and forgetful: always read. */
async function readAll(fresh = false, dev = app.target): Promise<DeviceState> {
  const c = client!, link = c.at(dev as Dev);
  const progress = (p: ReadProgress) => { if (client === c) app.progress = p; };
  const d = lastKind === "sim" ? await readDevice(link, progress)
    : await readDeviceCached(link, browserCache, `${__APP_VERSION__} ${__APP_COMMIT__}`, progress, fresh);
  // the lists the pages work with, once more when something is missing; then say so (gui#57)
  for (const reg of readGaps(d)) for (const a of await link.get(reg).catch(() => [])) applyAnswer(d, a);
  const gaps = readGaps(d);
  if (gaps.length && client === c && d.identity.keyInfo) app.error = devPrefix(dev) + t("app.readIncomplete", { list: gaps.join(", ") });
  return d;
}

let closing: Promise<void> | null = null;
export function disconnect(): Promise<void> {
  return (closing ??= close().finally(() => { closing = null; }));
}
async function close() {
  session++;
  flushWrites();
  while (app.writing > 0 && holds === 0) await sleep(20);   // the end of a drag still reaches the Forge
  dropWrites();
  for (const f of [...presetWait.values()]) f();   // no event will come any more
  await usbSlow().catch(() => undefined);   // the original GUI finds it at 38400 at once
  await transport?.close().catch(() => undefined);
  transport = null;
  client = null;
  app.bootloader = null;
  app.chain = [];
  app.target = 1;
  app.devices = { 1: emptyState() };
  app.readingChain = 0;
  app.status = "offline";
  app.progress = null;
  app.demo = false;
  app.transportName = "";
}

/** everything read again without the reading screen (the page stays, e.g. after a preset change) */
/** a preset comparison loads another preset and back: the undo steps stay valid */
let keepHistory = false;
export async function reloadQuiet(dev = app.target) {
  const c = client;
  if (!c || app.demo) return;
  const release = holdPort();   // no status reads in between
  try {
    const d = await readDevice(c.at(dev as Dev));
    if (client !== c) return;
    dropHeld(dev);
    app.devices[dev] = d;
    await readMaster(dev);
    loadInNames();
    if (!keepHistory) historyReset();
  } finally {
    release();
  }
}

/**
 * The identity decides which pages and functions the GUI offers (port firmware or original). A slow
 * line (Android VM, a Forge busy after a restart) can answer it only after the read moved on; the
 * answer then went to the replaced state. Asked again with more time when it is missing (#40).
 */
async function ensureIdentity(dev = app.target) {
  const c = client?.at(dev as Dev), d = app.devices[dev];
  if (!c) return;
  for (const reg of ["system.firmware", "system.firmware.port"]) {
    const have = reg === "system.firmware" ? d.identity.firmware : d.identity.port;
    if (have) continue;
    for (let i = 0; i < 2; i++) {
      const r = await c.get(reg, { timeoutMs: 4000 }).catch(() => []);
      for (const a of r) applyAnswer(d, a);
      if (r.some((a) => a.kind === "get" || a.kind === "error")) break;
    }
  }
}

export async function reload() { await readAgain(true); }
/** the button: every Forge of the chain, also one that was added or came back meanwhile */
export async function reloadAll() {
  await reload();
  if (app.status === "online" && !app.demo) await findChain(true);
}
async function readAgain(fresh: boolean) {
  if (!client || app.demo) return;
  const c = client;
  flushWrites();
  app.bootloader = null;   // a firmware runs again (after an update)
  app.status = "reading";
  const d = await readAll(fresh);
  if (client !== c) return;
  dropHeld(app.target);
  app.device = d;
  await ensureIdentity();
  await readMaster();
  app.progress = null;
  app.status = "online";
  findSilent();
  historyReset();
}

// --- preset changes (forge-dsp-firmware#66) --------------------------------------------------------
// The Forge sends "#.1 preset.loaded=N" when a preset is completely loaded (sound back on). The GUI
// waits for it after its own change, and reads everything again after a change on the device
// (rotary encoder, remote, control block) as well.
const presetWait = new Map<number, () => void>();   // by device
function presetLoaded(dev: number) {
  const wait = presetWait.get(dev);
  if (wait) { wait(); return; }
  if (app.status === "online" && !app.exclusive && !app.demo) void reloadQuiet(dev).catch((e) => (app.error = explain(e)));
}
/**
 * Load preset n (0-based), on every Forge of the chain unless devs names some (#30). No status reads
 * meanwhile: a Forge neither answers nor passes anything on while it loads. So the farthest gets the
 * command first, and if one refuses, those before it keep their preset.
 */
export async function loadPreset(n: number, devs = allDevices()): Promise<string> {
  const c = client;
  if (!c) return t("common.notConnected");
  flushWrites();   // the end of a drag still belongs to the preset before
  const release = holdPort();
  const sent: { dev: number; done: Promise<void> }[] = [];
  try {
    let err = "";
    for (const dev of [...devs].sort((a, b) => b - a)) {
      let fallback: ReturnType<typeof setTimeout> | undefined;
      const done = new Promise<void>((r) => { presetWait.set(dev, r); fallback = setTimeout(r, 30000); })   // older firmware: no event
        .finally(() => clearTimeout(fallback));   // #39: the 30 s fallback timer is not left behind
      const e = await writeOnce("preset.loaded", n, undefined, dev);
      if (e) { err = devPrefix(dev) + e; presetWait.get(dev)?.(); break; }
      sent.unshift({ dev, done });
      app.devices[dev].preset.loaded = n;   // the demo reads nothing back; on a device the read below confirms it
    }
    if (app.demo) return err;
    for (const { dev, done } of sent) await (dev === sent[0].dev ? done : Promise.race([done, presetAnswers(c, dev, n)]));
    // still held: a value moved meanwhile was meant for the preset before
    for (const { dev } of sent) { presetWait.delete(dev); if (client === c) await reloadQuiet(dev); }
    return err;
  } finally {
    for (const dev of devs) presetWait.delete(dev);
    release();
  }
}
/** the event of a Forge further down can be lost while the one before it loads: ask it as well */
async function presetAnswers(c: ForgeClient, dev: number, n: number) {
  for (let i = 0; i < 20 && client === c && presetWait.has(dev); i++) {
    const a = await c.at(dev as Dev).get("preset.loaded").catch(() => []);
    if (a.some((x) => x.kind === "get" && Number(x.value) === n)) return;
    await sleep(500);
  }
}

/**
 * Preset n next to the loaded one (#24): the Forge holds only the loaded preset in its DSPs, so
 * preset n is loaded, read and the loaded one loaded again. Both as register entries.
 * back: the loaded preset could not be loaded again (the device now runs preset n).
 */
export async function comparePreset(n: number, dev = app.target): Promise<{ a: Entry[]; b: Entry[]; err: string; back: boolean }> {
  const a = stateToEntries(app.devices[dev]), was = app.devices[dev].preset.loaded;
  if (app.demo) return { a, b: stateToEntries(demoPreset(n)), err: "", back: false };
  if (was === null || was === n) return { a, b: a, err: "", back: false };
  const only = [dev];   // the others go on playing
  if (app.silent) return { a, b: [], err: t("app.silentFirst"), back: false };   // it would end with sound
  keepHistory = true;
  const release = holdPort();
  await silence({ what: "compare", preset: was, other: n }, dev);   // the other preset is read, not heard (gui#57)
  try {
    let err = await loadPreset(n, only).catch((e) => explain(e));
    if (err) return { a, b: [], err, back: false };
    const b = stateToEntries(app.devices[dev]);
    err = await loadPreset(was, only).catch((e) => explain(e));
    if (err) err = await loadPreset(was, only).catch((e) => explain(e));   // once more: the wrong preset must not stay
    return { a, b, err, back: !!err };
  } finally {
    keepHistory = false;
    await soundOn(dev);
    release();
  }
}

/**
 * All outputs silent during a series of changes, on top of the mutes of the preset and across preset
 * changes: system.cfg.change=on, as the original GUI does. The Forge stays silent when the connection is lost
 * meanwhile (a restart ends it, the firmware by itself only after about half an hour), so it is remembered.
 */
async function silence(h: Omit<Hold, "key" | "at">, dev: number) {
  keepHold({ ...h, key: app.devices[dev].identity.keyInfo ?? "", at: Date.now() });
  await writeRaw("system.cfg.change", "on", dev);
}
/** the end of silence(): sound again after about a second. Not reached: app.silent says so on every page */
async function soundOn(dev = app.target): Promise<string> {
  const err = (await writeRaw("system.cfg.change", "off", dev)) && (await writeRaw("system.cfg.change", "off", dev));
  app.silent = err ? keptHold() : null;
  if (!err) keepHold(null);
  return err;
}
/** after reading a device: did this browser leave it silent? */
function findSilent() {
  const h = app.demo ? null : keptHold();
  const s = h ? Object.values(app.devices).map((d) => holdState(h, d)).find((x) => x !== "other") : null;
  app.silent = s === "here" ? h : null;
  if (s === "over") keepHold(null);
}
/** the Forge app.silent is about */
export const silentDevice = (): number => Number(Object.keys(app.devices).find((n) => (app.devices[Number(n)].identity.keyInfo ?? "") === app.silent?.key) ?? app.target);
/** the button of the message: back to the preset of before, then sound */
export async function endSilence(): Promise<void> {
  const h = app.silent;
  if (!h || app.status !== "online" || app.exclusive) return;
  const release = holdPort(), dev = silentDevice();
  try {
    const n = holdPreset(h, app.devices[dev].preset.loaded);
    if (n !== null) {
      await writeRaw("system.cfg.change", "on", dev);   // it may have run out meanwhile
      const err = await loadPreset(n, [dev]).catch((e) => explain(e));
      if (err) { app.error = t("presets.loadRefusedErr", { err }); return; }
    }
    const err = await soundOn(dev);
    if (err) app.error = err;
  } finally {
    release();
  }
}
/** the message is closed without doing anything */
export function forgetSilence() { keepHold(null); app.silent = null; }

/**
 * Writes the entries of a tuning file (gui#57): silent meanwhile, filters before levels and mutes last
 * (restoreOrder), what was refused once more at the end. If something still fails, the outputs are muted
 * instead of getting the mutes of the file: a speaker could be without its crossover. Reads everything
 * again. bad: entries not written; muted: the outputs were muted for that.
 */
export async function restoreTuning(todo: Entry[], step: (done: number) => void, dev = app.target): Promise<{ bad: number; muted: boolean }> {
  if (!client) throw new Error(t("common.notConnected"));
  flushWrites();
  const release = holdPort();
  try {
    await silence({ what: "restore" }, dev);
    const [mutes, values] = [todo.filter(([r]) => r.startsWith("mute.")), restoreOrder(todo.filter(([r]) => !r.startsWith("mute.")))];
    let failed: Entry[] = [], done = 0;
    for (const e of values) { if (await writeRaw(...e, dev)) failed.push(e); step(++done); }
    const again = failed;
    failed = [];
    for (const e of again) if (await writeRaw(...e, dev)) failed.push(e);
    let bad = failed.length;
    const muted = bad > 0;
    if (muted) for (let ch = 1; ch <= app.devices[dev].mute.length; ch++) await writeRaw(`mute.out.${ch}`, "1", dev);
    else for (const e of mutes) { if ((await writeRaw(...e, dev)) && (await writeRaw(...e, dev))) bad++; step(++done); }
    return { bad, muted };
  } finally {
    await soundOn(dev);
    release();
    await reloadQuiet(dev).catch((e) => { app.error = explain(e); });   // the page stays, and with it the result
  }
}

// --- outputs from the keyboard (#24) ---------------------------------------------------------------
/** mute or polarity of output ch on/off */
export function toggleOut(kind: "mute" | "phase", ch: number, dev = app.target) {
  const d = app.devices[dev];
  if (app.status !== "online" || app.bootloader || ch < 1 || ch > d.mute.length) return;
  const v = d[kind][ch - 1] ? 0 : 1;
  d[kind][ch - 1] = v;
  write(`${kind}.out.${ch}`, v, dev);
}
let mutedBefore: Record<number, number[]> | null = null;   // by device
/** all outputs of every Forge muted; once more: the mutes as they were before */
export function muteAll() {
  const devs = allDevices().filter((n) => app.devices[n].mute.length);
  if (app.status !== "online" || app.bootloader || !devs.length) return;
  const all = devs.every((n) => app.devices[n].mute.every((m) => m)), before = mutedBefore;
  if (!all) mutedBefore = Object.fromEntries(devs.map((n) => [n, [...app.devices[n].mute]]));
  for (const n of devs) {
    const d = app.devices[n];
    const want = all ? before?.[n] ?? d.mute.map(() => 0) : d.mute.map(() => 1);
    want.forEach((v, i) => { if (d.mute[i] !== v) { d.mute[i] = v; write(`mute.out.${i + 1}`, v, n); } });
  }
}
/** the loaded preset as a tuning file (.cfg of the original GUI); in a chain a file per Forge */
export function saveTuningFile(dev?: number) {
  if (dev === undefined) { for (const n of allDevices()) saveTuningFile(n); return; }
  const d = app.devices[dev], loaded = d.preset.loaded;
  const cfg = toCfg(d.identity.model, stateToEntries(d), [
    `Forge DSP ${d.identity.model}, Preset ${loaded !== null ? loaded + 1 : "?"}, ${new Date().toISOString().slice(0, 16)}`,
    `forge-dsp-gui-ng ${__APP_VERSION__} (${__APP_COMMIT__})`]);
  saveFile(cfg, `forge${app.chain.length > 1 ? dev : ""}-${d.identity.model}-preset${loaded !== null ? loaded + 1 : ""}-${new Date().toISOString().slice(0, 10)}.cfg`, "text/plain");
}

// --- undo / redo (#24) ----------------------------------------------------------------------------
historyAttach(() => allDevices().map((n) => [n, app.devices[n]]));
export { history };
const historyIo: HistoryIo = {
  writeRaw,
  async applied(reg, text, dev) {
    // the control blocks read back (hex fields in the text); everything else as written
    if (reg.startsWith("modc.") && !app.demo) return query(reg, dev);
    try { applyAnswer(app.devices[dev], { kind: "get", device: dev, register: reg.replace(/\.calc$/, ""), value: parseValue(text), raw: "" }); }
    catch { await query(reg.replace(/\.calc$/, ""), dev); }
  },
  async idle() { while (app.writing > 0) await new Promise((r) => setTimeout(r, 50)); },
};
export async function undoChange() { const e = await undo(historyIo); if (e) app.error = e; }
export async function redoChange() { const e = await redo(historyIo); if (e) app.error = e; }

// --- faster USB-COM (forge-dsp-firmware#62) -------------------------------------------------------
/** the port firmware switches its USB-COM up to 460800 Bd on request (not stored: 38400 again after
 *  a restart or 30 s without a line); the original firmware answers "unknown command" */
export const USB_FAST = 460800;
let usbBaud = 38400;
let lastTx = 0;
export async function usbFast() {
  const tr = transport, c = client;
  // the Android app: its service switches the rate (it connected first); the GUI switching as well left
  // both sides apart (#42)
  if (isAndroid()) return;
  if (!tr?.setBaud || !c || usbBaud === USB_FAST) return;
  const ok = (await c.set("system.baud.usb", USB_FAST / 1200, { timeoutMs: 1000 }).catch(() => [])).some((a) => a.kind === "info");
  if (!ok) {
    // no confirmation seen: the Forge may have switched all the same (a lost line); talk at the
    // rate it is at, never stay apart
    if ((await c.get("system.ping", { timeoutMs: 400 }).catch(() => [])).some((a) => a.kind === "get")) return;
    await atFastRate(tr);
    return;
  }
  await new Promise((r) => setTimeout(r, 30));   // the answer has left, the Forge switches
  await tr.setBaud(USB_FAST);
  usbBaud = USB_FAST;
  if ((await c.get("system.ping", { timeoutMs: 800 }).catch(() => [])).some((a) => a.kind === "get")) {
    c.quietMs = isAndroid() ? 400 : 100;   // lines of a wildcard answer come some ms apart at this rate (#21); Android: the bridge (#42)
    return;
  }
  // no answer at the fast rate: back (the Forge falls back by itself after 30 s at the latest)
  await tr.setBaud(38400);
  usbBaud = 38400;
}
/** back to 38400 (before a firmware update: the bootloader measures the rate itself) */
export async function usbSlow() {
  const tr = transport, c = client;
  // the Android app: the GUI does not know the rate the service set, so always (bootloader: 38400)
  if (!tr?.setBaud || !c || (usbBaud === 38400 && !isAndroid())) return;
  c.quietMs = isAndroid() ? 400 : 200;
  await c.set("system.baud.usb", 32, { timeoutMs: 600 }).catch(() => []);
  await new Promise((r) => setTimeout(r, 30));
  await tr.setBaud(38400);
  usbBaud = 38400;
}
/** after the Forge restarted by itself (backup restored, …): it comes back at 38400; read it again */
export async function afterRestart(dev = 1) {
  const tr = transport, c = client;
  if (!tr || !c || app.demo) return;
  if (dev > 1) {   // behind the slave port: the line to the first Forge stays as it is (#30)
    const release = holdPort();
    try {
      await new Promise((r) => setTimeout(r, 4000));
      for (let i = 0; i < 40 && !(await query("system.firmware", dev)).some((a) => a.kind === "get"); i++) await new Promise((r) => setTimeout(r, 1000));
      await reloadQuiet(dev);
    } catch (e) {
      app.error = explain(e);
    } finally {
      release();
    }
    return;
  }
  app.status = "reading";
  if (usbBaud !== 38400 && tr.setBaud) { await tr.setBaud(38400); usbBaud = 38400; c.quietMs = isAndroid() ? 400 : 200; }
  await new Promise((r) => setTimeout(r, 4000));
  for (let i = 0; i < 40 && !(await firmwareAnswers()); i++) await new Promise((r) => setTimeout(r, 1000));
  try {
    await usbFast();
    await reload();
    loadInNames();
  } catch (e) {
    app.error = explain(e);
    app.status = "online";
  }
}

// keep the fast rate: a line at least every 10 s, also while the tab is hidden (no status reads then)
if (typeof window !== "undefined") setInterval(() => {
  if (usbBaud !== 38400 && client && !app.exclusive && Date.now() - lastTx > 10000)
    client.get("system.ping", { target: 1 }).catch(() => []);
}, 2000);

/**
 * Page and Forge at different rates: the Forge went back to 38400 while the tab was hidden (browsers
 * slow its timers down, the keepalive misses the 30 s of the firmware), or a confirmation of
 * system.baud.usb arrived too late (the Forge busy for a moment) and only one side switched.
 * Checked after two requests in a row without any line and when the tab is shown again: asked at
 * the present rate, then at the other one; the one where the Forge answers is kept.
 */
let recovering = false;
export async function recoverRate() {
  const tr = transport, c = client;
  // #41: not while the port is in use for something else (firmware update: its bytes go to the
  // bootloader, a ping in between broke the update in the Android app)
  if (recovering || !tr?.setBaud || !c || app.bootloader || app.demo || app.exclusive) return;
  recovering = true;
  try {
    if (isAndroid()) {   // the service finds the rate (#42); the GUI only waits for the answer
      const ok = await c.get("system.ping", { target: 1, timeoutMs: 3000 }).then((a) => a.some((x) => x.kind === "get")).catch(() => false);
      if (!ok && androidRecover()) await new Promise((r) => setTimeout(r, 4000));
      return;
    }
    const ping = (ms: number) => c.get("system.ping", { target: 1, timeoutMs: ms }).then((a) => a.some((x) => x.kind === "get")).catch(() => false);
    // a slow line is not a wrong rate: the Android app waits longer before it switches (#42; with 600 ms
    // it switched on slow answers, and then the rate was really wrong)
    const slow = isAndroid();
    if (await ping(slow ? 3000 : 600)) return;
    if (slow && (await ping(3000))) return;
    const now = usbBaud, other = now === USB_FAST ? 38400 : USB_FAST;
    await tr.setBaud(other);
    await tr.write("\r\n");
    if (await ping(slow ? 3000 : 800)) {
      usbBaud = other;
      c.quietMs = isAndroid() ? 400 : other === USB_FAST ? 100 : 200;
      lastTx = Date.now();
      if (other === 38400) await usbFast();   // and up again
    } else {
      await tr.setBaud(now);   // not there either (busy, or switched off): stay
    }
  } catch {
    /* #34: the port went away meanwhile; its onClose reports it */
  } finally {
    recovering = false;
  }
}
if (typeof document !== "undefined")
  document.addEventListener("visibilitychange", () => { if (!document.hidden) void recoverRate(); });

// --- devices in the RS485 chain (#15) ------------------------------------------------------------
/** further Forge behind the slave port answer as .2, .3, … (firmware cmd_route.c); 1 is this one */
const CHAIN_MAX = 6;
export async function findChain(fresh = false) {
  const c = client;
  if (!c) return;
  const found: { n: number; model: string }[] = [{ n: 1, model: app.devices[1]?.identity.model ?? "" }];
  const release = holdPort();
  try {
    for (let n = 2; n <= CHAIN_MAX; n++) {
      const target = n as Dev;
      const ping = await c.get("system.ping", { target, timeoutMs: 600 }).catch(() => []);
      if (!ping.some((a) => a.kind === "get")) break;
      const key = (await c.get("system.key.info", { target, timeoutMs: 800 }).catch(() => [])).find((a) => a.kind === "get");
      found.push({ n, model: parseKeyInfo(String(key?.value ?? "")).model });
    }
    if (client !== c) return;
    if (!found.some((f) => f.n === app.target)) { app.target = 1; c.target = 1; }
    for (const n of Object.keys(app.devices).map(Number)) if (!found.some((f) => f.n === n)) delete app.devices[n];
    app.chain = found.length > 1 ? found : [];
    // every Forge is there before the pages show them: all levels, one master, one preset (#30)
    for (const { n } of app.chain) if (!app.devices[n] || (fresh && n !== app.target)) await readChained(c, n, fresh);
  } finally {
    if (client === c) { app.readingChain = 0; app.progress = null; if (app.status === "reading") app.status = "online"; }
    release();
  }
  if (client !== c || !app.chain.length) return;
  loadInNames();
  findSilent();
  historyReset();
}
async function readChained(c: ForgeClient, n: number, fresh: boolean) {
  if (app.demo) { app.devices[n] = demoState(n); return; }
  app.readingChain = n;
  app.status = "reading";
  const d = await readAll(fresh, n);
  if (client !== c) return;
  if (!d.identity.keyInfo && !d.identity.firmware) { app.error = t("app.chainNoAnswer", { n }); return; }
  app.devices[n] = d;
  await ensureIdentity(n);
  await readMaster(n);
}
/** a Forge further down no longer answers (switched off, cable out): it and those behind it leave the pages */
function chainLost(n: number) {
  if (app.target >= n) { app.target = 1; client!.target = 1; }
  const left = app.chain.filter((c) => c.n < n);
  app.chain = left.length > 1 ? left : [];
  for (const k of Object.keys(app.devices).map(Number)) if (k >= n) delete app.devices[k];
  for (const [key, s] of [...slots]) if (s.dev >= n) { clearTimeout(s.timer); slots.delete(key); app.writing--; }
  historyReset();
  app.error = t("app.chainLost", { n });
}

// --- bootloader (#17) -----------------------------------------------------------------------------
/** the identity the device reported before it went into the bootloader (not readable there) */
let lastIdentity = { keyInfo: "", model: "", pcb: "" };
async function firmwareAnswers(tries = 2): Promise<boolean> {
  for (let i = 0; i < tries; i++) {
    const r = await client?.get("system.firmware").catch(() => []) ?? [];
    if (r.length) return true;
  }
  return false;
}
/** the firmware answers at USB_FAST: stay there (usbFast then has nothing to do); else back to 38400 */
async function atFastRate(tr: Transport): Promise<boolean> {
  if (!tr.setBaud || !client || isAndroid()) return false;   // Android: the service found the rate
  await tr.setBaud(USB_FAST);
  await tr.write("\r\n");
  if ((await client.get("system.ping", { timeoutMs: 600 }).catch(() => [])).some((a) => a.kind === "get")) {
    usbBaud = USB_FAST;
    client.quietMs = isAndroid() ? 400 : 100;
    lastTx = Date.now();
    return true;
  }
  await tr.setBaud(38400);
  return false;
}
/** the page goes away (closed, reloaded): ask the Forge back to 38400, as far as the browser lets it */
// (not in the Android app: the service keeps the line and its rate; the activity is recreated, e.g. after
// the USB permission dialog, and that switch went right through its connect, #42)
if (typeof window !== "undefined") window.addEventListener("pagehide", () => { flushWrites(); if (!isAndroid()) void usbSlow().catch(() => undefined); });

/** the bootloader on this port: already in contact (400 ms), or waiting at its start (autobaud for burstMs) */
async function findBootloader(t: Transport, burstMs: number): Promise<Bootloader | null> {
  if (!t.bytes) return null;
  try {
    await new Bootloader(t.bytes, 400).bootloaderVersion();
    return new Bootloader(t.bytes);
  } catch { /* no frame back */ }
  if (!burstMs) return null;
  const bl = new Bootloader(t.bytes);
  return (await bl.connect(burstMs)) ? bl : null;
}
async function bootloaderMode(bl: Bootloader) {
  browserCache.clear();   // its EEPROM may be written back here, and with it an older number (gui#81)
  const v = await bl.bootloaderVersion();
  const st = emptyState();
  Object.assign(st.identity, lastIdentity);
  app.device = st;
  const total = APP_SIZE + EEPROM_SIZE;
  app.bootloader = { version: `${v[0]}.${v[1]}`, read: { done: 0, total }, flash: null, eeprom: null, id: null, error: "",
    identity: lastIdentity.model && lastIdentity.pcb ? `${lastIdentity.model}-${lastIdentity.pcb}` : "" };
  app.page = "firmware";
  app.progress = null;
  app.status = "online";
  lastIdentity = { keyInfo: "", model: "", pcb: "" };
  void readBoot(bl, app.bootloader, total);   // in the background, the page shows the progress
}
async function readBoot(bl: Bootloader, b: BootState, total: number) {
  const release = holdPort({ restarts: true });
  try {
    const flash = await bl.readFlash(0, APP_SIZE, (d) => (b.read = { done: d, total }));
    const eeprom = await bl.readEeprom(0, EEPROM_SIZE, (d) => (b.read = { done: APP_SIZE + d, total }));
    const id = identifyFlash(flash);
    Object.assign(b, { flash, eeprom, id, read: null });
    if (!app.device.identity.model && id.model) {
      Object.assign(app.device.identity, { model: id.model, pcb: id.pcb });
      if (id.kind === "original") b.identity = `${id.model}-${id.pcb}`;
    }
  } catch (e) {
    b.error = explain(e);
    b.read = null;
  } finally {
    release();
  }
}
/** resolves when the read-out of the bootloader mode is finished (at once outside it) */
export async function bootReadDone(): Promise<void> {
  while (app.bootloader?.read) await new Promise((r) => setTimeout(r, 200));
}
/** leave the bootloader: the firmware in the flash starts, then everything is read in */
export async function leaveBootloader() {
  const t = transport;
  if (!t?.bytes || !app.bootloader) return;
  await new Bootloader(t.bytes).startApplication();
  app.bootloader = null;
  app.status = "reading";
  await new Promise((r) => setTimeout(r, 3000));
  try {
    for (let i = 0; i < 20 && !(await firmwareAnswers()); i++) await new Promise((r) => setTimeout(r, 500));
    await reload();
  } catch (e) {
    app.error = explain(e);
    await disconnect();
  } finally {
    androidPortDone();   // gui#64: the port back to the host service of the ROM
  }
}

/** the USB port of the Forge, if it is there; without asking (allowed before / the only CP2102) */
async function reopenUsb(): Promise<Transport | null> {
  try {
    if (isAndroid()) return androidPresent() ? await openAndroidSerial() : null;
    if (isNative()) {
      const p = autoPort(await portsNative());
      return p ? await openNativeSerial(p.name) : null;
    }
    const p = await grantedPort();
    return p ? await openWebSerial(38400, p) : null;
  } catch {
    return null;   // still enumerating, or taken by another program
  }
}
async function usbPresent(): Promise<boolean> {
  if (isAndroid()) return androidPresent();
  return isNative() ? !!autoPort(await portsNative().catch(() => [])) : !!(await grantedPort());
}

export type BootWaitState = "off" | "on" | "found" | "noBoot";
/**
 * First update from the original firmware (#17): it cannot start the bootloader itself. The port
 * is closed, the user switches the Forge off (its USB chip goes with it), holds the button and
 * switches it on again; the port is opened as soon as it is back and the bootloader is called
 * (autobaud) until it answers. ctl.skipOff: the port did not go away (go on anyway);
 * ctl.port: a port the user picked by hand (browsers without getPorts).
 */
export async function waitForBootloader(ctl: { signal: AbortSignal; onState(s: BootWaitState): void; skipOff?: boolean;
  port?: () => Promise<Transport | null> }): Promise<boolean> {
  lastIdentity = { keyInfo: app.device.identity.keyInfo, model: app.device.identity.model, pcb: app.device.identity.pcb };
  app.bootWait = true;
  const release = holdPort({ restarts: true });
  const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
  try {
    await transport?.close().catch(() => undefined);
    transport = null; client = null;
    app.status = "connecting";
    ctl.onState("off");
    while (!ctl.signal.aborted && !ctl.skipOff && (await usbPresent())) await sleep(300);
    ctl.onState("on");
    let since = Date.now();
    while (!ctl.signal.aborted) {
      const t = (await ctl.port?.()) ?? (await reopenUsb());
      if (!t) { await sleep(300); continue; }
      attach(t);
      const bl = new Bootloader(t.bytes!);
      if (await bl.connect(1500)) {
        ctl.onState("found");
        await bootloaderMode(bl);
        return true;
      }
      // the port is there but no bootloader: the firmware started (button not held); keep trying
      if (Date.now() - since > 6000) ctl.onState("noBoot");
      await t.close().catch(() => undefined);
      transport = null; client = null;
      if (!(await usbPresent())) { since = Date.now(); ctl.onState("on"); }
      await sleep(300);
    }
    return false;
  } finally {
    app.bootWait = false;
    release();
    if (!app.bootloader) await disconnect();
  }
}

// --- master volume (GUI-#3): the event values of the MODC volume block -------------------------------
/** events of the master to read: both volume events of the volume block */
const masterRegs = (dev: number) => {
  const m = masterOf(app.devices[dev]);
  return m ? [...new Set([m.odd, m.even])].map((e) => `event.${e}.value`) : [];
};
async function readMaster(dev = app.target) {
  const c = client?.at(dev as Dev);
  if (!c) return;
  for (const r of masterRegs(dev))
    try { for (const a of await c.get(r)) applyAnswer(app.devices[dev], a); } catch { /* no answer: shown as unknown */ }
}
/** master as event value 0..255 (255 = 0 dB); both events of the volume block of every Forge, throttled like a fader */
export function setMaster(v: number) {
  for (const dev of allDevices()) {
    const m = masterOf(app.devices[dev]);
    if (!m) continue;
    for (const e of new Set([m.odd, m.even])) {
      app.devices[dev].events[e] = v;
      write(`event.${e}.value`, v, dev);
    }
  }
}
/** the master of the chain as one value: from the first Forge that has one. off: the others, with their own
 *  value, or null without a volume block: the master does not reach them (#30) */
export function chainMaster(): { dev: number; value: number | undefined; off: { dev: number; value: number | null }[] } | null {
  const all = allDevices().map((dev) => { const m = masterOf(app.devices[dev]); return { dev, has: !!m, value: m ? app.devices[dev].events[m.odd] : undefined }; });
  const first = all.find((x) => x.has);
  if (!first) return null;
  return { dev: first.dev, value: first.value, off: all.filter((x) => x !== first && (!x.has || (x.value !== undefined && x.value !== first.value)))
    .map((x) => ({ dev: x.dev, value: x.value ?? null })) };
}

/** pairs of neighbours in the chain where the master of the first does not reach the second by itself:
 *  a rotary encoder or remote at the first would move only the first (#30) */
export const notForwarded = (): [number, number][] => {
  const devs = allDevices();
  return devs.slice(1).map((b, i): [number, number] => [devs[i], b]).filter(([a, b], i, all) =>
    (masterOf(app.devices[a]) || all.slice(0, i).some(([x]) => masterOf(app.devices[x]))) && !forwarded(app.devices[a], app.devices[b]));
};
/** sets up the control blocks that hand the master on (device/forward.ts); returns the error text or "" */
export async function forwardMaster(): Promise<string> {
  for (const [a, b] of notForwarded()) {
    const from = app.devices[a], to = app.devices[b], plan = planForward(from, to), master = masterOf(from);
    if (!plan || !master) return t("modc.fwNoRoom");
    if (from.events[master.odd] === undefined) await readMaster(a);
    const value = [from.events[master.odd], from.events[master.even]];
    if (value.some((v) => v === undefined)) return t("common.noAnswer");
    // first the values, then what listens to them: the second never jumps to full level
    for (const [i, e] of plan.events.entries()) {
      const err = await writeOnce(`event.${e}.value`, value[i], undefined, b);
      if (err) return `${devPrefix(b)}${err}`;
      to.events[e] = value[i];
    }
    for (const [dev, x] of [[b, plan.volume], [a, plan.sync]] as const) {
      const d = app.devices[dev], before = structuredClone($state.snapshot(d.modc[x.n]) ?? emptyModc());
      d.modc[x.n] = x.block;
      const err = await sendModc(x.n, before, dev);
      if (err) { d.modc[x.n] = before; return `${devPrefix(dev)}${err}`; }
    }
  }
  return "";
}

/** one read for a page (diagnostics); answers also go into the model */
export async function query(reg: string, dev = app.target): Promise<Answer[]> {
  if (!client) return [];
  const d = app.devices[dev];
  try {
    const r = await client.at(dev as Dev).get(reg);
    for (const a of r) applyAnswer(d, a);
    return r;
  } catch {
    return [];
  }
}

/** one write that is not a model value (diagnostics); returns the error text or "" */
export async function writeOnce(reg: string, value: Value, timeoutMs?: number, dev = app.target): Promise<string> {
  if (!client) return t("common.notConnected");
  flushWrites();
  try {
    const r = await client.at(dev as Dev).set(reg, value, { checksum: true, ...(timeoutMs ? { timeoutMs } : {}) });
    const bad = r.find((a) => a.kind === "error");
    return bad ? deviceError(bad) : "";
  } catch (e) {
    return explain(e);
  }
}

/** the same write on every Forge of the chain, the farthest first (see loadPreset); done(dev) after each */
export async function writeAll(reg: string, value: Value, done: (dev: number) => void = () => {}): Promise<string> {
  for (const dev of allDevices().reverse()) {
    const err = await writeOnce(reg, value, undefined, dev);
    if (err) return devPrefix(dev) + err;
    done(dev);
  }
  return "";
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/**
 * New biquad lengths for the channels of one DSP core (port firmware, forge-dsp-firmware#47).
 * The device moves the stored bands, restarts and loads the new DSP program; it may restart a
 * second time right after (forge-dsp-firmware#57). Waits until it has answered for 15 s in a row,
 * then reads everything again. step() reports progress. Returns the error text or "".
 */
export async function setPoolLengths(core: number, lengths: number[], step: (text: string) => void, dev = app.target): Promise<string> {
  if (app.demo) {
    const d = app.devices[dev];
    const chans = (d.pools ?? []).filter((c) => c.core === core);
    chans.forEach((c, i) => {
      const bq = (d.biquads[c.ch] ??= {});
      for (let n = c.len + 1; n <= lengths[i]; n++) bq[n] = { type: 0, f: 0, gain: 0, q: 0, b: 0, flags: 0 };
      for (let n = lengths[i] + 1; n <= c.len; n++) delete bq[n];
      c.len = lengths[i];
    });
    return "";
  }
  if (!client) return t("common.notConnected");
  flushWrites();
  const release = holdPort({ restarts: true });
  try {
    step(t("app.deviceReallocatesBiquads"));
    const err = await writeOnce(`system.biquads.${core}`, lengths, undefined, dev);
    if (err) return err;
    step(t("app.deviceRestartsLoadsNew"));
    await sleep(4000);
    const t0 = Date.now();
    for (let quiet = 0; quiet < 15000;) {
      if (Date.now() - t0 > 150000) return t("app.deviceDoesNotCome");
      let ok = false;
      try {
        ok = (await client.at(dev as Dev).get("system.firmware")).some((a) => a.kind === "get");
      } catch { /* still restarting */ }
      if (ok) quiet += 2500;
      else if (quiet) { quiet = 0; step(t("app.deviceStartsSecondTime")); }
      await sleep(2500);
    }
    step("Lese den neuen Stand …");
    if (dev === app.target) await reload();
    else await reloadQuiet(dev);
    return "";
  } finally {
    release();
  }
}

// --- level meter range ------------------------------------------------------------------------------
/** where the level bars start, dBFS; per browser. Lower values show quiet signals and noise, e.g.
 * to set the analog input gain pots of the Forge by the meter. */
export const VU_FLOORS = [-60, -80, -100, -120] as const;
function loadFloor(): number {
  try {
    const v = Number(localStorage.getItem("vuFloor"));
    return (VU_FLOORS as readonly number[]).includes(v) ? v : -60;
  } catch { return -60; }
}
/** header meter: "outputs" = sum of the outputs given per output (side 0 = left, 1 = right, -1 = not
 * counted), "inputs" = the loudest input pair */
export type MeterSource = "outputs" | "inputs";
const DEFAULT_SIDES = [0, 1, 0, 1, 0, 1, 0, 1];
function loadMeter(): { source: MeterSource; sides: number[] } {
  try {
    const m = JSON.parse(localStorage.getItem("meter") ?? "{}");
    const sides = Array.isArray(m.sides) && m.sides.length === 8 && m.sides.every((x: unknown) => x === 0 || x === 1 || x === -1)
      ? m.sides : DEFAULT_SIDES;
    return { source: m.source === "inputs" ? "inputs" : "outputs", sides };
  } catch { return { source: "outputs", sides: DEFAULT_SIDES }; }
}
const loaded = typeof window === "undefined" ? { source: "outputs" as MeterSource, sides: DEFAULT_SIDES } : loadMeter();
export const meter = $state({ floor: typeof window === "undefined" ? -60 : loadFloor(), source: loaded.source, sides: [...loaded.sides] });
export function setVuFloor(v: number) {
  meter.floor = v;
  try { localStorage.setItem("vuFloor", String(v)); } catch { /* private mode: only this session */ }
}
export function setMeter(source: MeterSource, sides: number[]) {
  meter.source = source;
  meter.sides = [...sides];
  try { localStorage.setItem("meter", JSON.stringify({ source, sides })); } catch { /* see above */ }
}
export const resetMeter = () => setMeter("outputs", DEFAULT_SIDES);

/** view "digital only" (#42): with the S/PDIF output from the DSP, the pages show only its outputs */
export const view = $state({ digitalOnly: typeof window !== "undefined" && (() => { try { return localStorage.getItem("digitalOnly") === "1"; } catch { return false; } })() });
export function setDigitalOnly(on: boolean) {
  view.digitalOnly = on;
  try { localStorage.setItem("digitalOnly", on ? "1" : "0"); } catch { /* see above */ }
}
/** the view "digital only" is in effect: it is switched on and S/PDIF comes from the DSP */
export const digitalView = (d = app.device) => view.digitalOnly && spdifFromDsp(d);
/** an output the mixer leaves out in the view "digital only": all but the two that feed S/PDIF */
export const outHidden = (ch: number, d = app.device) => digitalView(d) && ch < 30 && !SPDIF_OUTS.includes(ch);
/** an output chain (filters, delay) left out in the view "digital only": S/PDIF leaves before them,
 * so none of the outputs counts there; Filters & EQ shows the sums (35/36) instead */
export const chainHidden = (ch: number, d = app.device) => digitalView(d) && ch < 30;

// --- files on the microSD (forge-dsp-firmware#59) --------------------------------------------------
let sdBusy = false;
/**
 * Runs a transfer with the card exclusively: no status reads in between, blocks not in the
 * console. fn gets the link to the device.
 */
export function withSd<T>(fn: (l: SdLink) => Promise<T>, dev = app.target): Promise<T> {
  // the cards of several Forges share the line: one after the other
  const run = sdQueue.then(() => sdTransfer(fn, dev));
  sdQueue = run.catch(() => undefined);
  return run;
}
let sdQueue: Promise<unknown> = Promise.resolve();
async function sdTransfer<T>(fn: (l: SdLink) => Promise<T>, dev: number): Promise<T> {
  const c = client?.at(dev as Dev);
  if (!c) throw new Error(t("common.notConnected"));
  const link: SdLink = {
    get: (reg) => c.get(reg),
    async set(reg, value, timeoutMs) {
      const r = await c.set(reg, value, { checksum: true, timeoutMs });
      const bad = r.find((a) => a.kind === "error");
      return bad ? deviceError(bad) : r.some((a) => a.kind === "info") ? "" : t("common.noAnswer");
    },
  };
  flushWrites();
  const release = holdPort();
  sdBusy = true;
  try {
    return await fn(link);
  } finally {
    sdBusy = false;
    release();
  }
}

/** raw console line */
export async function sendRaw(line: string) {
  if (!client) return;
  flushWrites();
  try {
    for (const a of await client.send(line)) if (app.devices[a.device]) applyAnswer(app.devices[a.device], a);
  } catch (e) {
    app.error = explain(e);
  }
}

/** block n of the control blocks after a change from `before` (see modcWrites); "" = ok */
export async function sendModc(n: number, before: Modc, dev = app.target): Promise<string> {
  const d = app.devices[dev], total = d.identity.modcBlocks || 32;
  let err = "";
  for (const [reg, text] of modcWrites(n, total, before, d.modc[n])) err = (await writeRaw(reg, text, dev)) || err;
  if (n !== total) historyTouch();
  if (isAndroid()) androidRefreshMaster();   // the volume block may have changed (#29)
  return err;
}

/** one set with the value text of a tuning file; returns the error text or "" */
export async function writeRaw(reg: string, valueText: string, dev = app.target): Promise<string> {
  if (!client) return t("common.notConnected");
  flushWrites();
  try {
    const r = await client.at(dev as Dev).setRaw(reg, valueText, { checksum: true });
    const bad = r.find((a) => a.kind === "error");
    return bad ? deviceError(bad) : "";
  } catch (e) {
    return explain(e);
  }
}

// --- writes of the controls ------------------------------------------------------------------------
// Per register one write is on its way at a time, then the newest value follows; the last value of a
// drag is sent in any case. A value equal to the one just sent is left out.
// The Forge stores what it gets, so most controls also wait WRITE_MS between two values (#55). Not the
// level faders and the master: a level jumps to its new value, and at 120 ms the steps of a drag got
// coarse (7 dB instead of 3 dB, 3 s over 40 dB, measured on a 96ELN). The Forge takes 40 to 80 ms per
// value anyway; storing them less often is up to the firmware. The mixer glides by itself.
const WRITE_MS = 120;
const writeMs = (reg: string) => (/^(gain\.(in|out|spdif)|event)\./.test(reg) ? 0 : WRITE_MS);   // event: the master
interface Slot {
  c: ForgeClient;
  /** the Forge of the chain it goes to */
  dev: number;
  reg: string;
  /** newest value not sent yet */
  next?: Value;
  /** the value sent last while the slot exists; undefined: unknown (failed, or the device may have changed) */
  sent?: string;
  /** how far the last value was from the one before (#99) */
  step?: number;
  /** requests without an answer yet */
  open: number;
  /** the last value did not arrive: read back what the device has */
  failed?: boolean;
  /** runs until the next value may go out (WRITE_MS) */
  timer?: ReturnType<typeof setTimeout>;
}
const slots = new Map<string, Slot>();   // "device register" with a write on its way or just sent

/** Writes a register with checksum. The caller has already put the value into the state of that device. */
export function write(reg: string, value: Value, dev = app.target) {
  if (!client) return;
  historyTouch();
  const key = `${dev} ${reg}`, busy = slots.get(key);
  if (busy) {
    busy.next = value;
    return;
  }
  const s: Slot = { c: client, dev, reg, next: value, open: 0 };
  slots.set(key, s);
  app.writing++;
  if (holds === 0) sendNext(key, s);   // else when the port is free again (holdPort)
}
function sendNext(key: string, s: Slot) {
  const v = s.next!, text = JSON.stringify(v);
  s.next = undefined;
  s.step = s.sent === undefined ? 0 : Math.abs(Number(v) - Number(s.sent));
  s.sent = text;
  s.failed = false;
  s.open++;
  clearTimeout(s.timer);
  s.timer = setTimeout(() => { s.timer = undefined; advance(key, s); }, writeMs(s.reg));
  const failed = (msg: string) => {
    if (slots.get(key) !== s) return;    // disconnected meanwhile
    app.error = devPrefix(s.dev) + msg;
    if (s.sent === text || s.sent === undefined) { s.sent = undefined; s.failed = true; }   // the same value may be tried again
  };
  s.c.at(s.dev as Dev).set(s.reg, v, { checksum: true })
    .then((r) => { const bad = r.find((a) => a.kind === "error"); if (bad) failed(deviceError(bad)); }, (e) => failed(explain(e)))
    .finally(() => { s.open--; advance(key, s); });
}
/** the next value once the time is over and the answer is there; the slot ends when nothing is left */
function advance(key: string, s: Slot) {
  if (slots.get(key) !== s || s.timer !== undefined || s.open > 0) return;
  if (s.next !== undefined && holds > 0) return;
  if (s.next !== undefined && JSON.stringify(s.next) !== s.sent) return sendNext(key, s);
  slots.delete(key);
  app.writing--;
  if (s.failed) void readBack(s.reg, s.c, s.dev);
}
/** A line nobody asked for (the Forge reports all mutes after each one that changed) can be older than what is being written:
 *  the values on their way stay, otherwise the undo history would take the old ones for a change. */
function keepWritten(dev: number) {
  for (const s of slots.values()) {
    const value = s.next ?? (s.sent === undefined ? undefined : JSON.parse(s.sent) as Value);
    if (s.dev === dev && value !== undefined && !s.failed) applyAnswer(app.devices[dev], { kind: "get", device: dev, register: s.reg.replace(/\.calc$/, ""), value, raw: "" });
  }
}
/** a write failed (gui#57): the control shows again what the device has, not what was tried */
async function readBack(reg: string, c: ForgeClient, dev: number) {
  if (app.demo) return;
  const r = await c.at(dev as Dev).get(readRegister(reg)).catch(() => []);
  const d = app.devices[dev];
  if (client !== c || !d) return;
  // only this value: others may be moving right now; a new value for it wins
  const own = reg.replace(/\.calc$/, "");
  for (const a of r) if (!slots.has(`${dev} ${reg}`) && (a.register === own || !readRegister(reg).includes("*"))) applyAnswer(d, a);
  historyTouch();
}
/** the state of a Forge was read again: values for it that waited for the port belong to the one before */
function dropHeld(dev: number) {
  for (const [key, s] of [...slots]) if (s.dev === dev) { s.next = undefined; advance(key, s); }
}
/**
 * Sends the values still held back now, ahead of whatever is requested next: a preset change, another
 * device of the chain or a backup must not overtake the end of a drag.
 */
function flushWrites() {
  if (holds > 0) return;   // the port is taken: they wait
  for (const [key, s] of slots) {
    if (s.next !== undefined && JSON.stringify(s.next) !== s.sent) sendNext(key, s);
    s.next = undefined;
    s.sent = undefined;   // what follows may change the register on the device
  }
}
/** the connection is gone: nothing more to send */
function dropWrites() {
  for (const s of slots.values()) clearTimeout(s.timer);
  app.writing -= slots.size;
  slots.clear();
}

// --- values that change on their own (#13) ------------------------------------------------------
// Only while online, visible and idle (between the writes of a slider only the levels). The level meter is
// read a few times per second, temperature, error counters and supply every few seconds.
const VU_MS = 200;
const STATUS_EVERY = 25;  // x VU_MS = 5 s
let polling = false;
let tick = 0;
/** registers of the running status read: their requests and answers stay out of the console, the
 *  lines of a command typed meanwhile do not */
let pollRegs: string[] = [];
const regOf = (text: string) => /^\s*\S+?\.\d+\s+([\w.]+)/.exec(text)?.[1] ?? null;   // "get.1 reg", " <.1 reg=…"
function isPollLine(text: string) {
  const r = pollRegs.length ? regOf(text) : null;
  return r !== null && pollRegs.includes(r);
}

/** GALA (#71): the device page reads system.kmh once a second while it is shown */
const speedWatch = new Set<number>();
export function watchSpeed(on: boolean, dev = app.target) { if (on) speedWatch.add(dev); else speedWatch.delete(dev); }

/** Levels are read only while something shows them. Inputs (system.vu): the header meter on inputs
 *  (or without output levels), the overview. Outputs (system.vu.out): the header meter on outputs,
 *  the overview, the limiter marks of the mixer. The header meter is hidden in the touch skin.
 *  Use as `$effect(() => watchLevels("in"))`. */
const levelUsers: Record<string, number> = {};   // "kind device"
export function watchLevels(what: "in" | "out" | "spdif", dev = app.target): () => void {
  const kind = `${what} ${dev}`;
  levelUsers[kind] = (levelUsers[kind] ?? 0) + 1;
  let done = false;
  return () => { if (!done) { done = true; levelUsers[kind]--; } };
}

/** While a control is dragged something is always being written. The levels go on, one read at a time and
 *  less often (#99): a read takes the time of about one step of the fader. Everything else waits. */
const DRAG_VU_MS = 300;
/** The S/PDIF level takes the Forge longest: each read shows as a coarser step, so in a quick pull, more than 1 dB
 *  (2 counts) from one value to the next, the levels are read only about once a second. A pull of 4 s is slower than
 *  that often enough to be read every 0.4 s; its steps were 2.5 dB at most on the device. */
const DRAG_VU_SPDIF_MS = 1000;
const dragVuMs = () => ([...slots.values()].some((s) => s.reg.startsWith("gain.spdif.") && (s.step ?? 0) > 2) ? DRAG_VU_SPDIF_MS : DRAG_VU_MS);
let levelsAt = 0, dragTurn = 0;
async function poll() {
  const c = client, dragging = app.writing > 0;
  if (!c || polling || app.status !== "online" || (dragging && Date.now() - levelsAt < dragVuMs()) || app.exclusive || app.bootloader) return;
  if (typeof document !== "undefined" && document.hidden) return;
  if (!dragging) tick++;
  let jobs: { dev: number; reg: string; status?: boolean }[] = [];
  for (const dev of allDevices()) {
    const d = app.devices[dev], add = (reg: string, status = false) => jobs.push({ dev, reg, status }), users = (k: string) => levelUsers[`${k} ${dev}`] > 0;
    if (d.vu !== null && users("in")) add("system.vu");
    // output levels: the meter in the header shows their sum
    if (d.vuOut !== null && users("out")) add("system.vu.out");
    // the level at the tap of the S/PDIF output (forge-dsp-firmware#91): its section in the device settings
    if (d.vuSpdif !== null && users("spdif")) add("system.vu.spdif");
    if (dragging) continue;
    if (speedWatch.has(dev) && tick % 5 === 0) add("system.kmh");
    if (tick % STATUS_EVERY === 0) {
      for (const r of STATUS_REGS) if (!r.port || isPort(d)) add(r.reg, true);
      for (const r of masterRegs(dev)) add(r, true);  // a rotary encoder or the IR remote may have moved it
    }
  }
  if (!jobs.length) return;
  if (dragging) jobs = [jobs[dragTurn++ % jobs.length]];
  polling = true;
  levelsAt = Date.now();
  pollRegs = jobs.map((j) => j.reg);
  const quiet = new Set<number>();   // no answer in this round: not asked again in it, each costs the full wait
  try {
    for (const { dev, reg, status } of jobs) {
      if (client !== c || (app.writing > 0 && !dragging) || app.exclusive) break;
      const d = app.devices[dev];
      // those behind a Forge that does not answer cannot be reached; one that restarts is waited for
      if (!d || [...quiet, ...restarting].some((n) => n <= dev)) continue;
      try {
        for (const a of await c.at(dev as Dev).get(reg)) applyAnswer(d, a);
        silentRounds[dev] = 0;
      } catch {
        /* a missed status read is harmless, the next one follows (the rate is checked on misses) */
        quiet.add(dev);
        if (dev > 1 && status && (silentRounds[dev] = (silentRounds[dev] ?? 0) + 1) >= 3 && client === c && !app.exclusive) chainLost(dev);
      }
    }
  } finally {
    polling = false;
    pollRegs = [];
  }
}
/** a Forge restarts for a while and does not answer (factory reset): not taken for lost. Returns the end of it. */
const restarting = new Set<number>();
export function awaitRestart(dev: number): () => void {
  restarting.add(dev);
  return () => { restarting.delete(dev); };
}
/** status rounds in a row without an answer, by device: a preset load takes less than two */
const silentRounds: Record<number, number> = {};
if (typeof window !== "undefined") setInterval(poll, VU_MS);

// --- channel names --------------------------------------------------------------------------------
// Outputs: in the device (system.channel.name.N). Inputs: in the device as well when the firmware
// stores them (port: system.channel.in.N, forge-dsp-firmware#55); with the original firmware in
// this browser, per device serial. Default: the number of the stereo input with its side.
const inNames = $state<Record<string, Record<number, string>>>({});   // by serial
const serialOf = (d: DeviceState) => d.identity.keyInfo.split("-")[3] || "unknown";
const namesKey = (d: DeviceState) => `forge-in-names:${serialOf(d)}`;
const deviceHasInNames = (d: DeviceState) => d.inputNames !== null;

export function loadInNames() {
  for (const d of Object.values(app.devices)) {
    let names: Record<number, string> = {};
    try { names = JSON.parse(localStorage.getItem(namesKey(d)) ?? "{}"); } catch { /* no storage: names last for this session */ }
    inNames[serialOf(d)] = names;
  }
}

/** quotes, ';' and line breaks cannot be sent; the device keeps 16 bytes */
export function cleanName(t: string): string {
  let v = t.replace(/["; \r\n]+/g, " ").trim();
  while (new TextEncoder().encode(v).length > 16) v = v.slice(0, -1);  // 16 bytes, umlauts count twice
  return v.trim();
}

/** the mixer outputs that carry the S/PDIF output in its DSP mode. forge-dsp-firmware#82, measured on
 * a 96ELN PCB 4.0: the second CT7302 reads DA.IN.4 = core 1 DO7/DO8, the mixer rows of outputs 1/2
 * (mixer.P.3/4), before the output chains of core 3. On S/PDIF act input delay and level, the mixer and
 * the sums A/B (35/36); filters, delay, level and mute of the outputs do not. */
export const SPDIF_OUTS = [1, 2];
export const spdifFromDsp = (d = app.device) => d.spdifOut === 1;
export const outName = (ch: number, d = app.device) =>
  d.channelNames[ch] || (spdifFromDsp(d) && SPDIF_OUTS.includes(ch) ? `S/PDIF ${ch === SPDIF_OUTS[0] ? "L" : "R"}` : t("common.outputN", { n: ch }));
export const inDefault = (n: number, d = app.device) => inputDefaultName(n, d.gain.in.length || 6);
export const inNameRaw = (n: number, d = app.device) => (deviceHasInNames(d) ? d.inputNames![n] ?? "" : inNames[serialOf(d)]?.[n] ?? "");
export const inName = (n: number, d = app.device) => inNameRaw(n, d) || inDefault(n, d);
/** short caption where the group already says "Analog"/"Digital": "2 L", "R"; a given name as it is */
export const inShort = (n: number, d = app.device) => inNameRaw(n, d) || inPos(n, d);
/** "2 L" / "R": the number of an input without a name */
export const inPos = (n: number, d = app.device) => inputShortName(n, d.gain.in.length || 6);
export const outNameRaw = (ch: number, d = app.device) => d.channelNames[ch] ?? "";
/** number of a channel: with more than one Forge the device in front, "2·1" (#30) */
export const chNumber = (ch: number, dev = app.target) => (app.chain.length > 1 ? `${dev}·${ch}` : String(ch));

export function setOutName(ch: number, name: string, dev = app.target) {
  const v = cleanName(name);
  app.devices[dev].channelNames[ch] = v;
  write(`system.channel.name.${ch}`, v, dev);
}

export function setInName(n: number, name: string, dev = app.target) {
  const v = cleanName(name), d = app.devices[dev];
  if (deviceHasInNames(d)) {
    d.inputNames![n] = v;
    write(`system.channel.in.${n}`, v, dev);
    return;
  }
  const names = (inNames[serialOf(d)] ??= {});
  if (v) names[n] = v;
  else delete names[n];
  try { localStorage.setItem(namesKey(d), JSON.stringify(names)); } catch { /* see above */ }
}

// --- firmware update ------------------------------------------------------------------------------
/** access for lib/boot/update.ts: raw bytes and text lines of the same port; null without USB */
export function updateAccess(): { link: ByteLink; sendLine(l: string): Promise<void>; ask(reg: string): Promise<string> } | null {
  const t = transport, c = client;
  if (!t?.bytes || !c) return null;
  return {
    link: t.bytes,
    sendLine: (l) => t.write(l + "\r\n"),
    ask: async (reg) => (await c.get(reg).catch(() => []))[0]?.raw ?? "",
  };
}

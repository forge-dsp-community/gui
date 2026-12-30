import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Transport } from "../../src/lib/transport/types";
import { simTransport } from "../../src/lib/transport/sim";

// The application state against the real firmware (simulator), with a line that can be disturbed (gui#57, gui#58)
declare const process: { cwd(): string };
const REAL = `file://${process.cwd()}/tests/sim/forge-sim-V40-96ELN.mjs`;
const real = await import(/* @vite-ignore */ REAL).catch(() => null);
const line = vi.hoisted(() => ({
  tx: [] as string[],
  /** an answer instead of sending the line; "" = none at all */
  answer: (_l: string): string | null => null,
  /** answer lines of the device on their way */
  rx: (l: string): string | null => l,
  opened: 0, closed: 0, lose: (_why: string) => {},
  open: null as null | (() => Promise<unknown>),
}));
vi.mock("../../src/lib/transport/sim", async (orig) => ({ ...(await orig<object>()), openSim: () => line.open!() }));
const { app, comparePreset, connect, disconnect, holdPort, restoreTuning, write } = await import("../../src/lib/app.svelte");

async function openForge(): Promise<Transport> {
  line.opened++;
  const t = simTransport(await real.default({ print: () => undefined, printErr: () => undefined }), "V40-96ELN", { load: () => null, save: () => undefined }, 20);
  const listeners: ((l: string) => void)[] = [];
  t.onLine((l) => { const a = line.rx(l); if (a !== null) listeners.forEach((f) => f(a)); });
  return { name: "Forge", onLine: (f) => listeners.push(f), onClose: (f) => { line.lose = f; },
    write: async (l) => {
      line.tx.push(l.trim().replace(/;[0-9A-F]{2}$/, ""));
      const a = line.answer(l);
      if (a === null) return t.write(l);
      if (a) setTimeout(() => listeners.forEach((f) => f(a)), 5);
    },
    close: async () => { line.closed++; await t.close(); } };
}
const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
const idle = () => vi.waitFor(() => expect(app.writing).toBe(0), 5000);
const sets = (from = 0) => line.tx.slice(from).filter((l) => l.startsWith("set."));

describe.skipIf(!real)("the port (gui#57, gui#58)", () => {
  beforeEach(async () => {
    Object.assign(line, { tx: [], answer: () => null, rx: (l: string) => l, opened: 0, closed: 0, open: openForge });
    await connect("sim");
    expect(app.error).toBe("");
    expect(app.status).toBe("online");
  }, 30_000);
  afterEach(async () => { line.answer = () => null; line.rx = (l) => l; await disconnect(); });

  it("a refused value goes back to what the device has", async () => {
    const mix = app.device.mixer.values[1][3][7], level = app.device.gain.out[0];
    line.answer = (l) => (/^set\S+ (gain\.out\.1|mixer\.1\.3\.7)=/.test(l) ? ` !.1 ${/ ([\w.]+)=/.exec(l)![1]} command out of range` : null);
    app.device.gain.out[0] = level - 9;
    write("gain.out.1", level - 9);
    app.device.mixer.values[1][3][7] = mix + 1;
    app.device.mixer.values[1][4][7] = 33;          // another control being moved: stays
    write("mixer.1.3.7", mix + 1);
    await vi.waitFor(() => { expect(app.device.gain.out[0]).toBe(level); expect(app.device.mixer.values[1][3][7]).toBe(mix); }, 5000);
    expect(app.device.mixer.values[1][4][7]).toBe(33);
    expect(app.error).not.toBe("");
    app.error = "";
  }, 20_000);

  it("values moved while the port is taken arrive afterwards, the newest only", async () => {
    const outer = holdPort(), inner = holdPort();
    const from = line.tx.length;
    write("gain.out.2", 100);
    write("gain.out.2", 101);
    inner();
    inner();                                         // twice is once
    await wait(200);
    expect(app.exclusive).toBe(true);
    expect(sets(from)).toEqual([]);
    outer();
    expect(app.exclusive).toBe(false);
    await idle();
    expect(sets(from)).toEqual(["set.1 gain.out.2=101"]);
  });

  it("compare: silent from before the first change until the preset is back", async () => {
    const from = line.tx.length;
    const r = await comparePreset(1);
    expect(r.err).toBe("");
    expect(sets(from)).toEqual(["set.1 system.cfg.change=on", "set.1 preset.loaded=1", "set.1 preset.loaded=0", "set.1 system.cfg.change=off"]);
    expect(app.device.preset.loaded).toBe(0);
    expect(app.exclusive).toBe(false);
  }, 30_000);

  it("compare: the way back is tried once more", async () => {
    let refuse = 1;
    line.answer = (l) => (l.includes("preset.loaded=0") && refuse-- > 0 ? " !.1 preset.loaded chksum" : null);
    const r = await comparePreset(1);
    expect([r.err, r.back, app.device.preset.loaded]).toEqual(["", false, 0]);
  }, 30_000);

  it("a tuning file: silent, filters first, mutes last", async () => {
    const from = line.tx.length;
    const r = await restoreTuning([["mute.out.1", "0"], ["gain.out.1", "200"], ["mixer.position", "2"], ["mixer.2.3.7", "50"], ["biquad.1.1.calc", "[1,1000,35,1414,0,128]"]], () => undefined);
    expect(r).toEqual({ bad: 0, muted: false });
    expect(sets(from).map((l) => l.slice(6))).toEqual(["system.cfg.change=on", "biquad.1.1.calc=[1,1000,35,1414,0,128]", "mixer.2.3.7=50", "mixer.position=2",
      "gain.out.1=200", "mute.out.1=0", "system.cfg.change=off"]);
    expect(app.device.gain.out[0]).toBe(200);
  }, 30_000);

  it("a tuning file with a refused filter: tried twice, then the outputs are muted", async () => {
    line.answer = (l) => (/^set.*biquad/.test(l) ? " !.1 biquad.1.1.calc command out of range" : null);
    const from = line.tx.length;
    const r = await restoreTuning([["mute.out.1", "0"], ["biquad.1.1.calc", "[1,1000,35,1414,0,128]"]], () => undefined);
    expect(r).toEqual({ bad: 1, muted: true });
    expect(sets(from).filter((l) => l.includes("biquad")).length).toBe(2);
    expect(app.device.mute).toEqual(Array(8).fill(1));
  }, 30_000);

  it("a connection lost during a preset change: offline at once", async () => {
    line.answer = (l) => (l.includes("preset.loaded=1") ? " *.1 preset.loaded ok" : null);   // the event never comes
    const p = comparePreset(1);
    await vi.waitFor(() => expect(line.tx.some((l) => l.includes("preset.loaded=1"))).toBe(true));
    await wait(50);
    line.lose("unplugged");
    await p;
    await vi.waitFor(() => expect(app.status).toBe("offline"));
    expect(app.error).toContain("unplugged");
    expect(app.exclusive).toBe(false);
    app.error = "";
  }, 20_000);
});

describe.skipIf(!real)("connecting (gui#57)", () => {
  beforeEach(() => { Object.assign(line, { tx: [], answer: () => null, rx: (l: string) => l, opened: 0, closed: 0, open: openForge }); app.error = ""; });
  afterEach(async () => { line.answer = () => null; line.rx = (l) => l; await disconnect(); });

  it("a second click does nothing", async () => {
    await Promise.all([connect("sim"), connect("sim")]);
    expect([line.opened, app.status]).toEqual([1, "online"]);
  }, 20_000);

  it("disconnected while it reads: stays offline, no error, and connects again", async () => {
    const first = connect("sim");
    await vi.waitFor(() => expect(app.status).toBe("reading"));
    await Promise.all([disconnect(), disconnect()]);
    await first;
    expect([app.status, app.error, line.closed]).toEqual(["offline", "", 1]);
    await connect("sim");
    expect([app.status, app.error]).toEqual(["online", ""]);
  }, 20_000);

  it("a list that stays incomplete is named, a passing loss is repaired", async () => {
    let lose = 1;
    line.rx = (l) => (l.includes(" mixer.2.3.7=") && lose-- > 0 ? null : l);
    await connect("sim");
    expect(app.error).toBe("");
    expect(app.device.mixer.values[2][3][7]).toBeDefined();
    await disconnect();
    line.rx = (l) => (l.includes(" mixer.2.3.7=") ? null : l);
    await connect("sim");
    expect(app.status).toBe("online");
    expect(app.error).toContain("mixer.*");
  }, 30_000);
});

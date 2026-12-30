import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushSync, mount, unmount } from "svelte";
import type { Transport } from "../../src/lib/transport/types";
import { simTransport } from "../../src/lib/transport/sim";
import { chainTransport } from "../../src/lib/transport/chain";
import { masterOf } from "../../src/lib/device";

// Two Forges in the RS485 chain (gui#30), both the real firmware (simulator)
declare const process: { cwd(): string };
const real = await import(/* @vite-ignore */ `file://${process.cwd()}/tests/sim/forge-sim-V40-96ELN.mjs`).catch(() => null);
const line = vi.hoisted(() => ({ tx: [] as string[], answer: (_l: string): string | null => null, open: null as null | (() => Promise<unknown>) }));
vi.mock("../../src/lib/transport/sim", async (orig) => ({ ...(await orig<object>()), openSim: () => line.open!() }));
const { allDevices, app, chainMaster, connect, disconnect, loadPreset, muteAll, outName, selectDevice, setMaster, setOutName, undoChange, write } = await import("../../src/lib/app.svelte");
const { default: Overview } = await import("../../src/pages/Overview.svelte");
const { default: Presets } = await import("../../src/pages/Presets.svelte");

const boot = async () => simTransport(await real.default({ print: () => undefined, printErr: () => undefined }), "V40-96ELN", { load: () => null, save: () => undefined }, 20);
async function openChain(): Promise<Transport> {
  const t = chainTransport(await boot(), await boot());
  const listeners: ((l: string) => void)[] = [];
  t.onLine((l) => listeners.forEach((f) => f(l)));
  return { ...t, onLine: (f) => listeners.push(f), write: async (l) => {
    line.tx.push(l.trim().replace(/;[0-9A-F]{2}$/, ""));
    const a = line.answer(l);
    if (a === null) return t.write(l);
    if (a) setTimeout(() => listeners.forEach((f) => f(a)), 5);
  } };
}
const idle = () => vi.waitFor(() => expect(app.writing).toBe(0), 5000);
const sets = (from: number) => line.tx.slice(from).filter((l) => l.startsWith("set."));

describe.skipIf(!real)("two Forges in the chain (gui#30)", () => {
  beforeEach(async () => {
    Object.assign(line, { tx: [], answer: () => null, open: openChain });
    app.error = "";
    await connect("sim");
    expect([app.status, app.error, allDevices()]).toEqual(["online", "", [1, 2]]);
  }, 40_000);
  afterEach(async () => { line.answer = () => null; await disconnect(); });

  it("both are read, a value goes to its own Forge only", async () => {
    expect(app.devices[2].gain.out.length).toBe(8);
    expect(app.devices[2]).not.toBe(app.devices[1]);
    const from = line.tx.length, one = app.devices[1].gain.out[0];
    app.devices[2].gain.out[0] = 150;
    write("gain.out.1", 150, 2);
    write("gain.out.1", one - 3, 1);
    await idle();
    expect(sets(from).sort()).toEqual([`set.1 gain.out.1=${one - 3}`, "set.2 gain.out.1=150"]);
    setOutName(1, "Sub", 2);
    await idle();
    expect([outName(1, app.devices[2]), outName(1, app.devices[1])]).toEqual(["Sub", expect.stringMatching(/^(Ausgang|Output) 1$/)]);
  }, 20_000);

  it("a refused value goes back on the Forge that refused it", async () => {
    const [a, b] = [1, 2].map((n) => app.devices[n].gain.out[2]);
    line.answer = (l) => (/^set\.2 gain/.test(l) ? " !.2 gain.out.3 command out of range" : null);
    app.devices[2].gain.out[2] = b - 9;
    write("gain.out.3", b - 9, 2);
    await vi.waitFor(() => expect(app.devices[2].gain.out[2]).toBe(b), 5000);
    expect(app.devices[1].gain.out[2]).toBe(a);
    expect(app.error).toMatch(/^(Gerät|Device) 2: /);
  }, 20_000);

  it("preset: the farthest first, both have it afterwards", async () => {
    const from = line.tx.length;
    expect(await loadPreset(2)).toBe("");
    expect(sets(from)).toEqual(["set.2 preset.loaded=2", "set.1 preset.loaded=2"]);
    expect([1, 2].map((n) => app.devices[n].preset.loaded)).toEqual([2, 2]);
    expect(app.exclusive).toBe(false);
  }, 40_000);

  it("preset refused by the second: the first keeps its own", async () => {
    line.answer = (l) => (l.startsWith("set.2 preset.loaded") ? " !.2 preset.loaded command out of range" : null);
    const from = line.tx.length;
    expect(await loadPreset(2)).toMatch(/^(Gerät|Device) 2: /);
    expect(sets(from)).toEqual(["set.2 preset.loaded=2"]);
    expect([1, 2].map((n) => app.devices[n].preset.loaded)).toEqual([0, 0]);
    expect(app.exclusive).toBe(false);
  }, 20_000);

  it("mute all, back to the mutes of before on each, and undo over both", async () => {
    app.devices[2].mute[3] = 1;
    write("mute.out.4", 1, 2);
    await idle();
    await new Promise((r) => setTimeout(r, 900));     // a step of its own
    muteAll();
    await idle();
    expect([1, 2].every((n) => app.devices[n].mute.every((m) => m === 1))).toBe(true);
    muteAll();
    await idle();
    expect(app.devices[1].mute).toEqual(Array(8).fill(0));
    expect(app.devices[2].mute).toEqual([0, 0, 0, 1, 0, 0, 0, 0]);
    await new Promise((r) => setTimeout(r, 900));
    await undoChange();
    expect(app.devices[2].mute[3]).toBe(0);
    expect(sets(0).at(-1)).toBe("set.2 mute.out.4=0");
  }, 20_000);

  it("one master for both; a Forge without a volume block or at another value is named", async () => {
    const vol = { enable: 1, type: 16, flags: [255, 0, 0, 0], events: [58, 59, 0, 0], sets: [255, 0, 0, 0] };
    app.devices[1].modc[2] = structuredClone(vol);
    app.devices[1].events = { 58: 200, 59: 200 };
    if (masterOf(app.devices[2])) for (const m of Object.values(app.devices[2].modc)) if (m.type === 16) m.enable = 0;
    expect(chainMaster()?.off).toEqual([{ dev: 2, value: null }]);
    app.devices[2].modc[2] = structuredClone(vol);
    app.devices[2].events = { 58: 180, 59: 180 };
    expect(chainMaster()).toMatchObject({ dev: 1, value: 200, off: [{ dev: 2, value: 180 }] });
    const from = line.tx.length;
    setMaster(190);
    await idle();
    expect(sets(from).sort()).toEqual([1, 2].flatMap((n) => [58, 59].map((e) => `set.${n} event.${e}.value=190`)));
    expect(chainMaster()?.off).toEqual([]);
  }, 20_000);

  it("choosing a device reads nothing", async () => {
    const from = line.tx.length;
    await selectDevice(2);
    expect(app.device).toBe(app.devices[2]);
    expect(line.tx.slice(from).filter((l) => !/vu|status/.test(l))).toEqual([]);
    expect(app.status).toBe("online");
  }, 20_000);

  it("the pages show both", async () => {
    app.devices[2].preset.loaded = 1;
    app.devices[2].channelNames[1] = "Kiste";
    const at = document.createElement("div");
    const pages = [mount(Overview, { target: at }), mount(Presets, { target: at })];
    flushSync();
    expect(at.querySelector("[data-testid=overview-2]")!.textContent).toContain("Kiste");
    expect(at.querySelector("[data-testid=overview-2]")!.textContent).toContain("2·1");
    expect(at.querySelector("[data-testid=overview-1]")!.textContent).not.toContain("Kiste");
    expect(at.querySelector("[data-testid=presets-differ]")).not.toBeNull();
    app.devices[2].preset.loaded = 0;
    flushSync();
    expect(at.querySelector("[data-testid=presets-differ]")).toBeNull();
    for (const p of pages) void unmount(p);
  }, 20_000);

  it("the second is switched off: it leaves the pages, the first goes on", async () => {
    await selectDevice(2);
    line.answer = (l) => (/^\w+\.2 /.test(l) ? "" : null);
    await vi.waitFor(() => expect(allDevices()).toEqual([1]), 40_000);
    expect([app.target, app.status, app.chain.length]).toEqual([1, "online", 0]);
    expect(app.error).toMatch(/(Gerät|Device) 2/);
  }, 45_000);
});

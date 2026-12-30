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
const { allDevices, app, chainMaster, connect, disconnect, forwardMaster, loadPreset, muteAll, notForwarded, outName, query, sendModc, setMaster, setOutName, undoChange, write, writeOnce } = await import("../../src/lib/app.svelte");
const { default: Overview } = await import("../../src/pages/Overview.svelte");
const { default: Presets } = await import("../../src/pages/Presets.svelte");

const { default: Mixer } = await import("../../src/pages/Mixer.svelte");
const { default: Filters } = await import("../../src/pages/Filters.svelte");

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

  it("control blocks of the second are written to the second", async () => {
    const from = line.tx.length, other = JSON.stringify(app.devices[1].modc[3]);
    const before = JSON.parse(JSON.stringify(app.devices[2].modc[3]));
    Object.assign(app.devices[2].modc[3], { enable: 1, type: 50, events: [5, 0, 0, 0] });
    expect(await sendModc(3, before, 2)).toBe("");
    expect(sets(from).length).toBeGreaterThan(0);
    expect(sets(from).every((l) => l.startsWith("set.2 modc.3"))).toBe(true);
    expect(JSON.stringify(app.devices[1].modc[3])).toBe(other);
  }, 20_000);

  it("the master is handed on by control blocks: values first, then the blocks", async () => {
    app.devices[1].modc[2] = { enable: 1, type: 16, flags: [255, 0, 0, 0], events: [58, 59, 0, 0], sets: [0, 0, 0, 0] };
    app.devices[1].events = { 58: 200, 59: 202 };
    expect(notForwarded()).toEqual([[1, 2]]);
    const from = line.tx.length;
    expect(await forwardMaster()).toBe("");
    expect(notForwarded()).toEqual([]);
    const s = sets(from);
    expect(s.slice(0, 2)).toEqual(["set.2 event.81.value=200", "set.2 event.82.value=202"]);
    const sync = s.findIndex((l) => l.startsWith("set.1 modc."));
    expect(s.slice(2, sync).every((l) => l.startsWith("set.2 modc."))).toBe(true);
    expect(masterOf(app.devices[2])).toMatchObject({ odd: 81, even: 82 });
    expect(chainMaster()).toMatchObject({ dev: 1, value: 200, off: [] });
    // event.block.1, what the block sends to the slave port, is events 81 and on in the real firmware
    await writeOnce("event.block.1", [150, 151, 0, 0], 300, 2);
    await query("event.81.value", 2);
    expect(app.devices[2].events[81]).toBe(150);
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

  /** the page in the document, its elements by accessible name; done() takes it out again */
  function open(Page: typeof Mixer) {
    const at = document.createElement("div");
    document.body.appendChild(at);
    const c = mount(Page, { target: at });
    flushSync();
    return { at, one: <T extends HTMLElement>(sel: string) => at.querySelector<T>(sel)!, done: () => { void unmount(c); at.remove(); } };
  }

  it("mixer: a block per Forge, each writes to its own", async () => {
    const p = open(Mixer), from = line.tx.length;
    const mute = (n: number) => p.one(`[data-testid=mixer-${n}] .bank .mute`).click();
    mute(2);
    await idle();
    expect(sets(from)).toEqual(["set.2 mute.out.1=1"]);
    expect([app.devices[1].mute[0], app.devices[2].mute[0]]).toEqual([0, 1]);
    expect(p.one("[data-testid=mixer-2] .bank .chn").textContent).toBe("2·1");
    p.done();
  }, 20_000);

  it("filters: a channel of the second, laid over and copied to the first", async () => {
    const p = open(Filters);
    const tab = (text: string) => [...p.at.querySelectorAll<HTMLElement>("[role=tab]")].find((b) => b.textContent!.includes(text))!;
    tab("2·3").click();
    flushSync();
    let from = line.tx.length;
    p.at.querySelectorAll<HTMLElement>(".add")[1].click();      // an EQ band
    await idle();
    expect(sets(from)).toEqual([expect.stringMatching(/^set\.2 biquad\.3\.\d+\.calc=\[1,1000,/)]);
    const slot = sets(from)[0].split(".")[3];
    expect(app.devices[1].biquads[3][Number(slot)].type).toBe(0);
    // the first Forge's channel of the same number is offered for the overlay and as a target
    const over = [...p.at.querySelectorAll<HTMLElement>(".overlay .chip")].find((b) => b.textContent!.includes("1·3"))!;
    over.click();
    flushSync();
    expect(over.getAttribute("aria-pressed")).toBe("true");
    expect(p.one(".sumtoggle")).not.toBeNull();
    vi.stubGlobal("confirm", () => true);
    p.at.querySelectorAll<HTMLElement>(".copybtn")[0].click();
    flushSync();
    [...p.at.querySelectorAll<HTMLElement>(".copy .chip")].find((b) => b.textContent!.includes("1·3"))!.querySelector("input")!.click();
    flushSync();
    from = line.tx.length;
    p.one(".copy .primary").click();
    await idle();
    expect(sets(from)).toEqual([expect.stringMatching(new RegExp(`^set\\.1 biquad\\.3\\.${slot}\\.calc=\\[1,1000,`))]);
    vi.unstubAllGlobals();
    p.done();
  }, 20_000);

  it("the second is switched off: it leaves the pages, the first goes on", async () => {
    line.answer = (l) => (/^\w+\.2 /.test(l) ? "" : null);
    await vi.waitFor(() => expect(allDevices()).toEqual([1]), 40_000);
    expect([app.target, app.status, app.chain.length]).toEqual([1, "online", 0]);
    expect(app.error).toMatch(/(Gerät|Device) 2/);
  }, 45_000);
});

import { describe, expect, it } from "vitest";
import { ForgeClient } from "../src/lib/protocol";
import { emptyState, readDevice, readDeviceCached, readGaps, stateToEntries, type CacheEntry, type CacheStore, type DeviceState } from "../src/lib/device";
import { simTransport, type SimStore } from "../src/lib/transport/sim";
import type { Transport } from "../src/lib/transport/types";

// gui#81: a second connect reads only what may have changed (system.cfg.version, forge-dsp-firmware#63)
const memCache = () => {
  const kv = new Map<string, string>();
  const s: CacheStore = { load: (k) => JSON.parse(kv.get(k) ?? "null") as CacheEntry | null, save: (k, e) => void kv.set(k, JSON.stringify(e)), clear: () => kv.clear() };
  return { s, kv };
};
/** every line that goes out; answer() may replace an answer (null: lost) */
function spy(t: Transport, answer: (line: string) => string | null = (l) => l) {
  const tx: string[] = [];
  const s: Transport = { ...t, write: (l) => { tx.push(l.trim()); return t.write(l); }, onLine: (fn) => t.onLine((l) => { const a = answer(l); if (a !== null) fn(a); }) };
  return { t: s, tx };
}
/** without the values that run on their own */
const stored = (s: DeviceState) => ({ ...s, uptime: null, startup: null, vu: null, vuOut: null, vuSpdif: null, temperature: null, supply: null, events: null, errors: null });

// the firmware in the simulator, when CI has built it; before 2.13.0 it does not know the number
const REAL = new URL("./sim/forge-sim-V40-96ELN.mjs", import.meta.url).href;
const real = await import(/* @vite-ignore */ REAL).catch(() => null);
async function forge(mem: Map<string, Uint8Array> = new Map()) {
  const store: SimStore = { load: (k) => mem.get(k) ?? null, save: (k, d) => void mem.set(k, d) };
  const m = await real.default({ print: () => undefined, printErr: () => undefined });
  const t = simTransport(m, "V40-96ELN", store, 50);
  await new Promise((r) => setTimeout(r, 100));
  return t;
}

describe.skipIf(!real)("fast reconnect with the real firmware (gui#81)", () => {
  it("the same settings: few requests, the same state; a change: everything again", async () => {
    const mem = new Map<string, Uint8Array>(), { s: cache, kv } = memCache();
    const f = await forge(mem);
    const read = async (t: Transport, gui = "1", fresh = false) => {
      const x = spy(t), c = new ForgeClient(x.t, 1500, 60);
      const s = await readDeviceCached(c, cache, gui, undefined, fresh);
      return { s, tx: x.tx, full: x.tx.some((l) => l.includes("biquad.*")) };
    };
    const whole = async (t: Transport) => stored(await readDevice(new ForgeClient(t, 1500, 60)));

    const a = await read(f);
    expect(a.full).toBe(true);
    expect(readGaps(a.s)).toEqual([]);
    expect(kv.size).toBe(1);
    const b = await read(f);
    expect(b.full).toBe(false);
    expect(b.tx.length).toBeLessThan(a.tx.length / 2);
    expect(stored(b.s)).toEqual(await whole(f));
    expect(b.s.uptime!.ms).toBeGreaterThan(a.s.uptime!.ms);   // read, not kept
    expect((await read(f, "2")).full).toBe(true);             // another version of the interface
    expect((await read(f, "2", true)).full).toBe(true);       // asked for by hand

    // each of these is a change of the stored settings, whoever made it
    const c = new ForgeClient(f, 1500, 60);
    for (const [reg, v] of [["gain.out.3", "180"], ["mute.out.2", "1"], ["phase.out.1", "1"], ["delay.2", "17"], ["delay.in.1", "9"], ["mixer.2.3.7", "55"],
      ["mixer.position", "2"], ["biquad.1.1.calc", "[1,1000,35,1414,0,128]"], ["system.channel.name.1", '"X"'], ["system.channel.in.1", '"Y"'],
      ["modc.9", "[1,84,01000000,11,0,0,0,00000000]"], ["system.dsp.limiter.3", "-60"], ["system.dsp.limiter.release", "300"], ["biquad.clickless", "1"],
      ["system.shutdown.hold", "2000"], ["gain.in.1", "200"], ["gain.spdif.1", "201"]]) {
      expect((await c.setRaw(reg, v)).map((x) => x.kind), reg).toContain("info");
      await new Promise((r) => setTimeout(r, 60));
      const n = await read(f, "2");
      expect(n.full, reg).toBe(true);
      expect((await read(f, "2")).full, reg).toBe(false);
    }
    expect(stored((await read(f, "2")).s)).toEqual(await whole(f));

    await c.set("preset.select", 3);                          // no change of the number: read all the same
    const p = await read(f, "2");
    expect(p.full).toBe(false);
    expect(p.s.preset.select).toBe(3);
    await f.close();

    const g = await forge(mem);                               // off and on, now with preset 4
    const q = await read(g, "2");
    expect(q.s.preset.loaded).toBe(3);
    expect(q.full).toBe(true);
    expect(stored(q.s)).toEqual(await whole(g));
    await g.close();
  }, 60_000);

  it("an incomplete or disturbed read is not kept", async () => {
    const f = await forge();
    for (const bad of [(l: string) => (l.includes(" delay=") ? null : l), (l: string) => (l.includes("biquad.used") ? l + "x" : l.replace(/^ <\.1 modc\.5=/, " modc.5=")),
      (l: string) => (l.includes("mixer.2.3.7=") ? null : l)]) {
      const { s: cache, kv } = memCache();
      await readDeviceCached(new ForgeClient(spy(f, bad).t, 100, 60), cache, "1");
      expect(kv.size).toBe(0);
    }
    await f.close();
  }, 60_000);

  it("number 0, no preset and older firmware: always everything, nothing kept", async () => {
    const f = await forge();
    for (const v of ["system.cfg.version=[0,0]", "system.cfg.version=[4,255]", null]) {
      const { s: cache, kv } = memCache();
      const x = spy(f, (l) => (l.includes("system.cfg.version") ? (v ? ` <.1 ${v}` : " !.1 system.cfg.version unknown command") : l));
      expect(readGaps(await readDeviceCached(new ForgeClient(x.t, 1500, 60), cache, "1"))).toEqual([]);
      expect(kv.size).toBe(0);
    }
    await f.close();
  }, 60_000);

  it("the input of the active position is taken as it is now", async () => {
    const f = await forge(), { s: cache } = memCache();
    const read = (t: Transport) => readDeviceCached(new ForgeClient(t, 1500, 60), cache, "1");
    const a = await read(f);
    const other = a.mixer.input === 3 ? 5 : 3;
    const b = await read(spy(f, (l) => l.replace(/ mixer\.in=\d+/, ` mixer.in=${other}`)).t);
    expect(b.mixer.values[b.mixer.position][1][10]).toBe(other);
    await f.close();
  }, 60_000);
});

describe("gaps of a read", () => {
  it("names what is missing", () => {
    expect(readGaps(emptyState())).toContain("gain.out");
    expect(stateToEntries(emptyState())).toEqual([]);
  });
});

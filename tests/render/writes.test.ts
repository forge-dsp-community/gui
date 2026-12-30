import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushSync, mount, unmount } from "svelte";
import { app, connect, disconnect, loadPreset, setMaster, write } from "../../src/lib/app.svelte";
import { DemoTransport } from "../../src/lib/device/demo";
import Mixer from "../../src/pages/Mixer.svelte";

// gui#55: what a drag sends. Level faders and master as fast as the Forge answers (smooth steps), the
// other controls at most every 120 ms; the last value always
let lines: { at: number; text: string }[] = [];
const sent = (reg: string) => lines.filter((l) => l.text.startsWith("set.") && l.text.includes(` ${reg}=`));
const values = (reg: string) => sent(reg).map((l) => Number(/=(-?\d+)/.exec(l.text)![1]));
const real = DemoTransport.prototype.write;

beforeEach(async () => {
  await connect("demo");                          // looks for a chain, with real timeouts
  vi.useFakeTimers();
  lines = [];
  vi.spyOn(DemoTransport.prototype, "write").mockImplementation(function (this: DemoTransport, line: string) {
    lines.push({ at: Date.now(), text: line.trimEnd() });
    return real.call(this, line);
  });
});
afterEach(async () => {
  await vi.advanceTimersByTimeAsync(5000);
  const gone = disconnect();
  await vi.advanceTimersByTimeAsync(1000);
  await gone;
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe("writes while a control is dragged (#55)", () => {
  it("fader of the mixer, 2 s: the fader follows at once, one write per answer, the final value arrives", async () => {
    const el = document.createElement("div");
    document.body.appendChild(el);
    const c = mount(Mixer, { target: el });
    flushSync();
    const fader = el.querySelector<HTMLElement>('.bank [role="slider"].vf')!;
    fader.setPointerCapture = () => undefined;
    fader.getBoundingClientRect = () => ({ left: 0, top: 0, width: 38, height: 268 }) as DOMRect;
    const at = (type: string, y: number) => fader.dispatchEvent(new MouseEvent(type, { clientY: y, bubbles: true }));
    at("pointerdown", 250);
    for (let y = 250; y > 0; y--) {       // one move every 8 ms = 2 s
      const before = app.device.gain.out[0];
      at("pointermove", y);
      if (y < 240 && y > 20) expect(app.device.gain.out[0]).toBeGreaterThanOrEqual(before);
      await vi.advanceTimersByTimeAsync(8);
    }
    at("pointermove", 100);
    at("pointerup", 100);
    const final = app.device.gain.out[0];          // in the model at once
    await vi.advanceTimersByTimeAsync(500);
    const v = values("gain.out.1");
    expect(v.length).toBeGreaterThan(100);         // no time limit: the demo answers after 15 ms
    expect(v.length).toBeLessThanOrEqual(2000 / 15 + 2);
    expect(v.at(-1)).toBe(final);
    expect(app.writing).toBe(0);
    unmount(c);
    el.remove();
  });

  it("send level of the mixer, 2 s: few writes, the final value arrives", async () => {
    for (let v = 0; v < 250; v++) { write("mixer.1.3.7", v); await vi.advanceTimersByTimeAsync(8); }
    await vi.advanceTimersByTimeAsync(500);
    const v = values("mixer.1.3.7");
    expect(v.length).toBeGreaterThan(5);
    expect(v.length).toBeLessThanOrEqual(19);      // 2 s / 120 ms, first and last
    expect(v.at(-1)).toBe(249);
  });

  // levels: after the answer (15 ms in the demo); the others every 120 ms
  for (const [reg, ms] of [["gain.out.1", 15], ["gain.in.1", 15], ["gain.spdif.1", 15], ["event.58.value", 15], ["mixer.1.3.7", 120], ["delay.1", 120]] as const)
    it(`${reg}: the first value at once, the newest after ${ms} ms`, async () => {
      write(reg, 100);
      await vi.advanceTimersByTimeAsync(0);
      expect(values(reg)).toEqual([100]);
      write(reg, 101);
      write(reg, 102);
      await vi.advanceTimersByTimeAsync(ms - 5);
      expect(values(reg)).toEqual([100]);
      await vi.advanceTimersByTimeAsync(10);
      expect(values(reg)).toEqual([100, 102]);
    });

  it("master: the final value on both events", async () => {
    for (let v = 0; v < 100; v++) { setMaster(v); await vi.advanceTimersByTimeAsync(8); }
    await vi.advanceTimersByTimeAsync(500);
    const regs = [...new Set(lines.map((l) => /^set\.1 (event\.\d+\.value)=/.exec(l.text)?.[1]).filter((r) => r !== undefined))];
    expect(regs.length).toBe(2);
    for (const r of regs) expect(values(r).at(-1)).toBe(99);
  });

  it("the value just sent is not sent again; later it is", async () => {
    write("gain.out.1", 100);
    write("gain.out.1", 101);
    write("gain.out.1", 100);
    await vi.advanceTimersByTimeAsync(500);
    expect(values("gain.out.1")).toEqual([100]);
    write("gain.out.1", 100);                      // the device may have changed meanwhile
    await vi.advanceTimersByTimeAsync(500);
    expect(values("gain.out.1")).toEqual([100, 100]);
  });

  it("registers do not wait for each other (linked pair, mute all)", async () => {
    for (let ch = 1; ch <= 8; ch++) write(`mute.out.${ch}`, 1);
    await vi.advanceTimersByTimeAsync(8 * 15 + 5);
    for (let ch = 1; ch <= 8; ch++) expect(values(`mute.out.${ch}`)).toEqual([1]);
  });

  it("a value the Forge refused is sent again", async () => {
    let refuse = true;
    vi.mocked(DemoTransport.prototype.write).mockImplementation(async function (this: DemoTransport, line: string) {
      lines.push({ at: Date.now(), text: line.trimEnd() });
      if (!refuse) return real.call(this, line);
      refuse = false;
      throw new Error("lost");
    });
    write("gain.out.1", 100);
    write("gain.out.1", 100);
    await vi.advanceTimersByTimeAsync(500);
    expect(values("gain.out.1")).toEqual([100, 100]);
    app.error = "";
  });

  it("the end of a drag goes out before a preset change", async () => {
    write("gain.out.1", 100);
    write("gain.out.1", 105);
    const p = loadPreset(1);
    await vi.advanceTimersByTimeAsync(500);
    expect(await p).toBe("");
    const sets = lines.filter((l) => l.text.startsWith("set.")).map((l) => /set\.(\d [\w.]+)=/.exec(l.text)![1]);
    expect(sets).toEqual(["1 gain.out.1", "1 gain.out.1", "2 preset.loaded", "1 preset.loaded"]);   // the demo is a chain of two
    expect(values("gain.out.1")).toEqual([100, 105]);
  });

  it("the end of a drag goes to the device it was made on", async () => {
    write("gain.out.1", 100);
    write("gain.out.1", 105);
    write("gain.out.1", 50, 2);
    await vi.advanceTimersByTimeAsync(500);
    expect(sent("gain.out.1").map((l) => l.text.split(" ")[0])).toEqual(["set.1", "set.2", "set.1"]);
    expect(values("gain.out.1")).toEqual([100, 50, 105]);
  });

  it("the end of a drag goes out before disconnecting", async () => {
    write("gain.out.1", 100);
    write("gain.out.1", 105);
    const p = disconnect();
    await vi.advanceTimersByTimeAsync(1000);
    await p;
    expect(values("gain.out.1")).toEqual([100, 105]);
    expect(app.writing).toBe(0);
  });
});

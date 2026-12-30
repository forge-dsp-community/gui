import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { app, connect, disconnect, watchLevels, write } from "../../src/lib/app.svelte";
import { DemoTransport } from "../../src/lib/device/demo";

// gui#99: the levels go on while a fader is dragged, without making its steps coarser
let lines: { at: number; text: string }[] = [];
let off: (() => void)[] = [];
beforeEach(async () => {
  await connect("demo");
  const real = DemoTransport.prototype.write;
  lines = [];
  vi.spyOn(DemoTransport.prototype, "write").mockImplementation(function (this: DemoTransport, line: string) {
    lines.push({ at: performance.now(), text: line.trimEnd() });
    return real.call(this, line);
  });
}, 15_000);
afterEach(async () => { off.forEach((f) => f()); off = []; await disconnect(); vi.restoreAllMocks(); });

async function drag(ms: number, reg = "gain.out.1", step = 1) {
  const from = lines.length, t0 = performance.now();
  for (let v = 0; performance.now() - t0 < ms; v = (v + step) % 220) { write(reg, v); await new Promise((r) => setTimeout(r, 4)); }
  const got = lines.slice(from);
  const at = [t0, ...got.filter((l) => l.text.startsWith("get.")).map((l) => l.at), performance.now()];
  return { got, longest: Math.max(...at.slice(1).map((x, i) => x - at[i])) };
}

it("one level read at a time, at most every 300 ms, nothing else", async () => {
  off = [watchLevels("out")];
  const { got, longest } = await drag(3000);
  const gets = got.filter((l) => l.text.startsWith("get.")).map((l) => l.text);
  expect([...new Set(gets)]).toEqual(["get.1 system.vu.out"]);
  expect(gets.length).toBeGreaterThanOrEqual(5);
  expect(gets.length).toBeLessThanOrEqual(10);
  expect(longest).toBeLessThan(800);
  expect(got.filter((l) => l.text.startsWith("set.")).length).toBeGreaterThan(80);   // about one per answer (15 ms and more)
}, 15_000);

it("two kinds of levels take turns", async () => {
  off = [watchLevels("out"), watchLevels("in")];
  const { got } = await drag(2500);
  const gets = got.filter((l) => l.text.startsWith("get.")).map((l) => l.text);
  expect(new Set(gets)).toEqual(new Set(["get.1 system.vu", "get.1 system.vu.out"]));
}, 15_000);

it("no page shows levels: only the fader", async () => {
  const { got } = await drag(1000);
  expect(got.filter((l) => l.text.startsWith("get."))).toEqual([]);
  expect(app.error).toBe("");
}, 15_000);

it("S/PDIF level: rarer while it moves fast, as often as elsewhere while it moves slowly", async () => {
  off = [watchLevels("out")];
  const gets = (r: { got: { text: string }[] }) => r.got.filter((l) => l.text.startsWith("get.")).length;
  const fast = gets(await drag(3000, "gain.spdif.1", 2));     // about 8 counts per value
  expect(fast).toBeGreaterThanOrEqual(2);
  expect(fast).toBeLessThanOrEqual(4);
  const slow = gets(await drag(3000, "gain.spdif.2", 0.1));
  expect(slow).toBeGreaterThanOrEqual(5);
}, 15_000);

import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { flushSync, mount, unmount, type Component } from "svelte";
import { app, connect } from "../../src/lib/app.svelte";
import { DemoTransport } from "../../src/lib/device/demo";
import { emptyModc } from "../../src/lib/device";
import GalaPanel from "../../src/components/GalaPanel.svelte";
import ModcFields from "../../src/components/ModcFields.svelte";
import SpdifOut from "../../src/components/SpdifOut.svelte";
import { typeFields, type Modc } from "../../src/lib/device";

let done: (() => void) | null = null;
function show(C: Component<any>, props: Record<string, unknown> = {}) {
  const el = document.createElement("div");
  document.body.appendChild(el);
  const c = mount(C, { target: el, props });
  flushSync();
  done = () => { unmount(c); el.remove(); };
  return el;
}
beforeAll(async () => { await connect("demo"); });
afterEach(() => { done?.(); done = null; vi.restoreAllMocks(); });

describe("S/PDIF: pause of the input scan (gui#59)", () => {
  const box = (el: HTMLElement) => el.querySelector<HTMLInputElement>('[data-testid="spdif-hold"] input');
  it("only with the setting, the second chip and the input scan", () => {
    const see = (hold: number | null, out: number, other: number) => {
      Object.assign(app.device, { spdifHold: hold, spdifOut: out });
      app.device.features.hw = [110, 96, 63, 63, 24, other];
      const r = box(show(SpdifOut)) !== null;
      done!(); done = null;
      return r;
    };
    expect(see(1, 0, 0x18)).toBe(true);
    expect(see(null, 0, 0x18)).toBe(false);   // firmware before 2.12
    expect(see(1, 1, 0x18)).toBe(false);      // S/PDIF from the DSP: no scan
    expect(see(1, 0, 0x08)).toBe(false);      // one CT7302
  });
  it("writes the setting; refused: stays and says so", async () => {
    Object.assign(app.device, { spdifHold: 1, spdifOut: 0 });
    app.device.features.hw = [110, 96, 63, 63, 24, 0x18];
    const lines: string[] = [], real = DemoTransport.prototype.write;
    vi.spyOn(DemoTransport.prototype, "write").mockImplementation(function (this: DemoTransport, l: string) { lines.push(l); return real.call(this, l); });
    const el = show(SpdifOut);
    box(el)!.click();
    await vi.waitFor(() => expect(app.device.spdifHold).toBe(0));
    expect(lines.some((l) => l.startsWith("set.1 system.spdif.hold=0"))).toBe(true);
    vi.spyOn(DemoTransport.prototype, "write").mockRejectedValue(new Error("refused"));
    flushSync();
    box(el)!.click();
    await vi.waitFor(() => { flushSync(); expect(el.querySelector(".errtxt")?.textContent).toContain("refused"); });
    expect(app.device.spdifHold).toBe(0);
    expect(box(el)!.checked).toBe(false);
  });
});

describe("GALA: limits of the firmware (gui#80)", () => {
  const block = (volMax: number): Modc => ({ ...emptyModc(), enable: 1, type: 110, flags: [0x0f, 0, 30, volMax], events: [10, 20, 0, 0] });
  it("a larger stored value is named, with firmware 2.13 only", () => {
    const over = (port: string, v: number) => {
      app.device.identity.port = port;
      const r = show(GalaPanel, { m: block(v) }).querySelector('[data-testid="gala-over"]') !== null;
      done!(); done = null;
      return r;
    };
    expect(over("2.13.0", 40)).toBe(true);
    expect(over("2.13.0", 24)).toBe(false);
    expect(over("2.12.0", 40)).toBe(false);
  });
  it("the field takes 12 dB at most", () => {
    const m = block(12);
    const el = show(ModcFields, { m, fields: typeFields(app.device, 110), events: [], change: (fn: (b: Modc) => void) => fn(m) });
    const input = [...el.querySelectorAll("label")].find((l) => /Lautstärke höchstens|Volume at most/.test(l.textContent ?? ""))!.querySelector("input")!;
    input.value = "20";
    input.dispatchEvent(new Event("change", { bubbles: true }));
    expect(m.flags[3]).toBe(24);
    expect(input.value).toBe("12");
  });
});

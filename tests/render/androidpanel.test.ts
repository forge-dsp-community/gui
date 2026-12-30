import { flushSync, mount, unmount } from "svelte";
import { afterEach, expect, it } from "vitest";
import AndroidPanel from "../../src/components/AndroidPanel.svelte";

let c: Record<string, unknown> | null = null;
afterEach(() => { if (c) void unmount(c); c = null; delete (window as unknown as Record<string, unknown>).ForgeAndroid; document.body.innerHTML = ""; });

function open(extra: Record<string, unknown>) {
  const s: Record<string, unknown> = { volumeMode: "ABSOLUTE", rangeDb: 25, stepDb: 1, autostart: true, status: "ONLINE", absoluteAvailable: true, ...extra };
  (window as unknown as Record<string, unknown>).ForgeAndroid = {
    settings: () => JSON.stringify(s), setSettings: (j: string) => { Object.assign(s, JSON.parse(j)); return ""; },
  };
  c = mount(AndroidPanel, { target: document.body });
  flushSync();
  const field = [...document.querySelectorAll<HTMLElement>("label.fld")].find((l) => /Obergrenze|Upper limit/.test(l.textContent ?? ""))?.querySelector("input");
  return { s, field, type: (v: string) => { field!.value = v; field!.dispatchEvent(new Event("change", { bubbles: true })); flushSync(); } };
}

it("Obergrenze: 10 heißt -10, unlesbar oder leer ändert nichts, 0 hebt sie auf", () => {
  const { s, field, type } = open({ maxDb: 0 });
  for (const [typed, want] of [["-10", -10], ["12", -12], ["", -12], ["abc", -12], ["−6,4", -6], ["-90", -60], ["0", 0]] as const) {
    type(typed);
    expect(s.maxDb, typed).toBe(want);
    expect(field!.value, typed).toBe(String(want));
  }
});

it("ältere App ohne maxDb und Modus Aus: kein Feld", () => {
  expect(open({}).field).toBeUndefined();
  void unmount(c!); c = null; document.body.innerHTML = "";
  expect(open({ maxDb: 0, volumeMode: "OFF" }).field).toBeUndefined();
});

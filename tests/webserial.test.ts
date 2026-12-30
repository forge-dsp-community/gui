import { describe, expect, it } from "vitest";
import { grantedPort, openWebSerial } from "../src/lib/transport/webserial";

/** a port like Chromium's: new streams on every open, the writer of a closed open is released */
function fakePort() {
  const written: string[] = [];
  const port = {
    readable: null as ReadableStream<Uint8Array> | null,
    writable: null as WritableStream<Uint8Array> | null,
    async open() {
      await new Promise((r) => setTimeout(r, 5));
      this.readable = new ReadableStream<Uint8Array>({ pull: () => new Promise(() => undefined) });
      this.writable = new WritableStream<Uint8Array>({ write: (c) => { written.push(new TextDecoder().decode(c)); } });
    },
    async close() { await new Promise((r) => setTimeout(r, 5)); },
  };
  return { port, written };
}

describe("Web Serial transport (released writer)", () => {
  it("a write during a rate change waits for the reopened port", async () => {
    const { port, written } = fakePort();
    const tr = await openWebSerial(38400, port);
    const change = tr.setBaud!(460800);
    const w = tr.write("get.1 system.ping\r\n");   // in the gap between close and reopen
    await change;
    await w;
    expect(written).toEqual(["get.1 system.ping\r\n"]);
  });
  it("a write after close fails with a plain message", async () => {
    const { port } = fakePort();
    const tr = await openWebSerial(38400, port);
    await tr.close();
    await expect(tr.write("x\r\n")).rejects.toThrow("USB port closed");
  });
});

describe("only the USB chip of the Forge (gui#58)", () => {
  const other = { getInfo: () => ({ usbVendorId: 0x1a86, usbProductId: 0x7523 }) }, forge = { getInfo: () => ({ usbVendorId: 0x10c4, usbProductId: 0xea60 }) };
  const api = (ports: object[]) => { const asked: unknown[] = []; Object.defineProperty(navigator, "serial", { configurable: true, value: { getPorts: async () => ports,
    requestPort: async (o: unknown) => { asked.push(o); throw new Error("No port selected"); } } }); return asked; };
  it("asks for it and takes no other port", async () => {
    const asked = api([other]);
    expect(await grantedPort()).toBeNull();
    await expect(openWebSerial()).rejects.toThrow("No port");
    expect(asked).toEqual([{ filters: [{ usbVendorId: 0x10c4, usbProductId: 0xea60 }] }]);
    api([other, forge]);
    expect(await grantedPort()).toBe(forge);
    api([forge, { ...forge }]);
    expect(await grantedPort()).toBeNull();          // two Forge: the user chooses
  });
});

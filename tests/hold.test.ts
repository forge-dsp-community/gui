import { describe, expect, it } from "vitest";
import { emptyState } from "../src/lib/device";
import { holdPreset, holdState, type Hold } from "../src/lib/device/hold";

const h: Hold = { key: "A", what: "compare", preset: 0, other: 1, at: 1_000_000 };
const dev = (key: string, up: number | null) => { const s = emptyState(); s.identity.keyInfo = key; s.uptime = up === null ? null : { ms: up, at: 1_100_000 }; return s; };

describe("the Forge left silent (gui#57)", () => {
  it("only this device, and only until it restarts", () => {
    expect(holdState(h, dev("A", 500_000))).toBe("here");
    expect(holdState(h, dev("A", 60_000))).toBe("over");
    expect(holdState(h, dev("A", null))).toBe("here");   // older firmware
    expect(holdState(h, dev("B", 60_000))).toBe("other");
  });
  it("back to the preset of before, unless another one was chosen since", () => {
    expect([1, null, 0, 2].map((n) => holdPreset(h, n))).toEqual([0, 0, null, null]);
    expect(holdPreset({ key: "A", what: "restore", at: 0 }, 1)).toBeNull();
  });
});

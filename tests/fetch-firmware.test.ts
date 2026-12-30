import { describe, expect, it, vi } from "vitest";
// @ts-expect-error plain script without types
import { get, listReleases } from "../scripts/fetch-firmware.mjs";

const answer = (status: number, body: unknown = []) => new Response(JSON.stringify(body), { status });

describe("fetch-firmware", () => {
  it("tries again after a dropped connection and a server error", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    const fetcher = vi.fn()
      .mockRejectedValueOnce(new Error("socket hang up"))
      .mockResolvedValueOnce(answer(502))
      .mockResolvedValueOnce(answer(200, [1]));
    const waits: number[] = [];
    expect(await get("u", true, { fetcher, wait: async (ms: number) => void waits.push(ms) })).toEqual([1]);
    expect(waits).toEqual([1000, 2000]);
  });

  it("gives up after four tries, and at once on 404", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    const wait = async () => undefined;
    const down = vi.fn(async () => answer(503));
    await expect(get("u", true, { fetcher: down, wait })).rejects.toThrow("HTTP 503");
    expect(down).toHaveBeenCalledTimes(4);
    const gone = vi.fn(async () => answer(404));
    await expect(get("u", true, { fetcher: gone, wait })).rejects.toThrow("HTTP 404");
    expect(gone).toHaveBeenCalledTimes(1);
  });

  it("reads the release list page by page", async () => {
    const full = Array.from({ length: 100 }, (_, i) => i);
    const read = vi.fn().mockResolvedValueOnce(full).mockResolvedValueOnce([100]);
    expect(await listReleases("o/r", read)).toHaveLength(101);
    expect(read.mock.calls[1][0]).toContain("page=2");
  });
});

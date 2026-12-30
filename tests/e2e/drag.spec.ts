import { expect, test } from "@playwright/test";

/** A drag that leaves the control sideways used to select page text. The next drag then became drag and drop
    and stopped after its first values (gui#89). */
for (const [what, page, find, start, dy, back] of [
  ["Fader", "Mixer", ".bank .vf[role=slider]", 0.8, -166, false],
  ["Filterpunkt", "Filter & EQ", "circle[role=slider]", 0.5, 60, true],
] as const) {
  test(`${what}: jedes Ziehen läuft bis zum Ende`, async ({ page: p }) => {
    await p.goto("/?demo");
    await p.locator("nav").getByRole("button", { name: page, exact: true }).click();
    // the element itself: the filter points change places in the page when their frequencies do
    const el = (await p.locator(find).first().elementHandle())!;
    await el.scrollIntoViewIfNeeded();
    for (let k = 0; k < 4; k++) {
      const box = (await el.boundingBox())!;
      const x = box.x + box.width / 2, y = box.y + box.height * start;
      const way = back && k % 2 ? -8 : 8;   // a filter point stays where it was put, so pull it back again
      const seen = new Set<string | null>();
      await p.mouse.move(x, y);
      await p.mouse.down();
      expect(await el.evaluate((e) => e === document.activeElement), "Fokus").toBe(true);
      for (let i = 0; i <= 20; i++) {
        await p.mouse.move(x + i * way, y + (dy * i * way) / 160);
        await p.waitForTimeout(16);
        seen.add(await el.getAttribute("aria-valuenow"));
      }
      await p.mouse.up();
      expect(seen.size, `Ziehen ${k + 1}`).toBeGreaterThan(5);
    }
    expect(await p.evaluate(() => getSelection()!.toString())).toBe("");
  });
}

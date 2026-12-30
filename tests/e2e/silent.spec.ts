// A comparison or a tuning file holds the Forge silent; the user must learn it when that is not ended (gui#57).
import { expect, test, type Page } from "@playwright/test";

const online = (page: Page) => expect(page.getByRole("button", { name: "Trennen" })).toBeVisible({ timeout: 30_000 });
const nav = (page: Page, name: string) => page.locator("nav").getByRole("button", { name, exact: true }).click();

test("disconnected during a comparison: a message, and a button that brings the sound back", async ({ page }) => {
  test.setTimeout(120_000);
  page.on("dialog", (d) => d.accept());
  await page.goto("./?sim=V40-96ELN");
  await online(page);
  await nav(page, "Presets");
  await page.getByRole("button", { name: "Vergleichen", exact: true }).first().click();
  await expect(page.locator("footer")).toContainText("Preset 2", { timeout: 30_000 });
  await page.getByRole("button", { name: "Trennen" }).click();
  const msg = page.getByTestId("silent");
  await expect(msg).toContainText("Bitte neu verbinden", { timeout: 30_000 });

  // the simulator starts anew with every connection, a Forge does not: the note as if it came after that start
  await page.evaluate(() => {
    const h = JSON.parse(localStorage.getItem("forge-hold")!);
    localStorage.setItem("forge-hold", JSON.stringify({ ...h, at: Date.now() + 120_000 }));
  });
  await page.reload();
  await online(page);
  await expect(msg).toContainText("stummgeschaltet");
  if (process.env.SHOT) await page.screenshot({ path: process.env.SHOT });
  await msg.getByRole("button", { name: /Ton einschalten$/ }).click();
  await expect(msg).toHaveCount(0, { timeout: 30_000 });
  await expect(page.locator("footer")).toContainText("Preset 1");
});

test("a restored tuning file says how it went", async ({ page }) => {
  test.setTimeout(60_000);
  page.on("dialog", (d) => d.accept());
  await page.goto("./?sim=V40-96ELN");
  await online(page);
  await nav(page, "Presets");
  await page.locator("input[type=file]").setInputFiles({ name: "t.cfg", mimeType: "text/plain", buffer: Buffer.from(`[96ELN]\nFILE_v10 = "gain.out.1=199"\nFILE_v10 = "gain.out.2=198"\n`) });
  await page.getByRole("button", { name: /zurückspielen|schreiben/i }).click();
  await expect(page.getByRole("status")).toContainText("2 Werte geschrieben", { timeout: 30_000 });
  await page.waitForTimeout(1500);
  await expect(page.getByRole("status")).toContainText("2 Werte geschrieben");
  await expect(page.getByTestId("silent")).toHaveCount(0);
});

// Several Forge in the RS485 chain (#15), with the demo: a CORE D8 answers as device 2.
import { expect, test } from "@playwright/test";

test("finds the second device and shows it", async ({ page }) => {
  await page.goto("./?demo");
  const sel = page.getByLabel("Gerät in der Kette");
  await expect(sel).toBeVisible({ timeout: 15_000 });
  await expect(sel.locator("option")).toHaveText(["Gerät 1: 96ELN", "Gerät 2: CORED8"]);
  await sel.selectOption("2");
  await expect(page.locator("header.top strong")).toHaveText("Forge DSP CORED8");
  await page.locator("nav").getByRole("button", { name: "Firmware", exact: true }).click();
  await expect(page.getByText(/Das Update geht nur für Gerät 1/)).toBeVisible();
  await sel.selectOption("1");
  await expect(page.locator("header.top strong")).toHaveText("Forge DSP 96ELN");
});

test("overview, master and presets for both devices (#30)", async ({ page }) => {
  page.on("dialog", (d) => d.accept());
  await page.goto("./?demo");
  await expect(page.getByTestId("overview-1")).toContainText("1·1");
  await expect(page.getByTestId("overview-2")).toContainText("2·1");
  await expect(page.getByTestId("overview-2")).toContainText("Front L");
  // the master of both: one fader, nobody at another value
  await page.getByLabel("Master in dB").fill("-20");
  await page.getByLabel("Master in dB").press("Enter");
  await expect(page.locator(".master")).not.toContainText("Gerät 2");
  await page.locator("nav").getByRole("button", { name: "Presets", exact: true }).click();
  await page.locator(".card").nth(2).getByRole("button", { name: "Laden" }).click();
  await expect(page.locator(".card").nth(2)).toContainText("geladen");
  await expect(page.getByTestId("presets-differ")).toHaveCount(0);
  await page.getByLabel("Gerät in der Kette").selectOption("2");
  await expect(page.locator("footer")).toContainText("Preset 3");
});

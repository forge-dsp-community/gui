// Several Forge in the RS485 chain (#15), with the demo: a CORE D8 answers as device 2.
import { expect, test } from "@playwright/test";

test("finds the second device and shows it", async ({ page }) => {
  await page.goto("./?demo");
  await expect(page.locator("header.top strong")).toHaveText("Forge DSP 96ELN + CORED8", { timeout: 15_000 });
  await expect(page.getByLabel("Gerät in der Kette")).toHaveCount(0);      // nothing to choose: the pages show both
  await page.locator("nav").getByRole("button", { name: "Firmware", exact: true }).click();
  await expect(page.getByTestId("firmware-chain")).toContainText("Gerät 2: CORED8");
  await expect(page.getByText(/Das Update geht nur für Gerät 1/)).toBeVisible();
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
  await expect(page.locator("footer").getByText("Preset 3")).toHaveCount(2);
  await expect(page.getByTestId("preset-file-2")).toContainText("CORED8");
  // the comparison: a table per Forge
  await page.locator(".card").nth(1).getByRole("button", { name: "Vergleichen" }).click();
  await expect(page.getByText(/^Gerät 2: /).first()).toBeVisible();
});

test("mixer, filters and delay with the channels of both (#30)", async ({ page }) => {
  await page.goto("./?demo");
  const go = (name: string) => page.locator("nav").getByRole("button", { name, exact: true }).click();
  await go("Mixer");
  await expect(page.getByTestId("mixer-1").locator(".bank .ostrip")).toHaveCount(8);
  await expect(page.getByTestId("mixer-2").locator(".bank .ostrip").first()).toContainText("2·1");
  // keys: 1 mutes on the first, Shift+1 on the second
  const mute = (n: number) => page.getByTestId(`mixer-${n}`).locator(".bank .mute").first();
  const was = await mute(1).getAttribute("aria-pressed");
  await page.keyboard.press("Shift+Digit1");
  await expect(mute(2)).toHaveAttribute("aria-pressed", "true");
  await expect(mute(1)).toHaveAttribute("aria-pressed", was!);
  await go("Laufzeit");
  await expect(page.getByTestId("delay-2")).toContainText("Front L");
  // the distances align the outputs of both to the farthest speaker of all
  const strip = (n: number, i: number) => page.getByTestId(`delay-${n}`).locator(".strip:has(.dist)").nth(i);
  await strip(1, 0).locator(".dist input").fill("100");
  await strip(2, 1).locator(".dist input").fill("200");
  await page.getByRole("button", { name: "Abstände übernehmen" }).click();
  await expect(strip(1, 0).locator(".val input")).toHaveValue(/^2[.]9/);      // 1 m
  await expect(strip(2, 1).locator(".val input")).toHaveValue("0.00");
  await go("Filter & EQ");
  await page.getByRole("tab", { name: /2·1/ }).click();
  await expect(page.locator(".plothead h3")).toHaveText("2·1 Front L");
});

test("the other pages have a part for each device (#30)", async ({ page }) => {
  page.on("dialog", (d) => d.accept());
  await page.goto("./?demo");
  await expect(page.getByTestId("overview-2")).toBeVisible({ timeout: 15_000 });
  for (const name of ["Steuerblöcke", "Biquad-Verteilung", "Diagnose", "Speicherkarte", "Geräteeinstellungen"]) {
    await page.locator("nav").getByRole("button", { name, exact: true }).click();
    await expect(page.getByTestId("forge-1"), name).toContainText("Gerät 1: 96ELN");
    await expect(page.getByTestId("forge-2"), name).toContainText("Gerät 2: CORED8");
    await expect(page.locator("main h2"), name).toHaveCount(1);
  }
  await page.locator("nav").getByRole("button", { name: "Steuerblöcke", exact: true }).click();
  await page.getByRole("button", { name: "Weitergabe einrichten" }).click();
  await expect(page.getByTestId("forward-master")).toHaveCount(0);
});

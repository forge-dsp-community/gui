import { expect, test } from "@playwright/test";

// The test server delivers the page with the Content Security Policy of the Pages site
// (scripts/add-csp.mjs): the app and the simulator must run under it without a violation.
test("the page and the simulator stay within the Content Security Policy", async ({ page }) => {
  const violations: string[] = [];
  await page.addInitScript(() => document.addEventListener("securitypolicyviolation",
    (e) => console.log(`CSP ${e.violatedDirective} ${e.blockedURI}`)));
  page.on("console", (m) => { if (m.text().startsWith("CSP ") || m.text().includes("Content Security Policy")) violations.push(m.text()); });
  await page.goto("?sim");
  await expect(page.locator('meta[http-equiv="Content-Security-Policy"]')).toHaveCount(1);
  await expect(page.getByText("Simulator (").first()).toBeVisible();
  expect(violations).toEqual([]);
});

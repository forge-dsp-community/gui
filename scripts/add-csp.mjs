// Content Security Policy for the GitHub Pages copy of the page (#58). Pages sets no headers, so
// the policy goes into the page as a <meta> tag. The build is one file with its script inline: the
// policy names that script by its hash, any other inline script does not run.
//   node scripts/add-csp.mjs PAGE.html          (rewrites the file)
// Not for the ESP32 bridge, the Android app and the desktop app: they take dist/ as it is.
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

export function policy(html) {
  const hashes = [...html.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/g)]
    .map((m) => `'sha256-${createHash("sha256").update(m[1]).digest("base64")}'`);
  return [
    "default-src 'self'",
    // 'self': the simulator modules in sim/; wasm-unsafe-eval: their WebAssembly
    ["script-src 'self' 'wasm-unsafe-eval'", ...hashes].join(" "),
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "connect-src 'self' data:",
    "object-src 'none'",
    "base-uri 'none'",
    "form-action 'none'",
  ].join("; ");
}

/** the page with the policy as the first tag after <meta charset> */
export function addCsp(html) {
  const charset = /<meta charset="[^"]*"\s*\/?>/i.exec(html);
  if (!charset) throw new Error("no <meta charset> in the page");
  const at = charset.index + charset[0].length;
  return `${html.slice(0, at)}\n    <meta http-equiv="Content-Security-Policy" content="${policy(html)}" />${html.slice(at)}`;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (!process.argv[2]) {
    console.error("usage: node scripts/add-csp.mjs PAGE.html");
    process.exit(2);
  }
  writeFileSync(process.argv[2], addCsp(readFileSync(process.argv[2], "utf8")));
}

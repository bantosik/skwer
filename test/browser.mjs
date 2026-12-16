// Opens Chrome through Playwright. Playwright comes from npx/global or PLAYWRIGHT=/path/to/playwright.
import { createRequire } from "node:module";
import { execFileSync } from "node:child_process";
import { existsSync } from "node:fs";

export async function chrome() {
  const places = [process.env.PLAYWRIGHT, "playwright"];
  try { places.push(execFileSync("npm", ["root", "-g"], { encoding: "utf8" }).trim() + "/playwright"); } catch {}
  const req = createRequire(import.meta.url);
  let pw;
  for (const p of places) if (p && !pw) try { pw = req(p); } catch {}
  if (!pw) throw new Error("playwright not found: npm i -D playwright && npx playwright install chromium");
  const exe = process.env.CHROME_PATH;
  return pw.chromium.launch({ ...(exe && existsSync(exe) && { executablePath: exe }),
    args: ["--no-sandbox", "--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader"] });
}

/** A page in its own window that collects errors. */
export async function page(browser, url, o = {}) {
  const ctx = await browser.newContext(o);
  if (process.env.THREE_DIR) await ctx.route("https://cdn.jsdelivr.net/npm/three@*/**", (r) =>
    r.fulfill({ path: process.env.THREE_DIR + new URL(r.request().url()).pathname.replace(/^\/npm\/three@[^/]+/, ""), contentType: "text/javascript" }));
  const p = await ctx.newPage();
  p.errors = [];
  p.on("pageerror", (e) => p.errors.push(String(e)));
  p.on("console", (m) => m.type() === "error" && !/favicon/.test(m.location().url) && p.errors.push(m.text()));
  await p.goto(url);
  return p;
}

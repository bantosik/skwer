// Shared by the graders: a web server for the graded folder, a Skwer server, Chrome windows and a score.
import http from "node:http";
import { readFile } from "node:fs/promises";
import { resolve, join as path } from "node:path";
import { startServer, until, sleep, tmp } from "../test/lib.mjs";
import { chrome, page } from "../test/browser.mjs";
export { until, sleep };

export async function arena(here, serverArgs = []) {
  const dir = resolve(process.argv[2] ?? new URL("game", here).pathname);
  const web = http.createServer(async (q, r) => {
    const name = new URL(q.url, "http://x").pathname.slice(1) || "index.html";
    if (!/^[\w.-]+$/.test(name)) return r.writeHead(404).end();
    // The reference solutions always run with the client of this repository. A graded game has to bring its own.
    const own = name === "skwer.js" && dir.endsWith("/reference") ? new URL("../client/dist/skwer.js", import.meta.url) : path(dir, name);
    const body = await readFile(own).catch(() => null);
    r.writeHead(body ? 200 : 404, { "content-type": name.endsWith("js") ? "text/javascript" : "text/html" }).end(body);
  }).listen(0, "127.0.0.1");
  await new Promise((r) => web.once("listening", r));
  const srv = await startServer(["--grace", "1s", ...serverArgs], { data: tmp() });
  const browser = await chrome();
  const results = [];
  return {
    srv,
    async open(topic, { host = srv.host, ...o } = {}) {
      const p = await page(browser, `http://127.0.0.1:${web.address().port}/?server=${host}#${topic}`, o);
      p.dbg = () => p.evaluate(() => window.game?.debug());
      await until(async () => (await p.dbg().catch(() => null))?.me, "game start", 15000);
      return p;
    },
    async check(name, fn) {
      try { await fn(); results.push(true); console.log("PASS", name); }
      catch (e) { results.push(false); console.log("FAIL", name, "-", String(e.message).split("\n")[0]); }
    },
    async finish() {
      console.log(`${results.filter(Boolean).length}/${results.length}`);
      await browser.close(); web.close(); await srv.stop();
      process.exit(results.every(Boolean) ? 0 : 1);
    },
  };
}
export const both = (a, b) => Promise.all([a.dbg(), b.dbg()]);

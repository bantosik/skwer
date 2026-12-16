import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join as path } from "node:path";
import net from "node:net";

export const root = new URL("..", import.meta.url).pathname;
export const tmp = () => mkdtempSync(path(tmpdir(), "skwer-"));
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export async function freePort() {
  const s = net.createServer().listen(0, "127.0.0.1");
  await new Promise((r) => s.once("listening", r));
  const { port } = s.address();
  await new Promise((r) => s.close(r));
  return port;
}

export async function until(fn, what, ms = 4000) {
  const end = Date.now() + ms;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error("timed out waiting for: " + what);
    await sleep(10);
  }
}

export async function startServer(args = [], { port, data = "", env = {} } = {}) {
  port ??= await freePort();
  const p = spawn(path(root, "bin/skwer"), ["serve", "--addr", `127.0.0.1:${port}`, "--data", data, ...args],
    { env: { ...process.env, ...env }, stdio: ["ignore", "ignore", "pipe"] });
  let log = "";
  p.stderr.on("data", (d) => (log += d));
  const exit = new Promise((r, no) => p.once("close", (code) => (/DATA RACE|panic:/.test(log) ? no(new Error(log)) : r(code))));
  await until(() => log.includes("listening"), "server start: " + log);
  return { port, host: `127.0.0.1:${port}`, http: `http://127.0.0.1:${port}`, get log() { return log; },
    stop: (sig = "SIGTERM") => { p.kill(sig); return exit; } };
}

/** TCP proxy whose links can be cut without a close frame, like a lost phone signal. */
export async function flakyProxy(target, delay = 0) {
  const links = new Set();
  let down = false, stalled = false;
  const s = net.createServer((a) => {
    if (down) return a.destroy();
    const b = net.connect(target, "127.0.0.1");
    links.add(a).add(b);
    for (const [x, y] of [[a, b], [b, a]]) { x.on("data", (d) => { if (!stalled) delay ? setTimeout(() => y.write(d), delay) : y.write(d); }); x.on("error", () => {}); x.on("close", () => { y.destroy(); links.delete(x); }); }
  }).listen(0, "127.0.0.1");
  await new Promise((r) => s.once("listening", r));
  return { host: `127.0.0.1:${s.address().port}`, stall(v) { stalled = v; }, cut() { for (const l of links) l.destroy(); }, setDown(v) { down = v; if (v) this.cut(); },
    close() { down = true; this.cut(); s.close(); } };
}
export const run = (cmd, args, o = {}) => execFileSync(cmd, args, { cwd: root, encoding: "utf8", ...o });

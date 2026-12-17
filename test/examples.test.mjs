import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { writeFileSync } from "node:fs";
import { startServer, until, sleep, root, tmp } from "./lib.mjs";
import { chrome, page } from "./browser.mjs";
import { join, gameTopic } from "../client/dist/skwer.js";

let srv, br;
before(async () => { srv = await startServer(["--grace", "1s"]); br = await chrome(); });
after(async () => { await br.close(); await srv.stop(); });
const open = (p, o) => page(br, srv.http + "/examples/" + p, o);
const quiet = (...ps) => assert.deepEqual(ps.flatMap((p) => p.errors), []);

test("cursors", async () => {
  const a = await open("cursors.html#c1"), b = await open("cursors.html#c1");
  await until(async () => { await a.mouse.move(200 + Math.random() * 9, 200); return (await b.locator(".dot").count()) === 1; }, "dot");
  await a.context().close();
  await until(async () => (await b.locator(".dot").count()) === 0, "dot gone");
  quiet(b);
});

test("coins: a coin goes to one player, both see the same coins", async () => {
  const w = join(`${srv.host}/coins/k1`); await w.ready;
  const a = await open("coins/after.html#k1"), b = await open("coins/after.html#k1");
  await until(() => w.list("coin/*").length === 5 && w.peers.length === 2, "coins");
  for (let i = 0; i < 5; i++) w.set(`coin/${i}`, { x: 320, y: 60 + i * 80 === 220 ? 230 : 60 + i * 80 });
  const total = () => w.list("player/*").reduce((s, p) => s + (p.value.score ?? 0), 0);
  for (const p of [a, b]) await p.keyboard.down("ArrowUp");
  await until(() => total() >= 2, "collected"); await sleep(400);
  const taken = w.list("coin/*").reduce((s, c) => s + c.value.n, 0);
  assert.equal(total(), taken, "every collected coin counted exactly once");
  quiet(a, b); w.leave();
});

test("coins: start screen creates a secret world, joins by link or name, and explains a bad name", async () => {
  const start = "coins/after.html", topic = (p) => p.evaluate(() => decodeURIComponent(location.hash.slice(1)));
  const a = await open(start);
  assert.ok(await a.locator("#start").isVisible() && !(await a.locator("#game").isVisible()));
  await a.click("#create"); await a.waitForSelector("#game:not([hidden])");
  assert.ok(!(await a.locator("#start").isVisible()), "the form is gone");
  const made = await topic(a);
  assert.match(made, /^coins\/[a-z2-9]{16}$/);
  const w = join(`${srv.host}/${made}`); await w.ready;
  await until(() => w.peers.length === 1, "creator is in");

  const b = await open(start);
  await b.fill("#name", a.url()); await b.click("text=Join");
  await until(() => w.peers.length === 2, "friend with the link is in the same world");

  const c = await open(start);
  await c.fill("#name", "🎮"); await c.click("text=Join");
  assert.match(await c.locator("#problem").textContent(), /letters or digits/);
  await c.fill("#name", "Bartek's World"); await c.press("#name", "Enter");
  await c.waitForSelector("#game:not([hidden])");
  assert.equal(await topic(c), "coins/bartek-s-world");
  if (process.env.SHOTS) { await c.screenshot({ path: process.env.SHOTS + "/game.png" }); await (await open(start)).screenshot({ path: process.env.SHOTS + "/start.png" });
    await (await open(start, { viewport: { width: 360, height: 640 } })).screenshot({ path: process.env.SHOTS + "/start-phone.png" }); }
  quiet(a, b, c); w.leave();
});

test("coins on a closed server: no create button, a wrong code is explained, the right one opens", async () => {
  const token = "test-token-0123456789", s = await startServer(["--closed"], { env: { SKWER_ADMIN_TOKEN: token } });
  const { code } = await (await fetch(s.http + "/admin/codes", { method: "POST", headers: { authorization: "Bearer " + token } })).json();
  const p = await page(br, s.http + "/examples/coins/after.html");
  await p.waitForSelector("#create", { state: "hidden" });
  for (let i = 0; i < 2; i++) { // the same wrong code twice gives an answer twice
    await p.fill("#name", "wrong"); await p.click("text=Join");
    await p.waitForFunction(() => document.getElementById("problem").textContent.includes("does not exist"));
    if (process.env.SHOTS) await p.screenshot({ path: process.env.SHOTS + "/closed.png" });
    await p.evaluate(() => (document.getElementById("problem").textContent = ""));
  }
  await p.fill("#name", code); await p.click("text=Join");
  await p.waitForSelector("#game:not([hidden])");
  assert.equal(new URL(p.url()).hash, "", "the code stays out of the address");
  await p.context().close();
  for (const [ex, game] of [["cursors.html", "#game:not([hidden])"], ["town/index.html", "#start[hidden]"]]) { // the other examples ask the same way
    const q = await page(br, s.http + "/examples/" + ex);
    await q.waitForSelector("#create", { state: "hidden" });
    await q.fill("#name", "wrong"); await q.click("text=Join");
    await q.waitForFunction(() => document.getElementById("problem").textContent.includes("does not exist"));
    await q.fill("#name", code); await q.click("text=Join");
    await q.waitForSelector(game, { state: "attached" });
    assert.equal(new URL(q.url()).hash, "", "the code stays out of the address");
    await q.context().close();
  }
  await s.stop();
});

test("coins before integration still runs", async () => {
  const a = await open("coins/before.html"); await sleep(200); quiet(a);
});

test("town: the same car at the same moment, a ride seen by the other, the car stays", async () => {
  const size = { viewport: { width: 640, height: 400 } };
  const a = await open("town/index.html#m1", size), b = await open("town/index.html#m1", size);
  for (const p of [a, b]) await p.waitForFunction(() => window.town?.w.list("car/*").length === 6, null, { timeout: 30000 });
  for (const p of [a, b]) await p.evaluate(() => Object.assign(town.body, { x: 12, z: 6, rot: 0 }));
  await Promise.all([a, b].map((p) => p.evaluate(() => town.toggleCar())));
  const cars = await Promise.all([a, b].map((p) => p.evaluate(() => town.car)));
  assert.deepEqual(cars.filter(Boolean), ["car/1"]);
  const [drv, see] = cars[0] ? [a, b] : [b, a];
  await drv.bringToFront(); await drv.keyboard.down("w");
  await until(() => see.evaluate(() => town.w.get("car/1").value.z > 12), "drive", 20000);
  await drv.keyboard.up("w"); await sleep(300);
  if (process.env.SHOTS) { await see.screenshot({ path: process.env.SHOTS + "/see.png" }); await drv.screenshot({ path: process.env.SHOTS + "/drive.png" }); }
  await drv.keyboard.press("e");
  await until(() => see.evaluate(() => town.w.get("car/1").owner === null), "got out");
  const z = await see.evaluate(() => town.w.get("car/1").value.z);
  quiet(a, b); await a.context().close(); await b.context().close();
  const w = join(`${srv.host}/m1`); await w.ready;
  assert.ok(Math.abs((w.get("car/1")?.value.z ?? z) - z) < 1); w.leave();
});

test("npc: one process moves it, another takes over", async () => {
  const topic = gameTopic("npc"), env = tmp() + "/world.env"; // as the file says: the topic is in a file, not an argument
  writeFileSync(env, `SKWER_WORLD=${srv.host}/${topic}\n`, { mode: 0o600 });
  const args = ["--env-file=" + env, root + "examples/npc.mjs"];
  assert.ok(!args.join(" ").includes(topic));
  const go = () => { const p = spawn("node", args); p.out = ""; p.stdout.on("data", (d) => (p.out += d)); return p; };
  const ps = [go(), go()], w = join(`${srv.host}/${topic}`);
  await until(() => w.get("npc/dog")?.owner, "dog"); await sleep(400);
  const i = ps.findIndex((p) => p.out); assert.equal(ps.filter((p) => p.out).length, 1);
  ps[i].kill("SIGKILL");
  await until(() => ps[1 - i].out, "take over"); const at = w.get("npc/dog").value.a;
  await until(() => w.get("npc/dog").value.a > at, "walks on");
  ps[1 - i].kill(); w.leave();
});

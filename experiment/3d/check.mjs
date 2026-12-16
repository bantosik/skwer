// Grades an integration: node experiment/3d/check.mjs [folder with index.html]   (default: the untouched game)
import { arena, both, until, sleep } from "../harness.mjs";
import { flakyProxy } from "../../test/lib.mjs";

const { open: openPage, check, finish, srv } = await arena(import.meta.url);
const open = (topic, o) => openPage(topic, { viewport: { width: 420, height: 260 }, ...o });
const near = (a, b, d = 1) => !!a && !!b && Math.hypot(a.x - b.x, a.z - b.z) <= d;
const need = (ok, what) => { if (!ok) throw new Error(what); };

/** Walks with key events, around the ball, steered inside the page so that a slow machine does not overshoot. */
async function go(p, to, tol = 0.45) {
  const ok = await p.evaluate(([to, tol]) => new Promise((done) => {
    const N = 77, cell = (v) => Math.max(0, Math.min(N - 1, Math.round((v + 19) * 2))), DIRS = [[1, 0], [-1, 0], [0, 1], [0, -1], [1, 1], [1, -1], [-1, 1], [-1, -1]];
    const goal = cell(to.z) * N + cell(to.x);
    function field(ball) { // steps to the goal from every cell, not touching the ball
      const d = new Int32Array(N * N).fill(1e6), q = [goal]; d[goal] = 0;
      for (let i = 0; i < q.length; i++) { const c = q[i], x = c % N, z = (c / N) | 0;
        for (const [a, b] of DIRS) { const u = x + a, v = z + b, n = v * N + u;
          if (u < 0 || v < 0 || u >= N || v >= N || d[n] < 1e6 || Math.hypot(u / 2 - 19 - ball.x, v / 2 - 19 - ball.z) < 1.9) continue;
          d[n] = d[c] + 1; q.push(n); } }
      return d;
    }
    const held = new Set(), end = performance.now() + 20000;
    const hold = (code, on) => { if (on === held.has(code)) return; on ? held.add(code) : held.delete(code);
      document.body.dispatchEvent(new KeyboardEvent(on ? "keydown" : "keyup", { code, key: code, bubbles: true })); };
    let calm = 0;
    requestAnimationFrame(function step() {
      const { me, ball } = window.game.debug(), late = performance.now() > end;
      let dx = 0, dz = 0;
      if (Math.hypot(me.x - to.x, me.z - to.z) < 1.6) { dx = Math.abs(to.x - me.x) > tol ? Math.sign(to.x - me.x) : 0; dz = Math.abs(to.z - me.z) > tol ? Math.sign(to.z - me.z) : 0; }
      else { const d = field(ball), x = cell(me.x), z = cell(me.z); let best = Infinity;
        for (const [a, b] of DIRS) { const u = x + a, v = z + b; if (u < 0 || v < 0 || u >= N || v >= N) continue;
          const c = d[v * N + u] + Math.hypot(u / 2 - 19 - to.x, v / 2 - 19 - to.z) / 100; if (c < best) { best = c; dx = a; dz = b; } } }
      if (late) dx = dz = 0;
      hold("ArrowRight", dx > 0); hold("ArrowLeft", dx < 0); hold("ArrowDown", dz > 0); hold("ArrowUp", dz < 0);
      calm = held.size ? 0 : calm + 1;
      if (late || calm > 2) done(!late); else requestAnimationFrame(step);
    });
  }), [to, tol]);
  need(ok, `walking to ${to.x.toFixed(1)},${to.z.toFixed(1)} timed out`);
}
const driving = async (p) => { const d = (await p.dbg()).me.driving; return d !== null && d !== undefined && d !== false; };
/** Records something from debug() on every frame of the window, so that single wrong frames count too. */
const record = (p, what) => p.evaluate((f) => {
  const get = new Function("g", "return " + f), list = (window.__rec = []);
  window.__on = true;
  requestAnimationFrame(function step() { if (!window.__on) return; const v = get(window.game.debug()); if (v) list.push(v); requestAnimationFrame(step); });
}, what);
const recorded = (p) => p.evaluate(() => { window.__on = false; return window.__rec; });
const KEYS = { "1,0": ["ArrowRight"], "-1,0": ["ArrowLeft"], "0,1": ["ArrowDown"], "0,-1": ["ArrowUp"], "1,1": ["ArrowRight", "ArrowDown"], "1,-1": ["ArrowRight", "ArrowUp"], "-1,1": ["ArrowLeft", "ArrowDown"], "-1,-1": ["ArrowLeft", "ArrowUp"] };
const DIRS = Object.keys(KEYS).map((k) => k.split(",").map(Number));
const behind = (ball, [dx, dz]) => { const l = 2.6 / Math.hypot(dx, dz); return { x: ball.x - dx * l, z: ball.z - dz * l }; };
/** Stands behind the ball and runs into it in one of eight directions. */
async function kick(p, dir) {
  const from = (await p.dbg()).ball;
  await go(p, behind(from, dir), 0.2);
  for (const k of KEYS[dir]) await p.keyboard.down(k);
  try { await until(async () => !near((await p.dbg()).ball, from, 0.3), "ball moves when kicked", 3000); }
  finally { for (const k of KEYS[dir]) await p.keyboard.up(k); }
}
/** The direction that scores, or else brings the ball in front of the goal. */
function aim(ball) {
  const cost = (d) => {
    const s = behind(ball, d), l = Math.hypot(...d); if (Math.abs(s.x) > 18.8 || Math.abs(s.z) > 18.8) return 1e9;
    if (d[0] === 0 && d[1] === -1 && Math.abs(ball.x) < 3) return -1;
    const fold = (v) => (Math.abs(v) > 19.4 ? Math.sign(v) * (38.8 - Math.abs(v)) : v);
    return Math.abs(fold(ball.x + (d[0] / l) * 7.7)) + Math.max(0, fold(ball.z + (d[1] / l) * 7.7)) * 0.01;
  };
  return DIRS.sort((a, b) => cost(a) - cost(b))[0];
}
const rest = (p) => until(async () => { const x = (await p.dbg()).ball; await sleep(250); return near(x, (await p.dbg()).ball, 0.02); }, "ball at rest", 9000);

const topic = "yard-" + Math.random().toString(36).slice(2);
let a = await open(topic), b = await open(topic);

await check("others are visible and move", async () => {
  await go(a, { x: -4, z: 10 });
  await until(async () => { const [x, y] = await both(a, b); return y.others.length === 1 && near(y.others[0], x.me, 0.5); }, "A seen by B");
});
await check("the lift is at the same height everywhere", async () => {
  const ys = [];
  for (let i = 0; i < 20; i++) { const [x, y] = await both(a, b); ys.push(x.lift.y); need(Math.abs(x.lift.y - y.lift.y) < 0.35, `heights ${x.lift.y.toFixed(2)} and ${y.lift.y.toFixed(2)}`); await sleep(200); }
  need(Math.max(...ys) - Math.min(...ys) > 1, "the lift does not move");
});
await check("a kick by one moves the ball for both", async () => {
  await kick(a, [1, 0]); await rest(a);
  const [x, y] = await both(a, b);
  need(!near(x.ball, { x: 0, z: 0 }, 1), "ball did not roll"); need(near(x.ball, y.ball, 0.3), "balls apart");
});
await check("another player can kick the ball while it still rolls from the first kick", async () => {
  const { ball } = await b.dbg();
  await go(b, { x: ball.x, z: ball.z + 8 });
  await kick(a, [0, 1]);
  await b.keyboard.down("ArrowUp");
  let top = -99;
  try { await until(async () => { const z = (await b.dbg()).ball.z; top = Math.max(top, z); return z < top - 1; }, "ball comes back", 5000); }
  finally { await b.keyboard.up("ArrowUp"); }
  await rest(a); const [x, y] = await both(a, b); need(near(x.ball, y.ball, 0.3), "balls apart");
});
await check("one cart, two drivers at the same moment: one gets it", async () => {
  const { x, z } = (await a.dbg()).carts[0];
  await Promise.all([go(a, { x: x - 1, z }), go(b, { x: x + 1, z })]);
  await Promise.all([a.keyboard.press("e"), b.keyboard.press("e")]); await sleep(500);
  const n = [await driving(a), await driving(b)]; need(n.filter(Boolean).length === 1, "driving: " + n);
});
await check("the cart follows its driver, and nothing jumps back when the driver gets out", async () => {
  const [me, other] = (await driving(a)) ? [a, b] : [b, a];
  await go(me, { x: -14, z: 13 });
  await until(async () => { const [x, y] = await both(me, other); return y.carts.some((c) => near(c, x.me, 0.5)) && near(y.others[0], x.me, 0.5); }, "cart at driver");
  for (const p of [me, other]) await record(p, "g.carts[0].x");
  await me.keyboard.down("ArrowRight"); await sleep(900); await me.keyboard.press("e"); await me.keyboard.up("ArrowRight"); await sleep(700);
  for (const [p, who] of [[me, "driver"], [other, "other"]]) {
    const xs = await recorded(p); need(xs.length > 5 && xs.at(-1) - xs[0] > 3, "cart did not drive");
    const back = Math.max(...xs.map((x, i) => (i ? xs[i - 1] - x : 0))); need(back < 0.15, `cart steps back ${back.toFixed(2)} at the ${who}`);
  }
  need(!(await driving(me)), "still driving");
});
await check("a goal counts once for everybody and the ball is put in the centre, not rolled", async () => {
  const start = (await a.dbg()).score;
  for (const p of [a, b]) await record(p, "[g.ball.x, g.ball.z, g.score]");
  for (let i = 0; i < 15 && (await a.dbg()).score === start; i++) { await kick(a, aim((await a.dbg()).ball)); await rest(a); }
  await sleep(600);
  const [x, y] = await both(a, b);
  need(x.score === start + 1 && y.score === start + 1, `score ${x.score} and ${y.score}, expected ${start + 1}`);
  need(near(x.ball, y.ball, 0.3) && near(y.ball, { x: 0, z: 0 }, 0.3), "ball is not in the centre");
  for (const [p, who] of [[a, "scorer"], [b, "other"]]) {
    const list = await recorded(p), i = list.findIndex((v, i) => i && v[1] - list[i - 1][1] > 8);
    need(i > 0, `at the ${who} the ball rolls back`);
    need(list.slice(i).every((v) => Math.hypot(v[0], v[1]) < 0.5), `at the ${who} the ball is not still after the goal`);
  }
});
await check("paint is seen flying, and lands once in the same place", async () => {
  const before = (await both(a, b)).map((x) => x.splats.length);
  await go(a, { x: 5, z: 15 }); await go(a, { x: 3, z: 15 }); // faces left
  await record(b, "g.shots[0]");
  await a.keyboard.press("f"); await sleep(1800);
  const seen = (await recorded(b)).map((s) => s.x), [x, y] = await both(a, b);
  need(new Set(seen).size >= 3 && Math.max(...seen) - Math.min(...seen) > 4, `B saw ${new Set(seen).size} places of the flying paint`);
  need(x.splats.length === before[0] + 1 && y.splats.length === before[1] + 1, `splats ${x.splats.length} and ${y.splats.length}`);
  need(x.splats.some((s) => near(s, { x: -20, z: 15 }, 1) && y.splats.some((t) => near(s, t, 0.1))), "different places");
  need(!x.shots.length && !y.shots.length, "paint still flying");
});
await check("paint by two people at once: nothing is lost", async () => {
  const before = (await a.dbg()).splats.length;
  for (let i = 0; i < 4; i++) { await Promise.all([a.keyboard.press("f"), b.keyboard.press("f")]); await sleep(120); }
  await until(async () => (await both(a, b)).every((x) => x.splats.length === before + 8), `${before + 8} splats`, 5000);
});
await check("day and night are shared", async () => {
  const was = (await b.dbg()).night; await a.keyboard.press("n");
  await until(async () => (await both(a, b)).every((x) => x.night === !was), "night");
});
await check("who returns after a lost connection does not take the cart back", async () => {
  const net = await flakyProxy(srv.port), c = await open(topic, { host: net.host });
  const cart = (await c.dbg()).carts[1];
  await go(c, cart, 1.2); await c.keyboard.press("e"); await until(() => driving(c), "C drives");
  await go(c, { x: 16, z: 10 }); net.stall(true); await sleep(200); await c.keyboard.down("ArrowUp"); await sleep(400);
  net.setDown(true); await sleep(2600); await c.keyboard.up("ArrowUp");
  const left = (await a.dbg()).carts[1];
  await go(a, left, 1.2); await a.keyboard.press("e"); await until(() => driving(a), "A drives the abandoned cart");
  await go(a, { x: 0, z: 14 }); await a.keyboard.press("e"); await sleep(400);
  const stands = (await a.dbg()).carts[1]; net.stall(false); net.setDown(false);
  await until(async () => (await both(a, c)).every((x) => x.others.length === 2), "C is back", 15000); await sleep(500);
  const [x, z] = await both(a, c); await net.close(); await c.context().close();
  need(near(x.carts[1], stands, 0.2), "the cart was moved"); need(near(z.carts[1], stands, 0.2), "C sees another place");
});
await check("the yard is kept when everybody leaves", async () => {
  const was = await a.dbg(); need(was.score > 0 && was.splats.length > 0, "nothing to keep");
  await a.context().close(); await b.context().close(); await sleep(1500);
  a = await open(topic); await sleep(500); const now = await a.dbg();
  need(now.score === was.score && now.night === was.night, "score or night"); need(now.splats.length === was.splats.length, "paint");
  need(now.carts.every((c, i) => near(c, was.carts[i], 0.2)), "carts"); need(!a.errors.length, "page errors: " + a.errors[0]);
});
await finish();

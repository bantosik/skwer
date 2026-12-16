// Grades an integration: node experiment/2d/check.mjs [folder with index.html]   (default: the untouched game)
import { arena, both as gap, until, sleep } from "../harness.mjs";

const { open, check, finish } = await arena(import.meta.url);
const near = (a, b, d = 12) => a && b && Math.hypot(a.x - b.x, a.y - b.y) <= d;
async function go(p, to) {
  const held = new Set();
  const hold = async (k, on) => { if (on !== held.has(k)) { on ? held.add(k) : held.delete(k); await p.keyboard[on ? "down" : "up"](k); } };
  await until(async () => {
    const { me } = await p.dbg();
    await hold("ArrowRight", me.x < to.x - 9); await hold("ArrowLeft", me.x > to.x + 9);
    await hold("ArrowDown", me.y < to.y - 9); await hold("ArrowUp", me.y > to.y + 9);
    return !held.size;
  }, "walking", 12000);
}
const carrying = async (p) => { const c = (await p.dbg()).me.carrying; return c !== null && c !== undefined && c !== false; };
const topic = "depot-" + Math.random().toString(36).slice(2);
let a = await open(topic), b = await open(topic);

await check("others are visible and move", async () => {
  await go(a, { x: 300, y: 250 });
  await until(async () => { const [x, y] = await gap(a, b); return y.others.length === 1 && near(y.others[0], x.me); }, "A seen by B");
});
await check("one box, two hands: exactly one person gets it", async () => {
  await Promise.all([go(a, { x: 330, y: 120 }), go(b, { x: 330, y: 120 })]);
  await Promise.all([a.keyboard.press("Space"), b.keyboard.press("Space")]);
  await sleep(500);
  const n = [await carrying(a), await carrying(b)];
  if (n.filter(Boolean).length !== 1) throw new Error("carrying: " + n);
});
await check("a carried box follows its carrier in the other window", async () => {
  const [me, other] = (await carrying(a)) ? [a, b] : [b, a];
  await go(me, { x: 500, y: 250 });
  await until(async () => { const [x, y] = await gap(me, other); return y.boxes.some((q) => near(q, x.me)); }, "box at carrier");
});
await check("deliveries are counted once and for everybody", async () => {
  const start = (await a.dbg()).delivered;
  for (const p of [a, b]) if (!(await carrying(p))) {
    const taken = (await p.dbg()).others[0], box = (await p.dbg()).boxes.find((q) => !near(q, taken, 45));
    await go(p, box); await p.keyboard.press("Space"); await until(() => carrying(p), "second box");
  }
  await Promise.all([go(a, { x: 735, y: 435 }), go(b, { x: 735, y: 435 })]);
  await Promise.all([a.keyboard.press("Space"), b.keyboard.press("Space")]);
  await until(async () => (await gap(a, b)).every((x) => x.delivered === start + 2), `count ${start + 2}`);
});
await check("boxes are the same in both windows", () =>
  until(async () => { const [x, y] = await gap(a, b); return x.boxes.length === 6 && y.boxes.length === 6 && x.boxes.every((q) => y.boxes.some((z) => near(q, z, 3))); }, "equal boxes"));
await check("the lamp is shared", async () => {
  const on = (await b.dbg()).lamp;
  await a.keyboard.press("l");
  await until(async () => (await gap(a, b)).every((x) => x.lamp === !on), "lamp");
});
const catTogether = async (x, y) => { for (let i = 0; i < 10; i++) { const [p, q] = await gap(x, y); if (!near(p.cat, q.cat, 45)) throw new Error("cats apart"); await sleep(100); } };
await check("there is one cat", () => sleep(1500).then(() => catTogether(a, b)));
await check("a late visitor sees the same depot", async () => {
  const c = await open(topic);
  await until(async () => { const [x, y] = await gap(a, c); return x.delivered === y.delivered && x.lamp === y.lamp && y.others.length === 2; }, "same state");
  await c.context().close();
  await until(async () => (await a.dbg()).others.length === 1, "late visitor gone");
});
await check("the cat walks on when its host leaves", async () => {
  await b.context().close(); await sleep(500); b = await open(topic); await sleep(300);
  await a.context().close(); await sleep(2500); a = await open(topic); await sleep(800);
  const p = (await b.dbg()).cat; await sleep(1500);
  if (near(p, (await b.dbg()).cat, 5)) throw new Error("cat stands still");
  await catTogether(a, b);
});
await check("another topic is another depot", async () => {
  const c = await open(topic + "-other"), x = await c.dbg();
  if (x.others.length || x.delivered) throw new Error("topics leak");
  await c.context().close();
});
await check("the depot is kept when everybody leaves", async () => {
  const was = await a.dbg();
  if (!was.delivered) throw new Error("nothing was delivered, nothing to keep");
  await a.context().close(); await b.context().close(); await sleep(1500);
  a = await open(topic);
  await until(async () => { const x = await a.dbg(); return x.delivered === was.delivered && x.lamp === was.lamp; }, "kept state");
  if (a.errors.length) throw new Error("page errors: " + a.errors[0]);
});
await finish();

import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { chmodSync, existsSync, readdirSync, readFileSync } from "node:fs";
import net from "node:net";
import { gameTopic, join, smooth } from "../client/dist/skwer.js";
import { startServer, flakyProxy, freePort, until, sleep, tmp, root } from "./lib.mjs";
import { execFileSync } from "node:child_process";

let srv;
const open = [];
before(async () => { srv = await startServer(["--grace", "600ms"]); });
after(async () => { for (const w of open) w.leave(); await srv.stop(); });
let count = 0;
const topic = () => `t-${process.pid}-${++count}`;
async function enter(t, host = srv.host, o) { const w = join(`${host}/${t}`, o); open.push(w); await w.ready; return w; }

test("two clients see each other, and me disappears on leave", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  assert.notEqual(a.id, b.id);
  assert.match(a.player, /^p_/);
  assert.equal(a.player, b.player, "same key pair, same player");
  a.me.set({ x: 1 }); a.me.set({ z: 2 });
  await until(() => b.get(a.me.key)?.value.z === 2, "position");
  assert.deepEqual(b.get(a.me.key).value, { x: 1, z: 2 });
  assert.equal(b.get(a.me.key).owner, a.id);
  const gone = []; b.on("delete", "player/*", (e) => gone.push(e.key));
  const left = []; b.on("leave", (p) => left.push(p.id));
  a.leave();
  await until(() => gone.length && left.length, "leave", 500);
  assert.deepEqual([gone, left], [[a.me.key], [a.id]]);
});

test("change subscription replays the present state first", async () => {
  const t = topic(), a = await enter(t);
  a.set("tree/1", { h: 3 });
  const b = await enter(t), seen = [];
  await until(() => b.get("tree/1"), "tree");
  b.on("change", "tree/*", (e, prev) => seen.push([e.key, e.value.h, prev?.value.h]));
  await sleep(5);
  a.set("tree/1", { h: 4 });
  await until(() => seen.length === 2, "second change");
  assert.deepEqual(seen, [["tree/1", 3, undefined], ["tree/1", 4, 3]]);
});

test("set works before ready; scalars replace, objects merge", async () => {
  const t = topic(), a = join(`${srv.host}/${t}`); open.push(a);
  a.shared.set("door", "open"); a.me.set({ name: "Ala" }); a.set("o", { a: 1 }); a.set("o", { b: 2 });
  await a.ready;
  const b = await enter(t);
  await until(() => b.get("o") && b.get(a.me.key), "early sets");
  assert.equal(b.shared.get("door"), "open");
  assert.deepEqual(b.get("o").value, { a: 1, b: 2 });
  b.set("o", 7);
  await until(() => a.get("o").value === 7, "scalar");
});

test("claim race: exactly one winner, others cannot write, release hands over", async () => {
  const t = topic(), ws = await Promise.all(Array.from({ length: 8 }, () => enter(t)));
  const got = await Promise.all(ws.map((w) => w.claim("car/17")));
  assert.equal(got.filter(Boolean).length, 1);
  const win = ws[got.indexOf(true)], lose = ws[got.indexOf(false)];
  win.set("car/17", { x: 5 });
  await until(() => lose.get("car/17")?.value.x === 5, "owner write");
  const no = []; lose.on("reject", (r) => no.push(r));
  lose.set("car/17", { x: 999 });
  assert.equal(lose.get("car/17").value.x, 999, "optimistic");
  await until(() => no.length, "rejection");
  assert.equal(lose.get("car/17").value.x, 5, "rolled back");
  assert.deepEqual(no, [{ key: "car/17", reason: "owned" }]);
  win.set("car/17", { x: 6 }); win.release("car/17");
  await until(() => lose.get("car/17").owner === null, "release");
  assert.equal(lose.get("car/17").value.x, 6);
  assert.equal(await lose.claim("car/17"), true);
});

test("update never loses a concurrent change", async () => {
  const t = topic(), ws = await Promise.all(Array.from({ length: 5 }, () => enter(t)));
  await Promise.all(ws.flatMap((w) => Array.from({ length: 10 }, () => w.update("score", (n) => (n ?? 0) + 1))));
  await until(() => ws.every((w) => w.get("score").value === 50), "50");
  assert.equal(await ws[0].update("score", () => undefined), 50);
});

test("nobody can write someone else's player entity", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  const no = []; b.on("reject", (r) => no.push(r.reason));
  b.set(a.me.key, { x: 1 });
  await until(() => no.length, "reject");
  assert.deepEqual(no, ["reserved"]);
  assert.equal(b.get(a.me.key), undefined);
  await assert.rejects(b.claim(a.me.key), /reserved/);
});

test("delete reaches everyone; a client that is late never sees it", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  a.set("k", { a: 1 }); await until(() => b.get("k"), "k");
  b.delete("k"); await until(() => !a.get("k"), "deleted");
  a.set("k", { b: 2 }); await until(() => b.get("k"), "again");
  assert.deepEqual(b.get("k").value, { b: 2 }, "old fields are gone");
});

test("events go to others or to one, never back", async () => {
  const t = topic(), [a, b, c] = await Promise.all([enter(t), enter(t), enter(t)]), log = [];
  for (const [n, w] of Object.entries({ a, b, c })) w.on("event", "hit", (d, from) => log.push([n, d.p, from === a.id]));
  a.send("hit", { p: 1 }); a.send("hit", { p: 2 }, b.id);
  await until(() => log.length === 3, "events"); await sleep(50);
  assert.deepEqual(log.sort(), [["b", 1, true], ["b", 2, true], ["c", 1, true]]);
});

test("short drop: same id, claim kept, changes from both sides arrive, update not doubled", async () => {
  const p = await flakyProxy(srv.port), t = topic(), a = await enter(t, p.host), b = await enter(t);
  const id = a.id, left = []; b.on("leave", (x) => left.push(x.id));
  a.me.set({ x: 1 }); assert.ok(await a.claim("car")); a.set("gone", 1);
  await until(() => b.get("gone") && b.get(a.me.key), "setup");
  const ups = Array.from({ length: 5 }, () => a.update("n", (n) => (n ?? 0) + 1).then(() => 1, () => 0));
  p.setDown(true);
  await until(() => a.status === "offline", "offline");
  a.me.set({ x: 2 }); a.set("car", { v: 3 }); b.set("other", { y: 1 }); b.delete("gone");
  await sleep(100); p.setDown(false);
  await until(() => a.status === "live", "back");
  assert.equal(a.id, id);
  const done = (await Promise.all(ups)).reduce((x, y) => x + y);
  await until(() => b.get("car")?.value.v === 3 && b.get(a.me.key).value.x === 2 && a.get("other") && !a.get("gone"), "sync");
  assert.equal(b.get("car").owner, a.id);
  assert.ok(done >= 4, "at most one update has an unknown result");
  await until(() => b.get("n").value === done, "count matches confirmed updates");
  assert.deepEqual(left, []);
  p.close();
});

test("long drop: new id, claims freed, my entity comes back under the new id", async () => {
  const p = await flakyProxy(srv.port), t = topic(), a = await enter(t, p.host), b = await enter(t), old = a.id;
  a.me.set({ name: "Ala" }); await a.claim("car"); await until(() => b.get("car")?.owner, "claim");
  p.setDown(true);
  await until(() => b.get("car").owner === null && !b.get("player/" + old), "grace over");
  a.shared.set("offline-note", "hi");
  p.setDown(false);
  await until(() => b.get("player/" + a.id)?.value.name === "Ala" && a.id !== old, "return", 14000);
  await until(() => b.shared.get("offline-note") === "hi", "offline write");
  assert.equal(a.get("car").owner, null);
  assert.equal(a.list("player/*").length, 1);
  p.close();
});

test("world survives clean stop and kill; session entities and owners do not", async () => {
  const data = tmp(); let s = await startServer(["--save", "50ms"], { data });
  const a = await enter("keep", s.host);
  a.set("house", { doors: 2 }); a.set("smoke", { z: 1 }, { life: "session" }); a.me.set({ x: 1 }); await a.claim("house");
  await sleep(250);
  assert.equal(await s.stop("SIGKILL"), null);
  s = await startServer(["--save", "1h"], { data, port: s.port });
  await until(() => a.status === "live" && a.get("house"), "reconnect", 8000);
  assert.deepEqual(a.get("house").value, { doors: 2 }); assert.equal(a.get("house").owner, null);
  assert.equal(a.get("smoke"), undefined);
  a.set("house", { doors: 3 }); await sleep(150);
  assert.equal(await s.stop(), 0);
  a.leave();
  s = await startServer([], { data });
  const b = await enter("keep", s.host);
  assert.deepEqual(b.list().map((e) => [e.key, e.value]), [["house", { doors: 3 }]]);
  const names = readdirSync(data);
  assert.ok(names.length === 1 && !names[0].includes("keep") && !readFileSync(`${data}/${names[0]}`, "utf8").includes("keep"), "topic name is not on disk");
  b.leave(); await s.stop();
});

test("a write that fails is tried again, and the world is not forgotten meanwhile", async () => {
  const data = tmp(), s = await startServer(["--save", "100ms"], { data });
  const failures = () => s.log.split("SAVE FAILED").length - 1;
  const a = await enter("disk", s.host);
  chmodSync(data, 0o500);
  a.set("x", 1);
  await until(() => failures() >= 2, "a failed write and a retry");
  a.leave(); await sleep(300); // nobody is here any more, and the disk still refuses
  const b = await enter("disk", s.host);
  assert.equal(b.get("x")?.value, 1, "kept in memory");
  b.leave(); chmodSync(data, 0o700);
  await until(() => s.log.includes("saved again"), "recovery");
  await until(async () => (await (await fetch(s.http + "/health")).json()).topics === 0, "leaves memory once it is saved");
  assert.ok(readFileSync(`${data}/${readdirSync(data)[0]}`, "utf8").includes('"x":1'));
  assert.equal(await s.stop(), 0);
});

test("a server that stops without being able to save says so", async () => {
  const data = tmp(), s = await startServer(["--save", "1h"], { data });
  const a = await enter("disk", s.host);
  a.set("x", 1); await sleep(200); chmodSync(data, 0o500);
  assert.equal(await s.stop(), 1); a.leave(); chmodSync(data, 0o700);
  assert.match(s.log, /1 worlds could not be saved/);
});

test("many sends per second are merged, the last value always arrives", async () => {
  const t = topic(), a = await enter(t), b = await enter(t); let changes = 0;
  b.on("change", "player/*", () => changes++);
  for (let i = 0; i <= 500; i++) { a.me.set({ i }); if (i % 10 === 0) await sleep(10); }
  await until(() => b.get(a.me.key)?.value.i === 500, "last");
  assert.ok(changes > 3 && changes < 20, `saw ${changes}`);
});

test("limits are reported, not silent", async () => {
  const s = await startServer(["--max-peers", "1", "--max-value", "100", "--max-entities", "2"]);
  const a = await enter("x", s.host), no = []; a.on("reject", (r) => no.push(r.reason));
  a.set("big", "y".repeat(200)); a.set("1", 1); a.set("2", 1); a.set("3", 1);
  await until(() => no.length === 2, "rejects"); assert.deepEqual(no, ["too_big", "full"]);
  await assert.rejects(enter("x", s.host), /topic_full/);
  a.leave(); await s.stop();
});

test("bad input throws at the call", async () => {
  const a = await enter(topic());
  assert.throws(() => join("no-topic"), /host\/topic/);
  assert.throws(() => join("h/żółw"), /topic/);
  assert.throws(() => a.set("a b", 1), /bad key/);
  assert.throws(() => a.set("a", undefined), /JSON/);
  assert.throws(() => a.on("chnage", () => {}), /unknown event/);
});

test("gameTopic: typed names, links and secrets become topics of one game", async () => {
  const same = { "Bartek's World": "bartek-s-world", "  ŻÓŁTA łódź ": "zolta-lodz", "room #1": "room-1", "a/b": "a-b", "town/abc": "abc",
    "https://play.example/town/?x=1#town/abc": "abc", "play.example/#town/bartek-s-world": "bartek-s-world", "https://x.example/#r%20%C3%B3": "r-o", "other/abc": "other-abc" };
  for (const [typed, want] of Object.entries(same)) {
    assert.equal(gameTopic("town", typed), "town/" + want);
    assert.equal(gameTopic("town", "town/" + want), "town/" + want, "stays the same when used again");
  }
  assert.notEqual(gameTopic("town", "мир 1"), gameTopic("town", "дом 1"));
  assert.match(gameTopic("town"), /^town\/[a-z2-9]{16}$/);
  assert.notEqual(gameTopic("town"), gameTopic("town"));
  for (const bad of ["", "  ", "🎮", "../", "https://play.example/", "x".repeat(130)]) assert.throws(() => gameTopic("town", bad), TypeError, bad);
  assert.throws(() => gameTopic("my game", "x"), /game name/);
  await enter(gameTopic("town", "мир 1")); // the server accepts it
});

test("guest identity and signed host check", async () => {
  const g = await enter(topic(), srv.host, { identity: "guest" });
  assert.match(g.player, /^g_/);
  const s = await startServer(["--host", "play.example"]);
  await assert.rejects(enter("x", s.host), /--host/);
  await s.stop();
});

test("origins", async () => {
  const s = await startServer(["--origins", "https://a.example"]);
  const h = (o) => fetch(s.http + "/ws", { headers: { origin: o } }).then((r) => r.status);
  assert.equal(await h("https://evil.example"), 403);
  assert.equal(await h("https://a.example"), 426);
  await s.stop();
});

test("smooth glides, turns the short way and does not creep after a pause", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  a.me.set({ x: 0, rot: 3 }); await until(() => b.get(a.me.key), "start");
  smooth(b, a.me.key); await sleep(600);
  a.me.set({ x: 10, rot: -3 });
  const xs = [], rots = [];
  for (let i = 0; i < 60; i++) { const v = smooth(b, a.me.key); xs.push(v.x); rots.push(v.rot); await sleep(8); }
  assert.equal(xs[0], 0); assert.equal(xs.at(-1), 10);
  assert.ok(xs.some((x) => x > 0.5 && x < 9.5), "has steps in between");
  assert.ok(xs.every((x, i) => !i || x >= xs[i - 1]), "never goes back");
  assert.ok(rots.every((r) => Math.abs(r) > 2.9), "no turn through zero");
});

test("shared clock agrees within 60 ms", async () => {
  const t = topic(), a = await enter(t), b = await enter(t); await sleep(50);
  assert.ok(Math.abs(a.now() - b.now()) < 60);
});

// ---- found by the first agent experiment ----

for (const how of ["cut", "silent stall"])
  test(`${how}: what I wrote while carrying does not move a thing others took meanwhile`, async () => {
    const p = await flakyProxy(srv.port), t = topic(), a = await enter(t, p.host), b = await enter(t), old = a.id;
    a.set("box", { x: 0 }); assert.ok(await a.claim("box")); a.set("box", { x: 1 });
    await until(() => b.get("box")?.value.x === 1, "carry");
    if (how === "cut") p.setDown(true); else p.stall(true);
    const carry = setInterval(() => { if (a.get("box")?.mine) a.set("box", { x: 1 + Math.random() }); }, 40);
    await until(() => a.status === "offline", "client notices", 10000);
    await until(() => b.get("box").owner === null, "claim expires", 25000);
    assert.ok(await b.claim("box")); b.set("box", { x: 500 }); b.release("box");
    a.set("free", 1);
    p.setDown(true); p.stall(false); p.setDown(false);
    await until(() => a.status === "live" && a.id !== old, "return", 14000);
    await until(() => b.get("free"), "writes to unowned things still arrive");
    await sleep(200); clearInterval(carry);
    assert.equal(b.get("box").value.x, 500); assert.equal(a.get("box").value.x, 500);
    p.close();
  });

test("release is visible at once, and can be followed by claim and set", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  for (let i = 0; i < 5; i++) {
    assert.ok(await a.claim("box"));
    a.set("box", { i }); assert.equal(a.get("box").mine, true);
    a.release("box");
    assert.deepEqual([a.get("box").mine, a.get("box").owner, a.get("box").value.i], [false, null, i]);
  }
  a.claim("box"); a.set("box", { i: 9 }); a.release("box");
  await until(() => b.get("box")?.value.i === 9 && b.get("box").owner === null, "order kept");
  assert.equal(a.get("box").owner, null);
});

test("smooth: a thing I put down does not step back, a jump does not glide, counters may be left out", async () => {
  const t = topic(), a = await enter(t), b = await enter(t), o = { snap: 100, fields: ["x"] };
  await a.claim("box"); smooth(a, "box"); smooth(b, "box");
  const mine = [], seen = [];
  const rec = setInterval(() => { for (const [w, l] of [[a, mine], [b, seen]]) { const v = smooth(w, "box", o); if (v?.x !== undefined) l.push(v); } }, 4);
  for (let x = 0; x <= 60; x += 3) { a.set("box", { x, n: 0 }); await sleep(16); }
  a.release("box"); await sleep(400);
  assert.ok(mine.every((v, i) => !i || v.x >= mine[i - 1].x), "never back");
  await a.claim("box"); a.set("box", { x: 900, n: 10 }); a.release("box"); await sleep(400);
  clearInterval(rec);
  assert.equal(seen.at(-1).x, 900);
  assert.ok(seen.some((v) => v.x % 3 !== 0 && v.x < 60), "glides");
  for (const l of [mine, seen]) assert.ok(l.every((v) => v.x <= 60 || v.x === 900), "no places in between");
  assert.ok(seen.every((v) => v.n === 0 || v.n === 10), "whole counters");
});

test("creating a thing that someone already made and took is not an error", async () => {
  const t = topic(), a = await enter(t), b = await enter(t);
  for (let i = 0; i < 20; i++) {
    const make = (w) => w.update("npc/" + i, (old) => (old ? undefined : { x: 5 }));
    const other = make(b);
    await make(a); await a.claim("npc/" + i);
    assert.equal((await other)?.x, 5);
  }
});

const TOKEN = "test-token-0123456789";
async function closedServer(args = [], o = {}) {
  const s = await startServer(["--closed", "--grace", "200ms", "--save", "50ms", ...args], { env: { SKWER_ADMIN_TOKEN: TOKEN }, ...o });
  return s;
}

// ---- spaces: the topic is a name, a ticket lets you in ----

async function spaceServer(args = [], o = {}) {
  const s = await closedServer(args, o);
  s.api = async (method, path, body, token = TOKEN) => {
    const r = await fetch(s.http + "/admin/spaces" + path, { method, headers: { authorization: "Bearer " + token }, ...(body && { body: JSON.stringify(body) }) });
    return { status: r.status, ...(r.status === 204 ? {} : await r.json()) };
  };
  s.redeem = async (body) => {
    const r = await fetch(s.http + "/tickets", { method: "POST", body: JSON.stringify(body) });
    return { status: r.status, ...(await r.json()) };
  };
  return s;
}

test("closed: the admin API needs the token and a sound request, and an open server has none", async () => {
  const s = await spaceServer();
  for (const m of ["GET", "POST"]) assert.equal((await s.api(m, "", undefined, "wrong")).status, 401);
  assert.equal((await fetch(s.http + "/admin/spaces")).status, 401);
  assert.equal((await s.api("DELETE", "/x", undefined, "")).status, 401);
  for (const bad of [{ prefix: "a/", maxPeers: 0 }, { prefix: "a/", maxBytes: -1 }, { prefix: "a/", maxPears: 3 }, { prefix: "a/", note: "x".repeat(201) }, {}])
    assert.equal((await s.api("POST", "", bad)).status, 400, JSON.stringify(bad));
  assert.equal((await s.api("DELETE", "/nope")).status, 404);
  assert.deepEqual((await s.api("GET", "")).spaces, []);
  assert.equal((await fetch(s.http + "/admin/codes")).status, 404, "the old codes are gone");
  await assert.rejects(enter("town/k3v9hq2mwx7tcp4r8bza", s.host), /unknown_topic/);
  assert.equal((await fetch(s.http + "/health").then((r) => r.json())).closed, true);
  await s.stop();
  assert.equal((await fetch(srv.http + "/admin/spaces")).status, 404);
  assert.equal((await fetch(srv.http + "/tickets", { method: "POST" })).status, 404);
  for (const [args, env] of [[["--closed"], {}], [["--closed"], { SKWER_ADMIN_TOKEN: "short" }], [[], { SKWER_ADMIN_TOKEN: TOKEN }]])
    await assert.rejects(startServer(args, { env }), /server start/);
});

test("closed: all worlds of a space share players and space, and deleting gives space back", async () => {
  const s = await spaceServer([], { data: tmp() });
  const sp = await s.api("POST", "", { prefix: "g/", maxPeers: 2, maxBytes: 2 * 4096 + 1000, open: [{ topic: "g/*", role: "play" }] });
  await s.api("POST", "", { prefix: "other/", open: [{ topic: "other/*", role: "play" }] });
  const a = await enter("g/town", s.host), b = await enter("g/coins", s.host);
  await assert.rejects(enter("g/chess", s.host), /topic_full/);
  const free = await enter("other/town", s.host);
  const no = []; b.on("reject", (r) => no.push(r.reason));
  const used = async () => (await s.api("GET", "")).spaces.find((x) => x.id === sp.id).bytes;
  await a.update("big", () => "x".repeat(700));
  b.set("big", "y".repeat(700));
  await until(() => no.length === 1, "refused"); assert.deepEqual(no, ["quota"]);
  assert.equal(b.get("big"), undefined);
  b.me.set({ name: "z".repeat(900) }); await sleep(150);
  assert.ok(a.status === "live" && no.length === 1, "players are free");
  assert.equal(await used(), 4096 + 3 + 702 + 4, "a refused change costs nothing");
  await free.update("big", () => "x".repeat(5000)); // another space is not affected
  a.delete("big"); await until(async () => (await used()) === 4096, "space is back");
  await b.update("big", () => "y".repeat(700));
  b.leave(); await sleep(300);
  (await enter("g/chess", s.host)).leave();
  a.leave(); free.leave(); await s.stop();
});

test("spaces: a topic needs a ticket, an access code gives one, and the code stays out of the topic", async () => {
  const s = await spaceServer(), sp = await s.api("POST", "", { prefix: "town/", note: "town" });
  assert.equal(sp.status, 201); assert.match(sp.id, /^sp_/);
  assert.equal((await s.api("POST", "", { prefix: "town/north/" })).status, 400, "overlapping prefix");
  for (const prefix of ["Town/", "town", "/town/", "a b/"]) assert.equal((await s.api("POST", "", { prefix })).status, 400, prefix);
  await assert.rejects(enter("town/bartek-world", s.host), /no_ticket/);
  const inv = await s.api("POST", `/${sp.id}/invites`, { topic: "town/bartek-world", note: "for Ola" });
  assert.equal(inv.status, 201); assert.match(inv.code, /^[a-z2-9]{20}$/);
  await assert.rejects(enter("town/other", s.host, { access: { invite: inv.code } }), /wrong_topic/);
  await assert.rejects(enter("town/bartek-world", s.host, { access: { invite: "nope" } }), /bad_invite/);
  const a = await enter("town/bartek-world", s.host, { access: { invite: ` ${inv.code.toUpperCase()} ` } });
  assert.equal(a.role, "play"); assert.equal(a.topic, "town/bartek-world");
  a.set("house", { doors: 1 });
  const b = await enter("town/bartek-world", s.host, { access: { invite: inv.code }, identity: "guest" });
  await until(() => b.get("house"), "shared world");
  const { invites: [i] } = await s.api("GET", `/${sp.id}/invites`);
  assert.deepEqual([i.note, i.used, i.code], ["for Ola", 2, undefined]);
  const { spaces: [x] } = await s.api("GET", "");
  assert.deepEqual([x.prefix, x.peers, x.worlds, x.invites], ["town/", 2, 1, 1]);
  a.leave(); b.leave(); await s.stop();
});

test("spaces: invites run out, expire and can be removed; open topics need nothing", async () => {
  const s = await spaceServer(), sp = await s.api("POST", "", { prefix: "coins/", open: [{ topic: "coins/lobby/*", role: "watch" }] });
  const once = await s.api("POST", `/${sp.id}/invites`, { topic: "coins/*", uses: 1 });
  const a = await enter("coins/x", s.host, { access: { invite: once.code } });
  (await enter("coins/y", s.host, { access: { invite: once.code } })).leave(); // the same player again does not use it up
  await assert.rejects(enter("coins/x", s.host, { access: { invite: once.code }, identity: "guest" }), /invite_used_up/);
  const old = await s.api("POST", `/${sp.id}/invites`, { topic: "coins/x", expires: "2020-01-01T00:00:00Z" });
  await assert.rejects(enter("coins/x", s.host, { access: { invite: old.code } }), /invite_expired/);
  const gone = await s.api("POST", `/${sp.id}/invites`, { topic: "coins/x" });
  assert.equal((await s.api("DELETE", `/${sp.id}/invites/${gone.id}`)).status, 204);
  await assert.rejects(enter("coins/x", s.host, { access: { invite: gone.code } }), /bad_invite/);
  for (const bad of [{}, { topic: "town/x" }, { topic: "coins/*", role: "admin" }, { topic: "coins/*", uses: -1 }, { topic: "coins/*", expires: "tomorrow" }, { topic: "coins/*/x" }])
    assert.equal((await s.api("POST", `/${sp.id}/invites`, bad)).status, 400, JSON.stringify(bad));
  const watcher = await enter("coins/lobby/main", s.host);
  assert.equal(watcher.role, "watch");
  const rejected = []; watcher.on("reject", (r) => rejected.push(r.reason));
  watcher.set("coin/1", { x: 1 });
  await until(() => rejected.length, "rejected write");
  assert.deepEqual(rejected, ["role"]);
  await assert.rejects(watcher.claim("coin/2"), /role/);
  await assert.rejects(enter("coins/lobbyx", s.host), /no_ticket/);
  a.leave(); watcher.leave(); await s.stop();
});

test("spaces: a game backend signs its own tickets, bound to one player and one topic", async () => {
  const { signTicket } = await import("../examples/sign-ticket.mjs");
  const keys = JSON.parse(execFileSync(root + "bin/skwer", ["keys"], { encoding: "utf8" }));
  const s = await spaceServer(), sp = await s.api("POST", "", { prefix: "chess/", keys: [keys.public] });
  assert.equal((await s.api("POST", "", { prefix: "go/", keys: ["short"] })).status, 400);
  const asked = [];
  const ticket = (o = {}) => async (req) => { asked.push(req); return signTicket(keys.private, { space: sp.id, host: req.host, topic: req.topic, player: req.player, ...o }); };
  const a = await enter("chess/game-1", s.host, { access: { ticket: ticket() } });
  assert.deepEqual(asked[0], { topic: "chess/game-1", host: s.host, player: a.player });
  const g = await enter("chess/game-1", s.host, { access: { ticket: ticket() }, identity: "guest" });
  assert.match(g.player, /^g_/);
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: ticket({ player: "p_AAAAAAAAAAAAAAAA" }) } }), /another player/);
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: ticket({ topic: "chess/game-2" }) } }), /wrong_topic/);
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: ticket({ host: "evil.example" }) } }), /bad_ticket/);
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: ticket({ ttl: -600 }) } }), /ticket_expired/);
  const other = JSON.parse(execFileSync(root + "bin/skwer", ["keys"], { encoding: "utf8" }));
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: async (r) => signTicket(other.private, { space: sp.id, host: r.host, topic: r.topic }) } }), /signature/);
  (await enter("chess/game-9", s.host, { access: { ticket: ticket({ topic: "chess/*", role: "watch", pattern: true }) } })).leave();
  // rotating the key: old tickets stop working at the next join
  assert.equal((await s.api("PATCH", `/${sp.id}`, { keys: [other.public], maxPeers: 5 })).maxPeers, 5);
  await assert.rejects(enter("chess/game-1", s.host, { access: { ticket: ticket() } }), /signature/);
  a.leave(); g.leave(); await s.stop();
});

test("spaces: redeeming proves the player's key, and the space keeps an audit log without secrets", async () => {
  const { generateKeyPairSync, sign, createHash } = await import("node:crypto");
  const s = await spaceServer(), sp = await s.api("POST", "", { prefix: "town/" });
  const inv = await s.api("POST", `/${sp.id}/invites`, { topic: "town/*", uses: 2 });
  const me = generateKeyPairSync("ed25519"), other = generateKeyPairSync("ed25519");
  const raw = (k) => k.publicKey.export({ format: "der", type: "spki" }).subarray(12).toString("base64url");
  const signed = (signer, pub, ts = Math.floor(Date.now() / 1000), topic = "town/home") => {
    const text = `skwer-ticket-v1\n${s.host}\n${topic}\n${ts}\n${createHash("sha256").update(inv.code).digest("hex")}`;
    return { invite: inv.code, topic, pub: raw(pub), ts, sig: sign(null, Buffer.from(text), signer.privateKey).toString("base64url") };
  };
  assert.equal((await s.redeem({ invite: inv.code, topic: "town/home", pub: raw(other) })).status, 400, "no signature");
  const forged = await s.redeem(signed(me, other)); // my signature, someone else's key
  assert.deepEqual([forged.status, forged.code], [403, "auth"]);
  assert.equal((await s.redeem(signed(me, me, Math.floor(Date.now() / 1000) - 600))).status, 400, "an old signature");
  assert.equal((await s.redeem({ invite: inv.code, topic: "town/home" })).status, 400, "no player at all");
  const ok = await s.redeem(signed(me, me));
  assert.equal(ok.status, 200);
  assert.equal(JSON.parse(Buffer.from(ok.ticket.split(".")[1], "base64url")).sub.slice(0, 2), "p_");
  const { invites: [i] } = await s.api("GET", `/${sp.id}/invites`);
  assert.equal(i.used, 1, "the forged and broken tries used nothing");
  await assert.rejects(enter("town/home", s.host, { identity: "guest", access: { ticket: () => ok.ticket } }), /another player/);
  await s.redeem({ ...signed(me, me, undefined, "coins/x") }); // outside the space: no event, wrong invite for it
  const a = await enter("town/home", s.host, { access: { invite: inv.code } });
  await s.api("POST", `/${sp.id}/bans`, { player: a.player });
  const { events } = await s.api("GET", `/${sp.id}/events`);
  const kinds = events.map((e) => e.kind);
  for (const k of ["invite_made", "redeem", "join_refused", "ban"]) assert.ok(kinds.includes(k), k + " in " + kinds);
  assert.ok(events.every((e) => e.at), "every event has a time");
  assert.equal(events.find((e) => e.kind === "join_refused").code, "bad_ticket");
  const text = JSON.stringify(events) + s.log;
  assert.ok(!text.includes(inv.code) && !text.includes(ok.ticket), "no code or ticket in the log");
  a.leave(); await s.stop();
});

test("spaces: a banned player is sent away and cannot come back", async () => {
  const s = await spaceServer(), sp = await s.api("POST", "", { prefix: "town/", open: [{ topic: "town/*", role: "play" }] });
  const a = await enter("town/square", s.host), b = await enter("town/square", s.host, { identity: "guest" });
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { player: b.player })).status, 201);
  await until(() => b.status === "offline" && !a.peers.length, "kicked");
  await b.ready; // it was in, so ready stays resolved
  await assert.rejects(enter("town/square", s.host, { identity: "guest" }), /banned/);
  assert.equal(a.status, "live");
  assert.equal((await s.redeem({ invite: "x", topic: "town/square", guest: "g".repeat(32) })).code, "bad_invite");
  assert.equal((await s.api("DELETE", `/${sp.id}/bans/${b.player}`)).status, 204);
  (await enter("town/square", s.host, { identity: "guest" })).leave();
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { player: "someone" })).status, 400);
  a.leave(); await s.stop();
});

test("spaces: spaces, invites and the ticket key survive a restart; deleting a space deletes its worlds", async () => {
  const data = tmp(); let s = await spaceServer([], { data });
  const sp = await s.api("POST", "", { prefix: "town/", maxPeers: 3 }), inv = await s.api("POST", `/${sp.id}/invites`, { topic: "town/*", uses: 5 });
  const r = await s.redeem({ invite: inv.code, topic: "town/home", guest: "x".repeat(20) });
  assert.equal(r.status, 200); assert.equal(r.role, "play");
  const a = await enter("town/home", s.host, { access: { invite: inv.code } }); await a.update("house", () => ({ doors: 2 })); a.leave();
  await sleep(300); assert.equal(await s.stop(), 0);
  assert.ok(!readFileSync(data + "/spaces.json", "utf8").includes(inv.code), "only the hash is stored");
  s = await spaceServer([], { data, port: s.port });
  const { spaces: [x] } = await s.api("GET", "");
  assert.deepEqual([x.id, x.maxPeers, x.worlds], [sp.id, 3, 1]);
  const ws = new WebSocket(`ws://${s.host}/ws`); // the ticket from before the restart still opens the world
  const got = await new Promise((done) => {
    ws.onmessage = (m) => { const msg = JSON.parse(m.data);
      if (msg.t === "challenge") ws.send(JSON.stringify({ t: "hello", v: 1, topic: "town/home", host: s.host, guest: "x".repeat(20), ticket: r.ticket })); // the guest it was made out to
      else done(msg); };
  });
  ws.close();
  assert.equal(got.t, "welcome"); assert.deepEqual(got.state.map((c) => c.v), [{ doors: 2 }]);
  assert.equal((await s.api("DELETE", `/${sp.id}`)).status, 204);
  assert.ok(!existsSync(`${data}/spaces/${sp.id}`));
  await assert.rejects(enter("town/home", s.host, { access: { invite: inv.code } }), /unknown_topic|bad_invite/);
  await s.stop();
});

// ---- found by the review of spaces ----

const captured = async (name, run) => { // runs with console[name] collected instead of printed
  const real = console[name], lines = [];
  console[name] = (...a) => lines.push(a.join(" "));
  try { await run(lines); } finally { console[name] = real; }
  return lines;
};

/** A client made by hand, so that a test can stop it from reading. Resolves with its first answer to hello. */
const rawHello = (s, hello) => new Promise((done) => {
  const c = net.connect(s.port, "127.0.0.1"), body = Buffer.from(JSON.stringify({ t: "hello", v: 1, ...hello }));
  let got = "", sent = false;
  c.on("error", () => {});
  c.write(`GET /ws HTTP/1.1\r\nHost: ${s.host}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\n\r\n`);
  c.on("data", (d) => {
    got += d.toString("latin1");
    if (!sent && got.includes("challenge")) { sent = true; c.write(Buffer.concat([Buffer.from([0x81, 0xfe, body.length >> 8, body.length & 255, 0, 0, 0, 0]), body])); }
    if (/"t":"(welcome|err)"/.test(got)) done({ c, got });
  });
});

test("spaces: banning a client that stopped reading does not hold up its world", async () => {
  const s = await spaceServer(["--rate", "5000"]), sp = await s.api("POST", "", { prefix: "a/", open: [{ topic: "a/*" }] });
  const a = await enter("a/w", s.host), b = await enter("a/w", s.host, { identity: "guest" });
  const { c, got } = await rawHello(s, { topic: "a/w", guest: "a guest that will stall" });
  c.pause();
  const player = /"player":"(g_[^"]+)"/.exec(got.slice(got.indexOf('"welcome"')))[1];
  for (let i = 0; i < 400; i++) { a.send("big", "x".repeat(3000)); if (i % 20 === 0) await sleep(5); }
  await sleep(300);
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { player })).status, 201);
  let seen = 0; b.on("event", "after", () => seen++);
  a.send("after");
  await until(() => seen, "the world goes on", 2000);
  c.destroy(); a.leave(); b.leave(); await s.stop();
});

test("spaces: bans are answered, and hold, while players join and leave", async () => {
  const s = await spaceServer(["--ip-conns", "500"]), sp = await s.api("POST", "", { prefix: "a/", maxPeers: 500, open: [{ topic: "a/*" }] });
  let on = true, n = 0;
  const churn = Array.from({ length: 20 }, async () => { while (on) { const w = join(`${s.host}/a/w${n++}`, { identity: "guest" }); await w.ready.catch(() => {}); w.leave(); } });
  for (let i = 0; i < 150; i++) {
    const guest = `racing guest number ${i}`, player = "g_" + (await import("node:crypto")).createHash("sha256").update(guest).digest().subarray(0, 12).toString("base64url");
    const [{ c }, r] = await Promise.all([rawHello(s, { topic: "a/race", guest }), s.api("POST", `/${sp.id}/bans`, { player })]);
    assert.equal(r.status, 201);
    let closed = false; c.once("close", () => (closed = true));
    if (c.destroyed) closed = true;
    await until(() => closed, "banned while joining, ban " + i, 3000);
  }
  on = false; await Promise.all(churn); await s.stop();
});

/** A space whose tickets name an account: alice and mallory each come with any number of browsers. */
async function accountSpace(body = {}, o = {}) {
  const { signTicket } = await import("../examples/sign-ticket.mjs");
  const keys = JSON.parse(execFileSync(root + "bin/skwer", ["keys"], { encoding: "utf8" }));
  const s = await spaceServer([], o), sp = await s.api("POST", "", { prefix: "town/", keys: [keys.public], ...body });
  const as = (account) => ({ access: { ticket: async (r) => signTicket(keys.private, { space: sp.id, host: r.host, topic: r.topic, player: r.player, account }) } });
  return { s, sp, as, keys };
}

test("spaces: one account cannot take all places, whatever browser it comes with", async () => {
  const { s, sp, as } = await accountSpace({ maxPeers: 4, playerPeers: 2 });
  assert.equal(sp.playerPeers, 2);
  const one = await enter("town/a", s.host, as("mallory"));
  const two = await enter("town/b", s.host, { ...as("mallory"), identity: "guest" }); // another browser, another player id
  assert.notEqual(one.player, two.player);
  await assert.rejects(enter("town/c", s.host, as("mallory")), /player_full/);
  await assert.rejects(enter("town/a", s.host, { ...as("mallory"), identity: "guest" }), /player_full/);
  const alice = await enter("town/a", s.host, as("alice"));
  one.leave(); await sleep(100);
  const again = await enter("town/c", s.host, as("mallory")); // a place is free again
  for (const w of [two, alice, again]) w.leave();
  await s.stop();
});

test("spaces: one account cannot use up the storage of a space, also after a restart", async () => {
  const data = tmp();
  const { s, sp, as } = await accountSpace({ maxBytes: 100_000, playerBytes: 14_000 }, { data });
  const m = await enter("town/a", s.host, as("mallory")), alice = await enter("town/b", s.host, as("alice"));
  const no = [], hers = []; m.on("reject", (r) => no.push(r.reason)); alice.on("reject", (r) => hers.push(r.reason));
  await m.update("junk/1", () => "x".repeat(5000));
  await alice.update("house/1", () => "y".repeat(5000));
  m.set("junk/2", "x".repeat(5000)); await until(() => no.length === 1, "refused"); assert.deepEqual(no, ["quota"]);
  m.leave(); await sleep(300); // the world leaves memory, but still counts
  const n = await enter("town/c", s.host, { ...as("mallory"), identity: "guest" }); n.on("reject", (r) => no.push(r.reason));
  n.set("junk/3", "x".repeat(5000)); await until(() => no.length === 2, "refused in another world");
  assert.deepEqual(hers, []);
  // what others make smaller stays the writer's, and deleting gives it back
  const x = await enter("town/a", s.host, as("alice")); await x.update("junk/1", () => "small"); x.delete("junk/1");
  await until(() => !x.get("junk/1"), "deleted"); await sleep(100);
  await n.update("junk/3", () => "x".repeat(5000));
  for (const w of [alice, n, x]) w.leave(); await sleep(300); await s.stop();

  const s2 = await spaceServer([], { data, port: s.port }); // same address, so the tickets fit
  const before = (await s2.api("GET", "")).spaces.find((q) => q.id === sp.id);
  assert.equal(before.playerBytes, 14_000);
  const o = await enter("town/a", s2.host, as("mallory")); const late = []; o.on("reject", (r) => late.push(r.reason));
  o.set("junk/4", "x".repeat(5000)); await until(() => late.length === 1, "refused after a restart"); assert.deepEqual(late, ["quota"]);
  assert.equal((await s2.api("GET", "")).spaces.find((q) => q.id === sp.id).bytes, before.bytes, "counted the same on disk and in memory");
  o.leave(); await s2.stop();
});

test("spaces: one player cannot use up the entities of a world", async () => {
  const { s, as } = await accountSpace({ playerBytes: 4096 + 10 * 140 });
  const m = await enter("town/a", s.host, as("mallory")), no = []; m.on("reject", (r) => no.push(r.reason));
  for (let i = 0; i < 20; i++) m.set("k/" + i, 1);
  await until(() => no.length > 5, "refused"); assert.ok(no.every((r) => r === "quota"));
  m.leave(); await s.stop();
});

test("spaces: a ban follows the account into a new browser, and can name the account", async () => {
  const { s, sp, as } = await accountSpace();
  const a = await enter("town/a", s.host, as("mallory")), other = await enter("town/b", s.host, { ...as("mallory"), identity: "guest" });
  const alice = await enter("town/a", s.host, as("alice")); // same browser as a, another account
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { player: other.player })).status, 201);
  await until(() => a.status === "offline" && other.status === "offline", "both browsers kicked");
  assert.equal(alice.status, "live");
  await assert.rejects(enter("town/a", s.host, as("mallory")), /banned/);
  assert.deepEqual((await s.api("GET", "")).spaces[0].bans.sort(), ["@mallory", other.player].sort());
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { account: "alice" })).status, 201);
  await until(() => alice.status === "offline", "kicked by account");
  assert.equal((await s.api("DELETE", `/${sp.id}/bans/${encodeURIComponent("@mallory")}`)).status, 204);
  (await enter("town/a", s.host, as("mallory"))).leave();
  assert.equal((await s.api("POST", `/${sp.id}/bans`, {})).status, 400);
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { account: "a b" })).status, 400);
  await assert.rejects(enter("town/a", s.host, as("not an id")), /bad_ticket/);
  await s.stop();
});

test("spaces: nobody can get another account banned", async () => {
  const { signTicket } = await import("../examples/sign-ticket.mjs");
  const { s, sp, as, keys } = await accountSpace();
  const alice = await enter("town/a", s.host, as("alice")), mallory = await enter("town/a", s.host, { ...as("mallory"), identity: "guest" });
  const bans = async () => (await s.api("GET", "")).spaces[0].bans;
  const guest = (ticket) => enter("town/b", s.host, { access: { ticket }, identity: "guest" });
  const sign = (r, o) => signTicket(keys.private, { space: sp.id, host: r.host, topic: r.topic, player: r.player, account: "alice", ...o });
  // a ticket made out to alice's browser, one with her name written in, one she lost that names no player
  await assert.rejects(guest((r) => sign(r, { player: alice.player })), /another player/);
  await assert.rejects(guest((r) => {
    const [h, c, sig] = sign(r, { account: "mallory" }).split(".");
    return [h, Buffer.from(JSON.stringify({ ...JSON.parse(Buffer.from(c, "base64url")), acc: "alice" })).toString("base64url"), sig].join(".");
  }), /signature/);
  assert.throws(() => sign({ host: s.host, topic: "town/b" }, { player: undefined }), /needs player/);
  const { createPrivateKey, sign: edSign } = await import("node:crypto");
  await assert.rejects(guest((r) => {
    const b = (x) => Buffer.from(JSON.stringify(x)).toString("base64url");
    const input = b({ alg: "EdDSA" }) + "." + b({ sp: sp.id, top: r.topic, role: "play", acc: "alice", aud: r.host, exp: Math.floor(Date.now() / 1000) + 60 });
    return input + "." + edSign(null, Buffer.from(input), createPrivateKey({ key: Buffer.from(keys.private, "base64url"), format: "der", type: "pkcs8" })).toString("base64url");
  }), /must name its player/);
  // the ban call itself needs the admin token, and running into limits bans nobody
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { account: "alice" }, "wrong-token-0123456789")).status, 401);
  assert.deepEqual(await bans(), []);
  assert.equal((await s.api("POST", `/${sp.id}/bans`, { player: mallory.player })).status, 201);
  assert.deepEqual((await bans()).sort(), ["@mallory", mallory.player].sort());
  assert.equal(alice.status, "live");
  // alice and carol used one browser: banning it does not guess whose fault it was
  const shared = await enter("town/c", s.host, as("carol")); shared.leave(); // alice's browser, now with a second account
  await s.api("POST", `/${sp.id}/bans`, { player: alice.player });
  assert.deepEqual((await bans()).sort(), ["@mallory", alice.player, mallory.player].sort());
  await s.stop();
});

test("spaces: refused joins do not push redemptions out of the audit log", async () => {
  const s = await spaceServer(["--ip-conns", "200"]), sp = await s.api("POST", "", { prefix: "a/" });
  const inv = await s.api("POST", `/${sp.id}/invites`, { topic: "a/*" });
  assert.equal((await s.redeem({ invite: inv.code, topic: "a/w", guest: "x".repeat(20) })).status, 200);
  for (let i = 0; i < 21; i++) await Promise.all(Array.from({ length: 50 }, async () => (await rawHello(s, { topic: "a/w", guest: "x".repeat(20), ticket: "junk" })).c.destroy()));
  const kinds = (await s.api("GET", `/${sp.id}/events`)).events.map((e) => e.kind);
  assert.deepEqual(kinds.slice(0, 2), ["invite_made", "redeem"]);
  assert.equal(kinds.filter((k) => k === "join_refused").length, 1000);
  await s.stop();
});

test("spaces: a ticket signed with a replaced key is swapped for a fresh one", async () => {
  const { signTicket } = await import("../examples/sign-ticket.mjs");
  const keys = () => JSON.parse(execFileSync(root + "bin/skwer", ["keys"], { encoding: "utf8" }));
  const one = keys(), two = keys(), port = await freePort(), p = await flakyProxy(port);
  const s = await spaceServer(["--host", p.host], { port }), sp = await s.api("POST", "", { prefix: "chess/", keys: [one.public] });
  let now = one, asked = 0;
  const w = await enter("chess/1", p.host, { access: { ticket: (r) => { asked++; return signTicket(now.private, { space: sp.id, ...r }); } } });
  now = two; await s.api("PATCH", `/${sp.id}`, { keys: [two.public] });
  p.cut();
  await until(() => asked === 2 && w.status === "live", "back with a new ticket", 8000);
  assert.throws(() => signTicket(two.private, { space: sp.id, host: p.host, topic: "chess/*" }), /many worlds/);
  w.leave(); p.close(); await s.stop();
});

test("spaces: an access code works with a wrong clock and with capitals in --host", async () => {
  const port = await freePort(), s = await spaceServer(["--host", `LocalHost:${port}`], { port });
  const sp = await s.api("POST", "", { prefix: "a/" }), inv = await s.api("POST", `/${sp.id}/invites`, { topic: "a/*" });
  const real = Date.now;
  try {
    for (const off of [0, 3 * 3600_000, -3 * 3600_000]) {
      Date.now = () => real() + off;
      const w = join(`localhost:${port}/a/w`, { access: { invite: inv.code } }); open.push(w);
      await w.ready; w.leave();
    }
  } finally { Date.now = real; }
  await s.stop();
});

test("an access code on an open server, and a backend's no, reject ready; a backend that is down is asked again", async () => {
  await assert.rejects(enter("a/w", srv.host, { access: { invite: "abc" } }), /open_server/);
  await assert.rejects(enter("a/w", srv.host, { access: { ticket: () => "" } }), /no_ticket/);
  const warned = await captured("warn", async () => {
    let n = 0; const w = join(`${srv.host}/${topic()}`, { access: { ticket: () => { if (n++ < 2) throw new Error("backend is down"); return "any"; } } }); open.push(w);
    await w.ready;
  });
  assert.deepEqual(warned, ["skwer: got no ticket, trying again: backend is down"]);
});

test("spaces: uses of a code survive a restart, with and without a limit", async () => {
  const data = tmp(); let s = await spaceServer([], { data });
  const sp = await s.api("POST", "", { prefix: "a/" });
  const codes = [await s.api("POST", `/${sp.id}/invites`, { topic: "a/*" }), await s.api("POST", `/${sp.id}/invites`, { topic: "a/*", uses: 9 })];
  const all = await Promise.all(Array.from({ length: 12 }, (_, i) => s.redeem({ invite: codes[i % 2].code, topic: "a/w", guest: `guest number ${i}......` })));
  assert.ok(all.every((r) => r.status === 200));
  await s.stop(); s = await spaceServer([], { data });
  assert.deepEqual((await s.api("GET", `/${sp.id}/invites`)).invites.map((i) => i.used), [6, 6]);
  await s.stop();
});

// ---- found by the security review ----

/** Sends raw bytes and returns everything the server answers until it closes the connection. */
const raw = (text) => new Promise((done) => {
  const s = net.connect(srv.port, "127.0.0.1"); let out = "";
  s.on("data", (d) => (out += d)); s.on("close", () => done(out)); s.on("error", () => {}); s.end(text);
});

test("a line break in a link cannot add headers to a redirect", async () => {
  const get = async (path) => (await raw(`GET ${path} HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n`)).split("\r\n\r\n")[0];
  const head = await get("/x%0d%0aSet-Cookie:%20a=1%0d%0a%0d%0a%3Cb%3E//y"); // the double slash makes it redirect
  assert.match(head, /^HTTP\/1\.1 307 /, head);
  assert.ok(!/^set-cookie/im.test(head), head);
  assert.match(head, /^Location: \/x%0D%0ASet-Cookie:%20a=1%0D%0A%0D%0A%3Cb%3E\/y\r?$/m, head);
  assert.match(await get("/examples/coins?server=a:1"), /^Location: coins\/\?server=a:1\r?$/m, "a folder keeps its query");
  assert.match(await raw("GET /a\x01b HTTP/1.1\r\nHost: a\r\n\r\n"), /^HTTP\/1\.1 400 /, "control character in the request line");
});

test("a client that sends one byte now and then is cut off", { timeout: 20_000 }, async () => {
  /** Opens a connection, sends start, then one more byte every second. Resolves with the seconds until the server closed it. */
  const trickle = (start, upgrade) => new Promise((done) => {
    const s = net.connect(srv.port, "127.0.0.1"), t0 = Date.now(); let iv;
    const drip = () => (iv = setInterval(() => s.write("X"), 1000));
    s.on("close", () => { clearInterval(iv); done((Date.now() - t0) / 1000); }); s.on("error", () => {});
    s.write(start);
    if (upgrade) s.once("data", () => { s.write(Buffer.from([0x81, 0x80 | 125])); drip(); }); else drip(); // after the upgrade: the head of a 125-byte frame, then its bytes
  });
  const key = Buffer.alloc(16, 7).toString("base64");
  const [head, frame] = await Promise.all([
    trickle("GET / HTTP/1.1\r\nX-Slow: "),
    trickle(`GET /ws HTTP/1.1\r\nHost: a\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`, true),
  ]);
  assert.ok(head > 9 && head < 13, `request head: closed after ${head} s`);
  assert.ok(frame > 9 && frame < 13, `hello frame: closed after ${frame} s`); // 10 s for the hello
});

test("one address can hold --ip-conns connections, and a place frees when one leaves", async () => {
  const s = await startServer(["--ip-conns", "2"]), t = topic();
  const a = join(`${s.host}/${t}`), b = join(`${s.host}/${t}`);
  await Promise.all([a.ready, b.ready]);
  const c = join(`${s.host}/${t}`);
  await assert.rejects(c.ready, /address_full/);
  a.leave();
  await until(async () => { const d = join(`${s.host}/${t}`); return d.ready.then(() => (d.leave(), true), () => false); }, "a free place");
  b.leave(); await s.stop();
});

test("behind a trusted proxy the client's address comes from X-Forwarded-For", async () => {
  /** Upgrades with the given X-Forwarded-For and resolves with the first message and the open socket. */
  const first = (port, xff) => new Promise((done) => {
    const s = net.connect(port, "127.0.0.1"); let buf = Buffer.alloc(0), upgraded = false;
    s.on("error", () => {});
    s.on("data", (d) => {
      buf = Buffer.concat([buf, d]);
      if (!upgraded) { const i = buf.indexOf("\r\n\r\n"); if (i < 0) return; upgraded = true; buf = buf.subarray(i + 4); }
      if (buf.length >= 2 && buf.length >= 2 + (buf[1] & 0x7f)) done({ t: JSON.parse(buf.subarray(2, 2 + (buf[1] & 0x7f))).t + (buf.includes("address_full") ? ":address_full" : ""), s });
    });
    s.write(`GET /ws HTTP/1.1\r\nHost: a\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n` +
      `Sec-WebSocket-Key: ${Buffer.alloc(16, 1).toString("base64")}\r\nX-Forwarded-For: ${xff}\r\n\r\n`);
  });
  const s = await startServer(["--ip-conns", "1"]), open = []; // the test connects from 127.0.0.1, a trusted proxy by default
  const expect = async (xff, want) => { const r = await first(s.port, xff); open.push(r.s); assert.equal(r.t, want, xff); };
  await expect("203.0.113.5", "challenge");
  await expect("198.51.100.1, 203.0.113.5", "err:address_full"); // what the client wrote on the left does not count
  await expect("203.0.113.6", "challenge");
  await expect("2001:db8::1", "challenge");
  await expect("2001:db8::2", "err:address_full"); // the same /64
  await expect("2001:db8:0:1::1", "challenge");
  for (const x of open) x.destroy();
  await s.stop();
  const direct = await startServer(["--ip-conns", "1", "--proxies", ""]); // nobody trusted: the header is ignored
  const one = await first(direct.port, "203.0.113.5"), two = await first(direct.port, "203.0.113.6");
  assert.deepEqual([one.t, two.t], ["challenge", "err:address_full"]);
  one.s.destroy(); two.s.destroy(); await direct.stop();
  await assert.rejects(startServer(["--proxies", "10.0.0.0/99"]), /server start/);
});

test("health tells whether worlds are saved", async () => {
  assert.equal((await (await fetch(srv.http + "/health")).json()).saves, false);
});

// ---- found by the second agent experiment ----

test("the shared clock is right on a slow line and never runs backwards", async () => {
  const p = await flakyProxy(srv.port, 150), t = topic(), far = await enter(t, p.host), here = await enter(t);
  let last = 0, back = 0; const iv = setInterval(() => { const n = far.now(); if (n < last) back++; last = n; here.me.set({ n }); }, 3);
  await sleep(1500); clearInterval(iv);
  assert.ok(Math.abs(far.now() - here.now()) < 40, `apart by ${far.now() - here.now()} ms`);
  assert.equal(back, 0); p.close();
});

test("smooth moves evenly, also with 40 ms of delay each way", async () => {
  const p = await flakyProxy(srv.port, 40), t = topic(), a = await enter(t, p.host), b = await enter(t, p.host), speeds = [];
  const t0 = performance.now(), iv = setInterval(() => a.me.set({ x: (performance.now() - t0) / 100 }), 8);
  await until(() => b.get(a.me.key), "start"); smooth(b, a.me.key); await sleep(1000);
  let was;
  for (let i = 0; i < 60; i++) { const n = performance.now(), x = smooth(b, a.me.key).x; if (was) speeds.push((x - was.x) / (n - was.n) * 1000); was = { n, x }; await sleep(30); }
  clearInterval(iv); speeds.sort((x, y) => x - y);
  console.log("speeds", speeds[0].toFixed(1), speeds[3].toFixed(1), speeds.at(-4).toFixed(1), speeds.at(-1).toFixed(1), "of 10");
  assert.ok(speeds[3] > 5 && speeds.at(-4) < 15, "real speed is 10"); p.close();
});

test("events: one client's flood cannot use up another client's share", { timeout: 20_000 }, async () => {
  const s = await startServer(["--event-rate", "5", "--world-events", "5"]);
  const t = topic();
  const flood = join(`${s.host}/${t}`, {}); open.push(flood); await flood.ready;
  const honest = join(`${s.host}/${t}`, { identity: "guest" }); open.push(honest); await honest.ready;
  const watch = join(`${s.host}/${t}`, { identity: "guest" }); open.push(watch); await watch.ready;
  let got = 0, floodGot = 0;
  watch.on("event", "honest", () => got++);
  watch.on("event", "flood", () => floodGot++);
  // one client blasts events; the other sends a steady 4/s, within its own --event-rate of 5
  const blast = setInterval(() => { for (let i = 0; i < 20; i++) flood.send("flood", { x: 1 }); }, 3);
  for (let i = 0; i < 5; i++) { honest.send("honest", { i }); await sleep(250); }
  await sleep(300); clearInterval(blast); await sleep(150);
  assert.equal(got, 5, `all of the steady client's events arrived despite the flood (got ${got})`);
  assert.ok(floodGot > 0 && floodGot < 80, `the flood is throttled, not silenced (delivered ${floodGot})`);
  await s.stop();
});

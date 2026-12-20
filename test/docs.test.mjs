// Keeps the documentation honest: every code block runs or type-checks, and nothing is undocumented.
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, writeFileSync } from "node:fs";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import http from "node:http";
import { startServer, root, run, tmp, until } from "./lib.mjs";
import { chrome, page } from "./browser.mjs";

const names = ["llms.txt", "API.md", "PROTOCOL.md", "CONFIG.md", "CONCEPTS.md"];
const docs = Object.fromEntries(names.map((n) => [n, readFileSync(`${root}docs/${n}`, "utf8")]));
docs["README.md"] = readFileSync(root + "README.md", "utf8");
const server = ["Main.kt", "Topic.kt"].map((f) => readFileSync(`${root}kotlin/src/main/kotlin/skwer/${f}`, "utf8")).join("\n");
const client = readFileSync(root + "client/src/skwer.ts", "utf8");

const blocks = Object.entries(docs).flatMap(([file, text]) => {
  let heading = "";
  const out = [];
  for (const m of text.matchAll(/^#+ (.+)$|^```(.*)\n([\s\S]*?)^```$/gm))
    if (m[1]) heading = m[1]; else out.push({ file, heading, tag: m[2], code: m[3] });
  return out;
});

let srv;
before(async () => { srv = await startServer(); });
after(() => srv.stop());

test("code blocks say how they are checked", () => {
  for (const b of blocks) assert.ok(["js run", "js browser", "html run", "text", "sh"].includes(b.tag), `${b.file} / ${b.heading}: "${b.tag}"`);
  assert.ok(blocks.filter((b) => b.tag === "js run").length >= 8);
});

test("JavaScript blocks type-check against the published types", () => {
  const dir = tmp();
  writeFileSync(dir + "/skwer.d.ts", readFileSync(root + "client/dist/skwer.d.ts"));
  writeFileSync(dir + "/globals.d.ts", "declare const scene: any; declare const makeCarModel: any; declare const topic: string;");
  const js = blocks.filter((b) => b.tag.startsWith("js"));
  js.forEach((b, i) => writeFileSync(`${dir}/b${i}.ts`, b.code + "\nexport {};\n"));
  writeFileSync(dir + "/tsconfig.json", JSON.stringify({ compilerOptions: { target: "ES2022", module: "ES2022", moduleResolution: "bundler", lib: ["ES2022", "DOM"], types: [], noEmit: true, strict: false } }));
  try { run("tsc", ["-p", dir]); }
  catch (e) { assert.fail(e.stdout.replace(/.*?b(\d+)\.ts/g, (_, i) => `${js[i].file} / ${js[i].heading}`)); }
});

for (const b of blocks.filter((b) => b.tag === "js run"))
  test(`runs: ${b.file} / ${b.heading}`, async () => {
    let checks = 0;
    const code = b.code.split("\n").map((line) => {
      const m = /^(\s*)(.+?);\s*\/\/ => (.+)$/.exec(line);
      if (!m) { assert.ok(!line.includes("// =>"), "unchecked result: " + line); return line; }
      checks++;
      return `${m[1]}await __is(async () => (${m[2]}), ${m[3]}, ${JSON.stringify(m[2])}, ${/\bawait\b/.test(m[2])});`;
    }).join("\n").replaceAll("./skwer.js", `file://${root}client/dist/skwer.js`).replaceAll("localhost:8080", srv.host);
    assert.ok(checks, "a runnable block has to check something");
    const f = tmp() + "/block.mjs";
    writeFileSync(f, `import { isDeepStrictEqual as __eq, inspect as __in } from "node:util";
const __is = async (fn, want, what, once) => { const end = Date.now() + 3000; let got;
  do { got = await fn(); if (__eq(got, want)) return; await new Promise((r) => setTimeout(r, 15)); } while (!once && Date.now() < end);
  throw new Error(what + " is " + __in(got) + ", the document says " + __in(want)); };
${code}
console.log("finished"); process.exit(0);`);
    const r = await promisify(execFile)("node", [f], { timeout: 15000 });
    assert.match(r.stdout, /finished/);
    assert.equal(r.stderr, "");
  });

test("no example loads the client from a server", () => {
  for (const b of blocks) assert.ok(!/(?:from|import\()\s*["'`][^"'`]*\/\/[^"'`]*skwer\.js/.test(b.code), `${b.file} / ${b.heading}`);
});

test("the quick start page works in two windows", async () => {
  const [b] = blocks.filter((x) => x.tag === "html run");
  const html = b.code.replaceAll("localhost:8080", srv.host);
  const js = readFileSync(root + "client/dist/skwer.js");
  const web = http.createServer((q, r) => q.url === "/skwer.js" ? r.writeHead(200, { "content-type": "text/javascript" }).end(js)
    : r.writeHead(200, { "content-type": "text/html" }).end(q.url === "/" ? html : "")).listen(0, "127.0.0.1");
  await new Promise((r) => web.once("listening", r));
  const br = await chrome();
  try {
    const url = `http://127.0.0.1:${web.address().port}/`, one = await page(br, url), two = await page(br, url);
    for (const p of [one, two]) { await p.fill("#name", "Test World"); await p.press("#name", "Enter"); await p.waitForSelector("#c:not([hidden])"); }
    for (const p of [one, two]) assert.equal(new URL(p.url()).hash, "", "the world stays out of the address");
    await until(async () => {
      await one.mouse.move(100 + Math.random() * 5, 100); await two.mouse.move(300 + Math.random() * 5, 200);
      const seen = (p, x, y) => p.evaluate(([x, y]) => [...document.getElementById("c").getContext("2d").getImageData(x, y, 1, 1).data.slice(0, 3)].join(), [x, y]);
      return (await seen(two, 94, 92)) === "65,105,225" && (await seen(one, 294, 192)) === "65,105,225" && (await seen(one, 94, 92)) === "255,99,71";
    }, "blue square of the other window", 8000);
    assert.deepEqual([...one.errors, ...two.errors], []);
  } finally { await br.close(); web.close(); }
});

test("CONFIG.md holds the real options", () => {
  const t = /<!-- generated[^\n]*-->\n([\s\S]*?)\n<!-- end -->/.exec(docs["CONFIG.md"])[1];
  assert.equal(t.trim(), run(root + "bin/skwer", ["config-docs"]).trim(), "run: npm run docs");
});

test("every flag named in the documents exists", () => {
  const real = new Set([...docs["CONFIG.md"].matchAll(/^\| `(--[a-z-]+)`/gm)].map((m) => m[1]));
  // In a line that runs docker, caddy or node, only what follows `serve` is ours.
  const ours = (t) => t.split("\n").map((l) => (/\b(docker|caddy|node) /.test(l) ? l.split(/ serve\b/).slice(1).join(" ") : l)).join("\n");
  for (const [f, t] of Object.entries(docs)) for (const m of ours(t).matchAll(/(?<![\w-])--[a-z][a-z-]+/g)) assert.ok(real.has(m[0]), `${f}: ${m[0]}`);
});

test("API.md covers the whole public API and nothing else", () => {
  const dts = readFileSync(root + "client/dist/skwer.d.ts", "utf8");
  const world = /export interface World \{([\s\S]*?)^\}/m.exec(dts)[1].replace(/\/\*\*[\s\S]*?\*\//g, "");
  const real = new Set([...world.matchAll(/^ {4}(?:readonly )?(\w+)[<(:]/gm)].map((m) => "w." + m[1]));
  for (const m of dts.matchAll(/^export declare function (\w+)/gm)) real.add(m[1]);
  const told = new Set([...docs["API.md"].matchAll(/^### `(w\.\w+|\w+)/gm)].map((m) => m[1]));
  assert.deepEqual([...told].sort(), [...real].sort());
  for (const name of ["JoinOptions", "SetOptions", "SmoothOptions", "Entity", "Rejection"]) {
    const body = new RegExp(`export interface ${name}\\b[^{]*\\{([\\s\\S]*?)^\\}`, "m").exec(dts)[1].replace(/\/\*\*[\s\S]*?\*\//g, "");
    for (const m of body.matchAll(/^ {4}(?:readonly )?(\w+)\??:/gm)) assert.ok(docs["API.md"].includes(m[1]), `${name}.${m[1]}`);
  }
  for (const m of client.matchAll(/on\(ev: ("[^)]*?), (?:pattern|type|cb)/g))
    for (const ev of m[1].matchAll(/"(\w+)"/g)) assert.ok(docs["API.md"].includes(`w.on("${ev[1]}"`), ev[1]);
});

test("PROTOCOL.md names every message, code and reason", () => {
  const p = docs["PROTOCOL.md"], need = new Set();
  for (const m of server.matchAll(/^ *((?:"[a-z]+"(?:, )?)+) ->/gm)) for (const x of m[1].matchAll(/"([a-z]+)"/g)) need.add(x[1]);
  for (const c of ["serve", "version", "config-docs", "keys"]) need.delete(c);
  for (const re of [/\.s\("t", "(\w+)"\)/g, /(?:errMsg|peerMsg)\("(\w+)"/g, /(?:refuse|refusal)\("(\w+)"/g, /return (?:null to )?"([a-z]+_?[a-z]+)"/g, /errCode = "(\w+)"/g]) for (const m of server.matchAll(re)) need.add(m[1]);
  assert.ok(need.size > 25, "extraction still works: " + need.size);
  for (const x of need) assert.ok(p.includes("`" + x + "`"), `"${x}" is not in PROTOCOL.md`);
  for (const x of ["owned", "reserved", "too_big", "full", "rate", "conflict", "bad_key", "bad_value"]) assert.ok(docs["API.md"].includes("`" + x + "`"));
});

test("every path the documents mention is served", async () => {
  const paths = new Set(["/", "/health"]);
  for (const t of Object.values(docs)) for (const m of t.matchAll(/(?<![\w.:@])\/(?:docs|examples)\/[\w./-]*\w|\/skwer(?:\.d)?\.(?:js|ts)|\/llms\.txt/g)) paths.add(m[0]);
  assert.ok(paths.size > 9);
  for (const p of paths) assert.equal((await fetch(srv.http + p, { redirect: "manual" })).status, 200, p);
  assert.equal((await fetch(srv.http + "/skwer.js")).headers.get("access-control-allow-origin"), "*");
});

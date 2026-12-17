// What `npm install @skwer/client` brings into a game: one module, nothing else to trust.
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";

const pkg = JSON.parse(readFileSync(new URL("../package.json", import.meta.url)));

test("the npm package has no dependencies", () => {
  for (const k of ["dependencies", "peerDependencies", "optionalDependencies", "bundleDependencies", "bundledDependencies"])
    assert.equal(pkg[k], undefined, `package.json has ${k}: every one would be code that games run without seeing it`);
  const js = readFileSync(new URL("../client/dist/skwer.js", import.meta.url), "utf8");
  assert.doesNotMatch(js, /^\s*(import|export .* from)\s|\bimport\(|\brequire\(/m, "skwer.js loads another module");
});

test("the npm package holds only the client, the licence and the readme", () => {
  const [{ files }] = JSON.parse(execFileSync("npm", ["pack", "--dry-run", "--json"], { encoding: "utf8" }));
  assert.deepEqual(files.map((f) => f.path).sort(), ["LICENSE", "README.md", "client/dist/skwer.d.ts", "client/dist/skwer.js", "package.json"]);
});

test("build tools are pinned to exact versions", () => {
  for (const [name, v] of Object.entries(pkg.devDependencies)) assert.match(v, /^\d+\.\d+\.\d+$/, `${name}@${v}`);
});

// Writes the option table into CONFIG.md from the definitions in Config.kt.
import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
const root = new URL("..", import.meta.url).pathname, file = root + "docs/CONFIG.md";
const table = execFileSync(root + "bin/skwer", ["config-docs"], { cwd: root, encoding: "utf8" }).trim();
writeFileSync(file, readFileSync(file, "utf8").replace(/(<!-- generated[^\n]*-->\n)[\s\S]*?(\n<!-- end -->)/, (_, a, b) => a + table + b));

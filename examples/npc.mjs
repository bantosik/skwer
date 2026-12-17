// A creature that walks on its own. Run it in several terminals at once: exactly one
// process moves the dog. Kill that one and another takes over.
//
// The world's address holds its topic, which is a secret, so it is not an argument: shell
// history, process lists and terminal logs would keep it. Write it with an editor into a
// file only you can read, world.env:
//
//   SKWER_WORLD=localhost:8080/town/...
//
// and start the program with:
//
//   node --env-file=world.env examples/npc.mjs
import { join } from "../client/dist/skwer.js";

const world = process.env.SKWER_WORLD;
if (!world) {
  console.error("SKWER_WORLD is not set. Put it in world.env and run: node --env-file=world.env examples/npc.mjs");
  process.exit(2);
}
delete process.env.SKWER_WORLD; // programs started from here do not get it
const w = join(world);
await w.ready;

setInterval(async () => {
  const dog = w.get("npc/dog");
  if (dog?.mine) {
    const a = (dog.value.a ?? 0) + 0.05;
    w.set("npc/dog", { a, x: Math.cos(a) * 12, z: Math.sin(a) * 12, rot: -a });
  } else if (!dog?.owner && (await w.claim("npc/dog"))) {
    console.log("this process walks the dog now");
  }
}, 100);

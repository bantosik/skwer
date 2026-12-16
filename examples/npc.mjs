// A creature that walks on its own. Run it in several terminals at once: exactly one
// process moves the dog. Kill that one and another takes over.
//
//   node examples/npc.mjs localhost:8080/my-topic
import { join } from "../client/dist/skwer.js";

const w = join(process.argv[2] ?? "localhost:8080/my-topic");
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

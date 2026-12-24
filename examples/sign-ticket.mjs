// Signs Skwer tickets in a game's own backend (Node 22 or newer, no dependencies).
//
// Make a key pair once with `skwer keys`. Register its public half on your space
// (POST /admin/spaces with "keys": ["<public>"]) and keep the private half in your backend's secrets.
// Then answer the client's ticket function, for example:
//
//   app.post("/api/skwer-ticket", requireLogin, (req, res) => {
//     const { topic, player } = req.body; // what join() passes to access.ticket
//     if (topic.includes("*") || !mayPlay(req.user, topic)) return res.sendStatus(403);
//     res.send(signTicket(process.env.SKWER_TICKET_KEY, { space: "sp_...", host: "engine.example", topic, player, account: req.user.id }));
//   });
import { createPrivateKey, randomBytes, sign } from "node:crypto";

const b64 = (b) => Buffer.from(b).toString("base64url");

/**
 * A ticket: a JWT signed with Ed25519.
 * space: the space id. host: the engine's host, as players connect to it. topic: one topic, or a start ending in *.
 * A start ending in * needs pattern: true, so that a topic sent by a page never opens more than one world by accident.
 * player: bind the ticket to this player id (from the client); leave it out only for a ticket anyone may use.
 * account: the player's account in your backend, 1-64 characters from A-Z a-z 0-9 _ - (an id, not an email address).
 * Needs player. Limits per player and bans then follow the account; without it they follow the browser, and a new browser is a new player.
 * role: "play" or "watch". ttl: seconds, default 15 minutes.
 */
export function signTicket(privateKey, { space, host, topic, player, account, role = "play", ttl = 900, pattern = false }) {
  if (String(topic).includes("*") && !pattern) throw new TypeError("skwer: this topic opens many worlds; pass pattern: true if you mean it");
  if (account && !player) throw new TypeError("skwer: a ticket with an account needs player too, or anyone holding it could play as that account");
  const key = createPrivateKey({ key: Buffer.from(privateKey, "base64url"), format: "der", type: "pkcs8" });
  const now = Math.floor(Date.now() / 1000);
  const claims = { sp: space, top: topic, role, ...(player && { sub: player }), ...(account && { acc: account }), aud: host, iat: now, exp: now + ttl, jti: b64(randomBytes(8)) };
  const input = b64(JSON.stringify({ alg: "EdDSA", typ: "JWT" })) + "." + b64(JSON.stringify(claims));
  return input + "." + b64(sign(null, Buffer.from(input), key));
}

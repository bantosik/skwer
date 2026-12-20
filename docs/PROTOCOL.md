# Wire protocol, version 1

Read this only to write a client in another language. Games use [API.md](API.md).

JSON text messages over one WebSocket per world, at `/ws`. The topic is not in the address, so it stays out of access logs.
The server answers WebSocket pings and sends one every 5 s. It drops a socket that is silent for 15 s.

## Opening

```text
S  {"t":"challenge","nonce":"9f..."}
C  {"t":"hello","v":1,"topic":"my-topic","host":"localhost:8080","pub":"...","sig":"..."}
S  {"t":"welcome","you":"1a2b3c4d5e6f","player":"p_...","role":"play","resume":"...","resumed":false,"full":true,
    "seq":12,"ack":0,"now":1797400000000,"tick":66,"peers":[{"id":"...","player":"..."}],"state":[CHANGE, ...]}
```

`hello` proves identity in one of two ways:

- `pub`, `sig`: raw Ed25519 public key and signature, base64url without padding. Signed text: `skwer-v1`, the nonce,
  `host` and the topic, joined with `\n`. `host` must equal the host the server believes it has, see `--host`.
- `guest`: any secret of 16 to 128 characters. The player id is derived from its hash.

On a closed server, a topic under a space's prefix also needs `ticket`: a JWT signed with Ed25519 (`alg` `EdDSA`) by a key
of the space or by the server. Claims: `sp` space id, `top` the topic or a start ending in `*`, `role` (`play` or `watch`),
`sub` the player id from this hello (optional), `aud` the server's host, `exp` in seconds. It is checked only here, so a
ticket that expires during play ends nothing. Get one from the game's backend, or with `POST /tickets` and an access code:

```text
C  POST /tickets  {"invite":"k3v9...","topic":"town/home","pub":"...","ts":1797400000,"sig":"..."}   (or "guest":"..." instead)
S  200 {"ticket":"eyJ...","exp":1797400900,"role":"play","topic":"town/home"}
S  4xx {"error":"...","code":"bad_invite"}   codes: bad_invite, invite_expired, invite_used_up, wrong_topic, banned, origin, auth, rate, bad_topic, bad_request
```

The ticket is made out to the player, so the request proves it is that player. With a key: `ts` is the time in seconds
(within 2 minutes of the server's) and `sig` signs `skwer-ticket-v1`, the host, the topic, `ts` and the lower-case hex
SHA-256 of the access code as typed (trimmed, lower case), joined with `\n`. A guest sends its `guest` secret, as in `hello`.

`welcome` then has `role`. A `watch` client may read and ping; every change gets the reason `role` and its events are dropped.

A returning client adds `resume` from the last `welcome`, and `since`, the last `seq` it received in a `welcome` or `tick`.
If the server still knows it (`--grace`), the answer has `resumed: true`, the same `you`, and only the changes after `since`.
Otherwise it is a new session with the full state.

## Client to server

`n` numbers the messages that change something, growing by at least 1. After a resumed connection, send again every message
with `n` greater than `ack` and every unanswered `claim` and `cas`, with their old numbers. The server applies none twice.

| `t` | Fields | Meaning |
|---|---|---|
| `set` | `n`, `k`, `p`, `life?` | Merge `p` into an object, or replace the value. `life: "session"` ties it to this session. |
| `del` | `n`, `k` | Remove. |
| `claim` | `n`, `k` | Take ownership. Always answered with `res`. |
| `release` | `n`, `k` | Give ownership back. |
| `cas` | `n`, `k`, `ver`, `val` | Replace the value if its version is still `ver`, 0 for "does not exist". Always answered with `res`. |
| `send` | `type`, `data`, `to?` | Event for others, or for one peer. Over the limits it is dropped silently. |
| `ping` | `c` | Answered by `pong` with the same `c`. For the clock. |

## Server to client

A `CHANGE` is `{"k","v","o"?,"ver","at"}` with the whole new value, or `{"k","ver","at","del":true}`.
Ignore a change whose `ver` is lower than the one you have.

| `t` | Fields | Meaning |
|---|---|---|
| `challenge` | `nonce` | First message. |
| `welcome` | above | You are in. |
| `tick` | `seq`, `ack`, `now`, `ch` | All changes since the last tick, at most one per key. Everything you sent up to number `ack` is included or was refused. |
| `res` | `n`, `ok`, `err?`, `cur?` | Answer to `claim` and `cas`, and to anything refused. `cur` is the present entity. |
| `ev` | `type`, `data`, `from` | Event. |
| `join`, `leave` | `id`, `player` (only `join`) | People. |
| `pong` | `c`, `now` | Clock. |
| `err` | `code`, `msg` | Fatal. The socket is closed after it. |

A client whose socket is busy gets no tick until it is free, and then the newest value of everything that changed.
So it can miss intermediate values but never falls behind.

Error codes in `err`: `bad_message`, `version`, `bad_topic`, `auth`, `unknown_topic` (closed server, no valid code).
For a space: `no_ticket`, `bad_ticket`, `ticket_expired` (worth one retry with a fresh ticket), `wrong_topic`, `banned`,
`origin` (the space does not allow this page). A banned player's socket is closed with 1008 `banned`. A page from a forbidden origin does not get this far:
it is refused with HTTP 403. Temporary ones, worth retrying: `topic_full`, `server_full`, `address_full`, `shutting_down`, `storage`.
`address_full` (the address has `--ip-conns` connections open) comes instead of the `challenge`, right after the upgrade.

Reasons in `res`: `role`, `owned`, `reserved`, `conflict`, `too_big`, `full`, `quota`, `rate`, `bad_key`, `bad_value`, `bad_message`.

A `cas` is checked for `conflict` before `owned`.

## How a local change settles

1. Show it immediately on top of the server state.
2. Send it with the next `n`. Merge changes of one key that are waiting to be sent.
3. When `tick.ack` reaches `n`, forget the local copy: the server state already contains it.
4. When `res` says `ok: false` for `n`, forget it too. The old value is back.
5. When a `welcome` comes with `resumed: false`, forget every unconfirmed change made to an entity while this client owned
   it. The claim is gone, and someone else may have changed the entity since. Other changes are sent again.
6. Send a `ping` every few seconds. If no `pong` comes for 6 s, close the socket and connect again.

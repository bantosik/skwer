# Client API

One ES module, no dependencies, about 7 kB gzipped. Types: `/skwer.d.ts`.
Runs in current browsers and in Node 22 or newer. Code blocks here are executed by the test suite,
and `// =>` shows the checked result.

```js browser
import { join, smooth, gameTopic, topicFromURL } from "./skwer.js";
```

With a bundler, install it from npm and import from `"@skwer/client"` instead of `"./skwer.js"`:

```sh
npm install @skwer/client
```

Without one, download `/skwer.js` from your server and ship it with the game. Importing it from the server also works, but
lets that server run any code in your page, see "Why a copy" in [llms.txt](llms.txt). Use the client of the same version as
the server; `GET /health` gives the server's.

## Functions

### `join(address, options?)`

Returns a `World` at once and connects in the background. `address` is `host/topic`, with an optional `ws://`, `wss://`,
`http://` or `https://` in front. Without it, `localhost` and private IPv4 addresses use `ws`, everything else `wss`.
The topic has 1 to 128 characters from `A-Z a-z 0-9 . _ / -`. It is created when the first visitor joins.

| Option | Default | Meaning |
|---|---|---|
| `identity` | `"auto"` | `"auto"` signs in with a key pair kept in the browser. `"guest"` uses a random secret instead. Browsers allow key pairs only on `https` and `localhost`; elsewhere `"auto"` falls back to guest. |
| `access` | none | For a topic of a space on a closed server, see "Spaces" in [CONFIG.md](CONFIG.md). `{ invite: code }`: the player typed an access code; the library swaps it for a ticket at the Skwer server (`POST /tickets`). `{ ticket: fn }`: the library calls `fn({ topic, host, player })`, which returns a ticket signed by your game backend; it is called again when the last ticket has less than 30 s left or its key was replaced. Return `""` when the player may not enter (`ready` rejects with `no_ticket`); throw when the backend is out of reach (the library asks again). Leave it out for open topics. |

The access code and the ticket travel only in request bodies and the WebSocket, never in an address. A refused code
rejects `ready` with its reason, such as `bad_invite`, `invite_used_up`, `wrong_topic` or `no_ticket`.

```js browser
import { join, gameTopic } from "./skwer.js";
const inputs = document.querySelectorAll("input"), nameField = inputs[0], codeField = inputs[1];
// static game: the player typed the world name and an access code into the start form
const w = join(`engine.example/${gameTopic("town", nameField.value)}`, { access: { invite: codeField.value } });
// game with a backend: it decides who may play and signs the ticket (examples/sign-ticket.mjs)
const v = join("engine.example/chess/game-1", {
  access: { ticket: async (req) => (await fetch("/api/skwer-ticket", { method: "POST", body: JSON.stringify(req) })).text() },
});
```

### `gameTopic(game, name?)`

Makes a topic of one game, so that games on the same server do not meet by accident. Without `name` it is a new one that is
hard to guess. With `name` it accepts what people type or paste: a name, a code, a topic it made earlier, or an old link to a world.

```js run
import { gameTopic } from "./skwer.js";
gameTopic("town", "Bartek's World"); // => "town/bartek-s-world"
gameTopic("town", "town/bartek-s-world"); // => "town/bartek-s-world"
gameTopic("town").length; // => 21
```

Capital letters, accents and punctuation do not matter; letters of other alphabets are kept as codes. Throws a `TypeError`
if nothing usable is left, if a link has no world, or if the name is too long. `game` has 1 to 40 characters from
`A-Z a-z 0-9 . _ -`.

### `topicFromURL(prefix?)`

Returns the part of the page address after `#`. If it is empty, makes a hard to guess topic that starts with `prefix`
(default `"world"`) and puts it in the address, ready to share. An existing topic is used as it is, without `prefix`. Browser only.
Not for new games: from the address a topic reaches history, bookmarks and logs. Ask for it in a form instead, see
"Start screen" in [llms.txt](llms.txt). On a closed server never use it.

### `smooth(w, key, options?)`

The value of an entity for drawing. Numbers glide between network updates; other fields take their newest value.
Returns `undefined` if the entity does not exist. Entities I own are returned unchanged, and one I release
stays where it is. When I claim a thing that was moving, it skips once to its newest place. Meant for every frame; calling it more often does no harm.

| Option | Default | Meaning |
|---|---|---|
| `delay` | `200` | Others are shown this many ms in the past. 200 moves evenly with up to about 40 ms to the server. On a fast network 150 is enough; with less, things stop and jump. |
| `snap` | never | If any gliding field steps by more than this between two updates, the new value is shown at once. Use it for teleports. Angles do not count. |
| `fields` | all numbers | Names of the fields that glide, for example `["x", "z", "rot"]`. Others, like counters, keep whole values. |
| `angles` | `["rot"]` | Fields in radians that turn the short way round. |

Only top-level numbers glide: use `{ x, y, z }`, not `{ pos: [x, y, z] }`.

## World: identity and connection

### `w.ready`

Promise. Resolves when the whole world has arrived for the first time. Rejects when the server refuses, for example
because the topic is full, or does not exist on a closed server. The message holds the code, such as `topic_full`,
`address_full` or `unknown_topic`.

### `w.id`

Id of this connection, empty until `ready`. It survives short connection losses. After a longer one (`--grace`, 10 s by
default) the client gets a new id: its claims and session entities are gone, and `w.me` is published again by itself.

### `w.player`

Durable id of this browser profile, empty until `ready`. All tabs share it. Guests have ids starting with `g_`,
key pairs `p_`. Use it to recognise a returning player:

```js run
import { join, gameTopic } from "./skwer.js";
const w = join(`localhost:8080/${gameTopic("docs")}`); // a new secret world
await w.ready;
const key = `save/${w.player}`;
await w.update(key, (old) => ({ visits: (old?.visits ?? 0) + 1 }));
w.get(key)?.value; // => { "visits": 1 }
w.leave();
```

### `w.role`

`"play"`, or `"watch"` when the ticket or open topic only lets this client look: then every change is rejected with
`role` and events are not sent. Empty until `ready`.

### `w.topic`

The topic, as given to `join`. It is the key to the world: do not print, log or send it anywhere.

### `w.status`

`"connecting"` at first, then `"live"` or `"offline"`. The client reconnects by itself. While offline the world stays
readable and changes are kept. They are sent on return, and overwrite newer values of the same fields. The exception is
what I wrote to things I owned: if the claim was lost meanwhile, those changes are dropped.

A connection that dies without a word, as on a phone in a tunnel, is noticed after about 8 s. The others see such a player
leave after about 15 s plus `--grace`.

### `w.peers`

Array of `{ id, player }` of everyone else in the topic, including those who have not called `me.set`.

### `w.now()`

Server clock in ms since 1970, the same for everyone within a few tens of ms. It never runs backwards and stays comparable
across days and server restarts, so it can be stored in entities. Use it for timers and for everything that moves by a
formula:

```js run
import { join, gameTopic } from "./skwer.js";
const world = `localhost:8080/${gameTopic("docs")}`; // a new secret world, not written down
const a = join(world), b = join(world);
await Promise.all([a.ready, b.ready]);
a.shared.set("round-ends", a.now() + 60_000);
Math.round((b.shared.get("round-ends") - b.now()) / 1000); // => 60
```

### `w.leave()`

Disconnects for good. Others see it at once. Closing or reloading the page does the same by itself, and sends the last
changes first.

## World: reading

### `w.get(key)`

The entity or `undefined`:

| Field | Meaning |
|---|---|
| `key`, `value` | Name and JSON value. Read-only. |
| `owner` | Peer id of the owner, or `null`. |
| `mine` | `true` when I am the owner. |
| `version` | Grows with every accepted change. |
| `at` | Server time of the last change in ms. |

My own `set`, `delete` and `release` are visible immediately, before the server confirms them. `claim` and `update` are
visible when their promise resolves.

### `w.list(pattern?)`

Array of entities whose key matches. `*` stands for any characters, also `/`. Default: everything.

### `w.on(event, ...)`

Returns a function that unsubscribes.

| Call | When |
|---|---|
| `w.on("change", pattern, (entity, previous) => {})` | Value or owner changed, by anyone including me. First fires once for each entity that already exists, with `previous` undefined. |
| `w.on("delete", pattern, (last) => {})` | The entity is gone. |
| `w.on("event", type, (data, from) => {})` | Someone used `send`. `type` may contain `*`. |
| `w.on("join", (peer) => {})` | Someone came. First fires for those already here. |
| `w.on("leave", (peer) => {})` | Someone left. |
| `w.on("status", (status) => {})` | `w.status` changed. |
| `w.on("reject", ({ key, reason }) => {})` | The server refused a `set` or `delete` and it was undone here. Without a listener it is printed as a warning. |

A slow connection may skip intermediate values. Everyone always ends with the same last value.

## World: writing

Calls of `set`, `delete`, `claim` and `release` for one key reach the server in the order you make them. `update` takes a
round trip or more, so `await` it before other calls for the same key.

### `w.me`

My entity `player/<w.id>`, owned by me and removed when I leave.

- `w.me.set(fields, { hz }?)` merges fields.
- `w.me.value` is what I published, `undefined` before the first `set`.
- `w.me.key` is the key, empty until `ready`.

### `w.set(key, value, options?)`

Writes an entity and creates it if needed. If both the old and the new value are objects, top-level fields are merged.
Otherwise the new value replaces the old one. Refused when someone else owns the entity.

| Option | Default | Meaning |
|---|---|---|
| `life` | `"persistent"` | `"session"`: the entity disappears when I leave. For smoke, sparks, a built preview. |
| `hz` | server tick, about 15 | Most sends per second for this key. The last value is always sent. |

```js run
import { join, gameTopic } from "./skwer.js";
const w = join(`localhost:8080/${gameTopic("docs")}`); // a new secret world
await w.ready;
w.set("lamp", { on: true, color: "red" });
w.set("lamp", { color: "blue" });
w.get("lamp")?.value; // => { "on": true, "color": "blue" }
```

### `w.shared`

Shortcuts for plain values: `w.shared.set(key, value)` is `w.set(key, value)`, and `w.shared.get(key)` is
`w.get(key)?.value`.

### `w.update(key, fn)`

Changes an entity based on its present value, without losing anyone's change. `fn` gets the value, or `undefined` if
there is none, and returns the new whole value. `fn` may run several times, so it should have no side effects other than
setting local variables. While offline `update` waits for the connection. Return `undefined` to leave the entity alone. Resolves to the resulting value.
Rejects if someone else owns the entity and `fn` wants to change it, or if the connection was lost for so long that the result is unknown.

```js run
import { join, gameTopic } from "./skwer.js";
const world = `localhost:8080/${gameTopic("docs")}`; // a new secret world, not written down
const a = join(world), b = join(world);
await Promise.all([a, b].flatMap((w) => [1, 2, 3].map(() => w.update("score", (n) => (n ?? 0) + 1))));
a.shared.get("score"); // => 6
```

### `w.claim(key)`

Asks for ownership. Resolves to `true` if I own it now, and `false` if someone else does or I sent too many messages.
Creates the entity with the value `{}` if it does not exist. While offline it waits for the connection. While I own it, writes by others are refused. Ownership ends
with `release`, `leave`, or a connection loss longer than `--grace`.

### `w.release(key)`

Gives ownership back. The entity stays.

### `w.delete(key)`

Removes an entity for everyone. Refused when someone else owns it, and does nothing if there is none.

### `w.send(type, data?, to?)`

A message to everyone else, or to the peer id `to`. Not stored, not delivered to myself, dropped while offline.
Its order relative to entity changes is not guaranteed. A client that sends faster than the server accepts (`--event-rate`,
and a world's shared `--world-events` for bursts above that) has the extra events dropped silently, so keep steady streams
such as a cursor to a handful per second with `hz`.

## Errors

Wrong arguments, such as a bad key or a value that is not JSON, throw a `TypeError` at the call.
Reasons the server gives in `reject`, and in the errors of `claim` and `update`:

| Reason | Meaning |
|---|---|
| `owned` | Someone else owns the entity. |
| `reserved` | `player/...` of another person. |
| `too_big` | Larger than `--max-value`. |
| `full` | The topic has `--max-entities` entities. |
| `quota` | Closed server: the worlds of this space have used up its storage. Making things smaller or deleting them still works. |
| `role` | This client may only watch. |
| `rate` | More than `--rate` messages per second. |
| `bad_key`, `bad_value`, `bad_message` | Malformed message. The client checks this first, so it means a bug in a custom client. |
| `conflict` | Changed meanwhile. Only on the wire: `update` retries by itself. |

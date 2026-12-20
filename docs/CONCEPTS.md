# Concepts

This document explains what Skwer is made of and how the parts relate: servers, spaces, topics, worlds, entities,
players, connections and tickets. It describes ideas, not calls. For calls see [API.md](API.md), for the wire format
[PROTOCOL.md](PROTOCOL.md), for running a server [CONFIG.md](CONFIG.md).

Every section can be read on its own. Each term is defined in "The terms" and used with that meaning everywhere.

## The picture

```text
Skwer server (one process, one --data directory)
│
├── open topics                        (server without --closed: anyone opens any topic)
│
├── code  k3v9…                        (closed server, the old way)
│     ├── topic town/k3v9…   ──► world
│     └── topic coins/k3v9…  ──► world
│
└── space sp_3f9a… prefix "town/"      (closed server, the new way)
      ├── keys, open rules, access codes, bans, limits
      ├── topic town/bartek-world  ──► world ──► entities ◄── connections ◄── players
      └── topic town/lobby/main    ──► world
```

A **topic** names a **world**. A world holds **entities**. **Players** look at a world through **connections**.
On a closed server, a topic belongs either to a **code** or to a **space**, and that decides who may open it.

## The terms

| Term | What it is | Made by | Lives |
|---|---|---|---|
| Skwer server | One `skwer serve` process with its `--data` directory. Knows nothing about any game. | Operator | Until stopped |
| Operator | Whoever runs the Skwer server and holds `SKWER_ADMIN_TOKEN`. | | |
| Game maker | Whoever writes a game: the game page and, optionally, a game backend. | | |
| Game page | The game in a player's browser. Uses the Skwer client library (`skwer.js`). | Game maker | A page visit |
| Game backend | The game maker's own server with its own login. Optional. Never holds the admin token. | Game maker | |
| Topic | A name of 1 to 128 characters, such as `town/bartek-world`. The address of exactly one world. | Game page (usually with `gameTopic`) | As long as its world |
| World | The shared state behind one topic: a set of entities. | Created by the first join | On disk until deleted |
| Entity | One JSON value under a key, such as `house/1`, with an optional owner. | Any connection that may write | Until deleted, or until its creator leaves if `life: "session"` |
| Player | A durable identity: one browser profile, or one program with its own key. Id `p_...` or `g_...`. | The player's own browser | As long as the browser keeps its key |
| Connection | One WebSocket of one player into one world. Id `w.id`. Two tabs are two connections of one player. | `join` | Until it leaves, or `--grace` after it drops |
| Code | Closed server, old way: a secret that is the last part of a topic and opens it. | Operator | Until deleted |
| Space | Closed server, new way: owns every topic that starts with its prefix, and decides who may open them. | Operator | Until deleted |
| Ticket | A signed pass for one player into one topic (or a prefix), for minutes. | The Skwer server or a game backend | Minutes |
| Access code | A secret the operator hands to people. A game page swaps it for a ticket. | Operator | Until deleted, used up or expired |
| Role | What a connection may do in a world: `play` (read and write) or `watch` (read only). | Ticket or open rule | One connection |

## Topic and world

A topic and a world are one-to-one: the topic is the name, the world is the content. Opening a topic that has no world
yet creates an empty world. There is no separate "create world" step and no list of worlds that anyone can read.

The Skwer server never stores a topic as text. It stores the world in a file named after the SHA-256 of the topic, so
the data directory reveals no names.

What the topic means depends on where it lives:

| Where | The topic is | Whoever knows the topic |
|---|---|---|
| Open server | Name and key at once | Can read and change the world |
| Topic of a code | Name and key at once (the code is part of it) | Can read and change the world |
| Topic of a space | Only a name | Still needs a ticket or an open rule |

That is the reason for spaces: with the first two, a world name cannot be shown, linked or listed without giving away
access. In a space it can.

Topics of different games meet only if their names collide. `gameTopic("town", name)` puts the game's name in front,
so two games that both use `test` get `town/test` and `coins/test`.

## World and entity

A world is a flat map from key to entity. Each entity has:

- a **value**: any JSON; objects are merged field by field by `set`;
- a **version** that grows with every accepted change;
- an optional **owner**: one connection. Only the owner may change an owned entity. `claim` takes ownership of a free
  entity, `release` gives it back, and a connection's ownership ends when the connection ends;
- a **life**: `persistent` (saved to disk) or `session` (deleted when the connection that made it leaves).

`player/<connection id>` is reserved: each connection has exactly one such entity, owned by itself and deleted when it
leaves. It holds what others should see of that connection, such as a position.

The Skwer server checks keys, sizes, ownership and limits. It does not check meaning: rules of the game live in the game
page. A client can lie, so Skwer is not for prizes or rankings.

A world is in memory while at least one connection is in it, and is written to disk every `--save`. When the last
connection leaves, it is written and leaves memory.

## Identity: player, connection, role

Skwer has three layers of "who", and they answer different questions.

| Layer | Answers | Proven by | Example |
|---|---|---|---|
| Player | Is this the same person as before? | A signature with the browser's key, or a guest secret | `p_Xk3…` |
| Connection | Which tab or program in this world, right now? | Being the WebSocket the Skwer server opened | `1a2b3c4d5e6f` |
| Role | What may this connection do here? | A ticket or an open rule | `play`, `watch` |

**Player.** On first use the Skwer client library makes an Ed25519 key pair in the browser and keeps it. In every
`hello` it signs a fresh random value from the Skwer server; the server derives the player id from the public key.
The private key never leaves the browser. Where browsers offer no key pairs (plain `http` on a non-local address), the
library uses a random guest secret instead, and the id starts with `g_`.

A player id is made by the player's own browser. It proves continuity ("the same browser as yesterday"), not who a
person is. A new browser, or cleared storage, is a new player. Real identity, such as an account, only exists in a game
backend.

**Connection.** Ownership, `player/...` entities and `life: "session"` entities belong to a connection, not to a player.
After a short drop (within `--grace`) the connection resumes with the same id and keeps all of that; after a longer one
it gets a new id and loses it.

**Role.** Decided when the connection joins, from its ticket or an open rule. On an open server, and for topics of a
code, every connection has the role `play`.

## Access on a closed server

A closed server (`--closed`) answers one question at every join: may this player open this topic? It looks for the
answer in this order:

1. Does the topic start with the prefix of a space? Then only that space decides (below).
2. Otherwise, does the topic end in a code? Then whoever names it may play.
3. Otherwise the join is refused with `unknown_topic`.

A space decides like this:

```text
join(topic, ticket?) from player P, page origin O
  │
  ├─ O not in the space's origins?            → refused: origin
  ├─ P banned in the space?                   → refused: banned
  ├─ no ticket:
  │    an open rule matches the topic?        → joins with the rule's role
  │    otherwise                              → refused: no_ticket
  └─ ticket:
       signed by a key of the space or by the Skwer server?   else bad_ticket
       for this space, this Skwer server, this topic?        else bad_ticket / wrong_topic
       for player P (if it names one)?                       else bad_ticket
       not expired?                                          else ticket_expired
                                              → joins with the ticket's role
```

There are three ways to get past it, and a space may allow any of them:

| Way | Who decides who may enter | Who signs the ticket | Fits |
|---|---|---|---|
| Access code | The operator, by handing out codes | The Skwer server, at `POST /tickets` | A game page without a backend |
| Game backend | The game backend's own login | The game backend, with a key registered on the space | A game with accounts |
| Open rule | Nobody: everyone | No ticket | Lobbies, demos, spectating |

A ticket is checked only when a connection joins. It never ends a game in progress; a ticket that runs out only matters
at the next reconnect, and the client library gets a fresh one by itself.

## Limits and who pays for them

Every world belongs to exactly one budget, and all worlds of a budget share it:

| Budget | Holds |
|---|---|
| A code | `maxPeers` (connections over all its worlds) and `maxBytes` (stored data over all its worlds) |
| A space | The same two, set by the operator per space |
| Open server | No shared budget; only the per-world and per-connection limits |

Per-world and per-connection limits apply everywhere: connections per world (`--max-peers`), entities per world
(`--max-entities`), size of a value (`--max-value`), messages per second per connection (`--rate`), connections per
address (`--ip-conns`). Not yet limited per space: the number of worlds open at once and the total message rate, so one
busy space can still slow down others on the same Skwer server.

## Trust boundaries

| Party | Trusted with | Never trusted with |
|---|---|---|
| Operator | Everything on the Skwer server | |
| Game backend | Deciding who enters its space's topics, through its signing key | Other spaces; the admin token |
| Game page | Its own player's key, a ticket, an access code the player typed | Anything the player could change: it is the player's code |
| Player | Their own connection | Other players' entities they do not own |

Secrets travel only where they are needed. Access codes and tickets go in request bodies and the WebSocket, never in a
page address, log or storage on disk; the Skwer server keeps only hashes of access codes. The private key of a player
stays in their browser; the private key of a game backend stays in that backend.

## Open questions

- A `host` role that may send others away or lock a world.
- Limits per space for worlds open at once and for messages per second, against one space slowing down another.
- Several Skwer servers behind one name: a space would then live on exactly one of them.
- Whether codes should become spaces of their own once nobody uses them, and then be removed.

# Skwer

Shared worlds for browser games, as simple as ntfy: pick a topic, and everyone who opens it is in the same world.
One Go binary, one JavaScript module, no accounts, no dependencies.

```sh
go run . serve
```

The built client is in the repository, so Go is all you need. Open http://localhost:8080 and one of the examples in two windows.

A game ships its own copy of the client, `/skwer.js`, and only connects to the server. It does not run code from it.

- [docs/llms.txt](docs/llms.txt): start here, also what to give to an agent
- [docs/API.md](docs/API.md): every call of the client
- [docs/CONFIG.md](docs/CONFIG.md): server options, HTTPS, saved worlds, testing with a phone
- [docs/PROTOCOL.md](docs/PROTOCOL.md): wire format
- [experiment/](experiment/README.md): can an agent integrate a game using only the specification?

## Development

Needs Go 1.24 and Node 22. `client/dist` is committed, because the Go binary embeds it: run the build before you commit.

```sh
npm install
npx playwright install chromium   # for the browser tests, or set CHROME_PATH to an installed Chrome
npm run build   # client, configuration table, server
npm test        # engine, documentation, examples
npm run check:3d -- ../my-folder   # grades an agent's game, see experiment/
```

The documentation is part of the tests. Blocks marked `js run` are executed and their `// =>` results compared, all blocks
are type-checked, and an option, call, message or error that is missing from the documents fails the build.

## Limits of this version

- Clients are trusted about what they own. There is no item ledger yet, so nothing here is safe to trade or to rank.
- `w.player` identifies a browser, but there are no roles, bans or invitations.
- One process per server. There is no limit on topics per address, so do not leave it open to strangers.

## Licence

[MIT](LICENSE). The 3D experiment contains a copy of [three.js](experiment/3d/THREE-LICENSE), also MIT.

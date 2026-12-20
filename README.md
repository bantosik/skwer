# Skwer

Shared worlds for browser games, as simple as ntfy: pick a topic, and everyone who opens it is in the same world.
One server jar, one JavaScript module, no accounts, no dependencies.

```sh
npm run server && bin/skwer serve
```

The server is written in Kotlin and needs Java 21 or newer; Gradle comes with it. The built client is in the repository.
Without Java: `docker build -t skwer . && docker run -p 8080:8080 -v skwer-data:/data skwer`, see
[docs/CONFIG.md](docs/CONFIG.md#running-in-a-container).
Open http://localhost:8080 and one of the examples in two windows.

A game ships its own copy of the client, from npm (`npm install @skwer/client`) or downloaded from the server as `/skwer.js`, and
only connects to the server. It does not run code from it.

- [docs/llms.txt](docs/llms.txt): start here, also what to give to an agent
- [docs/API.md](docs/API.md): every call of the client
- [docs/CONFIG.md](docs/CONFIG.md): server options, HTTPS, saved worlds, testing with a phone
- [docs/PROTOCOL.md](docs/PROTOCOL.md): wire format
- [docs/CONCEPTS.md](docs/CONCEPTS.md): what spaces, topics, worlds, players and tickets are, and how they relate
- [experiment/](experiment/README.md): can an agent integrate a game using only the specification?

## Development

Needs Java 21 and Node 22. The server is in `kotlin/`, without libraries besides the Kotlin standard library.
`client/dist` is committed, because the server jar contains it: run the build before you commit.

```sh
npm install
npx playwright install chromium   # for the browser tests, or set CHROME_PATH to an installed Chrome
npm run build   # client, server, configuration table
npm test        # engine, documentation, examples
npm run check:3d -- ../my-folder   # grades an agent's game, see experiment/
```

The documentation is part of the tests. Blocks marked `js run` are executed and their `// =>` results compared, all blocks
are type-checked, and an option, call, message or error that is missing from the documents fails the build.

## Releasing

1. Set the same version in `package.json` and in `VERSION` in `kotlin/src/main/kotlin/skwer/Main.kt`, run
   `npm run build`, and merge that.
2. Tag the merged commit on `main` and push the tag:

   ```sh
   git tag v0.3.0 && git push origin v0.3.0
   ```

CI then tests it, checks that the tag matches both versions, and publishes the image `ghcr.io/bantosik/skwer:0.3.0` and
the npm package `@skwer/client@0.3.0` with provenance. A version with a hyphen, such as `0.3.0-rc.1`, goes to npm's `next` tag.
npm trusts the workflow `ci.yml` of this repository in the environment `npm`, so there is no npm token to keep.

Every commit merged to `main` also gets an image, `ghcr.io/bantosik/skwer:sha-<full commit hash>` (and `:main` for the
newest), for amd64 only. A server that pins a commit, such as skwer.cloud, pulls that instead of building it. GitHub
makes a new package private: once, after the first image is published, open the package `skwer` under Packages on your
GitHub profile, Package settings, and change its visibility to public, so a server can pull it without a login.

Setting that up, once: create the free npm organization `skwer` on npmjs.com (Add Organization, for public packages).
npm allows trusted publishing only for a package that exists, so publish the first version by hand (`npm login`, then
`npm publish` on `main`). Then on npmjs.com open the package, Settings, Trusted Publisher, GitHub
Actions, and enter owner `bantosik`, repository `skwer`, workflow `ci.yml`, environment `npm`. Under Publishing access
choose to disallow tokens. To approve each release by hand, add yourself as a required reviewer of the environment `npm`
in the repository's Settings, Environments.

Every action, tool and base image the build uses is pinned to an exact commit, version or digest; Dependabot proposes
updates weekly, see `.github/dependabot.yml`. The npm package has no dependencies, and a test keeps it so.

## Limits of this version

- Clients are trusted about what they own. There is no item ledger yet, so nothing here is safe to trade or to rank.
- `w.player` identifies a browser, not a person: a ban on a closed server holds only as long as that browser keeps its key.
- One process per server. For strangers run it with `--closed`, see [docs/CONFIG.md](docs/CONFIG.md#closed-server): then only
  topics of spaces you made open, with a ticket or an access code. One address can hold `--ip-conns` connections, see
  [docs/CONFIG.md](docs/CONFIG.md#connections-per-address).

## Licence

[MIT](LICENSE). The 3D experiment contains a copy of [three.js](experiment/3d/THREE-LICENSE), also MIT.

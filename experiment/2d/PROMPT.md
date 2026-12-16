# Task for the agent

`game/index.html` is a finished single-player game. Make it multiplayer with Skwer:
people who open the same address share one depot.

- Skwer specification: `http://localhost:8080/llms.txt`. It is the only source you need.
- The topic is the part of the page address after `#`. The server is `localhost:8080`, unless the
  address has `?server=host:port`. Ship the client with the game: save `http://localhost:8080/skwer.js` as
  `game/skwer.js`, and never load code from `?server=`.
- Apart from that file, edit only `game/index.html`. Keep the controls and the look. Other players are drawn in another colour.
- Everything that exists once in the depot exists once for everybody: boxes, the cat, the lamp and the
  delivered count. A box can be carried by one person at a time.
- The depot is still as it was left when people come back later.
- Keep `window.game.debug()` truthful. It returns what this window shows, with every other player
  in `others` as `{ x, y }`.

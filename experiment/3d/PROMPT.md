# Task for the agent

`game/index.html` is a finished single-player 3D game. Make it multiplayer with Skwer:
people who open the same address share one yard.

- Skwer specification: `http://localhost:8080/llms.txt`. It, and the pages it links to, are the only sources you need.
- The topic is the part of the page address after `#`. The server is `localhost:8080`, unless the
  address has `?server=host:port`. Ship the client with the game: save `http://localhost:8080/skwer.js` as
  `game/skwer.js`, and never load code from `?server=`.
- Apart from that file, edit only `game/index.html`. Keep the controls and the look. Other players are drawn in another colour.
- Everything that exists once in the yard exists once for everybody: the ball, the carts, the lift, the paint, the goals
  and day or night. Everyone can kick the ball at any time. One person at a time drives a cart.
- Others see paint while it flies, not only when it has landed.
- It has to look right: nothing jumps back, and the ball returns to the centre after a goal without rolling there.
- The yard is still as it was left when people come back later.
- Keep `window.game.debug()` truthful. It returns what this window shows, with every other player
  in `others` as `{ x, z }`, and everybody's flying paint in `shots`.

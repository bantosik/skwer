# Experiment: can an agent integrate a game from the specification alone?

Two games: `2d` (a depot with boxes, a cat and a lamp) and `3d` (a yard with a ball, carts, a lift and paint).

1. Start the server: `go build -o bin/skwer . && ./bin/skwer serve`. Keep saving on, the task needs it.
2. Copy `2d/game/` or `3d/game/` to an empty folder **outside this repository**, so the agent sees neither `reference/` nor
   the sources.
3. Give the agent that folder and the text of `PROMPT.md`. It needs to reach `http://localhost:8080`.
4. Grade the result: `node experiment/3d/check.mjs /path/to/that/folder`.

The graders play in several Chrome windows. The untouched games pass 1 of 11 and 0 of 12, the solutions in `reference/` all.
Every misunderstanding of an agent is first of all a bug in `docs/llms.txt`.

## Runs

| Game | Documentation | Result | Time | What the agent had to solve itself |
|---|---|---|---|---|
| 2d | 0.1.0 | 11/11, five gradings | 13.5 min | Old writes moving things others took after a long loss; things stepping back after `release`; teleports gliding. Fixed in 0.2.0. |
| 3d | 0.2.0 draft | 12/12, five gradings | 18 min | No recipe for a ball anyone can kick or for bullets; clock up to 100 ms off on a slow line. Fixed in 0.2.0. |

The integrated games are in `results/`. They were made when the task still said to load the client from the server; now a
game has to ship its own copy. Both agents were Claude models started from the same session that wrote Skwer, with
only the folder and the address. Other models are untested.

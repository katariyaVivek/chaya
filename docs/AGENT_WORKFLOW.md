# How agents work on Chaya

How a coding agent, or a person directing several, takes a piece of work from request to merged PR here. It comes from
what went wrong and right in practice (the expired-address work, #168 and #169, took about two hours where one should
have done), and from Lauren Tan's ("poteto") account of shipping thousands of PRs a month with agents: invest in the
environment first, and the agents can be trusted with more.

## 1. Verify first

`python3 scripts/verify.py` is how every agent checks its work: it sets up what it needs, runs CI's checks for what
changed, and gives one answer (see [`BUILD_AND_TEST.md`](BUILD_AND_TEST.md#tests)). Do not set up an SDK, a compiler's
libraries or placeholder folders by hand inside a task; if the kit cannot do something, make the kit do it, in its own
PR. A cloud environment runs `python3 scripts/verify.py --setup` as its setup script, so a session starts ready.

What the kit cannot run here (the emulator walkthrough, the Windows installer and tour) runs in CI: open the PR as a
draft early, with `ui-check` where CLAUDE.md asks for it, and let CI report while the work goes on.

## 2. Who does what

Route work by how hard it is to get right, not by what a model costs. A cheap model that needs four rounds of review
costs more than a strong one that needs one.

| Work | Who |
|---|---|
| Design; anything with state, concurrency, ordering, migrations or one-way doors (data loss) | the strongest model, itself |
| Bounded work a test decides: parsers, ports between the apps, mechanical refactors, copy, docs, test scaffolding | a cheaper delegate, given the failing tests |
| Review of a design or a diff | a different model from the one that wrote it (Codex works well): fresh eyes find what the author's own reasoning hides |

Work runs in parallel only when it touches separate files and lands as separate PRs (the phone and Windows halves of
one change are a good split). Each delegate works in its own worktree and never pushes; the orchestrator verifies and
pushes.

## 3. Design before code, for anything risky

Before code that changes state or ordering, write a short design: the invariants (what must always be true), the order
of operations and why (for example: delete rejected bytes, then store the fresh address, then fetch), every way in
(first start, resume, Try again, a restart), and the tests that prove each. Have a second model attack the design; one
call costs minutes. Most of the four review rounds on #169 were problems a design review would have found before any
code existed.

## 4. Tests are the contract

A delegate gets the failing tests, or the list of them, up front, and is done when they pass and the kit is green. A
new test is run once with its fix taken out and seen to fail; "it would fail" is not enough (CLAUDE.md, Working rules).

## 5. Review in bounded rounds

- The reviewer reports every must-fix it can find in one pass, ranked, each with a file and line and a concrete way it
  fails. Check each claim in the code before acting on it: reviews and failing tests are sometimes wrong: all four
  of #168's first test failures were broken test setups, not bugs.
- Reject what conflicts with a decision already made, and say why (the two apps behave the same on purpose).
- Two rounds. If must-fix problems remain after the second, the work goes back to the strongest model, which fixes it
  itself rather than relaying another round.
- A problem older than the change is noted in the PR and becomes its own piece of work, not more scope.

## 6. Learn from every PR

When a PR lands, ask where the agent needed correcting and turn the answer into something that stops it next time:
a test, a lint rule, a type, a check in the kit, or a line under *Things that have bitten us* in CLAUDE.md. Fix the
environment, not the one agent. Prefer a check that fails over a sentence that asks.

## Using Codex from a session

OpenAI's Codex CLI runs headless on a ChatGPT plan, as a reviewer or a delegate.

- Sign in once per container: `codex login --device-auth`, then the person enters the code at
  auth.openai.com/codex/device (ChatGPT's Security settings must allow device-code sign-in). The login lives in
  `~/.codex/auth.json`; never commit or copy it anywhere.
- Always close its input: `codex exec ... < /dev/null`. Without it, it waits for more input and does nothing.
- Pick the model and effort for the job: `-m <model> -c model_reasoning_effort=<low|medium|high>`. A capable model
  at high effort for review and design critique; a faster one at medium for bounded code.
- Its sandbox: `-s read-only` for review; `-s workspace-write` to edit, which also blocks the network, so tests that
  start a local server fail there. Add `-c sandbox_workspace_write.network_access=true` when it must run them, and
  never trust its test report without running the kit yourself.
- Keep its context across rounds with `codex exec resume <session id> ...`; the id is in the first lines of its output.
  Write its final message to a file with `-o <file>`.

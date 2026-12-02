# Agent scorecard

One row per PR an agent did, so the way agents work here ([`AGENT_WORKFLOW.md`](AGENT_WORKFLOW.md)) is judged by
what it cost and what it caught, not by impressions. Add the row in the PR itself, and fill in *Bugs after merge*
when one turns up.

- **Time:** from the start of the work to the PR being ready to merge (all checks green), wall clock.
- **Review rounds:** rounds of review on the design and the diff, by a second model or a person, until no must-fix
  was left.
- **CI failures:** failed CI runs on the PR's branch, cancelled runs not counted.
- **Bugs found:** real bugs found before merge, by review, by the model or by a test; claims that were checked and
  turned out wrong are not counted.
- **Bugs after merge:** found once it was merged, with the PR or issue that found it.
- **Claude usage:** the share of the plan's limit, where the session showed it; otherwise the models used.

| PR | Date | What | Time | Review rounds | CI failures | Bugs found | Bugs after merge | Claude usage | Workflow |
|---|---|---|---|---|---|---|---|---|---|
| [#168](https://github.com/katariyaVivek/chaya/pull/168), [#169](https://github.com/katariyaVivek/chaya/pull/169) | 2026-12-01 | An expired YouTube or site address is looked up again and resumed, on Windows and Android (the baseline) | about 2 h | 4 (Android), 3 (Windows) | 0 | 7 | none known | Sonnet, then Opus; not measured | Before AGENT_WORKFLOW.md: Sonnet subagents wrote the concurrency code and reviewed rounds by relay; Opus took it back; the TLA+ model found the double-tap race after four reviews missed it |
| [#172](https://github.com/katariyaVivek/chaya/pull/172) | 2026-12-02 | A pause, removal or Try again stands through a new download's first store, a finished picture and a join (Android) | about 2.5 h active (spread over two sessions; about 1 h of it waiting on Maven Central's 429s, CI round trips and Codex sign-in) | 2 (Codex) | 1 (the device job's NDK download, passed on its one re-run); the deliberate tests-before-fix runs not counted | 12: 3 races by the model (first store, picture to sound, join), 5 by Codex's first round, 4 by its second; 6 older ones recorded for separate work | none known | Opus only, in the main chat; not measured | AGENT_WORKFLOW.md: model extended first (TLC), each path replayed as a test and seen failing on CI, then the fix; Codex gpt-6.2-astra at high effort reviewed design and diff together (it was not signed in before the code), two rounds, the second's findings fixed in the main chat; Android tests ran on CI because the container's Gradle was refused by Maven Central |

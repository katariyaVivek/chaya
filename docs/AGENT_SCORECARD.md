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

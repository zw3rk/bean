# Runbook — the 50-commit tech-debt ritual (rule 7)

`make tech-debt-check` compares the current commit count against
`.tech-debt-baseline`. When it reports **DUE** (≥ 50 commits since the last
sweep), do a deliberate sweep before adding more features.

## Checklist

1. Branch: `git checkout -b tech-debt/<n>`.
2. **Dead code / TODOs** — remove unused code; triage every `TODO`/`FIXME`
   (including any `FIXME CLAUDE:` review notes — fix and delete them).
3. **File size** — split any source file over ~1000 lines (rule: keep files small).
4. **Tests** — fill coverage gaps surfaced by `make lint` (test-pairing); ensure
   every bug fixed since the last sweep has a regression test (rule 9).
5. **Dependencies** — audit; confirm runtime deps are still crypto-only (rule 10).
6. **Docs** — reconcile `lode/` with reality; close resolved **OPEN:** items;
   review ADRs for anything now superseded.
7. **Performance** — re-check the footprint harness (RSS/heap) hasn't regressed.
8. Record the new commit count: `git rev-list --count HEAD > .tech-debt-baseline`
   and commit that.
9. Merge `tech-debt/<n>` into `master`.

Keep the sweep focused and time-boxed; large refactors get their own ADR.

# Goal Rnn: <TRACKER> — <module/theme title>

- **Goal ID:** `Rnn-<TRACKER-MODULE-THEME>`
- **Kind:** tracker remediation (source: <TRACKER>.md @ <HEAD sha or "local file, snapshot <path>">, curated <date> by /tracker-remediation)
- **Status:** open
- **Rework rounds:** 0
- **Wave class:** BUILD-slice | full-gate (full-gate when any Target Module is consensus, a ledger, storage, or security-relevant: coordinator runs `make check`)
- **Target Modules:** <bean-platform|benchmark|cbor|consensus|crypto|crypto-ffi-sodium|ledger-byron|ledger-conway|ledger-dijkstra|network-mux|network-protocols|node-app|node-diagnostics|node-diffusion|node-observability-api|plutus-uplc|storage|testkit; "root" for Makefile/settings.gradle.kts/config entries>
- **Reference Docs:** <lode/decisions/ ADRs / lode/research/ / upstream pins relevant to the theme>

---

## Objective

<One paragraph: what this batch fixes, why the entries group together, and
any shared mechanism or invariant behind them. Note upstream comparison
sources (Haskell cardano-node/ledger pins) when the entries came from an
HC/RV-style pass.>

## Entries (owned — quoted verbatim from the tracker; the Id is the provenance)

- `` | M6 | confirmed | high | Seal publishes the next segment before the previous one is forced | `storage/src/main/java/.../ImmutableDb.java:402-403` | ``
- `` - [ ] **HC17. [medium] [ledger] ...** ``
- ...

## BLOCKED (not dispatched — recorded for the user)

- `` | PF42 | confirmed | ... | ... | `` — blocked because: <needs authorization / ADR revision in lode/decisions/ / upstream pin / new dependency / needs a regression test or fixture change (tests are data)>
- ...

## Rules (binding — AGENTS.md is the constitution)

You are running in your own git worktree; commit on the current branch.

1. **Verify each entry against the current code before fixing it.** Read the
   cited `file:line` and any cited upstream reference; DEFECTS.md locations
   may predate the `io/iog/cardano/bean` → `com/zw3rk/bean` rename —
   re-resolve the path, never "fix" a stale path. If an entry is a false
   positive, change no code for it: report it under `REFUTED:` with one
   line of evidence.
2. **Fix minimally and idiomatically**, matching the surrounding module
   style under `com.zw3rk.bean`. Inline comments only for non-obvious
   cryptographic invariants or FFM memory-safety contracts. Never weaken a
   protocol, consensus, ledger, rollback, or chain-sync semantic check to
   make a candidate pass — fix the code or block the entry.
3. **Tests, golden vectors, and conformance fixtures are data.** Never edit
   anything under `**/src/test/**`, `**/src/propertyTest/**`,
   `**/src/integrationTest/**`, or `**/conformance/**`. If a fix needs a
   regression test or a fixture change, list that entry under `BLOCKED:` in
   your Report instead of deciding.
4. **PERF/PF entries are instrument-first**: measure before and after
   (state method, workload, environment, numbers) and put the result in
   your Report. No unmeasured performance claims, no fabricated numbers.
5. **Move-to-done flip (DEFECTS.md rows — never tick, never rewrite).**
   DEFECTS.md and DEFECTS.done.md are local, git-excluded files
   (`.git/info/exclude`): they are absent from your worktree and never part
   of your commits. After your fix commits exist, edit the repo-root copies
   (the absolute paths given in your goal header) directly, re-reading each
   file immediately before editing it:
   (a) remove exactly your owned rows from `DEFECTS.md`'s `## Index`
   table, whole-line exact-match deletions;
   (b) append those same rows verbatim to the end of `DEFECTS.done.md`'s
   `## Index (done rows)` table — every cell unchanged except Status, which
   reads `confirmed` for entries you fixed (the convention every fixed row
   there already follows) or `refuted` for entries you refuted with
   evidence;
   (c) if an owned Id also has a detailed checkbox entry in a DEFECTS.md
   pass section, tick `- [ ]` → `- [x]` in place and append
   ` — fixed: <commit sha>` (or ` (refuted: <one-line evidence>)`);
   detailed entries stay in their section.
   Never delete, edit, reorder, or move a row or entry you do not own;
   rows appended by external processes since your goal was curated stand.
   Never touch `GLM-DEFECTS.md`, `AGENTS.md`, or anything under `lode/`.
6. **Commits.** One atomic commit per entry (or tight group), conventional
   prefix, with the tracker Id in the subject, e.g.
   `fix(ledger-dijkstra): refuse removed stake certificates (fixes M4)`.
   Author AND committer of every commit must be
   `Moritz Angermann <moritz@zw3rk.com>` (check `git log --format='%an <%ae> %cn <%ce>'`
   before reporting); sign commits (`git commit -S`); never add
   `Co-authored-by:`, `Signed-off-by:`, "Generated with/by", or 🤖 lines —
   `scripts/check-commit-trailers.sh` refuses them. Green gate before every
   commit. Do not push.
7. **Gate (run inside this worktree).** BUILD-slice waves:
   `nix develop -c gradle :<module>:check` for each Target Module. Full-gate
   waves: `make check`. Never wrap `make` in `nix develop -c` (dev-shell
   make targets hang agent sessions).
8. **Never guess on authorization or design questions.** If an entry needs
   an upstream-pin change, an ADR revision (`lode/decisions/`), a new
   dependency, or a protocol decision, mark it blocked in your Report or
   raise an ESCALATION instead of deciding.

## Acceptance

1. Every owned entry is fixed-with-gate-green or refuted-with-evidence;
   nothing else in any tracker changed (the coordinator diffs pre-dispatch
   snapshots to prove it).
2. The wave's gate (Rule 7) is green in this worktree.
3. Commit log maps 1:1 onto the entry list, every fix subject referencing
   its Id; identity and trailers clean over the whole range.
4. A read-only senior reviewer (`astra` via codex) will verify this branch
   against this goal file before it is merged to master with a labeled
   no-ff merge (`merge: remediation/<stem> — ... (resolves <Ids>)`).

## Report (worker fills — keep to this shape)

```
FIXED:      <tracker Id> — <one line> (commit <sha>)
REFUTED:    <tracker Id> — <one-line evidence>
BLOCKED:    <tracker Id> — <reason>
ESCALATION: <question needing a senior/user ruling, or "none">
```

## Rework (coordinator appends verifier findings on FAIL)

## Advisory (coordinator appends senior rulings on ESCALATION)

## Review (coordinator appends the one-line verifier verdict on PASS)

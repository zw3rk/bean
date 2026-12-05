---
name: tracker-remediation
description: >
  Drain the cardano-bean trackers: cluster open DEFECTS.md rows (C/M/ZD/PF
  series and the pass sections) plus PERF backlog items into
  `goals/remediation/Rnn-*.goal` work orders, dispatch muse-spark
  contributor workers (model `muse-spark-1.3` with `--contributor-mode on`)
  to fix them concurrently in their own git worktrees, adversarially verify
  every branch with a read-only astra reviewer via the codex CLI, and land
  PASSes on master with labeled no-ff merge commits. Handles false-positive
  refutations, worker escalations, bounded rework loops, and open-count
  reconciliation. Use when the user asks to fix or drain tracker entries,
  run a fix/remediation wave or workflow, dispatch muse workers over goals,
  keep working the DEFECTS/PERF backlog, or burn down ZD/PF/HC items.
  Invoke as `/tracker-remediation [tracker ...] [max-goals=N]`.
---

# Tracker Remediation (cardano-bean)

Turn the bean trackers into muse-executable work orders and land them under
senior review, in a loop. The orchestrator (you) are the coordinator: you
curate, dispatch, verify, merge, and reconcile — you never fix tracker
entries yourself.

```
trackers ──> CURATOR (you) ──> goals/remediation/Rnn-*.goal
                                   │
                                   v  muse exec --model muse-spark-1.3 --contributor-mode on
                                      --trust-workspace --yolo --worktree create
                             WORKERS (concurrent, isolated .muse/worktrees/*)
                                   │
                                   v  codex exec -m gpt-6-astra -s read-only
                             VERIFIER (read-only, per goal)
                                   │
                     PASS ────────┴──────── FAIL ──> rework (<= 2 rounds) ──> blocked
                       │
                       v
             labeled no-ff merge to master, re-read counts, loop
```

Provenance: ported from redeye `.skills/tracker-remediation` (first
end-to-end run there pending; muse dispatch hardening 2026-11-21 included);
bean calibration pending.

## Roles and write-boundaries

| Role | Engine | May write | Never writes |
|---|---|---|---|
| Curator | this session | `goals/remediation/*.goal` (new + Status/Rework/Advisory edits) | source, tests, tracker rows, `lode/` |
| Worker | `muse exec --model muse-spark-1.3 --contributor-mode on` (in its own worktree) | source under its Target Modules, its owned tracker rows (move-to-done for DEFECTS — see below), its goal's `## Report` | tests/vectors/conformance fixtures, `GLM-DEFECTS.md`, `AGENTS.md`, `lode/`, other tracker rows, other goals, dependencies, module boundaries |
| Verifier | `codex exec -m gpt-6-astra -s read-only` | nothing (read-only) | everything |

These boundaries are the whole safety model: the only tracker edits a worker
may make are exact-match, whole-line operations on entries owned by exactly
one goal, so external appends and sibling goals can never be clobbered.
Workers only ever run in their own muse worktrees; the coordinator lands
from a clean master. Dirty trees are off-limits.

## Constitution (AGENTS.md is binding)

- Remediation waves are BUILD slices: run the affected-module checks. A wave
  that touches **consensus, ledger, persistence, or security** code
  escalates to the full `make check` gate (the HARDEN trigger in AGENTS.md).
- **Tests and conformance fixtures are data.** Workers never edit
  `**/src/test/**`, `**/src/propertyTest/**`, `**/src/integrationTest/**`,
  or `**/conformance/**` — a fix that needs a regression test or fixture
  change goes in the goal's `## BLOCKED` for the user, not into the diff.
- Every commit (worker and coordinator alike) has author AND committer
  `Moritz Angermann <moritz@zw3rk.com>`, is signed, carries no attribution
  trailers (`Co-authored-by:`, `Signed-off-by:`, "Generated with/by", 🤖 —
  what `scripts/check-commit-trailers.sh` refuses), and fix commits
  reference the tracker Id they resolve (`(fixes <Id>)` in the subject —
  house convention; the related fail-closed mechanism pins live-critical
  fix SHAs in `scripts/required-fix-commits.txt`, enforced at deploy time
  by `scripts/check-required-fix-ancestry.sh`).
- ADRs live in `lode/decisions/`. Never fabricate run statistics; PERF
  entries are instrument-first (measure before and after, report numbers).

## Tracker conventions (read before curating)

- **`DEFECTS.md` (956KB) is a table** `| Id | Status | Severity | Finding | Location |`
  in its `## Index` (C/F/U/M single-letter rows, `PF1`–`PF129` performance
  findings, `ZD1`–`ZD237` deep-pass rows), followed by per-pass sections
  whose entries are detailed checkboxes (`- [ ] **HC17. ...**`,
  `- [x] **RV1. ...** — FIXED <sha>`). HC = Haskell-comparison, DC/FR/AC =
  later passes, FR/AC are register tables the worker never edits.
- **Resolving an Index row does NOT tick a checkbox — the row MOVES
  VERBATIM from `DEFECTS.md` to `DEFECTS.done.md`** (whole-file split since
  2026-11-09). The worker "flip" is: remove exactly the owned rows from
  `DEFECTS.md`'s `## Index` AND append them unchanged to the end of
  `DEFECTS.done.md`'s `## Index (done rows)` — every cell identical except
  Status, which reads `confirmed` for fixed entries (the convention every
  fixed row there already follows) or `refuted` for refuted ones. A
  detailed checkbox entry for an owned Id is ticked in place
  (`- [ ]` → `- [x] — fixed: <sha>` / `(refuted: <one-line evidence>)`);
  detailed entries never move sections.
- **`DEFECTS.md` and `DEFECTS.done.md` are local, git-excluded files**
  (`.git/info/exclude` lines 38/42): they are absent from worker worktrees
  and never appear in any commit or merge. The worker performs its flip on
  the repo-root copies by absolute path; because they are unversioned,
  tracker-file merge conflicts cannot occur — instead the coordinator
  snapshots both files at dispatch and diffs the snapshots at verification
  (union-of-flips in these terms: the worker's owned-row removals stand,
  AND any rows appended externally after dispatch stand; a lost flip is
  caught by the snapshot diff and re-applied by the coordinator).
- `GLM-DEFECTS.md`: provenance for already-double-verified items; **never
  edited by anyone in this pipeline.**
- `PERF.md`: Part I is the measured-results record (context, never
  rewritten by workers); Part II's static findings are tracked as the PF
  rows in `DEFECTS.md` — curate those, not the prose.
- `TODO.md`: user-owned items (`[queue]`/`[ask]`/`[step N]`/`[release]`);
  in scope only when the user names them; a resolved TODO item is marked
  `[done]` in place.
- QUALITY/STYLE/ARCHITECTURE/FORMAL/FUZZ/OVERFIT.md (table `| Id | Status |
  Severity | Category | Finding | Location |`) do not exist yet. When one
  appears AND the user names it, the convention is: **resolved rows stay in
  place with Status `done`** (no move-to-done) unless the file grows huge
  enough to repeat the DEFECTS split — that split is the user's call, not
  the coordinator's.

## Preflight

1. `command -v muse codex` — both CLIs on PATH, else stop and report.
2. On `master` with no modifications to tracked files
   (`git status --porcelain` shows nothing except untracked paths like
   `.skills/` — the git-excluded trackers never show; that is expected).
3. **Goals home (decision, made once):** bean has no `goals/` directory.
   First use creates `goals/remediation/` with `mkdir -p`, plus a
   `goals/remediation/.gitignore` containing the single line `.logs/` (do
   not touch the root `.gitignore`), then `mkdir -p goals/remediation/.logs`.
   Because adding a top-level directory to this boundary-guarded repo is a
   repo-shape change, immediately run `make policy-check` (or at minimum
   the shape assertions it wraps: `boundary-check` plus the file-existence
   checks in the Makefile target). If the shape gate objects to `goals/`,
   fall back to `lode/plan/remediation/` as the goals home and update the
   paths in this skill, `scripts/*.sh`, and the references. This is stated
   here so the decision is auditable; do not re-litigate it per run.
4. Next goal number:
   `ls goals/remediation/R*.goal 2>/dev/null | sed 's/.*R\([0-9]*\).*/\1/' | sort -n | tail -1`.

## Stage 1 — Curate

1. **Re-read every in-scope tracker fresh.** Default scope: `DEFECTS.md`
   (all open Index rows including PF and ZD, plus open checkboxes in the
   pass sections) with `PERF.md` Part II as context; add `TODO.md` only
   when the user names it. Add QUALITY/STYLE/ARCHITECTURE/FORMAL/FUZZ/
   OVERFIT only when they exist AND the user names them. Skip files that
   do not exist.
2. **Skip owned entries**: an entry whose Id is already quoted in any
   existing `goals/remediation/*.goal` whose Status is `open`/`dispatched`/
   `verifying`/`rework` belongs to that goal. Check with
   `grep -F "<Id>" goals/remediation/*.goal` (match the Id token, e.g.
   `| M6 |` or `**HC17.`, not a substring that collides).
3. **Cluster** open entries by `tracker × module × theme` (shared
   mechanism, not just shared directory) into batches of 5–15 entries.
   Priority: critical/high before medium before low; DEFECTS correctness
   before PF performance (PF rows are "structural and unprofiled" —
   instrument-first). A wave (goals dispatched together) must have
   **pairwise-disjoint owned source files**; tracker rows are disjoint by
   construction (each Id assigned once). Entries needing user
   authorization, an ADR revision (`lode/decisions/`), an upstream-pin
   change, or a new dependency go in the goal's `## BLOCKED` section —
   never silently dropped, never dispatched.
   For >200 open entries in scope (the normal case — DEFECTS.md alone
   carries ~600), fan the clustering out to `worker` subagents (one per
   tracker/section, `references/cluster-scout-prompt.md`) and assemble;
   otherwise cluster directly.
4. **Write** one `goals/remediation/Rnn-<tracker>-<module>-<theme>.goal`
   per batch from `references/goal-template.md`. Entries are quoted
   **verbatim, Id included — the Id IS the provenance** (it carries the
   upstream `file:line` the worker needs; note DEFECTS.md paths may
   predate the 2026-11-12 `io/iog/cardano/bean` → `com/zw3rk/bean` rename:
   the worker re-resolves the path, the Id is immutable).
5. **Commit**: `docs(goals): curate Rnn..Rmm from <trackers> (<k> entries, <j> blocked)`.

## Stage 2 — Dispatch workers

1. Pick the wave (disjoint files, `max-goals` caps its size, default 4).
2. **Snapshot the local trackers** (they are git-excluded; this snapshot is
   the verification baseline):
   `mkdir -p goals/remediation/.logs/<stem>.pre && cp DEFECTS.md DEFECTS.done.md goals/remediation/.logs/<stem>.pre/`
   (plus TODO.md when in scope).
3. For each goal, launch in the background (Bash `run_in_background`; wait
   on completion events, never poll):

   ```sh
   .skills/tracker-remediation/scripts/dispatch.sh R07-storage-seal-perf
   ```

   which runs `muse exec --model ${MUSE_MODEL:-muse-spark-1.3}
   --contributor-mode ${MUSE_CONTRIB:-on} --reasoning-effort
   ${MUSE_EFFORT:-high} --trust-workspace --yolo --parallel-tool-calls
   --workspace "$REPO" --worktree create --worktree-base ${MUSE_BASE:-master}
   --prompt-file <goal> --json`.
4. Record the goal's worktree/branch. **Parse the first line of the JSONL
   log** (`goals/remediation/.logs/<stem>.log`):
   `muse: workspace root: <path> (explicit)` — muse worktrees live at
   `.muse/worktrees/<date>-<hex>` under the repo root, on branch
   `muse/session-<uuid>` based at the dispatch-time master. They appear in
   `git worktree list` only while alive and are cleaned up after a failed
   run, so parse the log's first line (or keep a stem→worktree map) rather
   than relying on `git worktree list` alone. `muse exec` buffers stdout
   until completion; for live progress read
   `~/.local/share/muse/sessions/YYYY/MM/DD/<session-id>/session.jsonl`
   (found via `~/.local/share/muse/runtime/muse/sessions/`).
5. Set the goal's `Status:` to `dispatched`.

A worker finishing with zero commits on its branch (crash, refusal, sandbox
block) is retried **once**; a second empty run sets `blocked` with a log
pointer. Workers that hit an authorization/design question stop and write
an `ESCALATION:` block in `## Report` instead of guessing.

## Stage 3 — Verify and land

For each finished worker, in completion order:

1. **Mechanical gate** (coordinator, before any review):
   - **Build gate.** BUILD slice (wave touches no consensus/ledger/
     persistence/security module): affected modules only —
     `nix develop -c gradle -p <worktree> :<module>:check ...` for each
     Target Module (`check` covers `test` + `propertyTest`). Full gate
     (consensus/ledger/persistence/security waves, or the goal says full):
     `make -C <worktree> check` (forces `--rerun-tasks`, JUnit-evidence
     gate, `test-report`; integrationTest suites are NOT in it). Bean has
     no `./gradlew` wrapper and no gradle on PATH — gradle comes from the
     Nix dev shell, hence the `nix develop -c gradle` prefix (non-
     interactive, verified working). Never wrap `make` itself in
     `nix develop -c` (dev-shell make targets hang agent sessions);
     `make -C <worktree> check` enters the shell only for its gradle line.
   - **Commit identity and trailers** (what
     `scripts/check-commit-trailers.sh` refuses, scoped to the range):
     `git -C <worktree> log --format='%an <%ae>%n%cn <%ce>' master...HEAD | sort -u`
     prints exactly `Moritz Angermann <moritz@zw3rk.com>`, and
     `git -C <worktree> log --format=%B master...HEAD | grep -niE '^(Co-authored-by|Signed-off-by)[[:space:]]*:|Generated[[:space:]]+(with|by)|Co-authored|🤖'`
     is empty.
   - **No test/fixture edits**:
     `git -C <worktree> diff --name-only master...HEAD -- '**/src/test/**' '**/src/propertyTest/**' '**/src/integrationTest/**' '**/conformance/**'`
     is empty.
   - **Flip hygiene**: `diff` the Stage-2 snapshots against the current
     repo-root `DEFECTS.md`/`DEFECTS.done.md` — only owned rows moved
     (removed here, appended there), only owned checkboxes ticked.
   - The branch has commits whose subjects reference the goal's Ids.
   - `scripts/verify.sh` automates the identity/trailer/test-diff checks
     (fail-fast) and embeds the tracker deltas in the review prompt. Any
     failure → `rework` (below) with the failure appended to the goal.
2. **Senior review**: from inside the worktree, run

   ```sh
   .skills/tracker-remediation/scripts/verify.sh R07-storage-seal-perf <worktree> [base=master]
   ```

   which streams `references/verifier-prompt.md` + the goal file + the
   commit range (+ the mechanical results and tracker deltas) to
   `codex exec -m gpt-6-astra -s read-only -` (the global ground rules
   require passing the astra model id explicitly; override via
   `ASTRA_MODEL`). The verdict is `PASS` or `FAIL` with per-entry findings.
3. **On PASS**: land from a clean `master` in the main checkout with a
   **labeled no-ff merge** (house style — see `git log` for
   `merge: fix/... — ...` precedents):

   ```sh
   git merge --no-ff <branch> -m "merge: remediation/<stem> — <one-line summary> (resolves <Ids>)"
   ```

   where `<branch>` is the worker's `muse/session-<uuid>` branch and
   `<stem>` the goal stem. The merge commit carries the house identity and
   no trailers. A conflict on a *tracked* tracker (TODO.md, or the future
   QUALITY-family files) resolves as the **union of flips** — the worker's
   owned-row changes stand AND any rows appended on master after branching
   stand; never delete a row the goal does not own. The git-excluded
   DEFECTS files cannot conflict (no merge carries them); their post-land
   truth is the worker's repo-root flip already verified against the
   snapshots. Set `Status: landed`, append the one-line verdict to
   `## Review`, and drop the worktree (`git worktree remove`). If a landed
   fix is live-critical (the class `scripts/required-fix-ancestry.sh`
   exists for — consensus/ledger divergence, chain-sync integrity), append
   `<40-hex-sha> <one-line reason>` to `scripts/required-fix-commits.txt`.
4. **On FAIL**: append the findings to `## Rework`, bump `Rework rounds:`,
   set `Status: rework`, and re-dispatch (same goal, workers see the
   Rework section). After 2 rework rounds set `Status: blocked` and report.
5. **On ESCALATION**: run `codex exec -m gpt-6-astra -s read-only` with
   `references/escalation-prompt.md` + the question + the relevant
   sources; append the ruling to `## Advisory`. If it unblocks the goal,
   amend the spec and re-dispatch; if it needs the user, set
   `Status: blocked`.

## Stage 4 — Reconcile and loop

1. Re-read the trackers (external processes may have appended) and report
   open counts per tracker (`grep -c '^| ' DEFECTS.md` minus header lines
   for Index rows; open checkboxes with `grep -c '^- \[ \]'`). There is no
   `make dashboard` here — the counts come from the files just re-read,
   and they are reported, never estimated.
2. Loop back to Stage 1 while actionable unowned entries remain.
3. Stop and report when: no actionable entries remain, everything left is
   blocked, or `max-goals` is exhausted. The report lists, per goal:
   landed entries (tracker + Id + file:line), refutations, reworks,
   blocks, and open counts per tracker. Cite measured numbers only —
   never fabricate run statistics.
4. Suggest `/adversarial-audit` (`.skills/adversarial-audit`) when a
   tech-debt sweep comes due — `make tech-debt-check` reports it against
   `.tech-debt-baseline` (threshold 50) — or when 50+ commits have
   accumulated since the last adversarial audit, before further waves.

## Command reference

| Command | Purpose |
|---|---|
| `scripts/dispatch.sh <stem>` | muse-spark contributor worker (muse-spark-1.3, contributor mode on, trusted workspace, yolo) in a fresh worktree, JSONL log to `.logs/<stem>.log` |
| `scripts/verify.sh <stem> <worktree> [base]` | fail-fast mechanical gate (identity, trailers, test/fixture diff) + read-only astra review of the goal's commit range |
| `scripts/status.sh` | one line per goal: stem, status, rounds, entries |
| `muse exec --model muse-spark-1.3 --contributor-mode on --reasoning-effort high --trust-workspace --yolo --parallel-tool-calls --worktree create --worktree-base master --prompt-file <goal> --json` | raw worker invocation (what dispatch.sh wraps) |
| `codex exec -m gpt-6-astra -s read-only -` | raw reviewer invocation, prompt on stdin |
| `nix develop -c gradle -p <worktree> :<module>:check` | affected-module gate (BUILD slices) |
| `make -C <worktree> check` | full integrated gate (consensus/ledger/persistence/security waves) |

## Hardening notes (update after the first end-to-end run)

- Ported from redeye, confirmed there 2026-11-21: `muse-spark-contrib` is
  NOT a provider model id — the meta provider 404s it at stream time
  ("model does not exist or you lack access", 16/16 failures). The working
  worker invocation is `--model muse-spark-1.3 --contributor-mode on
  --trust-workspace --yolo` (`--parallel-tool-calls` added per the global
  ground rules in `~/.config/ai/AGENTS.md`); dispatch.sh defaults to it,
  overridable via MUSE_MODEL/MUSE_CONTRIB. `--trust-workspace` is required
  or AGENTS.md/project skills are skipped ("workspace is untrusted") and
  muse agent delegation is disabled; `--yolo` clears headless
  approval/sandbox.
- Worktree/branch discovery (confirmed 2026-11-21 in redeye): muse
  worktrees live at `.muse/worktrees/<date>-<hex>` under the repo root,
  printed on the log's first line as `muse: workspace root: <path>
  (explicit)`; while a worker is alive they DO appear in
  `git worktree list`, on branch `muse/session-<uuid>` based at the
  dispatch-time master. After a failed run the worktree is cleaned up, so
  parse the log's first line (or keep a stem→worktree map) rather than
  relying on `git worktree list` alone.
- Bean-specific, unconfirmed until first run: whether the repo-root
  DEFECTS flip by absolute path works under the muse permission profile
  headlessly (if blocked, the coordinator performs the flip from the
  worker's verified `## Report` instead — same wording, sequenced after
  PASS); whether `make -C <worktree> check` completes inside one dispatch
  timeout or should ride the worker's own in-worktree gate; the exact
  codex read-only reachability of repo-root tracker files from a worktree
  cwd (verify.sh embeds the snapshot deltas in the prompt precisely so the
  reviewer never depends on it).
- FORMAL/FUZZ batches (Lean/jqwik specialist work) and the QUALITY-family
  trackers do not exist here yet; template Rules cover them but expect a
  specialist pass before curating them by default.

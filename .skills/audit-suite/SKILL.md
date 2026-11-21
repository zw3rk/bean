---
name: audit-suite
description: >
  Orchestrate the entire bean audit family in one pass and regenerate the
  trending report at reports/audit.html — current state matrix
  (series × severity), open-interest over time by audit type and by
  severity reconstructed from the trackers' git history, id-lifecycle
  red flags across DEFECTS.md and DEFECTS.done.md, per-run landing
  summary, hot files, LOC-by-category, and this run's newest findings
  by id prefix. Launches each audit as its own session (adversarial,
  conformance, quality, perf, architecture, style, formal Phase A,
  fuzz Phase A, overfit), waits, verifies every audit landed its
  tracker commit, then runs
  python3 .skills/audit-suite/scripts/report.py --tag <tag>
  --since-rev <anchor> and commits the report — that commit is the
  next run's delta anchor. Daily-friendly: defaults to delta scope
  (files changed since the previous suite report) instead of
  whole-repo sweeps. Use whenever the user asks to run all audits, an
  audit workflow or audit suite, a daily/periodic full audit pass, or
  to regenerate the audit report / trends / graphs over the trackers.
---

# Audit Suite (bean port)

One command, the whole family: launch every audit, wait, verify landing,
regenerate `reports/audit.html` + `reports/audit.md`. The orchestrator (you)
stays light — each audit runs in its own session exactly as if the user had
launched it; your job is sequencing, prefix allocation, landing verification,
and the report.

Three design commitments kept from the redeye original:

1. **Git is the time-series database.** Tracker rows are added and moved in
   commits, so open-interest over time is reconstructed by walking
   `git log --follow -p` over the tracker files, joining rows **by id**
   across `DEFECTS.md` and `DEFECTS.done.md` — no counters to maintain, no
   state that can drift. `scripts/report.py` does this (stdlib only; charts
   are build-time SVG, so the report is offline, printable, and stable).
2. **Delta by default.** A daily whole-repo sweep of nine audits is mostly
   re-reading unchanged code. Scheduled runs default to `mode=delta`: scope
   every audit to main sources changed since the previous suite report
   commit. `mode=full` forces whole-repo sweeps for periodic deep passes.
3. **Report failures honestly.** A missing landing commit is a FAILED row in
   the report, never an omission; a tag/prefix mismatch is caught by the
   newest-findings sanity check, not by hope; Phase B (model building, fuzz
   campaigns) never runs unattended.

Invocation forms:

- `/audit-suite` — delta mode, Phase A audits only (the default pass).
- `/audit-suite mode=full` — whole-repo sweeps.
- `/audit-suite report-only` — regenerate `reports/audit.html` +
  `reports/audit.md` without launching any audit session.
- `/audit-suite audits=quality,style` — subset family runs.

The report itself (document this form when asked; there is deliberately no
make target — see "No Makefile changes" below):

```
python3 .skills/audit-suite/scripts/report.py --tag <tag> --since-rev <anchor>
```

Inputs (ask only if not inferable):

- **Run tag**: default `suite-YYYY-MM-DD`. Passed to every audit session.
- **Mode**: `delta` (default) or `full`.
- **Phase discipline**: suite runs execute **Phase A only** for two-phase
  audits (formal, fuzz) — model building and campaigns are per-skill
  invocations with their own confirmation gates, never run unattended.

## Trackers (the formats are law)

- `DEFECTS.md` — table `| Id | Status | Severity | Finding | Location |`.
  Status is the verification verdict (`confirmed` / `disputed` / `refuted` /
  `not verified`), **not** the open/resolved axis: open = the row lives in
  `DEFECTS.md`; resolved rows move **verbatim** to `DEFECTS.done.md` (same
  table). The index table may continue after blank lines — it is still the
  index. Legacy checkbox detail sections (`- [ ] **DC1. [high] …**`) are
  parsed as a secondary source; a ticked checkbox means the fix is done
  (the file's own law: "tick only after the fix and both tests are done"),
  so ticked-but-unmoved ids count as *ticked in place*, not open.
- `GLM-DEFECTS.md` — the separate GLM-run tracker (`| Id | Severity |
  Already tracked | Finding | Location |`); its own series, all rows open.
  Its G-ids are **never** joined against `DEFECTS.done.md` — the historical
  DEFECTS G-series (G1–G7, refuted) collides with the GLM G-series.
- `PERF.md` — measured waves (Part I) and static findings prose (Part II).
  **Never parsed for counts**: the PF ids live as `DEFECTS.md` rows, and
  counting PERF.md prose would double count them. The Perf series is
  exactly the PF-prefixed rows of the DEFECTS pair.
- Six family trackers — `QUALITY.md`, `ARCHITECTURE.md`, `STYLE.md`,
  `FORMAL.md`, `FUZZ.md`, `OVERFIT.md` — table
  `| Id | Status | Severity | Category | Finding | Location |`, created by
  their first audit runs. Absent files are simply empty series (the report
  starts them at zero until then).

**The audit tag ↔ id-prefix equivalence.** Bean has no `(discovered in
<tag>)` suffix. A run's findings are the rows whose **id prefix** is that
run's allocated prefix: single letters are exhausted (A–Z, plus the
W-register), and new passes allocate fresh **two-letter** prefixes (in use:
ZD, PF, DC, FR, AC, HC, RV). "Newest this run" = rows carrying the run's
prefixes. Each landing commit's body therefore carries the mapping as
literal lines the report generator greps:

```
Audit tag: <tag>
Id prefix: <XX>          (or: Id prefixes: <XX>, <YY>)
```

`report.py` resolves the tag from those lines (fallback: a tag that is
itself a prefix, so `--tag PF` regenerates a single-series view).

**Reality note (state it, do not paper over it):** `DEFECTS.md`,
`DEFECTS.done.md` and `GLM-DEFECTS.md` are currently machine-local
(`.git/info/exclude`) and `reports/` is gitignored, so the trackers have no
git history yet and the trend charts stay hidden until tracker deltas
actually ride in commits (the by-type/by-severity charts need two days of
history; the LOC chart reads the repository's own history and always
renders). Whether the trackers become tracked (`git add -f`, or lifting the
exclusion) is an owner decision under AGENTS.md's "never commit raw
evidence" boundary — this skill changes nothing about it. The report
handles both worlds honestly either way.

## Constitution for every commit this suite makes

BUILD policy (AGENTS.md). Author and committer are
`Moritz Angermann <moritz@zw3rk.com>`; commits are signed;
`scripts/check-commit-trailers.sh` refuses attribution trailers — none land.
Landing commit subjects per audit:

| audit | landing subject |
|---|---|
| adversarial | `docs(defects):` |
| conformance | `docs(defects):` (a second, separate commit) |
| perf | `docs(perf):` |
| quality | `docs(quality):` |
| architecture | `docs(architecture):` |
| style | `docs(style):` |
| formal (Phase A) | `docs(formal):` |
| fuzz (Phase A) | `docs(fuzz):` |
| overfit | `docs(overfit):` |
| **suite report** | `docs(reports): audit suite report <tag>` |

The report commit's **fixed subject** is the next run's delta anchor.

**No Makefile changes.** This skill wires no make target; if the owner later
wants `make audit-report`, that edit must pass `make policy-check`'s
forbidden-pattern scan of the Makefile. Never invoke Nix-dev-shell make
targets from suite work — the dev-shell entry currently hangs.

## Step 0 — Baseline and delta scope

1. Record `git rev-parse HEAD`, branch, and the previous suite anchor:
   `git log --format='%H %ad' --date=short -1 --grep='docs(reports): audit suite'`.
   No anchor ⇒ first run ⇒ treat as `full`.
2. Delta file list: `git diff --name-only <anchor>..HEAD`, filtered to
   `*/src/main/*`. Empty ⇒ say so and offer `report-only` — auditing an
   unchanged tree is noise.
3. Re-read every tracker that exists before and after the wave — bean has
   multiple concurrent writer pipelines on master, and external processes
   may have appended between reads. These counts are the report's "before"
   column.
4. Allocate this run's prefixes: one fresh two-letter prefix per audit that
   will write rows (two DEFECTS writers ⇒ two distinct prefixes). Check the
   chosen prefixes against **both** `DEFECTS.md` and `DEFECTS.done.md`
   before launch — a collision corrupts the series attribution.
5. **Same-day overlap skip**: if a tracker already carries rows/entries
   from today's date by a dedicated session that covered (a superset of)
   this delta, skip that audit's leg and record it as
   `SKIPPED-ALREADY-AUDITED (covered by <commit>)` in the report; never
   re-sweep an identical delta the same day.
6. Ops pre-flight: free disk (agent outputs truncate silently when full);
   note that ~9 concurrent sessions will land commits into one working tree
   — see Lessons for the index-lock rule; `command -v muse` (scout waves
   run headless per `.skills/muse-scouts`).

## Step 1 — Launch wave

Create one session per audit (default all nine: adversarial, conformance,
quality, perf, architecture, style, formal Phase A, fuzz Phase A, overfit),
**all in one message** so they run concurrently. Each session's prompt is
self-contained:

```
Run the <audit-name> audit for the cardano-bean repo at <repo>. Load
.skills/<audit-name>/SKILL.md and follow it exactly — it is the procedure.
Scope: <delta file list, or "whole repo */src/main/* files" for full mode>.
Audit tag: <tag>. Id prefix: <XX> — every row you land uses ids <XX1>, <XX2>, …
and your landing commit body carries the lines:
Audit tag: <tag>
Id prefix: <XX>
Phase A only — do not build models or harnesses, do not run campaigns.
Land findings in your tracker and commit per the skill's landing step.
```

If an audit's `.skills/<audit-name>/SKILL.md` does not exist yet, say so and
skip it — the report marks it NOT RUN rather than pretending. The two
DEFECTS.md writers (adversarial, conformance) plus any pair sharing a
tracker may run concurrently — content safety comes from the
re-read-before-patch discipline; only their commits can race (Step 2
handles retries).

## Step 2 — Wait and monitor

Wait on all sessions; do not busy-poll — block on the wait, then check state
once per completion event. A session that finishes without its landing
commit (Step 3) gets one nudge ("your tracker commit did not land — re-read
the tracker and land again"), then one escalation to the user, never a
silent gap in the report.

## Step 3 — Landing verification

For each audit, its landing commit must exist in `<anchor>..HEAD`:

```
git log --oneline <anchor>..HEAD --grep='docs(defects):'    # adversarial AND conformance: expect 2
git log --oneline <anchor>..HEAD --grep='docs(perf):'
git log --oneline <anchor>..HEAD --grep='docs(quality):'
git log --oneline <anchor>..HEAD --grep='docs(architecture):'
git log --oneline <anchor>..HEAD --grep='docs(style):'
git log --oneline <anchor>..HEAD --grep='docs(formal):'
git log --oneline <anchor>..HEAD --grep='docs(fuzz):'
git log --oneline <anchor>..HEAD --grep='docs(overfit):'
```

An audit without its commit is FAILED in the report with the session's last
state. Verify by landing commit, never by "session said done".

## Step 4 — Generate the report and sanity-check it

```
python3 .skills/audit-suite/scripts/report.py --tag <tag> --since-rev <anchor>
```

(Outputs: `reports/audit.html`, `reports/audit.md`, and the standalone SVGs
`audit-trend-by-type.svg`, `audit-trend-by-severity.svg`,
`audit-loc-by-category.svg` referenced as images by the twin.) Then
sanity-check against the tree — the script itself prints a self-check; the
orchestrator verifies:

- open/ticked/resolved per series in the matrix must equal a live recount of
  the trackers (the script's stderr does this id-set recount — read it);
- the charts' rightmost totals must equal the matrix's open totals (once
  history exists);
- this run's "newest findings" section must be non-empty **iff** any audit
  landed rows (empty + non-empty landings ⇒ tag/prefix mismatch — re-check
  the tag and every session's allocated prefix, and the `Id prefix:` lines
  in the landing bodies);
- the anomaly table: ids living in both open and done files, ticked details
  left behind for done ids, and — once history exists — ids deleted from
  `DEFECTS.md` without a `DEFECTS.done.md` append (each deletion without a
  move is a red flag to surface to the user, never to "fix" by editing
  history).

## Step 5 — Land the report

Re-read the trackers one last time, then commit:

```
docs(reports): audit suite report <tag>
```

with a body summarizing per-audit landing status (landed / FAILED / skipped),
counts, and the tag→prefix mapping. **This commit is the next run's delta
anchor** — that is why it carries the fixed subject. `reports/` is
gitignored, so the commit is the anchor and the summary of record; the HTML
and SVGs stay local. Do not force-add them without owner instruction.

## Step 6 — Cadence (scheduling is the user's)

The suite never schedules itself. For a daily run, the user (or a scheduled
automation they create) invokes `/audit-suite`; delta mode keeps the cost
proportional to the day's change size. Suggest `full` mode roughly weekly or
after large merges.

## Future extension (not part of this port)

A roadmap/ADR **coverage wave** — a future `gaps` mode that verifies
`lode/roadmap.md` musts and `lode/decisions/` decision clauses against the
code (requirement-by-requirement verdicts: COVERED / PARTIAL / MISSING /
UNVERIFIABLE, gaps appended to TODO.md) — is a natural next pass for bean.
It is deliberately not ported with this suite; `.plan` mission files and
STATUS.md, the redeye wave's requirement sources, do not exist here.

## Report contents (what `scripts/report.py` guarantees)

- Header: tag, timestamp, branch/rev/commit count, mode.
- KPIs: open findings, ticked-in-place, resolved, series reporting, audit
  landings this run, open todos.
- Run summary: every `docs(defects|perf|quality|architecture|style|formal|
  fuzz|overfit):` commit since the anchor (`docs(defects)` twice when both
  DEFECTS writers ran).
- Anomalies: id-lifecycle red flags (dup across open/done, stale ticked
  copies, deletion without done-append once history exists).
- State matrix: per series (Defects, Perf = PF rows, Haskell-cmp = HC rows,
  GLM, Quality, Architecture, Style, Formal, Fuzz, Overfit) open by
  severity, plus ticked-in-place and resolved columns.
- Stacked area over time — open findings by series and by severity —
  reconstructed from git history by id; series start when their tracker is
  born (the family trackers start empty until their first run; today the
  DEFECTS/GLM trackers are uncommitted, so the charts wait for history).
- Hot files: paths carrying the most open findings (first backticked
  location per row).
- Progress: TODO.md open/done (its `[queue]`/`[ask]`/`[release]`/`[step N]`
  vs `[done]` markers) and the `make tech-debt-check` sweep-due arithmetic
  (`.tech-debt-baseline` vs commit count, threshold 50) — labelled
  *evidence, not status*.
- Lines of code over time, by category (main code / tests / tools+scripts /
  docs) from `git log --numstat`; the root tracker `*.md`, `.skills/` and
  `lode/` match no category rule by construction, so the chart shows the
  product, not the bureaucracy.
- Newest this run: every row carrying the run's id prefixes, grouped by
  series.
- Self-contained: no network, no JS, prints cleanly.
- GitHub twin: `reports/audit.md` (GFM) with the same data — charts are
  standalone SVG files referenced as images (`![…](audit-trend-by-type.svg)`):
  GitHub strips inline `<svg>` markup but renders repo SVGs through its
  image pipeline. The twin uses GitHub alerts (`> [!NOTE]`) for caveats and
  `<details>` collapsibles when a run's newest findings exceed 15 rows.

## Lessons that keep this honest

- **The index lock is the recurring hazard — doubly so on bean**, which runs
  multiple concurrent writer pipelines on master as well as this suite's
  nine sessions. One working tree, one `.git/index.lock` — a landing race
  fails one `git commit`. Content is never lost (append-after-re-read); the
  losing session retries on nudge. Verify by landing commit, never by
  "session said done".
- **Delta is the daily economics.** Anchor on the previous report commit,
  not on dates — anchors survive rebase, dates don't. Same-day double
  coverage is the other leak: a dedicated session that already swept this
  delta makes the suite leg a re-sweep — skip it (Step 0.5).
- **Git beats a counter.** Trends reconstructed from `git log -p` can't
  drift the way a sidecar JSON can, and the id-based join means a row's
  move from DEFECTS.md to DEFECTS.done.md is a first-class event, not a
  guess from line anchors. The day the trackers are committed, the whole
  history chart appears for free.
- **Ids are the join key.** Row position, line anchors and section headers
  are not. An id in both files is an anomaly row, not a merge decision; a
  deletion without a done-append is a red flag, not a resolution.
- **PF rows count once.** They live in DEFECTS.md; PERF.md prose is never
  parsed — otherwise every perf finding would double.
- **Report what happened, including failures.** A missing audit is a row in
  the report, not an omission; the current live tree already carries five
  ticked F-series details whose rows moved to DEFECTS.done.md — the anomaly
  table exists precisely to surface such residue instead of averaging it
  away.
- **Phase B stays gated.** Lean models and fuzz campaigns are
  confirmation-gated work with tooling prerequisites; a scheduled suite
  that built models unattended would violate the family's own rules.
- **GitHub's embed surface, mapped once:** inline `<svg>` markup is
  stripped, but repo SVG files referenced as images render (camo-sanitized —
  so chart SVGs must be standalone: explicit width/height, inline text
  styling, no external references). Mermaid cannot express legended stacked
  series; alerts and `<details>` do.
- **One message, all sessions.** Same concurrency rule as every wave in the
  family.
- **Unattended sessions stall on permission approvals.** redeye's first
  orchestrated run (suite-2026-11-21) found CreateSession-hosted audits
  parked waiting for approval clicks nobody was there to give — the wave
  was re-hosted as in-session coordinator subagents, and those in turn
  could not nest agent dispatch, so each audit ran solo-coordinator under
  its skill's gates (eight parked sessions needed manual dismissal). Plan
  accordingly: an attended run may keep session-per-audit; an unattended
  one should launch audits as coordinator-run subagents that follow their
  skill's steps themselves, accepting the reduced fan-out.
- **The anchor subject is load-bearing.** A seed commit whose subject broke
  the `docs(reports): audit suite` prefix silently orphaned the delta
  anchor in redeye's first run — every report commit keeps the exact
  prefix, and a broken anchor is caught by "no anchor found ⇒ treat as
  full", loudly reported.

## Provenance

Ported from redeye's `.skills/audit-suite` (matured 2026-11-17 → 2026-11-21)
for cardano-bean. The report generator was proven on redeye's trackers and
re-grounded here: its parsers were self-tested against the live 956 KB
`DEFECTS.md` and 1.2 MB `DEFECTS.done.md` (tables, blank-line index
continuations, both checkbox spellings, lowercase severities) and its
sanity checks recount ids independently. The orchestration design is
proven by redeye's first run (suite-2026-11-21, delta over a 144-file
merge): all nine audits landed — adversarial 5, conformance 7 (incl. two
CRITICAL adopt-invalid), quality 46, perf 18, architecture 14, style 36,
formal Phase A 4 HIGH + 5 drift flags, fuzz Phase A 17, overfit 8 (first
OVERFIT.md entries), 152 entries total — with two operational lessons
folded into Step 1/Lessons above (permission-stalled sessions re-hosted as
coordinator subagents; the anchor-subject regression). The suite has not
yet run on bean; fold bean's own run statistics here when they exist.

Copyright 2026 zw3rk pte. ltd. and Moritz Angermann <moritz@zw3rk.com>,
Apache-2.0 (see `LICENSE`, `config/license-header.txt`).

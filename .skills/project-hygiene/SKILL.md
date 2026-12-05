---
name: project-hygiene
description: >
  Verify and repair cardano-bean repo conventions so the repo stays
  self-describing: every skill under .skills/ has valid frontmatter, a root
  SKILLS.md inventory row, and working runtime symlinks (.grok per-skill links,
  .zcode/skills, and .claude/.agents links where present); tracker tables
  (DEFECTS.md, DEFECTS.done.md, GLM-DEFECTS.md, the six family trackers,
  TODO.md) are well formed with no duplicate ids and no id both open and done;
  the tech-debt sweep and docs(defects) audit cadences are current; and skill
  scripts carry the repo's license posture. Use when the user asks for project
  or repo hygiene, a conventions check, "make sure everything is documented",
  before wrapping up a session, after adding or editing a skill, or runs
  /project-hygiene.
---

# Project Hygiene

Check that the conventions the repo documents about itself still hold. Fix
mechanical drift directly and commit it; report judgment calls instead of
rewriting them. Never edit tracker entries, tests, or AGENTS.md while doing so,
and never weaken a semantic check to accept a candidate (AGENTS.md boundary).
Hygiene runs are BUILD-mode work.

All checks are read-only first (`find`, `readlink`, `grep`, `awk`, `git log`);
only step 4 writes. The Nix dev shell works but its cold eval takes minutes —
`nix develop -c <cmd>` is fine for non-interactive commands (the 2026-11-21
"hang" was slow eval mistaken for a break); prefer the direct scripts anyway.
`scripts/tech-debt-check.sh` runs directly; step 3 needs nothing else.

## 1. Skills

For every directory under `.skills/`:

- `SKILL.md` exists and parses: frontmatter has `name` (equals directory name,
  lowercase kebab-case, ≤ 64 chars) and a substantive `description` that names
  trigger conditions, not just a topic.
- Body is < 500 lines; if longer, suggest (don't perform) a `references/` split.
- The skill appears as a row in the root `SKILLS.md` Inventory with an accurate
  one-liner. Draft the missing row from its frontmatter `description` when
  absent; flag rows whose skill no longer exists.

Symlink exposure (all must resolve — a dangling link silently breaks discovery):

- `.grok/skills/<name>` exists for **every** skill and points to
  `../../.skills/<name>` (`skills/` is new beside the existing `workflows/`
  and `perf-muse/`). Recreate with
  `ln -s ../../.skills/<name> .grok/skills/<name>`.
- `.zcode/skills` points to `../.skills` (beside the existing
  `workflow-runs/` and `workflow-drafts/`).
- `.claude/skills` and `.agents/skills`, where the coordinator created them,
  each point to `../.skills`; absence is not a deviation — dangling or
  misdirected is.
- Every relative link inside `SKILLS.md` resolves (`test -e` each target).

## 2. Trackers

Table trackers: a tracker row is a table row whose **first cell is an Id**
(`^\| ?[A-Z]{1,3}[0-9]+ \|`) — headers, `|---|` separators, and the auxiliary
prose/coverage tables elsewhere in the file (shard lists, registers) are not
tracker rows. Every tracker row must match its tracker's shape. Report
deviations — never rewrite entries.

- `DEFECTS.md` and `DEFECTS.done.md` (5-col `| Id | Status | Severity |
  Finding | Location |`):
  `^\| ?[A-Z]{1,3}[0-9]+ \| (confirmed|disputed|refuted|not verified) \| (critical|high|medium|low) \|`
- `GLM-DEFECTS.md` has no Status column (its own 5-col `| Id | Severity |
  Already tracked | Finding | Location |`):
  `^\| ?[A-Z]{1,3}[0-9]+ \| (critical|high|medium|low) \| ([A-Z]{1,3}[0-9]+|—) \|`
- Family trackers `QUALITY.md`, `STYLE.md`, `ARCHITECTURE.md`, `FORMAL.md`,
  `FUZZ.md`, `OVERFIT.md`, when present (6-col `| Id | Status | Severity |
  Category | Finding | Location |`): each has a FIXED two-letter id prefix
  (`QT`, `ST`, `AR`, `FM`, `FZ`, `OF` — continuing numbers across passes)
  and the base Status vocabulary `not verified|confirmed|disputed|refuted|
  done`, extended per tracker — FORMAL adds `open|modeled`, FUZZ uses
  `open|built|covered|dropped`, OVERFIT adds `tests-pinned`:
  `^\| ?(QT|ST|AR|FM|FZ|OF)[0-9]+ \| (not verified|confirmed|disputed|refuted|done|open|modeled|built|covered|dropped|tests-pinned) \| (critical|high|medium|low) \| [^|]+ \|`
  Each is created by the first run of its audit skill, so an absent file is
  not a deviation.

Invariants:

- No Id appears twice within one tracker.
- No Id appears in **both** `DEFECTS.md` and `DEFECTS.done.md` — the
  move-to-done invariant; a violation means a row was copied instead of moved.
  Report it.
- Optionally report duplicate `Location` anchors across the open rows of one
  tracker (several live claims on the same lines).
- `TODO.md` items are well formed per its own legend:
  `- \[( |x|queue|ask|done|release|step [0-9]+)\]`. Report anything else.

## 3. Constitution artifacts

- Tech-debt sweep cadence: run `scripts/tech-debt-check.sh` (what
  `make tech-debt-check` wraps). It fails once commits since the count in
  `.tech-debt-baseline` reach 50; the sweep procedure is
  `lode/runbooks/tech-debt-ritual.md`, which also records the new baseline.
  Report "due" — do not perform the sweep or reset the baseline here.
- Audit cadence: count commits since the last
  `git log --oneline --grep='docs(defects): record'` commit (report plainly if
  no such anchor exists yet); suggest `/adversarial-audit` scoped to the files
  touched in that range.
- Cross-links: `SKILLS.md` exists at the root with an Inventory row per skill.
  Report — never edit AGENTS.md to add it — that bean's `AGENTS.md` does not
  yet reference `SKILLS.md`; adding that reference is a user decision.
- License posture of non-markdown files under `.skills/` (`.sh`, `.py`, …):
  `scripts/check-license-headers.sh` demands the Apache-2.0 header only for
  Java/Kotlin, but its previous-holder scan reads the first 20 lines of every
  tracked text file, so nothing under `.skills/` may name the previous holder
  or its e-mail domain. The majority `scripts/*.sh` precedent (e.g.
  `bean-bwrap.sh`, `check-commit-secrets.sh`) carries the two-line
  `Copyright … zw3rk pte. ltd.` / `Copyright … Moritz Angermann
  <moritz@zw3rk.com>` header followed by the Apache-2.0 grant; a skill script
  missing that header is reported, not patched.

## 4. Fix, report, commit

- **Fix directly**: dangling runtime symlinks, missing/stale Inventory rows,
  broken relative links, frontmatter that is malformed but unambiguous.
- **Report only**: tracker format deviations, duplicate ids, move-to-done
  violations, sweep or audit cadence due, oversized skill bodies, missing
  `AGENTS.md` → `SKILLS.md` cross-reference, skill-script header posture.
- Commit mechanical fixes as one signed `chore(hygiene): <what>` commit with
  author and committer `Moritz Angermann <moritz@zw3rk.com>`, listing the
  checks that passed in the message body so the run leaves a trace. No
  attribution or co-author trailers (`scripts/check-commit-trailers.sh`
  refuses them) and nothing unrelated in the commit. Nothing to fix → report
  only and leave the tree untouched.

*Ported from redeye's `project-hygiene` skill; adapted to cardano-bean's table
trackers, symlink topology, tech-debt cadence, and license posture.*

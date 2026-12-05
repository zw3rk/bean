---
name: muse-scouts
description: >
  Headless scout engine for the audit family — runs the cheap, wide
  read-only scout waves as concurrent `muse exec` CLI workers
  (muse-spark-1.3) instead of in-session GLM-Flash agents, so GLM tokens
  are reserved for the senior layers (validators, coordinator). Wraps the
  tracker-remediation-proven invocation with wave fan-out, JSONL log
  capture, final-message extraction, and a read-only tree guard. Used by
  adversarial/conformance/quality/perf/architecture/style/formal/fuzz/
  overfit audits; also the reference for any bulk read-only fan-out work.
---

# Muse Scouts

Engine split (user ruling 2026-11-21): **bulk recall → muse, senior
judgment → GLM-5.3 @ max.** Scouts are deliberately the cheap layer;
validators stay the quality gate, so a weaker scout engine costs extra
validator work, not wrong findings — provided recall holds. The first
audit run per repo dual-dispatches one batch (muse + one GLM-Flash
worker on identical files) and records candidate counts + downstream
refutation rates below; `SCOUT_ENGINE=glm-flash` on an audit invocation
reverts that wave to in-session workers if muse recall underperforms.

## Usage (from an audit skill's scout step)

1. Write each filled scout template to `/tmp/<tag>/scouts/<SCOUT-ID>.md`.
2. Launch the wave, detached (event-driven — it returns when all scouts
   finish):

   ```
   sh .skills/muse-scouts/scripts/wave.sh <repo> /tmp/<tag>/scouts
   ```

3. On completion, extract each report:

   ```
   .skills/muse-scouts/scripts/report.sh /tmp/<tag>/logs/<SCOUT-ID>.log
   ```

   Empty output = scout produced no final message — re-run that one
   prompt (`scripts/scout.sh` semantics are identical, single file).
4. Read-only guard: `git -C <repo> status --porcelain` must be empty
   before proceeding (audits start from a clean tree; the coordinator is
   the only writer). Dirty ⇒ stop and report.

## Invocation (proven flag set)

`muse exec --model ${MUSE_MODEL:-muse-spark-1.3} --contributor-mode
${MUSE_CONTRIB:-on} --reasoning-effort ${MUSE_EFFORT:-high}
--trust-workspace --yolo --worktree off --workspace <repo> --prompt-file
<prompt> --json > <log>`

- `--worktree off`: scouts are read-only; no worktree churn (contrast
  tracker-remediation's `create` for writing workers).
- `--contributor-mode on` is required to unlock muse-spark-1.3
  (tracker-remediation confirmation 2026-11-21); read-only-ness is
  enforced by the scout prompt plus the Step-4 tree guard.
- Concurrency cap: `MUSE_PARALLEL` (default 8) concurrent muse processes.
- Log shape: JSONL events; the final assistant message is the `text`
  field of the last `run.terminal.completed` event — `report.sh`.

## Dispatch record

- 2026-11-21 smoke + A/B (redeye, adversarial template, 330 lines): muse
  exit 0, report extracted, tree clean; **muse 3 candidates vs
  GLM-Flash 1** (identical prompt; muse a strict superset; one dedupe
  miss — a re-stated open DEFECTS.md entry — absorbed by validators;
  0 GLM tokens for the muse scout). Not yet exercised against bean's
  Haskell sources: the first bean audit dual-dispatches one batch both
  ways and records the counts here.

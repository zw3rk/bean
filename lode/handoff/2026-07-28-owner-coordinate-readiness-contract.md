---
type: Report
title: "Owner coordinate cold-readiness contract handoff"
date: 2026-07-28
status: implementation-ready; real candidate and terminal proof evidence absent
---

# Owner coordinate cold-readiness contract handoff

## Landing state

- Accepted metadata base: `97d63d36762447b442a77df20f2c6d4f689925bf`.
- Branch/worktree:
  `split/coordinate-readiness-97d63d367` /
  `/Users/angerman/Projects/iohk/cardano-bean-coordinate-readiness-97d63d367`.
- RED/GREEN: `422a2f8` / `dbc683fc6`.
- Real artifact generation, owner review, cold proof, materialization, publication, remote changes,
  and deployment were not performed.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [Owner proof generation/package handoff](2026-07-27-owner-proof-generation-package.md)
- [Owner reviewed-bundle handoff](2026-07-27-owner-root-cold-check-red.md)
- [Transactional split runner handoff](2026-07-27-transactional-local-split-runner.md)
- [Metadata reconciliation handoff](2026-07-28-split-metadata-reconciliation.md)
- `scripts/check-owner-coordinate-conversion.sh`
- `scripts/test/owner-coordinate-readiness-test.sh`

## Accepted implementation state

The production checker validates the exact 51-row cross-owner coordinate contract: 30
Bitgongjakso and 21 Kalxas edges, exact zw3rk artifact-family coordinates, strict byte order, exact
discovered owner frontier, committed helper calls, and one atomic source status:
`CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF`. Source rows may not claim terminal proof.

Two external evidence schemas close the exact-SHA lifecycle without writing a post-proof claim into
the source tree:

1. `bean-owner-coordinate-readiness-transition-v1` binds candidate `C`, its derived version and
   coordinate-contract SHA-256, all three owner bundle-manifest SHA-256 values, the local split
   acceptance-manifest SHA-256, reviewer/time, and `terminal_replay_required=true`.
2. `bean-owner-coordinate-terminal-closure-v1` binds terminal `T`, its derived version and
   coordinate-contract SHA-256, all three terminal owner bundle-manifest SHA-256 values, the
   terminal acceptance-manifest SHA-256, and `status=TERMINAL_COLD_PROOF_ACCEPTED`.

The checker also verifies owner/CUT/version metadata in each owner manifest and verifies that the
acceptance manifest binds those exact three manifest hashes. Records and manifests must remain
external to the clean source repository.

`check-shared-path-placement.sh --require-cut-ready` now rejects a coordinate placement changed to
bare `READY`. It accepts that row only when given either the exact reviewed transition inputs or the
exact terminal closure inputs. The committed placement row remains `BLOCKED`; this package supplies
mechanics, not evidence or authority.

## Blockers and integration hook

No real transition record, terminal closure, owner bundle, or acceptance bundle is included.
`config/architecture/owner-root-coordinate-conversion.tsv` therefore retains all 51 pending rows,
and its shared-placement row retains `coordinate-conversion-and-cold-owner-proof` / `BLOCKED`.

The split runner is intentionally unchanged in this package. Its future integration should:

1. pass the external transition record plus the exact three candidate owner manifests and candidate
   acceptance manifest to the committed shared-placement cut-ready gate;
2. repeat artifact, owner, acceptance, and cold checks at exact terminal `T`;
3. map the terminal closure fields into the durable coordinator plan or store the closure beside
   that plan; and
4. bind the terminal coordinate-contract SHA, three terminal owner-manifest hashes, terminal
   acceptance-manifest hash, and exact `TERMINAL_COLD_PROOF_ACCEPTED` status before reporting
   terminal coordinate proof.

A source edit after terminal proof would change `HEAD` and invalidate the exact-`T` evidence. Keep
terminal status in the durable external archive rather than changing the 51 checked-in rows.

## Verification

- `bash scripts/test/owner-coordinate-readiness-test.sh` — PASS for the positive pending,
  candidate-transition, terminal-closure, and placement paths plus malformed/stale/non-51/mixed
  source rows; source terminal claim; missing, swapped, wrong-C, wrong-version, wrong-contract,
  owner, acceptance, terminal replay, terminal-T, and terminal-status negatives.
- `bash scripts/test/owner-root-templates-test.sh` — PASS.
- `bash scripts/test/shared-path-placement-test.sh` — PASS.
- `bash scripts/check-owner-coordinate-conversion.sh` — PASS, pending status only.
- `bash scripts/check-owner-root-templates.sh` — PASS, pending status only.
- `bash scripts/check-shared-path-placement.sh` — PASS with the same two explicit blockers.
- Bash syntax and `git diff --check` — PASS.
- No Nix, Gradle, Java, formatter, network, publication, materialization, or deployment command ran.

## Next safe move

Independently review this frozen package. Integrate it only after rebase onto the selected coordinator
tip and rerun the focused static fixtures. At the eventual clean candidate `C`, produce and review
the existing source-bound artifact, owner, and acceptance evidence; then create the external
transition record from those exact manifest bytes. Do not change the placement row or claim terminal
proof until that evidence exists.

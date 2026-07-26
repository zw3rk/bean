---
type: Report
title: "Transactional local split runner handoff"
date: 2026-07-27
---

# Transactional local split runner handoff

## Landing state

- Base: `43235d13740f505cb7619df113d97916570ebdfb`.
- Branch/worktree:
  `split/transactional-split-runner-43235d137` /
  `/Users/angerman/Projects/iohk/cardano-bean-transactional-split-runner`.
- TDD red: `c739e7617`.
- Implementation: `5e2756120`.
- Exact-authority/recovery adversarial red: `8eb4b066d`.
- Exact-authority/recovery green: `0284ea837`.
- Caller-capture identity follow-up: `f908000a6`.
- Merge, rebase, push, materialization, final-path creation, zw3rk prune, and deployment: not
  performed.

## Read first

- [Runner design and evidence](../reports/2026-07-27-transactional-local-split-runner.md)
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Full local split coordination](2026-07-26-three-owner-full-local-split.md)
- `scripts/architecture/run-local-three-owner-split.sh`
- `scripts/test/local-three-owner-split-runner-test.sh`

## Accepted state

- The implementation has a tested `PREPARED` → `DOWNSTREAM_PUBLISHED` →
  `ZW3RK_PRUNE_REHEARSAL_STAGED` state machine.
- Preparation reads an exact clean committed cut through a private detached checkout and binds
  legal inputs, immutable artifact tuple, source/tool identities, materialized owner inodes/heads,
  and final tree ledgers. It captures the tuple, NOTICE files, and prune authority into private
  owned regular files before validating or copying their bytes.
- Kalxas and Bitgongjakso final paths remain absent until the explicit downstream-publish phase.
- A catchable mid-publish failure restores both owner stages and `PREPARED`; a surviving
  `PUBLISHING` journal is recoverable on the next invocation only when a promoted path is the exact
  recorded inode with the accepted HEAD and freshly recomputed clean tree. Unexpected replacements
  are preserved, the failed journal remains, and no `PREPARED` claim is written.
- Every phase receives and recanonicalizes the same explicit authority inputs. State binds the
  exact plan hash; promotion binds the three recorded Git inodes, HEADs, tree ledgers, evidence,
  policy, and cold-consumer acceptance; fixture mode cannot write outside its marked fixture
  sandbox.
- The zw3rk phase can publish only a rehearsal and requires a separate exact downstream-acceptance
  record plus the unchanged rehearsal-only authority file. It first independently rechecks the
  current Kalxas and Bitgongjakso roots and uses a separate catchable-failure journal.
- The state journal and namespace renames are not fsynced. They provide fail-closed catchable
  recovery and best-effort abrupt-stop evidence, not power-loss durability.

## Blockers and pickup points

- Do not run normal `prepare` until the final committed cut passes
  `check-shared-path-placement.sh --require-cut-ready`,
  `check-repository-boundary-contracts.sh --require-source-ready`,
  `check-bean-supported-api.sh --require-remediated`, artifact verification, and owner
  `cut-cold-check`.
- Do not invent the persistent coordinator archive path or any owner NOTICE wording.
- Do not treat fixture mode as history, gitleaks, artifact, or cut evidence.
- Do not perform actual zw3rk deletion from this runner. After external downstream acceptance,
  materialize the rehearsal, review its exact delta, and create a separate zw3rk feature commit.
- If a run stops in `PUBLISHING`, rerun `publish-downstream` with all original explicit arguments.
  Exact-object recovery stops at `PREPARED` for inspection. If any target is missing, partial, or a
  replacement, preserve it, leave the journal untouched, and investigate; never manually accept
  only one downstream path.

## Verification already run

- full fixture state-machine and adversarial suite, including real `TERM`, `SIGKILL` recovery,
  coherent plan mutation, caller NOTICE replacement, and downstream replacement: PASS;
- shared placement checker and fixture: PASS at 171 rows;
- final three-owner manifest checker: PASS at zero conditionals;
- Bash syntax and changed-script ShellCheck: PASS;
- diff check: PASS.

No Gradle or live process was started.

## Next safe move

Independently review this branch. If accepted, back up its tip, rebase onto the then-current clean
`master`, reconcile only real manifest/placement/doc-index conflicts, repeat the static and fixture
gates, and fast-forward merge. Keep normal execution blocked until the final cut tuple and explicit
operator inputs exist.

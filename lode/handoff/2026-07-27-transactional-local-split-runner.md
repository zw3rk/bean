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
- Archive/target/validation-cleanup adversarial red: `a818bb322`.
- Archive/target/validation-cleanup green: `e554c562f`.
- Merge, rebase, push, materialization, final-path creation, zw3rk prune, and deployment: not
  performed.

Proof-bound R12 amendment:

- Base: `a022b34fb1221b4d9157ce30d11797b997036083`.
- Branch/worktree:
  `split/r12-proof-bridge-a022b34fb` /
  `/Users/angerman/Projects/iohk/cardano-bean-r12-proof-bridge`.
- Acceptance RED/GREEN: `392d1a8c3`, `5ee2b5e4e`, `e4a091819`.
- Independent-build and exact-Gradle RED/GREEN:
  `5b05735db`, `db44ca2ca`, `772dd271b`, `e21b41286`.
- Pristine-compile/runner RED/GREEN: `5c98dcecd`, `5c192f7de`, `cd99e04ba`.
- Production Gradle-path RED/GREEN: `6add6e71a`, `cbdc9a31b`. The runner now resolves the pinned
  development-shell `gradle` symlink to its physical executable before calling the class helper,
  whose no-symlink contract remains unchanged.
- Merge, rebase, push, normal prepare, owner materialization, final-path creation, zw3rk prune, and
  deployment remain unperformed.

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
- The privileged runner establishes a caller-nonwritable canonical `PATH` before its first
  external command. Git, git-filter-repo, and gitleaks are explicit physical authorities whose
  bytes are captured into a private command directory; their paths and SHA-256 values are bound
  into the plan and revalidated in every later phase. Caller-writable sibling tools are never
  exposed through `PATH`.
- Preparation captures one immutable `bean-local-split-acceptance-bundle-v1`, re-verifies the
  captured copy against the captured artifact tuple and all three full owner proof bundles, builds
  the exact committed 22-project R12 class domain in a unique absent Gradle home, and only then
  invokes `check-bean-supported-api.sh --epoch R12 --require-remediated
  --local-split-acceptance-bundle ...`. The checker still reports proposal-only authority.
- The current machine-proof scope is deliberately limited to seven exact accepted-family
  non-`node-app` artifact rows, 80 exact owner-configuration rows, and the one exact global closure
  row. Type/API rows, adapter artifacts, `node-app`, native rows, both distribution rows, unknown
  IDs, and unexpected remediation packages remain fatal. Owner review attestations are immutable
  operator-supplied byte bindings, not authenticated signatures.
- The zw3rk phase can publish only a rehearsal and requires a separate exact downstream-acceptance
  record plus the unchanged rehearsal-only authority file. It first independently rechecks the
  current Kalxas and Bitgongjakso roots and uses a separate catchable-failure journal.
- Every archive phase recursively rejects symlinks without following them. zw3rk evidence
  destinations must be absent before staging; cleanup removes only the exact captured inode/hash,
  preserves unexpected replacements, and leaves the journal non-accepted on incomplete cleanup.
- Normal targets are exactly the two ADR-0041 paths. Fixture targets are their exact sandbox
  mappings. The unrelated Bitgongjakso `www` repository is excluded from every output path; normal
  phases require its clean HEAD to remain equal to the prepared record.
- The state journal and namespace renames are not fsynced. They provide fail-closed catchable
  recovery and best-effort abrupt-stop evidence, not power-loss durability.

## Blockers and pickup points

- Do not run normal `prepare` until the final committed cut passes
  `check-shared-path-placement.sh --require-cut-ready`,
  `check-repository-boundary-contracts.sh --require-source-ready`,
  the proof-bound R12 checker, artifact verification, and owner `cut-cold-check`.
- Native and distribution rows remain intentionally fatal. Do not expand the acceptance scope
  until the separate source-bound distribution proof has passed independent review and its full
  bundle is captured and reverified by the acceptance bridge.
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
  coherent plan mutation, caller NOTICE replacement, downstream replacement, archive-internal
  symlink sentinel protection, protected-`www` targeting, and exact validation-evidence cleanup:
  PASS;
- protected `/Users/angerman/Projects/bitgongjakso/www`: clean at
  `33cbbf0d5b7c1aac436899e35f8e46deb3527e73` before and after its negative fixture;
- shared placement checker and fixture: PASS at 171 rows;
- final three-owner manifest checker: PASS at zero conditionals;
- Bash syntax and changed-script ShellCheck: PASS;
- diff check: PASS.
- focused independent-artifact-build, acceptance-bundle, exact-row-policy, and R12 compile-helper
  fixtures: PASS;
- amended full runner fixture: PASS, including compile-before-checker ordering, acceptance
  capture, plan binding, and caller-inode swap rejection.
- the exact 22-project production R12 class helper at `691fa47eb46e2f50bfb1d16e48f51cecc53606aa`:
  PASS with a canonical initially absent Gradle home, physical Gradle 9.4.1 executable, strict
  dependency verification, disabled build cache, rerun tasks, one worker, and 53 executed tasks;
- symlinked-Gradle runner RED plus the full post-fix transactional fixture: expected RED at the
  physical-executable helper boundary, then PASS through the complete prepare/publish/recovery
  suite; focused Bash syntax, ShellCheck, and diff checks PASS.

No live process, final path, remote mutation, or deployment was started.

## Next safe move

Independently review this branch. If accepted, back up its tip, rebase onto the then-current clean
`master`, reconcile only real manifest/placement/doc-index conflicts, repeat the static and fixture
gates, and fast-forward merge. Keep normal execution blocked until the final cut tuple and explicit
operator inputs exist.

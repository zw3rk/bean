---
type: Report
title: "zw3rk source finalization handoff"
date: 2026-07-27
---

# zw3rk source finalization handoff

## Landing state

- Feature branch: `codex/zw3rk-finalization-recovery-hardening`.
- Feature worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-zw3rk-finalization-recovery`.
- Requested base: `52dcf2188fc5f487c3ad6477d82e6e7f62d574cb`.
- RED commits:
  - `bf7be596d` — initial recoverable finalization contract;
  - `6157f14dc` — independent no-hardlink clone and exact authority schema;
  - `a9fbc0856` — production-like audited Git config/hooks;
  - `cdc385503` — runner-faithful evidence and additional authority/recovery negatives;
  - `c105a679b` — no-replace/fsync/downstream/protected/recovery P0 closure.
- Independent-review hardening:
  - exact reviewed predecessor `2a1d8abf8e23af2dc23bc625eb204654b6c2ea8c`;
  - RED `491e15e6c9f797bb9203d03feb904dc020119115`;
  - promisor-history RED `83de26cf2f73065a03e0b980f093885ef238ace4`;
  - recovery-binding RED `3d6d9d2523bfc9ddef8cb52c988ea63fe8395c5f`;
  - GREEN subject `fix(split): harden finalizer recovery bindings`.
- Second independent-review P1 repair candidate:
  - reviewed predecessor `aa5244d23ef1026e7091898df9548783c14880fd`;
  - RED `414db07d7` — exact timestamp, environment, origin-HEAD, final-candidate, and recovery
    reproductions;
  - RED `9cd7e4f7b` — complete final-candidate influence matrix;
  - GREEN `ef6b07414` — committer-timezone, environment isolation, final fingerprint, and
    pre-mutation recovery validation.
- Third independent-review runtime-tool repair candidate:
  - reviewed predecessor `bad3fecc7f5a3bef58bb0e5a2c9c1875736bcbc2`;
  - RED `23bb060f5` — PATH-shadow Git/Make/CC and hidden packed-direct `origin/HEAD`;
  - RED `da162fa88` — exact external tool authority and publish/recovery recheck contract;
  - GREEN `d9577cfc9` — immutable physical tool binding, sealed execution environment, and raw
    packed-ref rejection.
- Fourth independent-review cold-execution repair candidate:
  - frozen reviewed predecessor `9223a6a4c63ec0e40f5267e2855c50d0ff10ce61`;
  - rejected-predecessor backup `backup/zw3rk-finalizer-round4-rejected-9223a6a4c`;
  - feature branch `codex/zw3rk-finalizer-round4-repair`;
  - RED `12fc7e5cf` — startup-hook, Make-shell, Gradle, JVM, Nix, and dynamic Gradle-property
    reproductions;
  - GREEN `b417d2d75` — privileged direct startup, exact Gradle/Java/JDK authority, and allowlisted
    cold Make execution.
- Actual normal-mode prepare, source move, filter, publication, remote contact, push, deploy, backup
  removal, and protected-tree mutation: not performed.

## Read first

- [Recoverable zw3rk source finalization](../reports/2026-07-27-zw3rk-source-finalization.md)
- [Transactional local split runner](2026-07-27-transactional-local-split-runner.md)
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- `scripts/architecture/finalize-zw3rk-source.sh`
- `scripts/architecture/rename-no-replace.c`
- `scripts/test/zw3rk-source-finalization-test.sh`

## Accepted implementation boundary

- The existing runner still stops at `ZW3RK_PRUNE_REHEARSAL_STAGED`.
- The new companion tool requires separate actual-source-replacement authority. Rehearsal
  authority cannot be reused.
- The final repository is a no-local/no-hardlink clone with a deterministic child of exact
  `CUT_SHA`; its tree is exact accepted zw3rk rehearsal tree.
- The deterministic child uses the CUT commit timestamp, never the rehearsal timestamp. That
  identity and the exact runner plan/state/downstream-validation/artifact-tuple identities and
  hashes are repeated in the fsynced finalizer plan/journal and rechecked by publish and recovery.
- The CUT timezone is taken from the committer date, matching the committer epoch even when CUT
  author and committer timezones differ.
- The prepared final repository has a complete no-follow fingerprint and the same graft,
  replacement, shallow, promisor, alternates, and operation-state rejection at stage, source, or
  failed-final locations. Recovery fully validates both recognized objects in place before writing
  a new state or moving either one.
- The finalizer has a direct-only `#!/bin/bash -p` startup boundary. Normal
  `bash finalize-zw3rk-source.sh` invocation is rejected, and `BASH_ENV`, imported functions, and
  shell-option injection cannot execute before the first script line.
- Cold checks run under `env -i` with exact command-line Gradle and
  `SHELL=/bin/sh`/`.SHELLFLAGS=-c`. The child receives the authority JDK home and only
  authority-tool/system directories in `PATH`; JVM/Gradle/Nix knobs and dynamic
  `ORG_GRADLE_PROJECT_*` inputs are absent.
- Git, Make, and the C compiler are exact physical non-symlink, caller-immutable tools whose
  path+mode+device/inode+SHA-256+version tuple is repeated in the CLI and external authority.
  Prepare, publish, and recovery recheck the tuple; all semantic calls use the absolute paths;
  child PATH excludes writable directories; and tool shadow/function plus loader/language-runtime
  injection fails before a journal write or rename.
- Gradle and Java are likewise exact physical path+mode+device/inode+SHA-256 authorities, and the
  immutable JDK home has its own path+device/inode binding. The Java executable must be exactly
  `<java_home>/bin/java`.
- Any raw packed direct `refs/remotes/origin/HEAD` row is rejected even when a safe loose symbolic
  ref hides it.
- The original repository is moved, never copied or deleted, to an external exact same-device
  backup. The recursively symlink-free archive retains the journal, independent stage, ledgers,
  bundle, and compiled no-replace helper.
- Normal source publication uses two no-replace rename syscalls with fsynced state and containing
  directories. Catchable failures restore `FINAL_PREPARED`. Abrupt stops require explicit
  rollback/complete.
- The original backup remains until separately reviewed authority permits removal.
- The protected Bitgongjakso `www` and zw3rk profile trees are path-excluded and full-fingerprint
  bound.

## Current real-source blockers

The synthetic tool is ready for review, not for immediate normal execution. The current live source
must first meet all finalizer preconditions:

- exact terminal cut and completed runner archive/rehearsal/downstream evidence;
- one primary worktree only;
- master as the only local branch;
- no stale backup or unsupported ref namespace;
- clean and sterile filesystem state;
- exact audited config, origin, master upstream, and tracked-safe hooks; and
- operator-created external `0600` actual-finalization authority with expected final tree/commit
  and exact absent backup/stage/failed paths.

Do not weaken those gates to make current state pass. Clean the slate, produce terminal evidence,
derive the deterministic identities, and create the separate authority.

## Verification

The full synthetic suite passed on Darwin with:

- successful prepare/publish and retained exact original;
- no-replace destination-race preservation;
- both catchable-failure and `TERM` rollback positions;
- `SIGKILL` rollback and complete recovery from both rename positions;
- deliberately different source/CUT and rehearsal commit timestamps for all four SIGKILL recovery
  paths, including distinct CUT author and committer timezones;
- unexpected replacement preservation;
- authority, bound runner-plan/state/downstream-validation/artifact-tuple, archive evidence,
  rehearsal, downstream, source and final Git graft/promisor/alternates/shallow/replace/origin/
  hook/config, external runtime-tool tuple, PATH-shadow Git/Make/CC, ambient environment, dirty
  same-inode recovery, and protected-tree tamper negatives;
  and
- independent clone, bundle, final ancestry/tree, origin/upstream, fsync journal ordering, and
  backup identity checks.

Static ShellCheck, Bash syntax, C warning/error compilation, placement fixtures, documentation
index, and diff gates are recorded in the final feature commit handoff once complete.

The round-4 candidate repeated the complete synthetic suite successfully after the final source
edit, including real GNU make 4.4 `.SHELLFLAGS`, caller-owned child-Bash shadow, direct startup,
malicious Gradle/JVM/Nix environment, exact Gradle/Java/JDK authority, and every pre-existing
transaction/recovery case. Bash 3.2 and current Bash syntax, diff, and shared-placement fixtures
are green. Its exact C helper is warning/error compiled throughout the synthetic suite. The
changed-shell-file ShellCheck repeat remains deferred while the scheduled forge-PDF regeneration
process is active; do not start a competing Nix process to force that diagnostic.

## Next safe move

Independently review the feature tip. If accepted:

1. back it up;
2. rebase it onto the then-current master;
3. resolve only coordinator manifest/index conflicts;
4. repeat the focused synthetic/static/documentation gates;
5. fast-forward merge and remove this worktree/branch;
6. clean the real worktree/ref slate and generate the terminal runner artifacts;
7. review the final tree/commit, paths, origin, protected identities, and backup-retention location;
8. create the separate immutable actual-finalization authority; and only then
9. run `prepare`, independently inspect/cold-check the stage, and explicitly run `publish`.

If any normal phase stops after a rename, do not move directories manually. Reinvoke the exact
committed tool and all original arguments with `recover --action rollback|complete`.

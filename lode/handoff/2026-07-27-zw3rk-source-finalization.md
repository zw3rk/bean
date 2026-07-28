---
type: Report
title: "zw3rk source finalization handoff"
date: 2026-07-27
---

# zw3rk source finalization handoff

## Landing state

- Feature branch: `codex/zw3rk-finalizer-round4-repair`.
- Feature worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-zw3rk-finalization-round4-repair`.
- Preserved repair predecessor: `9c1372f16dae924e1cebe089a9882b1c094101bf`.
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
- Fifth independent-review namespace/file-management repair candidate:
  - reviewed predecessor and RED `9c1372f16` — source-operand, state-publication,
    temporary-cleanup, and cold-path ancestry reproductions;
  - GREEN `2bc2035bbc410e31cb9a752314eb7d17faaaf7b5` — exact operand identity, no-replace
    publication, atomic state exchange, sticky-aware tool ancestry, and preserved private scratch.
- Sixth independent-review parent/closure repair candidate (2026-07-28):
  - rejected reviewed tip `813a3a4be93e2923bd8f18fb63c91c324622c0e0`;
  - RED `c27ffd0842a9c18da8b681de6b58e8178db4e090` — parent-dirfd,
    preparation-child, helper-rewrite, runtime-closure, and Linux compile findings;
  - RED `f02936f8abd5cb3817bb1098bcb34b25c705756c` — after-open replacement of
    both parents for directory, initial-state-file, and exchange operations;
  - RED `ecdcc12adc74e840be302cf358635d5875c9237c` — complete Gradle/JDK runtime-tree
    fingerprint negatives;
  - GREEN `ff0c1aba4c8a54610848f39b7d0ecc584d5b4332` — dirfd-relative resident
    helper broker, exclusive preparation, complete runtime trees, and Linux portability.
- Seventh independent-review broker/state repair candidate (2026-07-28):
  - frozen reviewed predecessor `e9926f8b5085be345521b939d864e7634a96814f`;
  - RED `80981d8c1b525040ebf6a0a0d1c86b5966475261` — armed-broker signal,
    conditional exchange restoration, state temporary, and Gradle-root binding reproductions;
  - GREEN `a7531db5b54d24ca255466dc39b518588a4cba85` — broker cancellation/reaping,
    exact-pair exchange restoration, bound-descriptor state writes, and content-bound Gradle
    closure containment.
- Eighth independent-review transient-evidence/state-content repair candidate (2026-07-28):
  - rejected reviewed tip `d7f5da61d3366a4c7d81f74b7a399e2c8fa9fa01`;
  - RED `4d374b4027c0a7266776d7e9d22bb0cebe9c6d63` — named owner/ref/hook
    ledger replacement and same-inode state-content-change reproductions;
  - GREEN `a6fd81d8b333bc9410c2d841c2aa919b0f89b325` — stream-only transient
    ledgers, descriptor-time state digests, exact state schemas, and conditional restoration of the
    exact previous state.
- Ninth independent-review special-entry repair candidate (2026-07-28):
  - reviewed predecessor `80e631ee3e1635b711d46a9c9563f96726d34ce1`;
  - RED `48acb6d1cffc8ec49ef9185400efb1b126356810` — bounded FIFO-changed
    source/destination reproductions for directory/file no-replace and file exchange;
  - GREEN `0740912bf88cb54aeadcbdb334a6eb587bb5103b` — nonblocking child opens
    before unchanged type, identity, link-count, and named-child validation;
  - exact GREEN helper-source SHA-256:
    `fc2e4a675574f69b55eef08374216d2764a51e86195055f2fe4967b6701880e3`.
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
  immutable Gradle distribution and JDK home have complete no-follow descendant fingerprints in
  addition to root identities. Every regular-file payload contributes a SHA-256 content digest,
  the Gradle executable must be contained by the exact Gradle runtime root, and the Java executable
  must be exactly `<java_home>/bin/java`. Caller-owned/writable descendants and externally
  redirected symlinks fail closed.
- Caller immutability is evaluated as effective write/replace authority, including sticky-directory
  ownership. This admits ordinary root-owned Nix store entries below root-owned mode-1775
  `/nix/store` for a caller who cannot replace them, while rejecting caller-owned mode-0555
  lookalikes. The cold `PATH` must resolve Git, Make, CC, Java, and Gradle to the exact five
  authority-bound executables.
- Any raw packed direct `refs/remotes/origin/HEAD` row is rejected even when a safe loose symbolic
  ref hides it.
- The original repository is moved, never copied or deleted, to an external exact same-device
  backup. The recursively symlink-free archive retains the journal, independent stage, ledgers,
  bundle, and compiled no-replace helper.
- Every source/stage/backup/failed directory move uses the exact planned source device/inode and a
  no-replace rename syscall. Both parent identities are opened and verified as dirfds before each
  operation; child opens are nonblocking so a changed special entry cannot delay the subsequent
  type/identity check. Operands, syscalls, and result checks are relative to those dirfds. The first
  state publication is likewise identity/parent-bound and no-replace; later generations atomically
  exchange the exact state and temporary inodes. An unexpected parent or state replacement is
  preserved, and layout rollback does not overwrite it.
- The compiled helper is identity/hash/mode/single-link verified and started as a resident broker
  before an operation can pause at a fixture barrier. Rewriting the preparation or archived helper
  path in place cannot substitute executed bytes; the on-disk mismatch cancels the armed move.
  Signals and ordinary rollback paths cancel an armed request or terminate an executing request,
  then stop and reap the broker before recovery begins.
- Finalization-state content is produced through the same exclusively opened descriptor returned by
  temporary creation, and its SHA-256 is computed from the exact byte stream written through that
  descriptor. Its named identity, mode, single-link count, descriptor-time digest, and regenerated
  exact schema are checked before publication; its identity, mode, link count, and exact digest are
  checked after publication and whenever an existing state is consumed. If the newly published
  inode's bytes change while the exact previous generation remains displaced, exchange recovery
  restores only that still-exact previous generation and retains the changed inode as evidence.
  Any different replacement or changed previous generation is preserved in place.
- Owner-tree comparison and final/original ref and hook validation emit their transient ledgers
  directly to a comparison or SHA-256 pipeline. They do not create a named truncation target that
  can be replaced between temporary-file creation and evidence generation.
- Preparation roots/directories and evidence/compiler/helper children are exclusively created
  relative to bound private directories. Preplanted symlinks/hardlinks fail before target
  bytes/modes change, and every regular preparation child must remain single-link.
- Private temporary creation begins only after validating its dedicated caller-owned mode-0700
  sibling parent. Old state generations, completed scratch, and failed scratch are retained by
  identity; cleanup never removes a different object that appears at a reused pathname.
- Catchable failures restore `FINAL_PREPARED`. Abrupt stops require explicit rollback/complete.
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

The namespace/file-management repair repeated the complete synthetic suite from exact commit
content and finished with `PASS zw3rk source finalization synthetic transaction suite`. It includes
exact source-operand replacement at every publication/recovery move, no-replace initial state,
identity-bound later state exchange, preparation-root/helper replacement, state and temporary
cleanup-path replacement preservation, a real pinned-Nix preflight, and exact cold `PATH`
resolution for Git, Make, CC, Java, and Gradle. The standalone helper passed
`cc -std=c11 -O2 -Wall -Wextra -Werror` plus no-replace directory/file, collision,
wrong-identity, and exchange fixtures. Bash syntax and `git diff --check` also passed.

The parent/closure repair repeated the complete synthetic suite after the final source edit and
finished with `PASS zw3rk source finalization synthetic transaction suite`. Both source and
destination parents were independently replaced after the resident helper had opened them for
directory no-replace, initial state-file no-replace, and state exchange; all six cases rejected
without changing accepted or replacement objects. Evidence/compiler/helper preplants and
preparation/archived helper in-place rewrites were likewise preserved without attacker execution.
The complete pinned Gradle and JDK trees were rebound on each invocation. The C helper passed
strict Darwin C11 compilation and live directory/file/exchange/collision selfchecks; the available
Darwin-hosted Linux musl compiler produced a strict warning/error-free static ELF helper without
network access.

The broker/state repair repeated the complete synthetic suite after the final source edit and
finished with `PASS zw3rk source finalization synthetic transaction suite`. It includes a signal at
an armed source move with complete rollback to `FINAL_PREPARED`, deterministic replacement after a
state exchange with preservation of every unexpected object, a hardlinked state temporary that is
rejected before publication, a Gradle executable outside its proposed runtime root, and
content-bound regular-file runtime fingerprints. Production and test-hook variants of the helper
passed strict Darwin C11 compilation; Bash syntax, diff, and documentation gates are green.

The transient-evidence/state-content repair adds deterministic replacement fixtures for the
owner-tree, final-ref, original-ref, and original-hook ledger barriers, plus a same-inode state
temporary content-change fixture that requires exact prior-state restoration and retention of the
changed inode. The complete synthetic suite finished with
`PASS zw3rk source finalization synthetic transaction suite`; changed-file ShellCheck, Bash syntax,
strict Darwin C11 production/test builds, helper usage, diff, and documentation gates are also
green.

The special-entry repair adds bounded FIFO-changed source/destination fixtures for directory and
file no-replace plus file exchange. The RED fixture stopped a blocked helper and failed at
`file-no-replace-source`; the GREEN helper returned promptly with nonzero status in all six cases,
with complete tree snapshots unchanged. Strict Darwin C11 production/test builds and the available
Darwin-hosted Linux musl static build are green. The complete synthetic suite remains pending until
the active forge process clears and a clean shared execution window is available.

## Next safe move

Independently review the frozen feature tip and its backup ref. If accepted:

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

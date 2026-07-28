---
type: Report
title: "Recoverable zw3rk source finalization"
date: 2026-07-27
---

# Recoverable zw3rk source finalization

## Outcome

`scripts/architecture/finalize-zw3rk-source.sh` supplies the deliberately separate actual zw3rk
source-finalization phase that the three-owner runner stops short of performing. The tool is local
only. It does not run `git-filter-repo`, rewrite the accepted pre-cut history, contact a remote,
push, deploy, delete the original repository, or infer authority from the coordinator archive.

The selected mechanism is:

1. require the accepted `ZW3RK_PRUNE_REHEARSAL_STAGED` coordinator state and exact downstream
   `ACCEPTED` evidence;
2. build a fully independent `git clone --no-local --no-hardlinks` repository;
3. create one deterministic commit whose parent is exactly `CUT_SHA` and whose tree is exactly the
   accepted zw3rk rehearsal tree;
4. cold-check that repository and all accepted downstream roots before source mutation;
5. fsync the plan, journal, repository, bundle, and containing directories;
6. identity-bind and no-replace rename the original source to a separately authority-bound
   same-device backup;
7. identity-bind and no-replace rename the prepared zw3rk repository to the exact source path;
8. verify the published repository and retained original again; and
9. retain the original backup and verified `git bundle --all` until a separate future authority
   releases them.

No normal-mode execution was performed by this package. All move, signal, collision, and recovery
tests use uniquely created synthetic repositories below `mktemp`.

## Why this mechanism

### Rejected: in-place history filtering

An in-place filter would rewrite accepted commit/tag identities, invalidate artifact and authority
bindings, remove or rewrite remote state, and strand linked worktrees. Its rollback boundary would
be a collection of reflogs and backups rather than the exact original repository. It also solves
the wrong problem: the zw3rk master worktree must become owner-only, while the accepted pre-cut
history should remain available.

### Insufficient alone: ordinary fast-forward in the live source

A prepared child commit could be fast-forwarded into the source repository, but checkout would
edit thousands of paths in place. A signal or filesystem failure could leave a partially updated
index/worktree, and the exact original administrative state would no longer be a one-rename
rollback object.

### Selected: independent prepared repository plus journaled swap

The independent repository is completely inspectable before the first source rename. The original
directory inode and all of its Git metadata remain byte-for-byte in the authority-bound backup
after success. Catchable failures return to the prepared layout. Abrupt stops leave two exact
objects whose locations are resolved only by explicit `recover --action rollback|complete`.

The transaction is implemented as a companion command rather than another large runner function.
It consumes the runner archive and accepted rehearsal state, but has a separate immutable authority
and separate fsynced journal. This keeps rehearsal authority incapable of granting source
replacement.

## History shape

The final commit is deterministic:

```text
FINAL_ZW3RK
├── parent: CUT_SHA
├── tree: accepted zw3rk rehearsal HEAD^{tree}
├── author/committer: Cardano Bean Split Coordinator
├── timestamp: CUT_SHA committer timestamp
└── message: cut: finalize zw3rk retained source at CUT_SHA
```

Therefore the new master preserves every ancestor reachable from `CUT_SHA`, while its checked-out
tree contains only the accepted zw3rk retained root.

## Separate authority

The authority must be a caller-owned, non-symlink, single-link regular file with mode `0600`,
outside the source, rehearsal, archive, backup, and protected trees. It has exactly these lines,
in this order, with one final LF and no duplicates or extra blank lines:

```properties
format=bean-zw3rk-source-finalization-authority-v1
scope=REPLACE_SOURCE_WITH_ZW3RK_ONLY_MASTER
cut_sha=<full 40-hex CUT>
source_repository=<exact canonical source>
coordinator_archive=<exact canonical archive>
zw3rk_rehearsal_repository=<exact canonical rehearsal>
final_stage_repository=<archive>/finalization/staged/zw3rk-final
backup_repository=<exact absent same-device path outside archive>
failed_final_repository=<archive>/finalization/failed/zw3rk-final
expected_final_tree=<full 40-hex Git tree>
expected_final_commit=<full 40-hex deterministic commit>
origin_url=<exact audited origin>
git_tool_path=<exact physical non-symlink Git executable>
git_tool_mode=<four octal digits>
git_tool_identity=<device:inode>
git_tool_sha256=<lowercase SHA-256>
git_tool_version=<exact first --version line>
make_tool_path=<exact physical non-symlink Make executable>
make_tool_mode=<four octal digits>
make_tool_identity=<device:inode>
make_tool_sha256=<lowercase SHA-256>
make_tool_version=<exact first --version line>
cc_tool_path=<exact physical non-symlink C compiler executable>
cc_tool_mode=<four octal digits>
cc_tool_identity=<device:inode>
cc_tool_sha256=<lowercase SHA-256>
cc_tool_version=<exact first --version line>
gradle_tool_path=<exact physical non-symlink Gradle executable>
gradle_tool_mode=<four octal digits>
gradle_tool_identity=<device:inode>
gradle_tool_sha256=<lowercase SHA-256>
gradle_runtime_root=<exact physical Gradle distribution root>
gradle_runtime_identity=<device:inode>
gradle_runtime_fingerprint=<complete no-follow runtime-tree fingerprint>
java_home=<exact physical immutable JDK home>
java_home_identity=<device:inode>
java_home_fingerprint=<complete no-follow JDK-tree fingerprint>
java_tool_path=<java_home>/bin/java
java_tool_mode=<four octal digits>
java_tool_identity=<device:inode>
java_tool_sha256=<lowercase SHA-256>
protected_www_repository=<exact protected www>
protected_profile_tree=<exact protected profile tree>
```

Every command receives every path and `CUT_SHA` again. The prepare plan binds the authority path,
device/inode, SHA-256, all explicit inputs, source/rehearsal/final root inodes, expected Git
identities, the exact runner plan/state/downstream-validation/artifact-tuple file identities and
hashes, protected-tree fingerprints, source/final config-ref-hook ledgers, bundle hash, the exact
external Git/Make/compiler path+mode+device/inode+bytes+version tuple, the exact Gradle and Java
path+mode+device/inode+bytes tuple, the complete Gradle distribution and JDK-home identities and
no-follow tree fingerprints, the compiled rename-helper identity/hash, and a full no-follow
fingerprint of the prepared final repository including its Git metadata. Each regular file in the
Gradle/JDK fingerprints contributes a SHA-256 of its bytes, rather than size-only metadata, and the
exact Gradle executable must be contained by the bound Gradle runtime root. Every Gradle/JDK
descendant must be a regular file, directory, or internal symlink that the effective caller can
neither write nor replace; caller-owned or externally redirected descendants fail closed. The
fsynced state journal repeats the runtime-tool and runner bindings and the exact CUT committer
epoch/timezone used to derive the final commit. Prepare rechecks the tools after compilation;
publish and recovery require the same external-authority tuple again before Git, Make, a journal
write, or a rename.

## Preconditions

The source must:

- be a canonical, clean and sterile non-bare Git repository on symbolic `master` at exact
  `CUT_SHA`;
- have one primary worktree and no linked worktrees, shallow state, alternates, active operation,
  lock, stash, graft, replacement, promisor object, backup, or non-master local branch;
- contain only tags and remote refs already absorbed by `CUT_SHA`;
- have exactly one audited `origin` URL and fetch refspec, exact master upstream, a restricted
  local-config schema, and either no `origin/HEAD` or one targeting `origin/master`;
- have only the exact tracked-safe `pre-commit`, `commit-msg`, and `pre-push` hooks, with active
  bytes and executable modes equal to `scripts/hooks/<name>` at `CUT_SHA`; and
- pass full Git object closure verification.

The finalizer disables hooks and user-controlled Git transport for all plumbing. It deliberately
reconstructs the accepted final config, origin/master tracking, refs, and three regular hook files.
The exact original config and regular/symlink hook representation remain unchanged in the backup.
It rejects a direct `origin/HEAD` in either loose or raw packed form, including a packed direct row
hidden by a safe loose symbolic ref.

The executable must be invoked directly so its `#!/bin/bash -p` startup boundary takes effect;
`bash finalize-zw3rk-source.sh` is rejected before argument parsing or mutation. Privileged Bash
suppresses `BASH_ENV`, imported functions, and startup-option injection before the first script
line. The outer process also isolates all `GIT_*`, loader, Perl, and AWK injection variables,
rejects ambient Git/Make/CC resolution or shell-function drift, and invokes those tools only by
their external-authority physical paths.

Each cold Make runs under `env -i`. Its allowlist contains only controlled locale/temp values,
authority-bound Git settings, exact `JAVA_HOME`, exact Gradle, the fresh Gradle cache, and the three
accepted artifact coordinates. Caller JVM, Gradle, Nix, `ORG_GRADLE_PROJECT_*`, Make, shell, and
startup variables do not enter the child. The child `PATH` contains only authority tool directories
plus verified system `/usr/bin` and the physical `/bin`. Git, Make, the C compiler, Java, and
Gradle must each resolve from that exact `PATH` to their authority-bound physical executable.
Every tool and JDK path is checked for the effective caller's ability to write or replace it;
sticky, group-writable `/nix/store` ancestry is accepted only when sticky-directory ownership
prevents that caller from replacing the root-owned entry. Caller-owned mode-0555 lookalikes remain
rejected. Both Make invocations force `SHELL=/bin/sh`, `.SHELLFLAGS=-c`, and an exact command-line
`GRADLE` value. Thus GNU make 4.4 cannot import `.SHELLFLAGS=-c true`, a caller
`GRADLE=/usr/bin/true` cannot replace the build, and a caller-owned apparently read-only Bash
shadow cannot run a recipe.

The coordinator archive must remain caller-owned mode `0700`, recursively symlink/special-free, and
bound to `ZW3RK_PRUNE_REHEARSAL_STAGED`. zw3rk, Kalxas, and Bitgongjakso tree ledgers are recomputed
against the accepted evidence. All three owner roots repeat clean policy and fresh-cache cold
checks before publication.

## Protected and recovery state

The existing coordinator archive can contain:

- the finalization plan and fsynced state journal;
- the independent symlink-free final repository;
- source config/ref/hook evidence;
- a verified `git bundle --all`; and
- the compiled, hash-bound no-replace rename helper.

It must not contain the opaque original repository directory. The accepted archive contract is
recursively symlink-free, while the source legitimately contains tracked repository-local hook
symlinks. The original backup is therefore a separately authority-bound same-device path outside
the archive. Publication scratch space is likewise created only after validating a private
caller-owned mode-0700 sibling parent outside the archive. Completed and failed scratch objects
are preserved by identity instead of path-cleaned, so a different object placed at the same
pathname is never removed. Preparation directories and direct evidence/compiler/helper children
are created exclusively relative to already bound private directories. Regular preparation files
must remain single-link objects with their creation identity and mode; preplanted symlinks,
hardlinks, or directory replacements are rejected before their target bytes or modes can change.

Protected `www` and profile paths are hard exclusions from every source, stage, backup, failed, and
archive target. Prepare binds their root identities and full recursive no-follow fingerprints,
including extended attributes on Darwin. Every later phase recomputes them.

## Journal and recovery DAG

```text
FINAL_PREPARED
    │
    ├─ fsynced SOURCE_MOVE_PENDING
    │        └─ source ──no-replace──> backup
    │
    ├─ fsynced SOURCE_BACKED_UP / FINAL_MOVE_PENDING
    │        └─ stage ───no-replace──> source
    │
    └─ FINAL_PUBLISHED_UNVERIFIED
             ├─ verify + cold check ──> ZW3RK_SOURCE_FINALIZED
             └─ catchable failure ───> quarantine final
                                         ─> restore original
                                         ─> restore final stage
                                         ─> FINAL_PREPARED

SIGKILL/power loss ──> recover --action rollback|complete
                       (exact object identities only; never guess/overwrite)
```

The first state generation is created exclusively and written through that same retained
descriptor while computing a digest of the exact bytes accepted by that descriptor. Its named
identity, mode, single-link count, descriptor-time digest, and regenerated exact schema are checked
before fsync and identity-bound no-replace publication. Every later generation is published by an
identity-bound atomic exchange with the exact recorded state inode; the displaced previous
generation remains in private scratch evidence. Publication rechecks the resulting state identity,
mode, link count, and exact digest, and state consumption regenerates the recognized state's whole
schema and requires the same digest. If a newly published inode's bytes change while the exact
previous generation is still displaced, the exact pair is conditionally exchanged back: the prior
state is restored and the changed inode is retained as evidence. A different replacement or changed
previous generation is preserved in place. Catchable rollback can still restore the recognized
directory objects without touching that compromised state pathname.

Owner-tree evidence comparison and final/original ref and hook validation do not materialize
named writable ledgers. The canonical rows stream directly from their producers into an accepted
evidence comparison or SHA-256 calculation, eliminating a pathname that could otherwise be replaced
before a truncating ledger write.

The source/stage and both source/backup parents must be on the same device. Every directory move,
including publication and every rollback/complete recovery edge, passes the planned source
device/inode plus both source and destination parent identities to the helper and uses no-replace
destination semantics. State no-replace/exchange operations carry the same complete operand and
parent tuple.

The small committed C helper opens and identity-verifies both parent directories, then opens
source/destination children nonblocking relative to those dirfds before verifying regular-file or
directory type, identity, and link count. A changed FIFO or other wrong child type therefore cannot
delay rejection. After the shell barrier it rechecks the named parents and children, invokes Darwin
`renameatx_np(RENAME_EXCL|RENAME_SWAP)` or Linux
`renameat2(RENAME_NOREPLACE|RENAME_EXCHANGE)` relative to the bound dirfds, and verifies the
resulting relative names. A parent-path replacement or wrong operand placement fails closed. After
an exchange, restoration occurs only while both names still contain the exact swapped pair;
otherwise every unexpected replacement is preserved in place.

The helper is compiled from the exact `CUT_SHA` blob with caller compiler flags removed into
private scratch. A hash-, identity-, mode-, and single-link-verified broker process is started
before its executable is moved no-replace into preparation evidence. That already resident
reviewed process performs all moves for the finalizer invocation. Each barrier rechecks the
on-disk helper before authorizing the armed operation, so an in-place rewrite is rejected and the
rewritten bytes never execute. Unsupported kernels fail closed. No compiled binary is committed.
The shell records broker request state before sending protocol bytes. A signal or ordinary
rollback cancels an armed operation or terminates an executing operation, then stops and reaps the
broker before recovery starts with a fresh protocol stream.

Recovery classifies only the recorded original and final root inodes with their accepted Git
identities. Unexpected source, backup, stage, failed-final, authority, state, temporary, or
evidence replacements remain in place. `rollback` restores original-at-source plus final-at-stage.
`complete` produces final-at-source plus original-at-backup. Neither action deletes the backup.

Classification is not mutation authority by itself. Before the first recovery journal write or
rename, the original object is rechecked against the complete prepared source evidence and the
final object is rechecked against the complete prepared final fingerprint at whichever recorded
location currently holds it. Dirty or Git-influenced same-inode objects therefore fail in place.

The rehearsal commit timestamp is never a recovery input. Prepare persists the exact CUT commit
epoch/timezone and binds the resulting final commit. Recovery first validates that plan and then
derives from an authority-bound source/backup/stage/failed repository that actually contains
`CUT_SHA`, falling back only to the already-bound CUT identity. This remains valid while the source
path is absent between the two renames.

## TDD and verification

The synthetic suite covers:

- deterministic parent/tree/commit identity and final symbolic master;
- exact authority schema, owner/mode/link/identity/byte binding and expected-ID tampering;
- deliberately different CUT and rehearsal timestamps across all four SIGKILL
  rollback/complete paths, plus distinct CUT author and committer timezones;
- accepted runner state, downstream evidence, and zw3rk final-tree-ledger tampering;
- coherent post-prepare runner-plan/downstream-validation/artifact-tuple mutation and runner-state
  inode replacement;
- clean/sterile source, detached/wrong branch, linked worktree, extra/stash refs, operation state,
  legacy graft, duplicate origin URL, loose, packed-direct, and loose-over-packed-direct unsafe
  `origin/HEAD`, unsafe config, ambient Git/make flag injection, and mutated tracked hook rejection;
- external Git/Make/CC mode, device/inode, byte, and version binding; exact Gradle/Java bytes and
  JDK-home identity; delegating PATH-shadow Git, no-op PATH-shadow Make, malicious-helper
  PATH-shadow CC; and repeated shadow rejection before publish and recovery without a journal
  write or rename;
- direct privileged-shebang startup, normal-`bash` rejection, `BASH_ENV`, caller-owned mode-0555
  child-Bash shadow, GNU make 4.4 `.SHELLFLAGS`, ambient `GRADLE`, JVM/Gradle/Nix option, and dynamic
  `ORG_GRADLE_PROJECT_*` isolation;
- real pinned-Nix execution with root-owned sticky/group-writable `/nix/store` ancestry; exact
  cold-environment resolution of Git, Make, the C compiler, Java, and Gradle; and caller-owned
  read-only-lookalike path rejection;
- complete content-bound Gradle-distribution and JDK-tree fingerprint binding, caller-owned tool
  rejection, launcher-outside-root rejection, and mismatched closure-fingerprint rejection;
- staged/final/failed graft, promisor, alternates, shallow, replacement-ref, dirty-worktree, and
  complete no-follow fingerprint rejection before publication or recovery mutation;
- independent clone with no alternates or shared/hardlinked regular-file inode;
- exact origin, upstream, config, refs, hook, source inode, no-follow tree, and bundle preservation;
- downstream and rehearsal changes after prepare;
- protected repository/profile changes;
- journal/fsync/parent-directory ordering around both renames;
- no-replace destination races and exact source-operand replacement at every publication and
  recovery directory move;
- FIFO-changed source/destination rejection for directory/file no-replace and file exchange, with
  bounded completion and unchanged accepted/replacement objects;
- independent after-open replacement of both parent pathnames for directory no-replace, initial
  state-file no-replace, and state-file exchange, with accepted and replacement objects unchanged;
- initial state destination collision, later state pathname replacement, state temporary-source
  replacement, state temporary hardlinking, bound-descriptor content production, same-inode
  temporary content change, exact prior-state restoration, and preserved unexpected state objects;
- replacement at the owner-tree, final-ref, original-ref, and original-hook transient-ledger
  barriers without changing the linked protected object;
- preplanted evidence-directory symlink and evidence/compiler/helper hardlinks, exclusive
  preparation-child creation, and preparation-root replacement without replacement-byte execution;
- in-place rewrite of both the preparation and archived rename helpers after validation, with no
  replacement-byte execution or accepted-object loss;
- strict Darwin and Linux C11 warning/error compilation, Darwin live no-replace/exchange
  selfchecks, and Linux live helper execution when the suite runs on Linux;
- active and cold temporary cleanup-path replacement preservation;
- catchable failure and `TERM` rollback after each source mutation;
- `TERM` while the rename broker is armed, with cancellation/reaping before exact rollback;
- post-exchange concurrent replacement, with conditional restoration of only the exact swapped
  pair;
- `SIGKILL` recovery in both rollback and complete directions; and
- unexpected replacement preservation.

Focused commands:

```text
bash scripts/test/zw3rk-source-finalization-test.sh
bash -n scripts/architecture/finalize-zw3rk-source.sh \
  scripts/test/zw3rk-source-finalization-test.sh
cc -std=c11 -O2 -Wall -Wextra -Werror \
  scripts/architecture/rename-no-replace.c -o <private-fixture>/rename-no-replace
cc -std=c11 -O2 -Wall -Wextra -Werror -DRENAME_NO_REPLACE_TESTING \
  scripts/architecture/rename-no-replace.c -o <private-fixture>/rename-no-replace-testing
<available-linux-cc> -std=c11 -O2 -Wall -Wextra -Werror -static \
  scripts/architecture/rename-no-replace.c -o <private-fixture>/rename-no-replace-linux
bash scripts/lode-check.sh
bash scripts/lode-frontmatter.sh
bash scripts/lode-index.sh --check
git diff --check
```

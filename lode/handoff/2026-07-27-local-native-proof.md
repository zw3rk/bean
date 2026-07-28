---
type: Report
title: "Local current-platform native split proof handoff"
date: 2026-07-27
---

# Local current-platform native split proof handoff

## Landing state

The first implementation ended at `1208091c67a96aaaf2b6fa038ac526e5aac5f97e` and failed independent
review. That rejected state is retained at `backup/local-native-proof-rejected-1208091c6`.

The repair is on `split/local-native-proof-hardening-1208091c6`, based exactly on that rejected
tip. Its separate RED commits are `48557cfc74d65954e58c91f3b38dbd71ecd791a4`,
`4a5105e3e007c11dc7fff418a06304bc6deb3cf7`, and
`f11a1a6c282bfd8bd5b7fb3e112b0135dc78cdec`. GREEN is
`fd6be36051b40151cf2548d24fe8716ce35fd266`.

A later independent review found that ambient Git configuration and repository/object environment
could still affect a run. That reviewed tip is frozen at
`backup/local-native-proof-git-env-rejected-daeca7890`. Its repair is on
`split/local-native-proof-git-env-repair-daeca7890`, with RED
`fc387172053ec8df2d51724f5af6b50106b2b9fa` and GREEN
`3aa6bac69e307ec615acd987a8561281070e8697`.

A further independent review rejected that candidate because shell startup/imported-function and
Perl state remained injectable, repository-local executable Git configuration could affect
commands, index flags could hide changed tool-root bytes from ordinary clean status, and
linked-worktree Git state was not checked in both the absolute and common Git directories. The
rejected tip `b596f1d0025cba664484f19b2597001006f8c25f` is frozen at
`backup/local-native-proof-shell-git-rejected-b596f1d00`. Its repair is on
`split/local-native-proof-shell-git-repair-b596f1d00`, with RED
`bec455ba84509853408ffad66788fbc4bcc7a9ff` and GREEN
`cb1b34f4ca5062284a06ab4fbc17d9d21732b975`. A final case-normalization audit added RED
`5d516a94e77347267cd483f8febcd6d4a8609351` and GREEN
`624cbcb69cd1300aed84f26e6cf5b5fa482ec8a6` for canonical lowercase partial-clone keys.

Independent review rejected tip `953513f3abd3a4aa087a7d325c685400366fe617`: `_JAVA_OPTIONS` and
`JAVA_OPTS` remained injectable, symlinked Git object subdirectories escaped storage-independence
checks, executable ancestry and cleanup still had replacement races, and included local Git
configuration escaped the claimed rejection. The complete adversarial RED is
`86f16ab29d3b4c1b09c31954396911a5f668ed17`; GREEN is
`034bd0991752ab4cd3c14bd4408db63177c8719b`.

Fresh independent review rejected frozen tip `52c6816b199334f3d22cdccb449314e31fe97561`.
Production executable ancestry rejected the normal root-owned `nixbld`-group-writable Nix-store
boundary even when the effective caller could not write it; publication did not bind the verified
bundle inode or a private verifier; external hardlinks and repository config replacement remained
possible authorities; and verifier diagnostics used a shared-parent temporary file. The complete
RED is `5e9691e71a218df27e780a39db9896d4a3423781`; GREEN is
`d98fa9755e9d67e26cbabacb260965eda3dd81ab`. This repair is not merged or pushed and must receive a
fresh independent review.

Independent review then rejected frozen tip
`70f6487230e2091ba21c66fc77b91bf5f394cae5`, retained at
`backup/local-native-proof-publication-authority-70f648723`. The private verifier pathname could
still be replaced between its last assertion and execution; a byte-coherent final output
replacement could be verified by pathname; publication rename authority was not bound to held
source and destination parent descriptors; and the validation result pathname was not bound for
its complete write/read/cleanup lifetime. The complete RED is
`df167427582e3ff725527744f0a9104ea1010066`; GREEN is
`af10e18b12365214321a9b7bdf9991f36e207a01`. This repair remains on
`split/local-native-proof-shell-git-repair-b596f1d00`. It is not merged or pushed and must receive
a fresh independent review.

Third independent review rejected frozen tip
`2799a14c2f7d713ed314601e521a3513dab185d6`, retained at
`backup/local-native-proof-descriptor-lifetimes-2799a14c2f`. Final verification still reopened the
published output pathname instead of traversing the held output-directory descriptor, so a valid
temporary pathname replacement restored before the final identity check was not observable.
Validation also retained its result pathname through Perl write and shell read, leaving a final
pathname-dependent cleanup interval. The complete RED is
`53ac51e8b5257cab59d2bffdc5219e30b9d19044`; GREEN is
`f9d2ade388aa0aa8e22d53841d3ece7310f25a08`. This repair remains on
`split/local-native-proof-shell-git-repair-b596f1d00`. It is not merged or pushed and must receive
a fresh independent review.

Fourth independent review rejected frozen tip
`18da8f798f77eac9fa98098fc7d538b549af2aa5`, retained at
`backup/local-native-proof-held-directory-18da8f798f`. Final validation cleanup still closed its
held directory before a pathname removal, `rmdir` was absent from the fixed system-tool ledger,
and production native input ancestry could remain caller-manageable. The complete RED is
`fac0386d245b388107dea574dc93cd7f370d3609`; GREEN is
`caec1d5bc9b7cc63298af57a15d188df3d8c7ff8`. This repair remains on
`split/local-native-proof-shell-git-repair-b596f1d00`. It is not merged or pushed and must receive
a fresh independent review.

## Read first

- `config/architecture/r12-native-proof-rows.tsv`
- `scripts/test/local-split-native-proof-test.sh`
- `lode/plan/2026-07-18-repository-boundaries-and-lean-execution.md`

## Candidate design

The proof format is `bean-local-split-native-proof-v1` and closes exactly the current-platform
machine-evidence rows `NATIVE-CRYPTO`, `NATIVE-NODE.DIFFUSION`, and `NATIVE-STORAGE`. It repeats the
fixed test commands in two fresh no-local clones with separate initially absent Gradle, Cargo, and
Rust target directories. The executing tool checkout and candidate source checkout are themselves
separate clean exact-SHA no-local/no-hardlink clones. It binds and rechecks the source commit/tree,
canonical immutable tool path/mode/device/inode/bytes/version and exact expected arguments, native
library source identities and private sealed no-hardlink snapshots, command logs, JUnit XML, result
properties, and complete bundle inventory.

The repaired authority boundary treats the repository root, candidate checkout, and both run
clones as four independent roots. The coordinator rejects ordinary or HTTP alternates, shared Git
common-object directories, shared or nested canonical object directories, and any shared
regular-file inode across those roots, both before and after execution. Repository-affecting
ambient Git config, repository/worktree/index, graft/replacement, namespace, template, executable,
and object-store variables are one fail-closed input class. All `GIT_*` state is then cleared before
each bound Git call; system/global config and replacement objects stay disabled for coordinator,
verifier, and transitive child Git.

The coordinator and verifier must be executed directly through their absolute privileged
`/bin/bash -p` shebangs; an explicit interpreter invocation is rejected. Privileged startup
suppresses `BASH_ENV` and imported functions before the first script statement, after which the
scripts reject ambient shell-startup/function and every `PERL*` input. Perl is an explicit
canonical immutable `--perl` authority, is included in the retained tool/version ledger, and is
the only interpreter used for proof parsing and hashing.

Caller `PATH` is discarded before any external command. Proof plumbing is restricted to
`/usr/bin:/bin`, and every used system executable is required to resolve to a root-owned regular
file that is not group/world writable. Its exact path, mode, identity, and SHA-256 are retained in
`system-tools.tsv` and independently rechecked by the verifier; the fixed inventory includes
`rmdir` even though final validation no longer depends on removing its retained directory.
Transitive Git receives only the sealed private Git shim prepended to that fixed system path.
Caller shadows of `shasum`, `stat`, `find`, or other plumbing cannot participate in byte, mode,
identity, or inventory decisions.

Production runtime executable ancestry is evaluated against the effective caller rather than raw
group/world mode bits. A root-owned `nixbld`-group-writable `/nix/store` is accepted only when the
caller is not in that group; caller-writable ancestry remains rejected, with the narrow normal
sticky/root-owned boundary honored. Fixture mode permits a sealed user-owned leaf hierarchy only
and rejects a directly mutable tool parent. The coordinator revalidates canonical path, ancestry,
mode, identity, and bytes immediately before and after every retained command; the verifier repeats
the effective-authority ancestry checks before and after each live version command. A fixture child
atomically replaces the Git parent with a symlink during execution and proves the post-command
check fails closed. A real pinned Nix-store Git 2.54.0 path now passes the production ancestry
preflight before the deliberate wrong-SHA stop. Production native input files and every ancestor
must likewise be non-caller-manageable; only the explicit fixture boundary permits a sealed
user-owned hierarchy.

Each run retains a complete tracked-file checkout ledger with exact source SHA/tree, Git mode and
blob id, raw-byte SHA-256, and size. The coordinator computes the raw Git blob id directly from
every checked-out file before execution, repeats the comparison afterward, and requires the
ledgers to remain byte-identical. The verifier matches both ledgers to the exact candidate commit
tree and independently hashes the complete candidate and tool checkouts. Ordinary clean status is
not proof authority: a direct filesystem walk rejects untracked or special entries regardless of
ignore rules, `assume-unchanged`, `skip-worktree`, or fsmonitor state. The full authority ledgers
are re-created and compared after both runs and again before publication. This closes clean-status
false negatives such as `core.autocrlf` normalizing a byte-rewritten checkout back to a clean
status.

Every bound Git call overrides fsmonitor, hooks, and external attributes to inert values.
Repository-local or worktree-local fsmonitor, hooks, filters, executable diff/merge/upload-pack,
SSH-command, protocol, checkout-normalization, or attribute configuration is rejected before any
status-like operation (ordinary status is not used). Local `include.path` and `includeIf.*.path`
are rejected, and unsafe/partial-clone queries resolve includes before deciding. Grafts, shallow
state, ordinary/HTTP alternates, partial/promisor configuration, and `.promisor` object markers are
inspected in both the absolute Git directory and the common Git directory, including linked
worktrees. Main and worktree config storage must be regular, non-symlink, single-link files; their
mode, device/inode, size, and bytes are bound across every include-aware query and the full run.
Every reachable object-storage entry must be a real single-link regular file or directory:
symlinked pack directories, loose-object fanouts, and external hardlinks from either loose or pack
objects are rejected before their contents can escape the shared-inode and promisor walks. Every
tracked authority file in both live checkouts must also have link count one.

The verifier independently repeats the corresponding alternates, common/object-directory, and
inode checks between the two live authority repositories and validates the sealed per-run
inventories. The exact three-row contract and the supported-API census are parsed rather than
matched as free text; their committed bytes and stable row fields are part of the evidence.

JUnit evidence is parsed structurally with `XML::Parser`: one root suite, exact direct testcase
children, no duplicates, skips, failures, or errors, and no document type or external entity. Java
is bound to the canonical supplied `JAVA_HOME/bin/java`. A sealed Gradle init script asserts both
the daemon `java.home` and daemon executable and sets every test worker's exact executable; the
bundle records and verifies those markers and a per-run Java runtime ledger.
`JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS`, `JAVA_OPTS`, and `GRADLE_OPTS` are removed
before any runtime child and again from the verifier's explicit child environment, closing both
HotSpot-agent and Gradle-launcher injection.

Cargo/Rust wrapper, encoded-rustflag, target/profile, and parent `.cargo/config*` injection paths
are removed or rejected. A private read-only `git` shim pins transitive bare-`git` invocations to
the explicit reviewed Git executable, and child-Git identity plus actual invocations are recorded
and verified. Temporary-tree cleanup opens the original work root as its working directory, checks
that descriptor-bound identity, and removes contents only through `.` with no symlink traversal or
filesystem crossing. It never recursively removes the root pathname: successful cleanup retains an
empty mode-0500 anchor, while a before-check replacement preserves both trees and an after-check
replacement preserves the replacement root and refuses pathname removal.

Verifier output is created as a mode-0700 private temporary directory. Its result file is created
exclusively and immediately opened on separate retained write and read descriptors; identity and
single-link state are captured from the descriptors, then the pathname is immediately removed by
descriptor-relative `unlinkat` before Perl writes. Perl writes and the shell reads only the
anonymous inode. After both file descriptors close, the verifier inspects the still-held
validation directory through its descriptor, requires it to be empty, seals it to mode 0500
through that descriptor, and repeats its descriptor/path identity and mode checks. The sealed empty
anchor is intentionally retained, eliminating a final pathname-removal interval. An unexpected
object or a replacement at the former pathname is preserved and fails closed.

The coordinator installs a private mode-0500 byte capture of the source-matched verifier. Every
invocation opens that capture, asserts its identity, and executes the already-open bytes through
`/bin/bash -p /dev/fd/9` while the descriptor remains held. A concurrent pathname replacement
immediately after the assertion is never executed, is preserved together with the captured
original, and produces an identity failure after descriptor-bound execution. A replacement of the
tracked source verifier after its final check is likewise preserved but never executed.

Publication binds the verified bundle device/inode and output-parent identity. On Darwin the bundle
is staged into the output parent, resealed, and fully reverified by the private captured verifier;
the source and destination parents remain open and identity-bound while all moves use relative
names with `renameatx_np(RENAME_EXCL)` on Darwin or `renameat2(RENAME_NOREPLACE)` on Linux. Replacing
the destination parent after binding causes no move into either parent. The final same-parent
publication uses the same held destination-parent descriptor. The post-rename output must retain
the exact verified directory identity. Final verification is started by a portable Perl
filehandle-`chdir` broker from the already-open output directory and traverses the proof as `.`; it
never reopens the output pathname. The verifier binds that working-directory identity while
retaining the absolute disjointness authority path. A valid temporary output pathname replacement
restored before the final postcheck is recorded as an identity change, while both proof trees are
preserved. A persistent byte-coherent output replacement, deterministic source-bundle replacement
after the final staged verifier, and a late occupied output likewise preserve the involved trees
without replacing an occupied destination.

Crypto evidence exercises libsodium Ed25519, blst BLS12-381, the Rust-built ed25519-dalek batch
cdylib, and `NodeDistributionNativeSmokeMain`, including `System.load` of libsecp256k1. The active
production secp256k1 implementation remains the reviewed BouncyCastle composition; this proves the
packaged native library is loadable, not that production Plutus secp calls use it.

The `NATIVE-NODE.DIFFUSION` census row remains owned by the `node-diffusion` module. Its present
current-platform process-memory probe is compiled and run from `node-app`; that evidence location
does not transfer ownership of the row. The verifier requires every exact testcase in the three
crypto classes, including all five non-skipped `Ed25519BatchNativeTest` methods.

## Blockers and pickup points

The proof is current-platform only: Darwin or Linux on aarch64 or x86_64. Cross-platform decision
D08 remains OPEN. No remote, deployment, durable publication, live-system, or credential authority
is granted.

No production native proof was run. The production coordinator must wait for the final candidate C
so its source SHA/tree and current-platform evidence bind the actual candidate. The split acceptance
packager/runner must consume the independently reviewed immutable bundle before claiming these
three rows. Cross-platform D08 stays open.

## Verification

- `bash scripts/test/local-split-native-proof-test.sh` — PASS. This covers two no-local/no-hardlink
  fixture runs plus wrong source/platform/rows/census, every exact non-skipped JUnit testcase,
  comment/text-forged XML, missing secp loadability, forged/swapped logs and arguments, same/nested
  authority roots, ordinary and HTTP alternates, linked worktrees with a shared common object
  store, absolute/common Git-directory graft/shallow/promisor state, repository-local fsmonitor
  (proven not executed), hooks and executable config, `assume-unchanged` and `skip-worktree`,
  distinct canonical object stores, cross-root hardlinks, colliding caches, parent Cargo
  configuration and runtime injection, all repository-affecting ambient `GIT_*` inputs, a concrete
  `core.autocrlf` checkout-byte rewrite, privileged-shell/direct-execution enforcement,
  `BASH_ENV`, exported-Perl-function and `PERL5OPT` injection, caller `shasum`/`stat`/`find`
  shadows, included local Git configuration, symlinked pack/loose-object storage, mutable and
  atomically replaced tool ancestry, real pinned-Nix Git ancestry, config symlink/hardlink and
  mid-verification replacement, loose/pack-object and tracked-authority external hardlinks,
  private validation-output replacement, private-verifier replacement, verified-bundle replacement,
  late no-replace publication collision, cleanup replacement before and after its identity check,
  poisoned child Git, all five JVM/Gradle launcher-injection variables,
  Java/daemon/worker mismatch, native/tool mutation, production-style native-input and
  native-library-source ancestry,
  extra/truncated/malformed payload, writable/symlink/hardlink rejection, and cleanup-root
  replacement preservation. It also requires `rmdir` in the fixed system-tool ledger and verifies
  that a final validation-directory replacement is preserved while the bound original anchor
  remains retained.
- `BEAN_NATIVE_PROOF_REAL_NIX_GIT=/nix/store/qv6gz3dh577d4n2hmdb4w7cl33gvqh1a-git-2.54.0/bin/git
  /bin/bash scripts/test/local-split-native-proof-test.sh` — PASS on the final GREEN source. In
  addition to the retained corpus above, this covers validation-result replacement before identity
  capture, an unexpected object at the already-unlinked validation-result pathname after Perl
  write and before shell read, private-verifier replacement immediately after assertion with a
  non-executing marker, source/destination-parent descriptor binding with zero unintended move on
  parent replacement, a persistent byte-coherent final-output replacement, and a valid temporary
  final-output replacement restored before the postcheck. The validation replacement is preserved
  and never read or removed; both output bundles are preserved and independently verify.
- Pinned ShellCheck 0.11.0 with `--severity=warning` on the coordinator, verifier, and fixture —
  PASS.
- `bash -n` on all three shell files and `git diff --check` — PASS.

Scheduled forge-PDF regeneration remained active during this synthetic work. Only the pinned Nix
Git resolution and production ancestry preflight were exercised; no real Gradle, Java, Cargo/Rust
build, formatter, remote, deployment, or live action was started.

## Next safe move

Obtain an independent review of the repaired tip. Do not accept the earlier review or the synthetic
fixture as production proof. After acceptance, rebase/linearize it with the other accepted split
proof slices. At final candidate C, run the real two-run current-platform proof with the exact
immutable Nix tools and bind its accepted bundle into the C/T acceptance evidence.

---
type: Report
title: "Local split distribution proof handoff"
date: 2026-07-27
---

# Local split distribution proof handoff

## Landing state

- Worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-local-distribution-proof-source-shell-repair`
- Branch: `split/local-distribution-proof-source-shell-repair-cd02f425`
- Reviewed predecessor: `49c1acb657855ad307b264bccfa9084f014c2322`
- Rejected review tip: `79c4f5f00da4d1d184f49a751d3b8040f2992fa4`
- Repair-base backup: `backup/local-distribution-proof-hardening-reviewed-79c4f5f00`
- Original RED/GREEN: `704b1953f` / `aa55c95d5`
- Review-hardening RED: `1801e0dbb`
- Review-hardening GREEN: `c2007732c`
- Final-hardening RED: `293e16891`
- Final-hardening GREEN: `842ec7179`
- Rejected round-three review tip: `4274cae2019f18c1137553616811431969886025`
- Round-three RED: `f90a72d8a`
- Round-three GREEN: `ed9a26fd7`
- Rejected-tip backup: `backup/local-distribution-proof-round3-rejected-4274cae20`
- Source/shell repair base: `cd02f425f380e2eca62cf335056f731656e2a8b8`
- Source/shell rejected-tip backup:
  `backup/local-distribution-proof-round3-rejected-cd02f425`
- Source/shell RED commits: `07176d084`, `cf712be47`, and `3815ba741`
- Source/shell fixture isolation: `55f024b`
- Source/shell GREEN: `d46130f3d`
- Rejected source/shell review tip: `8d167d1ba`
- Final authority-repair RED: `c1108386b`
- Final authority-repair GREEN: `0e25372a8`
- Final authority-repair handoff: this document commit
- Final authority-repair backup:
  `backup/local-distribution-proof-source-shell-repair-final`
- Reopened fixed-point/ownership review RED: `b5a84475f`
- Recursive-race fixture REDs: `530a46c`, `16bcf5e67`, and `de72ee703`
- Directory-root swap fixture GREEN: `a415f219b`
- Nested-authority branch RED: `f3413b4a0`
- Reopened fixed-point/ownership GREEN: `79cf52cc5`
- Nested-authority masking RED: `7c58f85eb`
- Nested-authority masking GREEN: `7cc31b199`
- Focused failure at frozen tip: `bdf31bf74`
- Restricted-clone/minimal-Bash RED: `b28af4506`
- Focused-promisor RED refinement: `87bf098f5`
- Restricted-clone/minimal-Bash GREEN: `13aacbb4d`
- Reopened repair state: the production/source-closure implementation and fixture repair are
  committed and static/micro-probe green. The first corrected focused dynamic exposed and retained
  two further defects; both are repaired, but the focused selector has not yet rerun or been
  accepted at the new tip.
- Merge/push state: not merged and not pushed.

## Current reopened review status

**NOT ACCEPTED.** The prior 56-minute fixture GREEN remains useful historical evidence, but a later
review found that the proof held only selected entry scripts rather than the recursively invoked
source-tool closure, and that production directory authority did not reject every caller-owned
descendant. The current repair therefore:

- derives one exact 15-file fixed-point source-tool inventory from raw committed Git blobs;
- records path, Git mode, SHA-256, and fixed descriptor number in
  `execution-source-tools.tsv`;
- opens one read-only descriptor per tool, removes every snapshot pathname, and routes every direct
  and transitive Bash/Perl source-tool edge through `/dev/fd/20` through `/dev/fd/34`;
- keeps source data roots separate from held tool descriptors so a fresh source clone supplies data
  without supplying executable helper paths;
- rejects caller-owned, effectively writable, special, and multiply linked production authority
  descendants, including bundle, artifact, JDK, and native-directory closures; and
- requires each selected native library to resolve inside its pinned native directory.

The fixture has deterministic, fixture-only barriers, forbidden-UID injection, and an exact
canonical descendant-path/tree-label sentinel for transient replacement/restoration and ownership
negatives. The path sentinel is rejected outside fixture mode and does not skip the production
tree root or weaken ordinary traversal. The focused matrix now reaches the writable-file,
special-entry, and hardlink diagnostics under sealed JDK and native roots with a nonmatching UID.
Exact-path cases also use that nonmatching UID, require a distinct diagnostic containing the exact
path and production tree label, track whether the sentinel was visited, and fail if traversal
completes without visiting it; ordinary caller-UID rejection cannot satisfy them. Two focused
attempts rejected the initial file-level swap harness: in-place replacement truncated the
executing coordinator inode, while rename-aside/back preserved the inode but changed tracked-file
ctime and invalidated Git's stat cache. The accepted fixture design now prebuilds a complete
replacement repository outside the live root, moves the untouched original repository directory
aside, installs the replacement at the exact root, then moves the replacement aside and restores
the exact original directory. Per-target original/replacement identities and modes, original
ctimes, repository-root identities, and the original index SHA are persisted and asserted.
Reverse-order EXIT cleanup restores any partial active swap before releasing barriers. No
`update-index` refresh is used.

The first focused run at `bdf31bf74` retained
`/private/tmp/nix-shell.FnA21i/bean-local-distribution-proof-test.jy8zTX` and
`/private/tmp/01-distribution-authority-review-bdf31bf744.log`. Its watcher failed after exact
restoration because the fixture incorrectly required physical mode `0755` for raw Git mode
`100755`; the runner's deliberate `umask 077` had correctly checked out every executable tool as
`0700`. The exact original identity, mode, ctime, root identity, index SHA, raw bytes, and
`diff-files` checks remain intact. The raw closure now maps Git `100755` to regular non-symlink
filesystem entries with at least one executable bit. The micro probe clones under `umask 077`,
asserts physical `0700` against raw Git `100755`, and exercises normal and EXIT restoration.

That run also exposed that the pinned minimal Bash is compiled without the optional `compgen`
builtin. Process-substitution and conditional uses had failed open for `ORG_GRADLE_PROJECT_*`
sanitization and `.promisor` marker discovery. Runner and verifier now use Bash 3-compatible
`${!ORG_GRADLE_PROJECT_@}` enumeration and explicit `-e`/`-L` promisor glob walks. The fixture
directly observes both exact injected ORG sentinels, requires every focused source-closure Gradle
capture to be clear, and places a standalone `.promisor` marker negative before the focused exit.

Static Bash 3 parsing, Perl syntax, exact 15-path runner/verifier parity, descriptor-map parity,
`git diff --check`, `authority-review-static`, and the dedicated `authority-swap-probe` pass. The
probe covers both normal restoration and EXIT-style cleanup of an active swap and proves raw Git
blob/executable-mode agreement, unchanged child identities/ctimes, default `diff-files` cleanliness, an
unchanged index SHA, an empty backup root, and no wrapper execution. The corrected focused dynamic
`authority-review` selector and the full corpus remain deliberately unrun at the new GREEN pending
fresh review and an idle shared forge.

## Read first

- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Three-owner full local split handoff](2026-07-26-three-owner-full-local-split.md)
- [CUT-04 node distribution report](../reports/2026-07-26-cut04-node-distribution.md)
- `scripts/architecture/run-local-split-distribution-proof.sh`
- `scripts/architecture/verify-local-split-distribution-proof.sh`
- `scripts/test/local-split-distribution-proof-test.sh`

## Previously verified state (superseded pending reopened acceptance)

The new coordinator produces one immutable
`bean-local-split-distribution-proof-v1` directory. It is source-bound to a clean exact commit and
records local-only evidence for:

- two `git clone --no-local --no-hardlinks` detached source clones with no alternates or shared
  regular-file inodes;
- two node-distribution stages using distinct initially absent Gradle caches, `--no-build-cache`,
  and `--rerun-tasks`;
- byte-identical complete distribution-repository and extracted-payload tree ledgers;
- two verified extractions, two packaged-native smokes, and two retained-node closure checks;
- one Bitgongjakso external local-N2C consumer run;
- strict dependency verification plus every exact application `installDist` in zw3rk,
  Bitgongjakso, and Kalxas owner materializations (13 applications total); and
- exact committed-tool hashes, runtime-tool hashes, filesystem identities, artifact tuple, and
  full embedded reviewed owner proof bundles.

The final hardening closes the independent-review gaps rather than relying on asserted properties:

- the coordinator and standalone verifier are entered with an exact privileged Bash and require
  an immutable, strictly sorted `command/path` system-tool manifest. They replace `PATH` with a
  sealed private shim directory, bind the original and resolved tool paths, identities, modes,
  link targets, and hashes, and recheck those authorities throughout the proof;
- all child proof scripts execute through the explicit Bash with
  `--noprofile --norc -p`. The private Bash and Gradle shims bind the same exact shell target,
  Gradle is pinned to the supplied JDK with auto-detection disabled, and Bash/JVM/Gradle startup
  and project-injection variables are cleared and proven absent at both ends of execution;
- the executing coordinator checkout, candidate checkout, and both run clones must be independent,
  non-containing clean exact-SHA roots. Their canonical Git common directories and object stores
  are pairwise disjoint, have distinct identities, and have no shared regular-file inodes; linked
  worktrees sharing one common object store are rejected;
- source authority rejects replacement refs, grafts, shallow state, alternates, promisor/partial
  clones, fsmonitor configuration/index extensions, and assume-unchanged or skip-worktree flags.
  HEAD and tree resolution use `--no-replace-objects`; index state is tied to the raw source tree;
  and every tracked working file is rehashed as a raw Git blob with its executable bit checked
  independently of clean/smudge or diff filters;
- the accepted artifact repository is copied without hard links into a private
  `artifact-repository-snapshot`, reverified against the exact tuple, sealed read-only, checked
  after every phase, and is the only repository URI any Gradle consumer receives;
- Git, Gradle, the JDK executable/release file, and the three selected native-library files are
  bound by canonical path, device/inode identity, immutable mode, SHA-256, and a deliberately
  narrow observation. Git and Gradle carry observed versions, the Java executable is tied to the
  adjacent JDK release's `JAVA_VERSION`, and native inputs are only claimed as
  `content-addressed-packaged-input` rather than assigned an unobserved version;
- every transitive source tool sees a sealed private `git` PATH shim whose exact bytes, identity,
  mode, target path, and target hash are bound into the proof. Git environment overrides are
  cleared, global/system configuration is disabled, PATH-shadow Git executables are never used,
  and the verifier recreates and rechecks the same authority independently;
- `census-rows.tsv` proves exactly `DIST-BITGONG` and `DIST-KALXAS`, the verifier emits exactly one
  `verified_rows=DIST-BITGONG,DIST-KALXAS` result row, and `NATIVE-CRYPTO`,
  `NATIVE-NODE.DIFFUSION`, and `NATIVE-STORAGE` remain open under D-06/D-08;
- `identities.tsv` binds live coordinator, candidate, artifact-input, and proof-output roots and
  derives every deleted private role from the exact output-parent/name work-root pattern. The
  standalone verifier repeats the runner's pairwise external-root disjointness checks, rejects
  coherently nested bundle/artifact layouts, and validates `git-stores.tsv` plus
  `git-path-authority.tsv`;
- `runs.tsv`, full tree ledgers, exact provenance/checksum schemas, and the semantic CycloneDX
  component inventory replace free-form `PASS` substring evidence.

All transitive temporary work is confined beneath the runner's guarded private temp root. The
standalone verifier records both its canonical temp parent and root identities, uses no-follow
permission repair, refuses to delete a replacement root, and rechecks the complete runtime and Git
PATH authorities at exit with a second distinct initially absent Gradle version cache.

The packaged-native smoke is deliberately narrower than a native-census acceptance gate: on the
one recorded host it executes the node distribution's packaged libsodium and blst bindings and
loads its packaged libsecp256k1. It does not prove the ed25519-batch replay library,
`node-diffusion` libproc behavior, storage mmap behavior, or any other platform. Consequently this
bundle can discharge the two exact `DIST-*` rows only. Every `NATIVE-*` row remains open under D-06
and D-08.

The verifier remains an independent post-source-closure proof interface:

    scripts/architecture/verify-local-split-distribution-proof.sh \
      --repository CLEAN_GIT_TOP \
      --bundle IMMUTABLE_DISTRIBUTION_PROOF \
      --artifact-repository VERIFIED_ARTIFACT_REPOSITORY \
      --expected-git IMMUTABLE_GIT \
      --expected-bash IMMUTABLE_BASH \
      --expected-gradle IMMUTABLE_GRADLE \
      --expected-system-tools IMMUTABLE_COMMAND_PATH_TSV \
      --expected-java-home IMMUTABLE_JDK \
      --expected-libsodium DIRECTORY \
      --expected-libblst DIRECTORY \
      --expected-libsecp256k1 DIRECTORY

It emits the proof format, source SHA, version, platform, exact scope, census authority, and
manifest SHA-256. The
outer acceptance packager must compare the embedded artifact tuple byte-for-byte with its tuple,
compare each embedded owner-proof manifest with the corresponding outer owner bundle, then invoke
this verifier on its captured copy. Distribution and native census rows remain fatal until the
relevant evidence is integrated, but this proof is sufficient only for the distribution rows.
Native rows require their separate exact native/platform evidence.

This is local same-host machine evidence only. It grants no D-08 cross-platform, remote,
durable-publication, deployment, credential-transfer, or live-system authority.

The final authority repair is implemented but remains pending a fresh independent review on a
clean immutable tip. It adds the following local-correctness constraints:

- runner and verifier clear Perl startup variables before their first Perl invocation and retain
  the existing Bash/JVM/Gradle environment clearing for every proof child;
- production inputs are checked before bootstrap tools run, reject caller-owned or writable
  ancestry, and accept immutable multi-user Nix paths whose symlink targets resolve to separately
  checked immutable paths;
- the full scripts parse and execute under macOS Bash 3.2, including fixture runs;
- Git raw configuration, HEAD, index, and object-store topology are recorded into the source
  authority and checked again after proof execution. Includes, behavior-changing filters, linked
  object storage, and identity replacement are rejected before their values can affect an
  accepted result;
- the complete JDK directory closure, including internal symlink targets and file contents, is
  recorded as `jdk-closure.tsv` and compared at the proof boundary;
- stage, materializer, and verifier entry scripts execute from private committed-blob snapshots
  held open by descriptor, while their repository root remains explicit;
- child temporary files are confined to private roots created after tool bootstrap; and
- cleanup checks both parent and root identities, retains an unexpected replacement, and reports
  the identity mismatch instead of removing the replacement.

## Verification

- RED failed on the absent coordinator as intended.
- `bash -n` on the coordinator, verifier, stage, materializer, and fixture: pass.
- `scripts/test/local-split-distribution-proof-test.sh`: pass at final authority-repair GREEN,
  including the complete slow positive and rejection matrix.
- focused `system-cleanup` selector: pass with both exact moves at status zero, replacement
  device/inode identity retained, and both runtime-root and system-tool-root replacements
  reported and retained by cleanup.
- focused `git-tail` selector: pass across the Git authority, cleanup, root-layout, runtime,
  descriptor-swap, and remaining tail cases.
- focused Nix ShellCheck on the coordinator, verifier, stage, materializer, and fixture: pass.
- `scripts/lode-check.sh` and `scripts/lode-index.sh --check`: pass.
- `git diff --check`: pass.
- Synthetic negatives pass for forged and omitted payloads, trailing manifest data, symlink and
  hardlink payload substitution, swapped owner proof, omitted and plugin-only applications,
  pre-existing output, stale source identity, header-only or malformed tree evidence, detached
  retained evidence, colliding identities, omitted logs, and false `PASS` substrings.
- Coherently rehashed negatives additionally cover aliased coordinator/candidate roots, an
  additional unproved distribution row, forged canonical identity layout, forged runtime
  authority, forged exact census/run ledgers, marker-only logs, semantically forged provenance,
  reordered checksums, a forged SBOM, mutation of the live artifact input after snapshot, and a
  runtime executable changing during the proof.
- Round-three negatives cover linked worktrees sharing one Git common/object store, a logging
  PATH-shadow Git executable, coherently nested proof/artifact roots, a forged work-root layout,
  replacement of the verifier temp root without deleting the replacement, a coherently forged
  native runtime observation, and distinct initial/final runtime rechecks.
- Source/shell negatives cover replacement refs, assume-unchanged and skip-worktree state,
  fsmonitor index state, promisor configuration, shallow history, grafts, object alternates,
  coordinator hidden bytes, PATH-shadow Git/Bash/system tools, `BASH_ENV`, JVM/Gradle injection,
  and exact `verified_rows` cardinality. Destructive source-authority cases run only against fresh
  disjoint fixture clones so the baseline proof roots remain byte-exact.
- Final authority-repair negatives cover Perl startup variables, caller-owned production
  ancestry, complete-JDK mutation, Git includes/filters/object-store topology, concurrent
  config/HEAD/index/object replacement, bootstrap/runtime temporary-directory capture,
  unexpected cleanup-root replacement, descriptor-bound verifier/stage/materializer execution,
  macOS Bash 3.2 runtime, and exact
  `verified_rows=DIST-BITGONG,DIST-KALXAS` output.

The real two-build node distribution, native/consumer executions, and real 13-application Gradle
proof remain deferred to final C/T and are not claimed by the synthetic fixture.

## Next safe move

1. Freeze and independently review the committed directory-root swap fixture and
   fixed-point/ownership implementation through `13aacbb4d`.
2. After that review and while the shared forge is idle, run only
   `BEAN_LOCAL_SPLIT_PROOF_TEST_GROUP=authority-review
   bash scripts/test/local-split-distribution-proof-test.sh`.
3. Review the retained focused log and all transient replacement captures, then run focused Nix
   ShellCheck. Do not start the broad corpus until both pass.
4. Freeze a new backup ref and require an independent immutable-tip review.
5. Only after that review, run and retain the complete fixture corpus; the historical 56-minute
   GREEN does not accept the reopened implementation.
6. Rebase the accepted tip onto the frozen acceptance/tooling stack and require an exact
   range-diff.
7. At final C and again at T, invoke the production coordinator with the exact artifact tuple,
   all three reviewed owner proof bundles, the pinned Gradle executable, and a new external output.
8. Update the outer acceptance packager to pass the exact expected tool/artifact arguments, then
   add the captured proof before allowing only `DIST-BITGONG` and `DIST-KALXAS` to be
   evidence-discharged. Keep all native rows blocked pending their exact platform evidence.

---
type: Report
title: "Local split distribution proof handoff"
date: 2026-07-27
---

# Local split distribution proof handoff

## Landing state

- Worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-local-distribution-proof-round3-repair`
- Branch: `split/local-distribution-proof-round3-repair-4274cae20`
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
- Merge/push state: not merged and not pushed.

## Read first

- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Three-owner full local split handoff](2026-07-26-three-owner-full-local-split.md)
- [CUT-04 node distribution report](../reports/2026-07-26-cut04-node-distribution.md)
- `scripts/architecture/run-local-split-distribution-proof.sh`
- `scripts/architecture/verify-local-split-distribution-proof.sh`
- `scripts/test/local-split-distribution-proof-test.sh`

## Accepted state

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

- the executing coordinator checkout, candidate checkout, and both run clones must be independent,
  non-containing clean exact-SHA roots. Their canonical Git common directories and object stores
  are pairwise disjoint, have distinct identities, and have no shared regular-file inodes; linked
  worktrees sharing one common object store are rejected;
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
- `census-rows.tsv` proves exactly `DIST-BITGONG` and `DIST-KALXAS`, while explicitly leaving
  `NATIVE-CRYPTO`, `NATIVE-NODE.DIFFUSION`, and `NATIVE-STORAGE` open under D-06/D-08;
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

The verifier interface reserved for the outer acceptance bundle is:

    scripts/architecture/verify-local-split-distribution-proof.sh \
      --repository CLEAN_GIT_TOP \
      --bundle IMMUTABLE_DISTRIBUTION_PROOF \
      --artifact-repository VERIFIED_ARTIFACT_REPOSITORY \
      --expected-git IMMUTABLE_GIT \
      --expected-gradle IMMUTABLE_GRADLE \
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

## Verification

- RED failed on the absent coordinator as intended.
- `bash -n` on both new scripts and their fixture: pass.
- `scripts/test/local-split-distribution-proof-test.sh`: pass after final hardening.
- focused Nix ShellCheck on the final-hardening coordinator, verifier, and fixture: pending a
  Forge-PDF-regeneration-free window.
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

The real two-build node distribution, native/consumer executions, and real 13-application Gradle
proof remain deferred to final C/T and are not claimed by the synthetic fixture.

## Next safe move

1. Independently review the round-three repair range `4274cae20..ed9a26fd7` plus this handoff.
2. Rebase it onto the frozen acceptance/tooling stack and require an exact range-diff.
3. Classify the three new paths in the final extraction/shared-placement manifests.
4. When the Forge PDF regeneration is absent, run focused ShellCheck in `nix develop`.
5. At final C and again at T, invoke the production coordinator with the exact artifact tuple,
   all three reviewed owner proof bundles, the pinned Gradle executable, and a new external output.
6. Update the outer acceptance packager to pass the exact expected tool/artifact arguments, then
   add the captured proof before allowing only `DIST-BITGONG` and `DIST-KALXAS` to be
   evidence-discharged. Keep all native rows blocked pending their exact platform evidence.

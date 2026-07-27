---
type: Report
title: "Local split distribution proof handoff"
date: 2026-07-27
---

# Local split distribution proof handoff

## Landing state

- Worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-local-distribution-proof-hardening`
- Branch: `split/local-distribution-proof-hardening-49c1acb65`
- Reviewed predecessor: `49c1acb657855ad307b264bccfa9084f014c2322`
- Review-base backup: `backup/local-distribution-proof-review-base-49c1acb65`
- Original RED/GREEN: `704b1953f` / `aa55c95d5`
- Review-hardening RED: `1801e0dbb`
- Review-hardening GREEN: `c2007732c`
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

The packaged-native smoke is deliberately narrower than a native-census acceptance gate: on the
one recorded host it executes the node distribution's packaged libsodium and blst bindings and
loads its packaged libsecp256k1. It does not prove the ed25519-batch replay library,
`node-diffusion` libproc behavior, storage mmap behavior, or any other platform. Consequently this
bundle can discharge the two exact `DIST-*` rows only. Every `NATIVE-*` row remains open under D-06
and D-08.

The verifier interface reserved for the outer acceptance bundle is:

    scripts/architecture/verify-local-split-distribution-proof.sh \
      --repository CLEAN_GIT_TOP \
      --bundle IMMUTABLE_DISTRIBUTION_PROOF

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
- `scripts/test/local-split-distribution-proof-test.sh`: pass.
- focused Nix ShellCheck on the coordinator, verifier, and fixture: pass.
- `scripts/lode-check.sh` and `scripts/lode-index.sh --check`: pass.
- `git diff --check`: pass.
- Synthetic negatives pass for forged and omitted payloads, trailing manifest data, symlink and
  hardlink payload substitution, swapped owner proof, omitted and plugin-only applications,
  pre-existing output, stale source identity, header-only or malformed tree evidence, detached
  retained evidence, colliding identities, omitted logs, and false `PASS` substrings.

The real two-build node distribution, native/consumer executions, and real 13-application Gradle
proof remain deferred to final C/T and are not claimed by the synthetic fixture.

## Next safe move

1. Independently re-review the repaired range `49c1acb65..c2007732c`.
2. Rebase it onto the frozen acceptance/tooling stack and require an exact range-diff.
3. Classify the three new paths in the final extraction/shared-placement manifests.
4. When the forge PDF regeneration is absent, run focused ShellCheck in `nix develop`.
5. At final C and again at T, invoke the production coordinator with the exact artifact tuple,
   all three reviewed owner proof bundles, the pinned Gradle executable, and a new external output.
6. Add the captured proof to the outer acceptance bundle before allowing the two distribution rows
   to be evidence-discharged. Keep all native rows blocked pending their exact platform evidence.

---
type: Report
title: "CUT-04 — pinned local Bean node distribution"
date: 2026-07-26
status: provisional
---

# CUT-04 — pinned local Bean node distribution

## Outcome

CUT-04 now has a deterministic, same-host, local-only node distribution path separate from the
aligned Maven library family. The implementation does not publish `node-app`, create a durable
artifact, claim a cross-host runtime cell, or authorize a release or deployment.

`LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08`

The work is isolated on `split/cut04-node-distribution-d4fd7ea7b`, originally based on
`d4fd7ea7b1202f993a6647ab873c8dd749a81e70`. The implementation series is currently through
`e5c7838e9710884d1e85274b8293327967d9bd0e`, with safe fixture alignment through
`48907fe2bc8fd9e6baf3f5fa28e493f4d620a312`; this evidence commit necessarily changes the exact tip.
Nothing in this package has been rebased, merged, pushed, published, or deployed.

## Distribution contract

`make dist NODE_DIST_OUT=/new/external/path` delegates to
`scripts/stage-local-node-distribution.sh`. The stager requires:

- one lowercase 40-hex source SHA equal to checked-out `HEAD`;
- a clean source tree;
- an absent output under an existing parent outside the checkout;
- Gradle and the exact JDK from the Nix development shell;
- the pinned Nix directories for libsodium-vrf, blst, and libsecp256k1; and
- verification before one atomic output rename.

The verifier independently requires the supplied source SHA to equal its own checkout's exact
`HEAD`, and requires that checkout to be clean. A distribution repository cannot therefore be
accepted by presenting self-consistent provenance for a different or dirty verifier source.

The immutable version is `0.1.0-cut.<source-sha-12>`. The canonical archive is
`cardano-bean-node-<version>-<os>-<arch>.tar.gz`. The payload contains:

- `node-app`'s `installDist` runtime JARs;
- a dereferenced copy of the exact JDK;
- mandatory canonical native libraries for libsodium-vrf, blst, and libsecp256k1;
- a fixed launcher with `run-node`, `local-n2c`, and `native-smoke` modes; and
- a local-only authority README.

GNU tar and gzip are pinned by `flake.nix`. The archive uses ustar, sorted paths, fixed time zero,
numeric UID/GID zero, hard-link dereferencing, and `gzip -n -9`. Repeated fixture construction is
byte-identical.

Adjacent evidence is deterministic:

- `provenance.properties` binds source, version, host platform, exact tar/gzip identity, exact JDK
  version/implementor/release hash, launcher hash, mandatory natives, D-08-open marker, and the exact
  module-layer inventory hash used for runtime closure;
- `sbom.cdx.json` is CycloneDX 1.5 and records every runtime JAR, every native library, and the JDK
  at its actual version;
- `contents.sha256.tsv` records every payload path, mode, size, and SHA-256; and
- `sha256sums.tsv` records every adjacent artifact/evidence hash except itself.

The verifier fails closed before extraction on absolute or traversal paths and on symlink/hard-link
or other non-regular/non-directory tar members. It then extracts into a temporary directory,
regenerates the complete archive and evidence, and requires a byte-for-byte recursive match. The
extractor copies exactly the archive plus the four adjacent evidence files into a mode-`0700`
private snapshot. It verifies and extracts that same snapshot before atomically installing only the
immutable top-level directory into an absent external target. A mutation fixture replaces the
public repository while the private copy is being verified and proves that the extracted bytes
still come from the verified snapshot.

## Retained-node closure

`scripts/check-local-node-distribution-closure.sh` derives every downstream project from
`config/architecture/module-layers.tsv` where `target_owner` is `bitgongjakso` or `kalxas`.
There are no manual forward declarations. After the ordered LEAN-05 integration, `node-ops-forge`
and `node-ops-perf` are covered by their authoritative inventory rows. Every matching project JAR
is forbidden.

Filename exclusion is insufficient for shaded code, so every runtime JAR is also scanned for:

- `com/zw3rk/bean/node/forkoracle/`;
- `com/zw3rk/bean/node/relay/NetworkForkMain.class`; and
- `META-INF/services/com.zw3rk.bean.observability.tip.TipEventSinkProviderV1`.

The positive smoke states that all inventory-derived Bitgongjakso/Kalxas project JARs and shaded
split utilities are absent. On the current pre-integration base this gate intentionally rejects
`bean-commons-*.jar`, while `node-app-*.jar` still contains `forkoracle` and `NetworkForkMain`.
That is accepted evidence of the ordered blocker, not a bypass: final staging waits for
forge/observability and then FORK-COMMONS to land.

## External distribution consumer

The former `tx-fuzzer` integration test imported `NodeToClientServer` from `node-app`. It has been
deleted. A dedicated `distributionTest` suite now has no `node-app` project edge and launches the
verified extracted distribution as an external process in `local-n2c` mode. Ownership is explicit:
the zw3rk runner stages, verifies, extracts, checks version/help, and performs the packaged-native
smoke without invoking `tx-fuzzer`; the separate Bitgong runner accepts an already verified,
extracted distribution and invokes only its wire-level `distributionTest`. The test uses only the
public local Node-to-Client wire:

- the fixed adversarial corpus must never hang, drop, or accept a fundamentally invalid
  transaction;
- 500 deterministic random mutations must return accepted or rejected rather than wedging the
  process; and
- the node opens only the temporary Unix-domain N2C socket, with no external network connection.

The launcher additionally executes all three packaged native-library smokes. libsodium-vrf and blst
use their production FFM paths; libsecp256k1 is loaded from its exact packaged path because the
active Plutus implementation does not expose a production secp FFM binding.

## TDD and verification

The red-first history includes missing distribution machinery, stale/mutable artifact shapes,
unsafe tar paths and link members, read-only copied Nix JDK cleanup, missing exact version help, and
missing native-library execution. A verifier defect where a Perl `END` block masked an earlier
failure was reproduced by the traversal fixture and corrected before integration.

Current-tip safe green evidence, with no launcher, staging, materializer, live action, or Gradle:

- `scripts/test/local-node-distribution-hardening-test.sh` — safe, no-launcher fixtures for exact
  verifier `HEAD`, dirty-checkout rejection, producer/consumer runner ownership, authoritative-only
  node-ops inventory, exact private five-file snapshots, and public-repository mutation at the
  verification boundary;
- focused ShellCheck and `git diff --check`;
- the lode documentation/link/frontmatter and generated-index checks; and
- provisional three-owner extraction manifests complete after classifying the two new scripts
  (`38` already-recorded conditionals remain provisional).

The earlier full distribution fixture, `:node-app:compileJava`,
`:tx-fuzzer:compileDistributionTestJava`, dependency-direction `32/88/16/2`, and generated project
inventory passes remain recorded evidence from the prior implementation. They were deliberately not
rerun in this no-launcher/no-Gradle hardening pass.

A complete clean-tree same-host system proof passed at superseded implementation tip
`fc30fd17e512`: atomic stage, semantic verification, atomic extraction, exact help/version,
libsodium-vrf/blst/libsecp256k1 smoke, external local N2C node, fixed corpus, and 500 mutations. Its
archive SHA-256 was
`1c14f7beab6e1054fd8e967ea7530f0328fabfff5a6b93df65ba10f423c19d6a`; its repository-ledger
SHA-256 was
`bdea9363f0abda4058ca023d4ebb9877eae306d4d1dd365fcfa671cd32fc636a`. Later contract commits
invalidate that tuple for final identity, so it is behavioral evidence only.

## Open gates

- This held package was not rebased. The integration coordinator must preserve the audited commit
  dispositions while replaying it onto the accepted combined base.
- Rebuild `node-app:installDist` and require the complete inventory-derived runtime-closure gate to
  pass with no exception.
- Run two clean-tip stages at one final SHA and compare the archive plus every adjacent evidence
  file byte-for-byte.
- Repeat the full external-process native and N2C system proof at that same SHA.
- Reconcile the supported-API census only in the coordinator's combined authorized refresh; this
  package does not independently mint a new R5 table. The expected delta is the internal
  `NodeDistributionNativeSmokeMain` executable (not a supported Java API), removal of
  `integrationTestImplementation:node-app` from `CONFIG-TX.FUZZER-TEST-FAMILY`, the 16-edge plus
  `distributionTest` `CLOSURE-CURRENT`, the `DIST-BITGONG` distribution closure no longer consuming
  `node-app`, and the new universal-manifest shared documents.
- D-08 macOS/aarch64, Linux/x86_64, and Linux/aarch64 cells remain open.
- D-06 durable publication/signing/retention and all remote/release/deployment authority remain
  open.

The exact pickup state is in the
[node-distribution handoff](../handoff/2026-07-26-cut04-node-distribution.md).

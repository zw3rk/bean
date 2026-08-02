# zw3rk bean node

This CUT-08 repository contains the complete zw3rk bean node source: `bean-platform`, `benchmark`,
`cbor`, `consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`,
`network-mux`, `network-protocols`, `node-app`, `node-diagnostics`, `node-diffusion`,
`node-observability-api`, `plutus-uplc`, `storage`, and `testkit`. The list is exact and
unconditional. Wallet, relay/swarm, control-plane, sentry, ClickHouse, indexer, analytics, and
owner-operations source is intentionally absent and owned by the downstream repositories.

The committed dependency helper keeps this root on in-tree zw3rk projects. Ordinary retained-node
builds therefore need no owner-artifact environment. If a build resolves an external
`com.zw3rk.bean` coordinate, repository settings demand and verify an exact local artifact
URI, immutable cut version, and producer checksum ledger at resolution time. Gradle also verifies
the committed third-party dependency metadata. Configure `ZW3RK_ARTIFACT_REPOSITORY_URI`,
`ZW3RK_ARTIFACT_VERSION`, and `ZW3RK_ARTIFACT_LEDGER_SHA256` for external-consumer and cold-owner
proofs. `make cut-cold-check` additionally requires an absolute, nonexistent `GRADLE_USER_HOME`
and proves strict empty-cache resolution.

For example, this retained-source compilation succeeds with all owner-artifact inputs absent:

```sh
env -u ZW3RK_ARTIFACT_REPOSITORY_URI \
  -u ZW3RK_ARTIFACT_VERSION \
  -u ZW3RK_ARTIFACT_LEDGER_SHA256 \
  nix develop -c gradle :cbor:compileJava
```

`architecture-tests/external-consumer-node-diagnostics` is a standalone Gradle fixture, not an
included root project. Run it with `--project-dir` and the exact `-Pzw3rkCutRepository` and
`-Pzw3rkCutVersion` values. It fails closed when either property is absent and verifies that the
published `node-diagnostics` artifact has no compile-dependency leak. The root settings independently
require and verify all three environment inputs when any external `com.zw3rk.bean` coordinate
is resolved.

The accepted Phase 2 producer source and immutable local artifact tuple are:

```text
ZW3RK_ARTIFACT_VERSION=0.1.0-cut.05568ff73ea6
ZW3RK_ARTIFACT_LEDGER_SHA256=d11ed100d6feb19f9f378ed5dad1136e580a6abfd4f24f59c9dfe4c3dd25490d
producer_source_sha=05568ff73ea693944357deba23d846ad419b6919
repository_tree_sha256=799b81c9e1c56c4adb5b086b6ced1995b262c354be7dc7a60fbe7014d68a5ce7
```

Set `ZW3RK_ARTIFACT_REPOSITORY_URI` to a verified local repository with that exact tree digest; the
URI is deliberately not committed because it is machine-local. The artifact version names the
producer source commit, even when later documentation-only commits are present on `master`.

The shared `LICENSE` remains byte-exact across the three owner repositories. Each repository's
`config/license-header.txt` is instead an owner-local template for newly authored files; downstream
templates do not inherit this zw3rk template. The completed split materializer was retired after
CUT-08, and this repository's `materialize` target remains fail-closed. This repository carries the
owner-specific `NOTICE` granted by all three owners; downstream notices retain the upstream Input
Output Group attribution required by Apache-2.0 section 4(d).
Legal readiness: `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

The manual CI workflow is read-only and policy-only. Local build, test, native verification, and
distribution verification are supported. Publication, release, deployment, and materialization
remain fail-closed and require separate authority.

Readiness: `READY_ZW3RK_NODE_ONLY`.

# zw3rk bean node

This CUT-08 repository is the complete zw3rk bean node source, and only that: a Cardano full node —
its CBOR codecs, cryptography, Byron/Conway/Dijkstra ledgers, consensus, network protocols and
multiplexer, chain storage, diagnostics, an observability seam, and the node application, plus the
benchmark and test-fixture support they are verified with. The project list is exact and
unconditional: `bean-platform`, `benchmark`, `cbor`, `consensus`, `crypto`, `crypto-ffi-sodium`,
`ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-mux`, `network-protocols`, `node-app`,
`node-diagnostics`, `node-diffusion`, `node-observability-api`, `plutus-uplc`, `storage`, and
`testkit`. Anything outside that list belongs to a separate repository.

Implemented performance optimizations, benchmark results, and a source review of algorithm and data-structure costs are in [PERF.md](PERF.md), and the remaining UPLC optimization backlog is in [TODO.PERF.md](TODO.PERF.md).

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

This file does not carry an accepted producer-source/artifact tuple, and never will as a static
value: `ZW3RK_ARTIFACT_VERSION` names the exact commit a build was cut from (see
`exactZw3rkArtifactVersion` in `build.gradle.kts`), so a commit that quoted its own tuple here would
be quoting a SHA computed before this text existed — self-referential and, by the next commit,
stale. The tuple from the last accepted acceptance run is recorded in the restricted evidence
repository (not this tree) and re-asserted in each downstream consumer's own build configuration,
which pins the exact version/ledger digest it was accepted against. Set
`ZW3RK_ARTIFACT_REPOSITORY_URI`, `ZW3RK_ARTIFACT_VERSION`, and `ZW3RK_ARTIFACT_LEDGER_SHA256` from
that record when reproducing a specific accepted build locally; none of the three is committed here
because all three are machine-local or acceptance-run-specific.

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

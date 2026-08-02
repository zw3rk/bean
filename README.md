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

The shared `LICENSE` and license header remain byte-exact materializer inputs. This repository
carries the owner-specific `NOTICE` granted by all three owners; downstream notices retain the
upstream zw3rk pte. ltd. attribution required by Apache-2.0 section 4(d).
Legal readiness: `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

The manual CI workflow is read-only and policy-only. Local build, test, native verification, and
distribution verification are supported. Publication, release, deployment, and materialization
remain fail-closed and require separate authority.

Readiness: `READY_ZW3RK_NODE_ONLY`.

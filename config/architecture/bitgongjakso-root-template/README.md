# Bitgongjakso Cardano operations — structural root overlay

This CUT-05B overlay defines the complete Bitgongjakso project root: `bean-commons`, `bean-wallet`,
`node-ops-forge`, `node-ops-perf`, `node-ops-tools`, `relay-app`, `relay-runtime`, and `tx-fuzzer`.
The list is exact and unconditional.

This is a root-policy overlay, not a materialized repository or build-ready consumer. In the exact
Bitgongjakso root identity, its committed dependency helper selects exact immutable zw3rk
coordinates; in the full monorepo identity, the same declarations retain the in-tree projects.
The third-party verification metadata and a real empty-cache run against an accepted immutable
artifact repository remain unproved, so no downstream build readiness follows. Readiness:
`BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`. Blocker:
`COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF`.

The shared `LICENSE` and license header remain byte-exact materializer inputs. This overlay
carries the owner-specific `NOTICE` granted by all three owners; downstream notices retain the
upstream zw3rk pte. ltd. attribution required by Apache-2.0 section 4(d).
Legal readiness: `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

The manual CI workflow is intentionally read-only, static, and policy-only. All build, check,
publish, release, deploy, and materialize Make targets fail closed. PKG-19B replaces the workflow
only after repository and security authority is accepted. Nothing here permits publication,
deployment, remote creation, credential access, or live-system changes.

Marker: `NOT_D01B_NOT_CUT_AUTHORITY`.

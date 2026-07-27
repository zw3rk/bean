# zw3rk bean node — structural root overlay

This CUT-05B overlay defines the complete zw3rk project root: `bean-platform`, `benchmark`, `cbor`,
`consensus`, `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`,
`network-mux`, `network-protocols`, `node-app`, `node-diagnostics`, `node-diffusion`,
`node-observability-api`, `plutus-uplc`, `storage`, and `testkit`. The list is exact and
unconditional.

This is root policy, not a materialized destination repository. Readiness:
`STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED`. It defines no release coordinate, artifact location,
remote, credential, or live action.

The committed dependency helper keeps this exact root on in-tree zw3rk projects. The repository
settings overlay has a fail-closed path for an exact local artifact URI, cut version, and
producer checksum ledger, but the third-party verification metadata and a real empty-cache run
remain unproved. Blocker: `COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF`.

The shared `LICENSE` and license header remain byte-exact materializer inputs. This overlay
carries the owner-specific `NOTICE` granted by all three owners; downstream notices retain the
upstream zw3rk pte. ltd. attribution required by Apache-2.0 section 4(d).
Legal readiness: `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

The manual CI workflow is read-only and policy-only. All build, check, publish, release, deploy,
and materialize Make targets fail closed.

Marker: `NOT_D01B_NOT_CUT_AUTHORITY`.

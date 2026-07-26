# Bitgongjakso repository guidance

This is the structural root policy for the wallet, relay, integration, control-plane, and node
operations product described by ADR-0040. Its exact projects are `bean-commons`, `bean-wallet`,
`node-ops-forge`, `node-ops-perf`, `node-ops-tools`, `relay-app`, `relay-runtime`, and `tx-fuzzer`.

## Boundary

- Consume zw3rk node/protocol capabilities only through released, immutable coordinates.
- Consume Kalxas HTTP and wire behavior through versioned contracts and offline fixtures.
- Never depend on sibling source trees, absolute paths, composite builds, copied internal source,
  unpublished jars, snapshots, or dynamic versions.
- Never commit keys, wallets, databases, captures, raw evidence, state, build output, or secrets.

## Authority

`NOT_D01B_NOT_CUT_AUTHORITY` applies. Exact cross-owner coordinate conversion, an immutable
artifact lock, standalone builds, compatibility rehearsals, and owner approval are still required.
Readiness is `BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`. The workflow may check policy only;
it may not publish or deploy.
Legal readiness is `BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

## Verification

Run `make policy-check` for this overlay. Build, check, publish, release, deploy, and materialize
targets fail closed. A later, separately reviewed root may introduce a product build only after
the exact immutable dependency contract lands.

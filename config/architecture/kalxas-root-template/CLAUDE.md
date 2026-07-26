# Kalxas Cardano data repository guidance

This is the structural root policy for the sentry, ClickHouse, indexer, and analytics product
described by ADR-0040.

## Boundary

- Consume zw3rk node, protocol, ledger, and fixture capabilities only through immutable artifacts.
- Keep Sentry wire/storage contracts and public data behavior explicitly versioned.
- Never depend on sibling source trees, absolute paths, composite builds, copied internal source,
  unpublished jars, snapshots, or dynamic versions.
- Never commit keys, databases, captures, raw evidence, state, build output, or secrets.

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

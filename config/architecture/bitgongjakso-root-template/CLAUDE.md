# Bitgongjakso repository guidance

This is the provisional root policy for the wallet, relay, integration, control-plane, and node
operations product described by ADR-0040.

## Boundary

- Consume zw3rk node/protocol capabilities only through released, immutable coordinates.
- Consume Kalxas HTTP and wire behavior through versioned contracts and offline fixtures.
- Never depend on sibling source trees, absolute paths, composite builds, copied internal source,
  unpublished jars, snapshots, or dynamic versions.
- Never commit keys, wallets, databases, captures, raw evidence, state, build output, or secrets.

## Authority

`NOT_D01B_NOT_CUT_AUTHORITY` applies. D-12, supported zw3rk artifacts, relay/tool extraction,
standalone builds, compatibility rehearsals, and owner approval are still required. The provisional
workflow may check policy only; it may not publish or deploy.

## Verification

Run `make policy-check` for this scaffold. Build, check, publish, release, deploy, and materialize
targets fail closed. A later, separately reviewed root may introduce a product build only after
PKG-16D and the accepted LEAN-01/LEAN-05 module roots land.

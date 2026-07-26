# zw3rk bean repository guidance

This is the structural root policy for the Bean node product described by ADR-0040.

## Boundary

- Maintain the public node, protocol, ledger, storage, diagnostics, and fixture artifact family.
- Do not introduce wallet, relay-operations, sentry, indexer, or owner-infrastructure projects.
- Use exact immutable publication coordinates only after their separate acceptance.
- Never commit keys, wallets, databases, captures, raw evidence, state, build output, or secrets.

## Authority

`NOT_D01B_NOT_CUT_AUTHORITY` applies. This overlay is
`STRUCTURAL_ROOT_ONLY_NOT_MATERIALIZED`; no source cut, artifact publication, remote creation,
credential access, or deployment is authorized.
Legal readiness is `BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

## Verification

Run `make policy-check` for this overlay. Build, check, publish, release, deploy, and materialize
targets fail closed until a separately reviewed materialized root replaces this structural policy.

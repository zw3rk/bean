# Fixture provenance ledger

Every test fixture we **port or vendor** from an external project is logged here
— so attribution is auditable and we can re-sync when upstream changes. This is
the bookkeeping side of the reuse policy in
[fixture-sources.md](fixture-sources.md) (rules 2, 11, 14).

## Rules

- Log a row **before** committing a vendored fixture into our tree.
- Pin the **exact upstream commit SHA** (not a branch) — Blueprint and the node
  repos are moving targets.
- Reuse only **Apache-2.0 / MIT / BSD / CC0**; preserve the upstream
  `NOTICE`/copyright. **No GPL/LGPL or unlicensed** material in-tree
  (see the avoid-list in [fixture-sources.md](fixture-sources.md)).
- If a fixture is *derived* (reimplemented from a description) rather than
  copied, note "derived" — attribution is courtesy, not a license obligation.

## Ledger

_None vendored yet — populate as fixtures are ported (M1 onward)._

| Date | Our path | Upstream repo | Commit SHA | Upstream path | License | Copied/derived |
|---|---|---|---|---|---|---|
| — | — | — | — | — | — | — |

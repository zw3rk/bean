# Ogmios v7.0 JSON schema — vendored conformance oracle

Vendored verbatim for the `OgmiosConformanceTest` (test-only; never on the runtime
classpath). These are the authoritative request/response schemas bean's Ogmios endpoint
is validated against — see `lode/plan/ogmios-conformance.md` and
`lode/research/indexer/ogmios-conformance.md`.

- **Source:** https://github.com/CardanoSolutions/ogmios — `docs/static/api/v7.0/`
- **Pinned commit:** `435189aea2d9a047dc395a6f1cdef737d52f1cbe` (master, latest release `v7.0.0`)
- **License:** Apache-2.0 (CardanoSolutions/ogmios) — compatible with this repo.
- **Files:**
  - `ogmios.json` — the JSON-RPC API: `<Method>` (request) + `<Method>Response` (the full
    `{jsonrpc, method, result|error, id}` envelope). JSON Schema draft-07.
  - `cardano.json` — Cardano ledger type `definitions` (`Block`, `Tip`, `Value`,
    `GovernanceProposalState`, `SubmitTransactionFailure`, …); referenced from `ogmios.json`
    as `cardano.json#/definitions/<X>`.
  - `specification.yaml` — the human OpenRPC/AsyncAPI spec (reference only; not used by the validator).

## Local validation patches (applied in-memory by `OgmiosSchema`, files stay verbatim)

The published schema has a few self-contradictory spots where strict validation rejects shapes
real Ogmios actually emits. `OgmiosSchema.loadPatched` fixes these in memory only; each is justified
by observed Ogmios behaviour:

- **`cardano.json#/definitions/Value.propertyNames`** = `^[0-9a-f]{56}$` forces every key to be a
  policy id, yet the same object `require`s `ada` (which can never match) — so a real `{ada, …}`
  value is unvalidatable. Patched to `^([0-9a-f]{56}|ada)$`. (No policy id equals `ada`.)

Add further patches here as they surface, always with the upstream justification.

To refresh: re-download the three files at a newer pinned commit and update this note.

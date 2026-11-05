# Workbench-substitution funding compat (`cardano-cli` vs Dijkstra ledgers)

Scope: how a workbench-style backend funds and checks balances on a bean
cluster. Bean-side claims are verified against source in this worktree (cited
inline); every workbench-side claim is an **unverified assumption** — no
workbench source exists in this repo.

## Funding path (assumed workbench side)

- Load/funding goes through the tx-generator, which speaks both protocols:
  phase-1 secures genesis funds and builds initial UTxOs via the local
  protocol (N2C); the benchmarking submission phase connects to the target
  nodes over N2N and streams signed txs via `TxSubmission2` at the configured
  rate, reading protocol parameters over N2C `LocalStateQuery`
  (`lode/research/performance/iog-perf-frameworks.md` Tier 1: "connect to
  nodes over N2N and stream txs at a configured rate").
- `cardano-cli` in a workbench context is a key-generation / operational-cert
  tool only — it is not the funding rail and not the readiness probe.
- Readiness is the N2C query-tip probe over `<dbDir>/node.socket` (exported as
  `CARDANO_NODE_SOCKET_PATH`); there is no HTTP health endpoint (`/metrics` is
  telemetry, off by default).

## The Conway pin (verified runbook `lode/runbooks/leios-darwin2-operations.md` §1)

`cardano-cli` **cannot query a Dijkstra-era ledger.** Every `query utxo`
fails with:

```text
cardano-cli: shelleyBasedEraConstraints: Dijkstra is not yet supported
```

Two consequences that have cost hours before:

1. Under `2>/dev/null` that failure is **silent** — it yields clean-looking
   zero balances. Never trust an empty `cardano-cli` balance on a Dijkstra
   network; treat "zero" as "tool failed" until proven otherwise.
2. `query tip` still answers on a Dijkstra tip but **reports the wrong epoch**.

Rules for the backend:

- Pin `cardano-cli` usage (key-gen, certs, Conway-net funding) to the Conway
  era. Fund stream/load wallets with `cardano-cli` on Conway only.
- On Dijkstra/Leios nets, assert balances with `bean-wallet`
  (`WalletCliMain`) — it is era-agnostic — never with `cardano-cli`.
- Submit Dijkstra-shaped transactions only to a bean node running with the
  Dijkstra era enabled (`--leios`); otherwise admission rejects them.
  (Same rule as the replay importer in `lode/runbooks/tx-stream-ingress.md`.)

## Backend pre-flight checklist

- Fresh `--db-dir` per run, always passed explicitly (never the shared
  `db/<network>` default); never reuse one across a respun `systemStart`.
- `--shelley-genesis <dir>/shelley-genesis.json` with the `conway-genesis.json`
  sibling staged beside it (absent = warning: governance seed unseeded,
  proposal-deposit tracking off — the boot accepts it, so the dry run does
  too); plus `dijkstra-genesis.json` under `--leios`.
- Pool keys regrouped to one dir per pool (`kes.skey`, `vrf.skey`,
  `opcert.cert` each); relay/follower shapes pass no `--pool-keys`.
- Contract: `scripts/cardano-node-compat/wb-boot-contract-test.sh`
  (`wb-boot-contract-test: PASSED`).

## Verification status

- CLI contract (flags accepted / unknown rejected exit 2 / golden argv for
  producer, relay, peerless-follower shapes incl. `--target peerless:<magic>`
  / exit-2 error codes with the conway-absent warning at exit 1 /
  fresh-db-dir rule / resolve-semantics F1–F6): RUN — suite above, 30
  assertions green in this worktree (`wb-boot-contract-test: PASSED`).
- Live fund-then-query round-trip against a real cluster (Conway fund via
  `cardano-cli`, Dijkstra balance via `bean-wallet`): NOT-RUN — no cluster in
  this session.
- Workbench tx-generator profile/phase wiring: UNVERIFIED ASSUMPTION — no
  workbench source in this repo.

# WB substitution — bean interface checklist (workbench local backend)

Scope: what a workbench-style local backend must pass bean (`FullNodeMain`
via `NodeConfig.parse` / `BootConfigStage.resolve`) instead of
`cardano-node run`. Bean side verified against source in this worktree;
every workbench-side claim is an **unverified assumption** — no workbench
source exists in this repo (never invent workbench internals).

## 1. Flag-by-flag: bean vs `cardano-node run`

| `cardano-node run` arg (assumed) | Bean equivalent (verified) | Notes |
| --- | --- | --- |
| `--config` | NONE — bean has no config JSON | All behaviour is CLI flags + `BEAN_*` env; there is nothing to map a `config.json` to. Backend must not pass one. |
| `--topology` | `--peers` + `--target` + `--ledger-peers` (see §2) | Bean never reads a topology file. Backend translates it (§2). |
| `--database-path` | `--db-dir <dir>` | Verified: `BootConfigStage` defaults to `db/<network>` when absent (`NodeConfig.java`, `BootConfigStage.java`). Backend must pass a fresh dir per run (§5). |
| `--socket-path` | `--socket <path>` | Verified: default `<dbDir>/node.socket` (`BootConfigStage.resolve`). Backend may omit and derive it, or pass explicitly. |
| `--config` genesis keys (`ShelleyGenesisFile`, `AlonzoGenesisFile`, `ConwayGenesisFile`, `ByronGenesisFile`) — `cardano-node run` has NO `--*-genesis-file` CLI flags; genesis paths come only from `--config` JSON keys (real `--help` usage block) | `--shelley-genesis <shelley-genesis.json>` | Verified: single file flag; siblings auto-loaded by fixed name (§4). |
| `--port` | `--listen <port>` | Verified: `1…65535`; omitting the flag (not `0`) disables inbound (`NodeConfig.parsePortFlag`). |
| `--host-addr` (bind) | `--metrics-bind` ONLY for telemetry | Verified: bean has no N2N bind-address flag; `--metrics-bind` binds `/metrics` only, loopback-only by default. Do not map `--host-addr` to it. |
| `--shelley-kes-key/--shelley-vrf-key/--shelley-operational-certificate` (per-file) | `--pool-keys <dir>[,<dir>...]` (+ `--producer`) | Verified: per-DIR, not per-file; repeatable/comma-separated for multi-pool (§6). Backend must regroup per-file keys into dirs. |
| `--bulk-credentials-file` | NONE | No equivalent; backend must expand to `--pool-keys` dirs. (Unverified: confirm workbench usage.) |
| Tracing/metrics via `--config` — NO `--prometheus-port` / `--host` flags exist on `cardano-node run` (the real `--help` usage block has neither) | `--metrics-port` (+ `--metrics-bind`, `--peers-expose`) | Verified: Prometheus text on `/metrics`; off when `0`/unset. `/peers` needs the separate `--peers-expose` opt-in on an off-box bind. |
| P2P `--enable-p2p`, `--testnet-magic` | `--network <name>` \| `--target host:port:magic` | Verified: `preview`/`preprod`/`mainnet`/`leios` named nets (`NetworkTarget.resolve`); custom nets need `--target` with explicit magic (`NetworkTarget.fromSpec`). No `--testnet-magic`-only mode. |
| `--shutdown-ipc`, `--snapshot-*`, `--trace-*`, `--mempool-*` misc | NONE (except below) | No IPC-shutdown file, no snapshot-conway export, no tracer config. `--mempool-capacity-bytes` exists (exact bytes, `0` = default). |
| Health check endpoint | NONE — no health endpoint | Verified: `MetricsServer` serves `/metrics` (+ `/peers` gated); no `/health`. Readiness = N2C query-tip probe (§3). |

Leios extras (only for `--leios` nets): `--leios`, `--leios-produce`,
`--leios-wire cip|demo|none`, `--leios-header-mode`, `--protocol-major`.
Verified: sub-switches without `--leios` abort the boot
(`requireLeiosForSubSwitches`); `--leios` on a public magic aborts unless
`BEAN_ALLOW_PUBLIC_NETWORK_LEIOS=1`.

## 2. Topology-JSON → `--peers` / `--target` translation (assumed)

Workbench topology JSON has no reader in this repo — the rules below are
**unverified assumptions** about its shape; bean side is verified.

- `Producers: [{addr, port, valency}]` → `--peers addr1:port1,addr2:port2`
  (comma list; verified: blank entries abort boot, `parseCommaList`).
- The single upstream a single-peer follow boots from → `--target
  host:port:magic` (verified `host:port:magic`, magic explicit; named
  `--network` stays the label for db-dir/era config).
- Stake-weighted peer sampling (`--ledger-peers N`, default `0` = off) is a
  SEPARATE, snapshot-seeded mechanism — not a translation of a topology
  `valency`. Do not derive one from the other.
- `--peers` roots are pinned trust anchors (`configuredRoots` in
  `MultiPeerFollowBoot`); ledger-churn never drops the operator's intent.
  Keep at least one static root even when `--ledger-peers` is set.

## 3. Socket path + readiness probe

- Path: `--socket <path>`, default `<dbDir>/node.socket` (verified
  `BootConfigStage`: `dbDir = --db-dir` else `db/<network>`; parents
  created at boot). Convention for the backend: `<dbDir>/node.socket`;
  export the same value as `CARDANO_NODE_SOCKET_PATH` for clients.
- Transport: Unix-domain socket, N2C mini-protocols (Handshake 0,
  LocalChainSync 5, LocalTxSubmission 6, LocalStateQuery 7, LocalTxMonitor
  9 — verified `NodeToClientServer` header).
- Readiness probe: **LocalStateQuery → query tip** (era/tip/UTxO/pparams
  served; tip proves the dispatcher is up). There is NO HTTP health
  endpoint to poll — do not probe `/metrics` for readiness (it is
  telemetry; off by default).
- Dijkstra caveat (verified runbook
  `lode/runbooks/leios-darwin2-operations.md`): `cardano-cli` cannot query
  a Dijkstra ledger (`query utxo` fails; `query tip` answers but reports
  the wrong epoch). Prefer `bean-wallet` (`WalletCliMain`) for balance
  assertions on Leios nets.

## 4. Genesis sibling-file layout

Backend stages ONE directory; bean takes only `--shelley-genesis <file>`
and reads siblings beside it (verified):

- `shelley-genesis.json` (the flag target) — seeds `systemStart`, slot
  length, `maxBlockBodySize`, Praos/k constants (`BootConfigStage`,
  `FullNodeMain` `SlotTime`/`networkSystemStart`).
- `conway-genesis.json` — FIXED name (`ConwayGenesis.FILE_NAME`),
  `readSibling`; absent/unparsable ⇒ governance seed stays off (prior
  behaviour, warning only).
- `dijkstra-genesis.json` — FIXED name (`DijkstraGenesis.FILE_NAME`),
  read ONLY with `--leios`; 24 top-level keys = W42 else boot aborts.
- Byron/Alonzo-era inputs: HARD REJECT for Byron, warn-ignore for Alonzo —
  per the shim rule (`scripts/cardano-node-compat/cardano-node.sh`).
  `--byron-delegation-certificate` / `--byron-signing-key` (and the deprecated
  `--delegation-certificate` / `--signing-key`) are a CLEAN REJECT (exit 2):
  bean has no Byron era. A `--config` `ByronGenesisFile` naming an existing
  file is likewise rejected (exit 2). `AlonzoGenesisFile` is only
  warned-ignored (bean reads no Alonzo genesis). Do not stage either for
  bean — Byron credentials are never harmless-if-present.

## 5. Fresh `--db-dir` per run

- Give every backend run a FRESH `--db-dir` and never reuse one across
  runs whose genesis `systemStart` differs. Verified reasons: `SlotTime`
  is anchored at the loaded genesis `systemStart` (`FullNodeMain`), and
  everything the node owns (ChainDb, off-heap UTxO base, LSM overlay,
  derived N2C socket, dumps) lives under `dbDir` (`BootConfigStage`).
  A reused dir across a respun `systemStart` mixes slot↔wall-clock frames.
- Default when the flag is absent is `db/<network>` (verified) — the
  backend must ALWAYS pass `--db-dir` explicitly so co-located nodes never
  share it.

## 6. `PoolKeys` dir layout vs workbench keys (assumed)

Bean side verified (`forge/PoolKeys.loadFrom`):

- Required in each dir: `kes.skey`, `vrf.skey`, `opcert.cert`.
- Optional (derived when absent): `vrf.vkey` (trailing 32 B of
  `vrf.skey`), `cold.vkey` (trailing element of `opcert.cert` outer
  array).
- Default when `--pool-keys` is empty: `wallet/<network>`.
- HOW workbench lays out keys (per-file vs per-pool dirs,
  `bulk-credentials`) is an **unverified assumption** — the backend author
  must confirm and regroup into one dir per pool before passing
  `--pool-keys`.

## 7. Shutdown / restart semantics

Verified (`FullNodeMain`, `network-mux/.../NodeFatal`):

- Fatal path: `NodeFatal.HANDLER` is the uncaught-exception handler on
  node-wide threads; a node-wide failure logs ONE `FATAL` line and
  `Runtime.halt(70)` (`NodeFatal.EXIT_CODE = 70`). `main` arms it via
  `armNodeFatal(Runtime.getRuntime()::halt)`.
- Graceful path: ordered shutdown-hook steps with per-step isolation (one
  step's failure is logged, never skips later steps).
- There is NO in-band shutdown IPC (`--shutdown-ipc` has no equivalent).
  The backend restarts the process from OUTSIDE on exit code 70 (or any
  crash); a `FATAL` + halt always means restart-the-process, never
  wait-for-recovery-in-place.
- `Error` halts the node; a plain `Exception` out of `main` is a clean
  stop, not a halt — the backend must treat non-70 exits as clean stops,
  not crashes.

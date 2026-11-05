# run-bean-local-cluster.sh — local-backend launcher

> Placement (boundary decision:
> `lode/plan/wb-substitution-validation-and-boundary.md` §3): the production
> workbench wrapper / supervisor backend live in the ops/bench repo, NOT here.
> This script is spike-only scaffolding for local smoke runs — not the shipped
> launcher — and must not grow into one.

`scripts/run-bean-local-cluster.sh` wraps the workbench local-backend pattern
for bean. It is a launcher, not a supervisor daemon: `start` launches N nodes
once, `stop` terminates them from the outside, and there is no respawn loop.
Per-node flag translation lives in the b-wrap contract,
`scripts/bean-bwrap.sh`, which the launcher calls once per node.

## Workbench mapping

Unverified assumption: no workbench source exists in this repository, so the
mapping below follows the documented pipeline only (profile → workbench
materializes genesis/topology/service configs → cluster runs).

| Workbench step | Launcher equivalent |
|---|---|
| Profile inputs | `start` flags: `--nodes`, `--cluster-dir` (or `--genesis-dir` + `--keys`), `--base-port`, `--run-dir`, plus trailing bean flags after `--` |
| Materialize configs | Per-node run dirs (`db/`, `node.socket`, `args`, logs, `pid`) under `--run-dir`, plus `cluster.env`, `run-manifest.json`, `log-manifest.json` |
| Run the cluster | `start`; `stop` / `status` operate on the same run dir |

## Per-node input dirs (`--cluster-dir` layout)

The launcher's own convention (not an upstream schema):

```text
<cluster>/node<i>/genesis/shelley-genesis.json (+ conway/dijkstra siblings)
<cluster>/node<i>/keys[/<pool>/]{kes.skey,vrf.skey,opcert.cert}
<cluster>/node<i>/topology.json ({"Producers":[{"addr","port",...}]})
```

Without `--cluster-dir`, the legacy flat mode (`--genesis-dir` + `--keys`
with `keys/node<i>` subdirs) stages an equivalent per-node dir under
`<run>/cfg/node<i>` (symlinked genesis/keys plus a generated topology:
empty for node 0, seed-producer for node *i* > 0) and feeds that to b-wrap,
so both paths share one translation. `--nodes` is inferred from the
cluster dir's `node*` entries when omitted there.

## b-wrap translation (per node *i*)

The translation rules live in `scripts/bean-bwrap.sh` (which delegates to
`scripts/cardano-node-compat/wb-translate-lib.sh`, the ONE translator) and
are NOT repeated here. Launcher-side additions only:

- `--seed HOST:PORT` (node *i* > 0) → `--target <HOST:PORT:magic>` (follow
  the seed node).
- node 0 (unseeded) → `--target peerless:<magic>` (magic-only, no upstream —
  the same form `cardano-node.sh` emits peerless, never a self-dial). Fixed
  on the w-peerless track: previously node 0 carried NO `--target`, whose
  real devnet boot threw "unknown network" in `BootConfigStage.resolve` (no
  `targetSpec` emitted). Pinned by the launcher `selftest` (node 0 argv
  carries `--target peerless:42`) and the shim `selftest.sh` §23.

Node *i* listens for N2N inbound on `--base-port`+*i* (`--listen`) and serves
`/metrics` on `--metrics-base-port`+*i* (`--metrics-port`). Defaults are 3001
and 3101. `start` refuses overlapping ranges. A b-wrap refusal (exit 2, e.g.
missing genesis or incomplete pool keys) aborts the whole `start` before any
node launches.

## Readiness

Readiness is a successful N2C tip query against each node's socket
(`cardano-cli query tip --socket-path <socket> --testnet-magic <magic>`),
each query bounded by `timeout 10` and the whole wait bounded by
`--wait-seconds` (default 120, `--no-wait` skips). A `NodeFatal` halt during
boot ends the wait early. `/metrics` is metrics-only, not health: an HTTP 200
from it proves the JDK `HttpServer` is up, not that the node follows or
serves the chain, so it is never used as a readiness signal. Caveat:
`cardano-cli` cannot query a Dijkstra ledger, so on a Leios net a tip-query
failure is not unready — check the node log instead. Without `cardano-cli`
on `PATH`, readiness degrades to socket-exists plus process-alive with a
warning.

## Stop semantics

`stop` sends SIGTERM (ordered shutdown) to every node, waits, then SIGKILLs
stragglers — an outside restart, matching `NodeFatal`: a node-wide thread
failure logs one FATAL line and halts the JVM with exit code 70
(`EX_SOFTWARE`) so the supervisor restarts the node from its on-disk state.
Exit 70 therefore means restarting from the same `--db-dir` is safe; it is the
operator's call, never automatic. Any other non-zero exit needs the log, not a
restart.

## Artifact layout

```text
<run>/cluster.env            nodes, network, magic, base ports, genesis/keys/cluster dirs
<run>/run-manifest.json      nodes with argv, listen/metrics/socket/db, genesis sha256, keys
<run>/log-manifest.json      locli-aligned input: per-node stdout/stderr/resources paths
<run>/cfg/node<i>/           staged per-node inputs, legacy mode only (symlinks + topology)
<run>/node<i>/db/            fresh --db-dir for this run
<run>/node<i>/node.socket    --socket for this node
<run>/node<i>/args           exact bean argv as launched (b-wrap output)
<run>/node<i>/genesis.path   resolved genesis file the manifest hashed
<run>/node<i>/topology.json  effective topology copy (generated or from the cluster dir)
<run>/node<i>/stdout.log     node stdout
<run>/node<i>/stderr.log     node stderr (FATAL lines land here)
<run>/node<i>/resources.csv  t_unix,rss_kb,cpu_pct samples across the readiness wait
<run>/node<i>/pid            node pid for stop/status
```

## Verification

`scripts/run-bean-local-cluster.sh selftest` starts/stops a 2-node cluster
with fake binaries (a fake bean that binds a real unix socket, a fake
`cardano-cli` answering `query tip`), in both flat and `--cluster-dir` modes,
plus the b-wrap refusal path; exit 0 means the launcher contract holds.

A live multi-node run is NOT-RUN by this change: the tree holds no bootable
real genesis plus pool keys (the `dev2bean` fixture lacks a conway sibling
and `kes.skey`/`vrf.skey`; see `lode/runbooks/wb-boot-smoke.md`), so only
the fake-binary self-test ran.

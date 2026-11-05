# Boot smoke (step 0): workbench-substitution launcher dry-run

> Placement (repo-boundary decision,
> `lode/plan/wb-substitution-validation-and-boundary.md` §3): the production
> boot launcher lives in the ops/bench repo with the wrapper and supervisor.
> `WbBootDryRun` / `WbBootDryRunMain` and `scripts/cardano-node-compat/` are
> spike-only scaffolding in this tree, not the shipped launcher. This note
> moved here from `node-app/.../bench/boot-smoke.md` — markdown does not
> belong in the Java source tree.

`WbBootDryRun` + `WbBootDryRunMain` (this package) translate workbench-style
launch inputs into the resolved `FullNodeMain` argv and validate the genesis
layout the real boot would read. The dry-run never starts the node, opens no
socket, and creates no directories.

## Input → argv mapping

| Workbench-style input | FullNodeMain argv |
| --- | --- |
| genesis dir | `--shelley-genesis <dir>/shelley-genesis.json` |
| keys dir (per-pool subdirs) | `--pool-keys <dir>/pool1,... --producer` (REQUIRED with peers for a real boot: the shim refuses keyless peered mappings, see Role policy; this dry-run only reports argv plausibility and does not itself refuse) |
| peers | `--peers h:p,...` (omitted when empty: single-node devnet) |
| listen port | `--listen` |
| socket path | `--socket` |
| network name | `--network` |
| `--leios` | `--leios` |
| `--db-dir` | `--db-dir` (omitted when unset: `db/<network>` default) |

`--pool-keys` entries are per-pool dirs because the boot loads each via
`PoolKeys.loadForForging`, which requires `kes.skey`, `vrf.skey` and
`opcert.cert` (`vrf.vkey`/`cold.vkey` are derived when absent).

## Role policy: no keyless peered nodes

The shim refuses a keyless peered mapping up front
(shim message fragment `cannot follow as a pure relay...`, exit 2) instead of
emitting an argv that fails closed at boot (exit 70 from the multi-peer seed
guard, abridged: `--peers requires either --snapshot or the from-genesis
producer seed`; verbatim text in the handoff, `MultiPeerFollowBoot`). Rationale: on a snapshot-less network a pure relay
has no η seed — the per-peer validators are seeded from a snapshot or the
from-genesis producer seed, which only exists when producing. So every bean
node in a benchmark cluster is a producer with staged pool keys; explorer /
observer roles stay on cardano-node, which needs no seed to relay. The
`cardano-node.sh` contract tests pin the refusal (`relay-keyless-refused`,
`p2p-topology-keyless-refused`, `resolve-semantics-relay-refused`,
`non-producing-peered-refused`); only the peerless seed shape and keyed
producer shapes emit argv.

## Validation rules

- `shelley-genesis.json` must exist in the genesis dir and parse via
  `ShelleyGenesis.parse` — else error, no argv (fail-closed).
- `conway-genesis.json` beside it (the `BootConfigStage` convention); absent
  only warns — `GovernanceBoot.loadConwayGenesis` treats it as unseeded
  tracking-off and boots — and present-but-unparsable likewise warns.
- `--leios` additionally requires `dijkstra-genesis.json` beside it (the
  `BootConfigStage` refusal, verbatim).
- Staking-only genesis (pools registered, `initialFunds` empty per
  `ShelleyGenesisInjection`) warns: genesis σ is zero, no pool leads.
- Era-at-epoch-zero guard: the genesis `protocolVersion.major` must map to a
  known `Era` (unknown fails closed — `Era` forbids defaulting to Conway). A
  pre-Conway era, or Dijkstra without `--leios`, warns and clears
  argv-plausible: this launcher only boots devnets born in the running era
  at epoch 0.
- Exit codes: 0 argv-plausible, 1 warnings only, 2 errors. `--boot` performs
  a real boot only when argv-plausible, via `FullNodeMain.main` (blocking
  follow loop);
  otherwise it prints BLOCKED with the exact missing inputs and boots nothing.
  No workbench internals are assumed: every rule above cites the bean class
  that enforces it at real boot.

## Observed tree state (2026-10-30, worktree `spike/wb-substitution`)

- `node-app/src/integrationTest/resources/devnet/dev2bean/`: has
  `shelley-genesis.json` (protocolVersion major 2 → `Era.SHELLEY`) with 2 pools
  and 4 funded addresses, but **no** `conway-genesis.json` sibling, and
  `pools-keys/pool{1,2}/` hold only `cold.vkey`/`opcert.cert`/`vrf.vkey`
  (**no** `kes.skey`, **no** `vrf.skey`).
- `node-app/src/test/resources/genesis/live-d68984be/`: full sibling set at
  major 12 (`DIJKSTRA`), but a live-network snapshot fixture, not a devnet
  with pool signing keys.
- Verdict: real boot is **BLOCKED**. Exact missing inputs: `dev2bean/
  conway-genesis.json`; era at epoch 0 (genesis is `SHELLEY`, node runs
  Conway/Dijkstra); `kes.skey` + `vrf.skey` for each pool. See run log below.

## Run log (observed 2026-10-30; classes compiled with `javac` against the
prebuilt module outputs — the full Gradle build is currently broken by a
sibling package's untracked file, see report)

```
# 1. devnet fixture + pool keys + --boot → BLOCKED, exit 2, no argv:
WbBootDryRunMain --genesis-dir .../devnet/dev2bean \
  --keys-dir .../devnet/dev2bean/pools-keys \
  --peers 127.0.0.1:3001 --listen 3001 --socket /tmp/wb-smoke/node.socket \
  --network devnet --boot
# WARN: era not at epoch 0 (protocolVersion.major → Shelley)
# ERROR: conway sibling absent: .../dev2bean/conway-genesis.json
# ERROR: pool keys incomplete: .../pool1/kes.skey, .../pool1/vrf.skey,
#   .../pool2/kes.skey, .../pool2/vrf.skey missing
# BLOCKED — real boot refused; missing inputs: (as above)

# 2. live-d68984be fixture (major 12, full sibling set), keyless peered shape:
WbBootDryRunMain --genesis-dir .../test/resources/genesis/live-d68984be \
  --peers 127.0.0.1:3001 --listen 3001 --socket /tmp/wb-smoke/node.socket \
  --network devnet --leios
# → exit 0, DRY-RUN OK (heuristic argv shape only — NOT bootable):
#   --network devnet --shelley-genesis .../shelley-genesis.json
#   --socket /tmp/wb-smoke/node.socket --listen 3001
#   --peers 127.0.0.1:3001 --leios
# NOTE: the shim refuses this shape (Role policy above) and a real boot
# would fail closed at the multi-peer seed guard — keyless peered nodes
# stay on cardano-node.

# 3. synthetic staking-only genesis (/tmp, 1 pool, empty initialFunds):
# → exit 1, argv emitted but NOT argv-plausible:
#   WARN: staking-only genesis: 1 pool(s) registered but initialFunds is
#   empty — genesis σ is zero, no pool leads

# nearest committed bench tests (prebuilt classes, JUnit launcher):
# JsonTest + StageTimerTest + CsdBoundaryCheckTest →
# TESTS_FOUND=16 SUCCEEDED=16 FAILED=0
```

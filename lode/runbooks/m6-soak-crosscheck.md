# Runbook — M6 zero-divergence soak (`make soak`)

Gate for **M6a**: cardano-bean follows a network for **≥1 epoch with zero
divergence** from a stock cardano-node oracle (tip, protocol parameters, whole
UTxO). Reused for **M6b** (mainnet). Implemented by
[`scripts/soak-crosscheck.sh`](../../scripts/soak-crosscheck.sh) with the
testable diff core [`scripts/json-match.sh`](../../scripts/json-match.sh)
(unit-tested by `scripts/test/json-match-test.sh`, run in `make lint`).

## Why it works

bean and cardano-node speak the **same N2C protocol**, so the *same* `cardano-cli
query` runs against both sockets and the JSON must be identical (modulo
key/array-map ordering, which `jq -S` canonicalisation removes). No bespoke
oracle — the stock node *is* the oracle.

## Run it (three terminals, all in the nix dev shell, same snapshot)

```bash
# 0. One full snapshot — NOT START= (the oracle needs the complete ImmutableDB; ~14 GB on Preview).
nix develop -c make snapshot NETWORK=preview

# 1. bean: follow + serve N2C (off-heap UTxO; see ADR-0010).
nix develop -c make node NETWORK=preview SNAPSHOT=db/preview/db/ledger/<slot>

# 2. oracle: stock cardano-node on the same chain DB (also unpacks the cardano-cli the harness uses).
nix develop -c make oracle NETWORK=preview

# 3. soak: babysit + cross-check, gate on >=1 epoch zero-divergence.
nix develop -c make soak NETWORK=preview EPOCHS=1 INTERVAL=60
```

## What it checks, and when

| Aspect | Cadence | Query |
|---|---|---|
| tip (slot/hash/block/epoch) | every tick — the alignment point | `query tip` |
| protocol parameters | every `INTERVAL` | `query protocol-parameters` |
| **whole UTxO** | baseline + **each epoch boundary** (+ every `UTXO_EVERY` s) | `query utxo --whole-utxo` |
| **validation (G1)** | every tick — when `BEAN_LOG` is set | scans bean's log for its own divergences |

The first three are **STATE** checks (bean's N2C answers must equal the oracle's).
With `BEAN_LOG=<bean's stdout/err log>` the soak adds the **VALIDATION** gate (G1):
it scans the log for bean's own header (`[hdrmon] DIVERGENCE`), phase-1 (`⚠ block
phase-1 divergence`) and governance (`⚠ GOV diverge`) divergences — blocks the
network accepted that bean's Praos/phase-1 validation would reject. Phase-2
divergences are **not** gated (Plutus phase-2 / M5 is not yet wired into
validation). Matching STATE while VALIDATION diverges means bean tracks the right
state but would wrongly reject blocks — exactly what G1 must rule out before the
G3 enforce flip.

The whole-UTxO dump is guarded against a block landing mid-dump (it re-checks the
tip and retries). **Pass** = `EPOCHS` epoch boundaries crossed clean → exit 0.
**Divergence** = both raw outputs + the diff saved under `ARTIFACTS`
(`artifacts/soak-<net>/divergence-<aspect>-slot<n>/`), printed loudly, exit 1
(set `STOP_ON_DIVERGENCE=0` to keep tallying).

## Knobs (env)

`NET` · `MAGIC` · `BEAN_SOCKET` · `ORACLE_SOCKET` · `CARDANO_CLI` · `INTERVAL` ·
`UTXO_EVERY` (0 = epoch-boundary only) · `EPOCHS` · `ALIGN_TIMEOUT` ·
`STOP_ON_DIVERGENCE` · `ARTIFACTS` · `BEAN_LOG` (bean's stdout/err log — set it to
enable the G1 validation gate) · `BEAN_RESTART_CMD` (re-run when bean's socket
goes silent).

To capture `BEAN_LOG`, tee bean's output when you launch it, e.g.
`make node NETWORK=preview SNAPSHOT=<dir> 2>&1 | tee node.log`, then
`make soak NETWORK=preview EPOCHS=2 BEAN_LOG=node.log`.

## Mainnet (M6b) caveats

- **Whole-UTxO diff doesn't scale to ~100M entries.** For mainnet, sample by
  tx-in instead (a future `UTXO_MODE=sample`); the epoch-boundary whole diff is a
  Preview/Preprod-scale check.
- The oracle needs the full mainnet ImmutableDB (~150 GB+); and bean's snapshot
  bootstrap needs the external-sort refinement first (see
  [ADR-0010](../decisions/0010-off-heap-ledger-storage.md)).

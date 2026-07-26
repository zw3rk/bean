---
type: Runbook
title: "N2C staking-query byte-exact cross-check (#98 / I6)"
---

# N2C staking-query byte-exact cross-check (I6)

The executable procedure for I6 of [../plan/n2c-staking-queries.md](../plan/n2c-staking-queries.md):
**prove bean's nine N2C LocalStateQuery staking encoders are byte-identical to a stock cardano-node**.
The method is the established chain-as-oracle discipline (the same M4.3 used for
`tip`/`pparams`/`utxo`, and `LedgerStateCrossCheckIT` for the staking ledger): a stock cardano-node on
the **same** Mithril ledger snapshot is the oracle; a small N2C client captures each query's raw
reply CBOR from it; an **offline** test then runs bean's *production* encoder over the *same* snapshot
`state` and asserts byte-identity. Because both sides read the same state, any diff is an **encoder**
bug, isolated to the codec.

The queries covered (inner Shelley/Conway LedgerQuery tags):
GetFilteredDelegationsAndRewardAccounts (10), GetStakePools (16), GetStakePoolParams (17),
GetPoolState (19, GetCBOR), GetStakeSnapshots (20, GetCBOR), GetStakeDelegDeposits (22),
GetFilteredVoteDelegatees (28), GetProposals (31), GetStakeDistribution2 (37).

## Why most of this is already offline-proven

- **`StakingQueryLoopbackIT`** (`integrationTest`) stands up bean's own `NodeToClientServer` on a
  loopback Unix socket and runs the public `NodeToClientSession` plus
  `network-protocols`' `StakingLsqQueries` against it, asserting the returned bytes equal the
  server's dispatcher output for all nine queries. This proves the shared **N2C session round-trip**
  (handshake + LSQ acquire/query/release + raw `MsgResult` payload preservation) **without a stock
  node** and without depending on the operational capture executable — so the only remaining
  variable in the live cross-check is the *server's* encoder.
- **`StakingQuerySpecGoldenTest`** (`test`) asserts the reply CBOR for GetStakePools (16),
  GetProposals (31) and GetFilteredDelegationsAndRewardAccounts (10) against **hand-derived spec
  goldens** (literal byte strings from the CBOR rules + the ouroboros-consensus serialisers), driven
  through the production dispatcher. So the harness has a real byte-level assertion even before any
  live capture.
- **`StakingQueryGoldenCrossCheckIT`** (`integrationTest`) is the offline gate for the *live* goldens:
  it loads the snapshot `state`, seeds bean via the production `SnapshotLoader` path, and asserts each
  reply matches the captured stock-node golden byte-for-byte. It **skips** until a snapshot + goldens
  are supplied.

The **irreducible human step** is the one-time capture from a real stock cardano-node (step 2 below);
everything else runs offline / in CI.

## Memory-safety caveats (READ FIRST)

- The stock cardano-node needs **several GB of RAM** and an ImmutableDB to follow. **Only run the
  oracle when the host has headroom.**
- **Never** kill the live production node (`FullNodeMain …`) or other long-lived processes to make
  room. Scope any cleanup to the oracle you started.
- The oracle needs a **COMPLETE** ImmutableDB (`make snapshot` WITHOUT `START=` — the full download),
  same as `scripts/oracle.sh` requires. A partial download is fine for bean but the stock node aborts
  on a missing chunk.

## Step 0 — build the tools (offline, CI-safe)

```
nix develop -c gradle --no-daemon :node-app:compileJava
# offline self-tests (no stock node, no snapshot):
nix develop -c gradle --no-daemon :node-app:test \
  --tests 'com.zw3rk.bean.node.localclient.StakingQuerySpecGoldenTest'
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests 'com.zw3rk.bean.node.localclient.StakingQueryLoopbackIT'
```

## Step 1 — run the stock-node oracle on the same snapshot

On a host with RAM headroom (and a FULL `db/preview`):

```
NET=preview DB=db/preview SOCKET=/tmp/oracle.socket ./scripts/oracle.sh
# or: NET=preview make oracle      (wraps scripts/oracle.sh)
```

Wait until it has **loaded the ledger snapshot** and is serving the socket (it logs `Started
opening Ledger DB` → `Opened lgr db` and then follows). Note the exact snapshot it loaded —
`db/preview/db/ledger/<slot>/{state,tables}`. Bean must be seeded from the **same** `<slot>/state`.

## Step 2 — capture the goldens from the oracle (THE human step)

```
# optional: a representative stake-credential set so the credential-filtered queries (10/17/22/28)
# carry real data. Get some from a known delegator / cardano-cli query stake-address-info, e.g.:
#   --creds K:<hex28>,S:<hex28>          (K: key-hash, S: script-hash; bare hex = key-hash)
# pool ids for the pool-filtered queries default to the first 8 GetStakePools reports.

nix develop -c gradle --no-daemon :node-ops-tools:captureStakingQueries \
  -PcaptureArgs="--socket /tmp/oracle.socket --out /tmp/staking-goldens --magic 2 --era 6 \
                 --creds K:<hex28>,..."
```

Output: `/tmp/staking-goldens/{getStakePools,getFilteredDelegationsAndRewardAccounts,
getStakeDelegDeposits,getFilteredVoteDelegatees,getStakePoolParams,getPoolState,getStakeSnapshots,
getStakeDistribution2,getProposals}.cbor` (+ a `.hex` twin each) and a **`manifest.txt`** recording
the exact era / magic / cred / pool arguments — the offline test reads this so it asks bean the
**identical** query.

> Once captured, **stop the oracle** to free its several GB (`Ctrl-C` the `oracle.sh` you started —
> never `pkill` broadly).

## Step 3 — run the offline byte-exact golden test

Point the test at the **same** snapshot `state` the oracle loaded + the goldens dir:

```
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests 'com.zw3rk.bean.node.localclient.StakingQueryGoldenCrossCheckIT' \
  -Dstaking.crosscheck.state=$PWD/db/preview/db/ledger/<slot>/state \
  -Dstaking.crosscheck.goldens=/tmp/staking-goldens \
  -Dstaking.crosscheck.networkId=0
```

Green ⇒ all nine staking-query replies are **byte-identical** to the stock node. A red lists each
mismatching query with both hex strings (`golden=…` vs `bean=…`) — that diff is an **encoder** bug
(the state is identical), to fix in `StakingQueryCodec` / `SnapshotNodeQueryState`.

## Step 4 (optional) — commit the goldens as a CI regression

To make the cross-check a permanent regression (re-runs offline forever), drop the captured `*.cbor`
+ `manifest.txt` into
`node-app/src/test/resources/com/zw3rk/bean/node/localclient/staking-goldens/` and keep the
matching `<slot>/state` available (or a trimmed fixture). The test then runs whenever both `-D` props
point at them; without them it skips, so the JVM-only build stays green.

## What the human must run (the irreducible step)

Only **Step 1 + Step 2** need a real stock cardano-node (and its RAM). Steps 0 and 3 — the
spec-golden assertion, the loopback self-test, and the offline byte-exact comparison against the
captured goldens — run with no stock node. So a single one-time capture on a host with headroom
discharges I6, after which the comparison is a committed, CI-able regression.

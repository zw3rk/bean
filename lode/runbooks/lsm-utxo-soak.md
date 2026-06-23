---
type: Runbook
title: "Runbook — off-heap UTxO (`--lsm-utxo`) byte-exact + footprint soak"
---

# Runbook — off-heap UTxO (`--lsm-utxo`) byte-exact + footprint soak

The gated step that flips `--lsm-utxo` (ADR-0022) to default: run bean's off-heap live
UTxO against a stock cardano-node oracle for ≥1 epoch of zero divergence, while
capturing the memory curve. Written for **`aarch64-darwin-3.lan`** (the box used for
the 2026-06-23 run), but the steps generalise to any Linux/darwin box.

## What "pass" means

1. **Byte-exact** — `query tip` / `query protocol-parameters` / `query utxo` match the
   stock-node oracle for ≥1 Preview epoch (~1 day) with zero divergence
   (`scripts/soak-crosscheck.sh`).
2. **Footprint** — `heap_used` stays **flat/bounded** (the volatile-window memtable)
   while `rss` carries the mmap'd off-heap UTxO base — read from bean's own
   `📊 mem:` log lines (no `ps`/`jcmd` needed).

## 0. Quiet the box (darwin-3) — needs sudo / `root@`

The runner is a nix-darwin **system** LaunchDaemon; stop it reversibly:

```sh
ssh root@aarch64-darwin-3.lan 'launchctl bootout system/com.zw3rk.tart-github-runner-stable-haskell'
ssh aarch64-darwin-3.lan 'pgrep -fl "Runner.Listener|tart-github-runner" || echo stopped'
# AFTER the soak, bring CI back:
ssh root@aarch64-darwin-3.lan 'launchctl bootstrap system /Library/LaunchDaemons/com.zw3rk.tart-github-runner-stable-haskell.plist'
```

## 1. Deploy the build (no private-repo clone needed — rsync)

darwin-3 has no GitHub creds for the private repo, so copy the worktree directly:

```sh
# from the bean worktree on your dev box:
rsync -az --delete --exclude='db/' --exclude='.git' --exclude='build/' \
  --exclude='.gradle/' --exclude='artifacts/' --exclude='*.log' --exclude='.cache/' \
  ./ aarch64-darwin-3.lan:/Users/angerman/cardano-bean-lsm/
# make it flake-visible (nix flakes read git-tracked files):
ssh aarch64-darwin-3.lan 'cd ~/cardano-bean-lsm && git init -q && git add -A'
```

All commands below run on darwin-3 in `~/cardano-bean-lsm`, inside the dev shell —
**always** `nix develop --accept-flake-config -c …` (the bean caches' keys aren't in
darwin-3's system trust list).

## 2. Fetch a snapshot (fallback bootstrap; ADR-0018)

The oracle needs a full snapshot; bean reuses the same one.

```sh
nix develop --accept-flake-config -c make snapshot NETWORK=preview   # writes db/preview/db/...
# note the printed ledger snapshot dir, e.g. db/preview/db/ledger/<slot>
```

> Genesis-first is the policy (ADR-0018); the snapshot is the fallback we use here only
> because (a) the multi-era from-genesis engine isn't on this branch and (b) the oracle
> needs a snapshot to start.

## 3. Start the oracle (stock cardano-node)

```sh
nix develop --accept-flake-config -c make oracle NETWORK=preview     # /tmp/oracle.socket
```

## 4. Start bean on the off-heap UTxO, capturing the memory curve

16 GB RAM is shared with the oracle, so cap the heap (the off-heap design needs little —
the UTxO is in mmap, not heap):

```sh
JAVA_TOOL_OPTIONS="-Xmx4g" LSM_UTXO=1 \
  nix develop --accept-flake-config -c make node NETWORK=preview \
  SNAPSHOT=$PWD/db/preview/db/ledger/<slot> > node.log 2>&1 &
# capture the footprint curve from bean's own self-report:
tail -F node.log | nix develop --accept-flake-config -c ./scripts/mem-csv.sh > mem.csv &
```

`📊 mem:` lines (every 30 s) feed `mem.csv`:
`iso_ts,idx,rss_mib,footprint_mib,heap_used_mib,heap_committed_mib`. Validated on
darwin-3: `proc_pid_rusage` reads correct values (`ProcessMemoryTest`).

## 5. Run the soak (the ≥1-epoch gate)

```sh
nix develop --accept-flake-config -c make soak NETWORK=preview EPOCHS=1 \
  MEM_CSV=$PWD/mem.csv    # MEM_CSV also samples each tick via scripts/rss-sample.sh
```

`soak-crosscheck.sh` self-babysits: it aligns bean + oracle each tick, compares
tip/pparams/utxo, and **exits 0 after EPOCHS epoch boundaries with zero divergence**
(or stops loudly on divergence, saving artifacts). It runs ~1 day for one Preview epoch
— leave it; check back.

## 6. Read the result

- **Byte-exact:** `✓ SOAK PASSED: N epoch(s) with zero divergence` → bean's off-heap
  UTxO is byte-identical to the stock node over a full epoch.
- **Footprint:** plot `mem.csv` — expect `heap_used` ~flat (tens–hundreds of MiB,
  bounded by the memtable window) while `rss`/`footprint` carry the off-heap base
  (~the snapshot UTxO size). That is the off-heap claim, on real data.

## 7. On pass

Flip the default to `--lsm-utxo`, delete the proven `SnapshotUtxo` + its tests
(ADR-0022 Stage 4 / the conformance guard retires with it), and restart the runner (§0).

## Notes from the 2026-06-23 prep

- darwin-3: macOS 26.5, 8 cores, **16 GB RAM**, ~82 GB free — cap the heap (§4).
- `ps -o rss` *works* on darwin-3 (the entitlement block was a different box), so
  `scripts/rss-sample.sh` is a viable second source; bean's self-report is the
  box-independent primary.
- Verified on darwin-3: rsync'd tree builds via nix, the node boots + follows + logs
  `📊 mem:` correctly.

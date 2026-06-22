---
type: Research
title: "RCA tool — permit-ledger diagnostics for a wedged semaphore-bounded pipeline"
---

# RCA tool — permit-ledger diagnostics

A reusable recipe for diagnosing a **wedged producer→consumer pipeline bounded by a counting
semaphore**: throughput drops to 0, work piles up, and the run never completes. Worked example: the
from-genesis sync tail-wedge ([../research/performance/from-genesis-tail-wedge-rca.md](../research/performance/from-genesis-tail-wedge-rca.md)),
where `FromGenesisSync` (header → `unitQueue` → fetch workers → reorder → store, bounded by the
`inFlight` permit semaphore) parked the header thread at the tip.

This is **temporary instrumentation** — add it to find the bug, read the output, then remove it. It
is deliberately *not* on master; it lives here as a ready-to-apply patch + how-to.

## When to reach for it

A pipeline where one stage acquires a permit per unit of work and another releases it on completion,
and the whole thing stalls. Symptoms: `0` units/s sustained; a bounded buffer pinned near full; no
clean completion / no "done" line. You need to know **(1) are permits leaking** (acquired but never
released — a slow drain to deadlock), and **(2) is the consumer wedged** on a unit that never
arrives.

## Step 1 — apply the permit-ledger patch

```sh
git apply lode/rca-tools/from-genesis-permit-ledger.patch   # adds the [PERMIT] ledger to FromGenesisSync.run()
# (re-derive by hand if it has drifted — the hooks are at the acquire / each release / produced
#  sites + the monitor printf; see "the pattern" below)
```

It adds, in `run()`: per-site counters at **each `inFlight.acquire()`** (`acqCount`) and **each
release** (`relDrop` on a header-peer drop, `relTip` at the tip, `relStore` on a stored batch), a
**`producedSeq`** watermark (units the header has offered), and a `[PERMIT]` line in the
`sync-monitor` loop.

## Step 2 — read the `[PERMIT]` line

```
[PERMIT] acq=N relDrop=d relTip=t relStore=s | producedSeq=p gap(prod-relStore)=g held(sem)=h errMinusRel=e
```

| field | meaning | healthy | what a bad value means |
|---|---|---|---|
| `held(sem)` = `cap − availablePermits` | permits currently held = units **produced but not yet consumed** | small, fluctuating; `= gap + 1` at a caught-up tip | pinned at `cap` = the consumer is stuck and producers are blocked on `acquire()` |
| `errMinusRel` = `acq − producedSeq − relDrop − relTip` | permits **acquired but neither produced-and-pending nor released** | `≈ 0` | **> 0 and growing = a permit LEAK** — an `acquire` whose matching release never fires |
| `gap(prod-relStore)` = `producedSeq − relStore` | how far the consumer (store) lags the producer | bounded (≈ the buffer depth) | **frozen while `held` is pinned and throughput is 0 = the consumer is WEDGED** on a missing unit |
| `relDrop` / `relTip` / `relStore` | which release path is firing | all advance | one stuck = that path is the bug (e.g. a release skipped on an error branch) |

**Two signatures, two conclusions:**
- **Leak →** `errMinusRel` climbs (and `held` slowly climbs to `cap`). Find the `acquire` site whose
  release counter does *not* keep pace — a release was skipped (an early `return`/`continue`/throw
  before `release()`).
- **Wedge →** `held` pinned at `cap`, `gap` frozen, `0` throughput, `errMinusRel ≈ 0` (no leak — the
  permits are legitimately held by produced-but-unconsumable units). The consumer is blocked on a
  unit it will never get. Now find *where* — Step 3.

(The from-genesis tail-wedge was the **wedge** signature: `held` pinned, `gap=0` at the converged
state, `errMinusRel≈0`. Permits weren't leaking — the head-of-line unit was never *produced*,
because the producer (header) was parked. Step 3 found where.)

## Step 3 — locate a parked **virtual** thread (the Loom trap)

bean's mini-protocol stages run on **virtual threads** (`Thread.ofVirtual()`). A virtual thread
**blocked on I/O is unmounted from its carrier**, so a plain `jstack` / `jcmd Thread.print` **does
not show it** — you'll see only the platform threads (e.g. the consumer parked on `lock.wait`), and
wrongly conclude the producer is "gone". Use the **Loom thread dump**, which includes virtual
threads:

```sh
jcmd <pid> Thread.dump_to_file -overwrite -format=text /tmp/td.txt   # or -format=json
grep -A12 '"sync-header"' /tmp/td.txt                                 # the parked producer + its stack
```

For the from-genesis wedge this pinned it exactly: `sync-header` parked in
`FromGenesisSync.collectUnit → ChainSyncClient.receiveNext → MuxChannel.receive` — blocked draining
pipelined chain-sync requests the peer would not answer at the tip.

## The pattern (re-derive if the patch has drifted)

1. An `AtomicLong` next to the semaphore for **each acquire site** and **each release site**;
   increment right where the `acquire()`/`release()` is called.
2. A produced/consumed **watermark** (`producedSeq` / the store's stored count).
3. In a periodic monitor: print `acq`, the per-site release counts, `held = cap −
   availablePermits()`, `gap = produced − consumed`, and the leak check `errMinusRel = acq − produced
   − Σ(non-store releases)`.
4. If a stage is on a virtual thread and looks "missing", take a **Loom** `Thread.dump_to_file`, not
   `jstack`.

Then: **leak** (errMinusRel grows) → the lagging release site; **wedge** (held pinned, gap frozen,
no leak) → the consumer is starved → Loom-dump the producer to find the block.

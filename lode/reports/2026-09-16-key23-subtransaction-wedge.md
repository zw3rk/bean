---
type: Report
title: "magic-164 producer wedge: a Dijkstra sub_transactions body in a ranking block"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# The key-23 wedge — a Dijkstra `sub_transactions` body froze the magic-164 producer (2026-09-16)

**Network:** magic-164 "musashi" (1-second slots) · **Node:** `aarch64-darwin-2.lan`, PID 98990
**Bundle:** `cardano-bean-61da2b98c-darwin-arm64` (commit `61da2b98c`, branch
`fix/leios-vote-seed-on-subscribe`, 7 commits behind this report's HEAD `1eb641db0`)
**Process start:** 2026-09-16T04:00:15Z · **Log:** `~/bean/leios/node.log`, 213,212,862 bytes at
2026-09-17T00:01:17Z, spanning 2026-09-15T21:22:49.261Z → present
**Status at the time of writing:** STILL WEDGED. Tip frozen at slot 853590 since
2026-09-16T21:06:41Z. Nothing on the node was restarted or modified for this investigation.

## VERDICT

**bean's block-apply path cannot decode a Dijkstra `transaction_body` key 23
(`sub_transactions`), and the block-body decoder has no per-transaction containment, so the first
such transaction to arrive inside a *ranking block* wedges the follow permanently.**

The same payload class arrived twice, on two different routes, with two different outcomes — and
the difference is the whole finding:

| route | arrived | decoder | containment | outcome |
|---|---|---|---|---|
| **Endorser Block** closure | 19:04:35Z | `ConwayTx` | per-tx `try/catch` | tx dropped, counted, node survived, fail-safes armed |
| **Ranking block** body | 21:06:45Z | `ConwayTx`, via `ConwayBlockBody.decodeNonSegregated` | **none** | throw escapes the sink → reorg rollback → infinite retry |

Everything the node did between 19:04:35Z and 21:06:45Z was a **fail-safe working exactly as
designed**, and must not be counted as part of the defect. The defect is the missing containment on
the ranking-block route, and nothing else.

A second, unrelated defect (a 1,649,986-lovelace reward-account shortfall, §7) surfaced nine hours
earlier and is **not** connected to this one. It is reported separately and remains open.

---

## 1. Timeline (measured from `node.log` unless marked)

All timestamps are the node's own, UTC.

| time | event | evidence |
|---|---|---|
| 04:00:15Z | process start (`etime` 19:44:44 read at 23:44:59Z) | `ps -Ao pid,etime` |
| 10:05:51.147Z | **separate defect** surfaces: Gate-B vote refusal, `IncompleteWithdrawals` — declared 5,028,167,676, bean holds 5,026,517,690 (Δ = **1,649,986**) | log line 568369 |
| 10:06:30.182Z | `LEIOS GATE-B DISAGREEMENT (#1)` for the same tx `638ab6b1…` | log line 569643 |
| **18:53:57.003Z** | **last block bean ever forged** — block 38745 at slot 845637 | `⚒️ forged block` |
| 19:04:16Z | last vote cast before a 60-minute vote gap (next cast 20:04:08Z) | `vote cast pool=` |
| **19:04:35.599Z** | **first key-23 payload**, inside an EB closure. `tx-body decode FAILED (IllegalStateException: unknown transaction_body key 23) … len=383`; the UTxO fold logs `utxo-fold: skipping EB tx that failed to decode/apply` | log lines 1009790-1009791 |
| 19:04:35.616Z | the σ fold drops the same body: `σ DIVERGENCE: EB tx failed to fold and was DROPPED … σ-fold drops so far: 1` | log line 1009793 |
| 19:04:38.744Z | census line names it: `Last: EB tx @ 846253: … unknown transaction_body key 23` (1 dropped cleanly, 0 partial) | log line 1009799 |
| **19:04:36.000Z** | **forging stops** — `⚒️ not forging: σ-dependent ledger state is quarantined after a fold failure; follow remains live, deterministic refold/restart required`. Logged exactly **once** (one-shot warn flag) | log line 1009796 |
| 20:53:55.015Z, 20:57:08.098Z | **cascade**: two `vote-time closure check REFUSED` naming `input not found in UTxO: 69c700d45ba4…#0` — the output the dropped tx would have created | log lines 1085520, 1090481 |
| 21:06:44.712Z | `body-fetch FAILED for 1-block chunk (block 39059..39059): TIMEOUT/abandoned`; `adopt STUCK … ourTip=39058 ancestor=39058 ahead=1 blk` | log line ~1102970 |
| **21:06:45.642Z** | **the wedge**: `[reorg] sink apply FAILED at slot 853600 (block 1/1) — rolling chain+sinks back to slot 853590 … : java.lang.IllegalStateException: unknown transaction_body key 23`, with a full stack trace | log line 1102974 |
| 21:06:45.644Z | `⚠ [chain-select] selection tick failed (1 total) — ticker survives, retrying` | log line ~1103002 |
| 21:07:00.865Z | first honest peer **banned**: `intersection Point(slot=853614, …) is not on our chain` | `[multipeer] … BANNED` |
| 21:14:42.559Z | `[tx-ingest] mempool refused 65536 relayed tx(s); latest: σ-dependent ledger state is quarantined pending deterministic refold` | log line 1140250 |
| **21:15:37.356Z** | **last vote ever cast** (`pool=63284bbf1e56 seat=137`) | byte offset 155,095,525 |
| 21:23:55Z | `leios-stall-dump.sh` fires (`age=498s`) — its **last** action ever | `~/bean/leios-stall-dump.log` |
| ~21:44:51Z | the stall watchdog's 12 MB tail window passes the last `vote cast` line → **permanently blind** (§4.2) | byte offset 167,095,525 |
| 22:49:52.382Z | `mempool refused 131072 relayed tx(s)` — same reason | log line 1342589 |
| 23:38:43.148Z | `tip 853590 (behind wall-clock 9133s, network 9123)`; **6,032** reorg retries so far | log line 1452456 |
| 2026-09-17T00:01Z | still wedged; 19 downstream consumers have decayed to **1** | `[consumers]` |

---

## 2. Root cause

### 2.1 bean has two Dijkstra decoders, and only one of them knows about key 23

The **DECIDE** path — Leios Gate B closure validation and local-client application — decodes with
`DijkstraTx` and validates with `DijkstraLedgerValidator`, both of which handle `sub_transactions`
in full:

- `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:79`
  — `KEY_SUB_TRANSACTIONS = 23; // nonempty_oset<sub_transaction> — TOP only`, decoded at `:337`.
- `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:85`
  — *"Sub-transactions (body key 23) — validated WITH aggregation (increment 3)"*; the cross-level
  rule is `validateWithSubTransactions` at `:484`, reached from `:390`.
- Call sites: `node-app/.../leios/LeiosEbValidatingGate.java:392` and
  `node-app/.../localclient/LedgerHandleTxApplier.java:162,186`.

The **APPLY** paths decode with `ConwayTx`, whose body loop is deliberately strict — an
out-of-range key is a malformed body, not a skippable one:

```java
// ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:533
default -> throw new IllegalStateException("unknown transaction_body key " + key);
```

Every apply path verified to reach that throw:

| path | site |
|---|---|
| ranking-block body fold (UTxO sink + σ) | `ledger-conway/.../ConwayBlockBody.java:361` via `consensus/.../runtime/ConwayShapedBody.java:64` |
| σ / CertState fold, standalone + bare body | `consensus/.../runtime/LedgerStateTracker.java:463,472,488` |
| EB-closure UTxO fold | `consensus/.../utxo/UtxoBlockDiff.java:162,173` |
| mempool admission | `ledger-conway/.../Mempool.java:214` (`Mempool.Tx.decode`) |
| mempool prune-on-block | `node-app/.../MempoolPruneBlockSink.java:217` |

So bean can *judge* a key-23 transaction correctly and cannot *apply* it at all. On a network where
that shape is now being produced, that asymmetry is the bug.

### 2.2 The containment asymmetry — the actual defect

`UtxoBlockDiff.of` treats its two inputs completely differently
(`consensus/src/main/java/com/zw3rk/bean/consensus/utxo/UtxoBlockDiff.java:104-127`):

```java
for (ConwayBlockBody.BlockTransaction bt : rbBody.transactions()) {
  applyTx(bt, diff);                       // no guard — but the body is ALREADY decoded by here
}
for (byte[] ebTx : endorserBlockTxBodies) {
  try { applyEndorserTx(ebTx, diff); }
  catch (RuntimeException notApplicable) { /* #172-B: skip, log, keep the follow alive */ }
}
```

The EB half has a per-transaction catch, added under #172-B for exactly this hazard — its comment
predicts the failure verbatim: *"one poison EB tx wedges the follower in a crash → 5 s-reconnect →
re-crash loop"*. The `LedgerStateTracker` σ fold has the same guard
(`LedgerStateTracker.java:452-497`, exiting through `recordFoldFailure` at `:496`), and so does
`MempoolPruneBlockSink`.

The ranking-block half has none — and *cannot* have one where the loop is, because the throw
happens **before** `UtxoBlockDiff.of` is ever called. `ConwayBlockBody.decodeNonSegregated`
(`ledger-conway/.../ConwayBlockBody.java:259-366`) decodes the entire body eagerly in one pass, and
its per-transaction loop calls `ConwayTx.decodeBody(bodyBytes)` at `:361` with no guard. One
undecodable transaction fails the whole block. The containment has to live in the block-body
decoder, not in the fold.

### 2.3 The retry loop

The node's own stack trace (2026-09-16T21:06:45.643Z; line numbers are the deployed commit
`61da2b98c`, and are **identical at HEAD `1eb641db0`**):

```
java.lang.IllegalStateException: unknown transaction_body key 23
  at ConwayTx.lambda$decodeBody0$0(ConwayTx.java:533)
  at ConwayCbor.forEachMapEntry(ConwayCbor.java:76)
  at ConwayTx.decodeBody0(ConwayTx.java:398)
  at ConwayTx.decodeBody(ConwayTx.java:320)
  at ConwayTx.decodeBody(ConwayTx.java:310)
  at ConwayBlockBody.decodeNonSegregated(ConwayBlockBody.java:361)
  at ConwayShapedBody.of(ConwayShapedBody.java:64)
  at ConwayShapedBody.of(ConwayShapedBody.java:53)
  at MultiForkUtxoSink.diffOf(MultiForkUtxoSink.java:439)
  at MultiForkUtxoSink.applyForward(MultiForkUtxoSink.java:176)
  at MultiForkUtxoSink.applyBlock(MultiForkUtxoSink.java:160)
  at EbFoldingBlockSink.applyBlock(EbFoldingBlockSink.java:722)
  at CompositeBlockSink.applyBlock(CompositeBlockSink.java:49)
  at LeiosAnnouncementBlockSink.applyBlock(LeiosAnnouncementBlockSink.java:63)
  at CompositeBlockSink.applyBlock(CompositeBlockSink.java:49)
  at AdoptionSinkCoordinator.applyBlock(AdoptionSinkCoordinator.java:47)
  at CompositeBlockSink.applyBlock(CompositeBlockSink.java:49)
  at ReorgCoordinator.reorg(ReorgCoordinator.java:208)
  at ReorgCoordinator.reorg(ReorgCoordinator.java:125)
  at ChainDbReorgExecutor.executeReport(ChainDbReorgExecutor.java:625)
  at MultiPeerFollower.selectAndMaybeSwitch(MultiPeerFollower.java:4499)
  at MultiPeerFollower.runSelectionTick(MultiPeerFollower.java:1809)
  at MultiPeerFollower.lambda$startSelectionTicker$0(MultiPeerFollower.java:1776)
```

`ReorgCoordinator.reorg` catches it at `node-app/.../ReorgCoordinator.java:208-250`, does the
correct thing for the hazard it was written for — rolls **both** the sinks and the chain store back
to the last fully-applied block so the failed block is re-fetched rather than gap-skipped (σ-drift
#35) — and rethrows. The selection ticker survives, re-selects the same canonical chain, re-fetches
the same block, and throws again. The loop has no backoff, no poison-block memory and no exit.

**Measured retry volume:** 3,110 failures in the 21:00 hour, 1,571 in the 22:00 hour, 1,694 in the
23:00 hour; **6,032 by 23:38:43Z**, **6,310 by 23:44:59Z**. Every one re-decodes the same
transaction: 6,445 `tx-body decode FAILED … len=618` lines, all sharing the same 60-hex-character
body prefix.

### 2.4 The two payloads

**The EB one (19:04:35Z, 383 bytes).** `-Dcardano.bean.ledger.bodyDumpOnFailure=true` is armed, so
the node dumped the body. Recomputing over the dumped bytes:

```
len 383   blake2b-256 = 69c700d45ba4a2f77dc50e53f996c2ab4fa6ea730e510322fdee4db4246bcd39
top-level transaction_body keys: 0 (inputs) 1 (outputs) 2 (fee) 18 (reference_inputs)
                                 23 (sub_transactions, 224 bytes)   — 383 of 383 bytes consumed
```

`69c700d4…` is exactly the id the node later names in its two vote-time refusals — so the
recomputation is confirmed against the node's own independent view, and the cascade is established,
not inferred: because the UTxO fold skipped the transaction, `69c700d4…#0` never entered bean's
UTxO, and bean then refused to vote on two later certified EBs that legitimately spend it.

**The RB one (21:06:45Z, 618 bytes).** The dump is **truncated at 512 bytes** —
`BODY_DUMP_MAX_BYTES` defaults to 512 (`ConwayTx.java:354-355`, applied at `:326`) — so **its transaction id could not
be computed**. What is visible: a 6-entry body map whose first five keys are 0, 1, 2, 13
(`collateral_inputs`) and 18; the sixth is the key 23 the decoder threw on.

It sits in block **39059** at slot **853600**, whose parent, block 38758-lineage tip 39058 at slot
**853590**, is where bean is stuck.

---

## 3. Blast radius

**Measured:**

- **Zero blocks forged** since 2026-09-16T18:53:57Z — 5.1 hours at the last sample. Pre-incident
  cadence was 53 forges in the 14.9 h from 04:00:15Z to 18:53:57Z (3.56/h), so the forfeited yield
  is **≈18 blocks** across 20 pools. *(The cadence is measured; the ≈18 is arithmetic on it.)*
- **Zero votes cast** since 21:15:37Z.
- **Tip frozen** at 853590 since 21:06:41Z. `behind wall-clock` 9,133 s / `network` 9,123 at
  23:38:43Z, and still climbing at 00:01Z.
- **Mempool closed.** A single tx-ingest consumer's cumulative refusal counter crossed 131,072 at
  22:49:52Z, all with `latest: σ-dependent ledger state is quarantined`. (The counter is
  per-consumer and lifetime — it stood at 32,768 with an ordinary `input not found in UTxO` reason
  at 18:24:07Z — so the quarantine's own contribution is **≥98,304 refusals in 3.8 h**, against a
  pre-incident baseline of 32,768 in 14.4 h.)
- **bean is actively destroying its own peer set.** Because its tip is 9,000+ slots behind, honest
  peers offer intersections past 853600, and bean bans them:
  `peer 212.83.42.61:3489 BANNED — intersection Point(slot=853614, …) is not on our chain`.
  **14 peers banned** between 21:00Z and 23:59Z. The ban set is an in-memory `HashSet`
  (`node-app/.../CandidateRegistry.java:43`) and clears on restart.
- **bean is serving a stale chain downstream.** `relay-egress:149.248.207.219:4003 is pulling our
  chain — 26670 block(s) served, latest at slot 853590` at 23:56:23Z. Downstream consumers decayed
  from **19** (21:02Z) to **1** (23:59Z).

**Inferred (not measured):** the block at 853600 is canonical — the network's announced tip is now
9,600+ slots past it and peers keep serving it — so **any** bean node following magic-164 that
reaches slot 853600 will wedge at the same block, in the same way. No second bean node was
available to confirm this directly.

---

## 4. Why monitoring missed it

This is the half that matters most, and it failed three separate ways.

### 4.1 The documented canary cannot see a wedge

`lode/runbooks/leios-darwin2-operations.md:314` states the rule:

> **The canary is `grep -ac UNOBTAINABLE` and `grep -ac closure-gap` — both MUST be 0.**

Independently verified across the **entire** 213 MB log, boot to present: `UNOBTAINABLE` = **0**,
`closure-gap` = **0**. Both canaries were correct, and both were useless. A wedge emits neither
string. The hourly monitor reported `canary=0` throughout — truthfully.

### 4.2 The frozen numbers read as a quiet network, not a dead node

During the wedge the Leios status counters froze at the node's last good values: `votes cast`
pinned at 13300 from 21:48Z onward, `votes received` pinned at 113920 from 23:38Z, `certs ready=0`,
`best-tally=none`. That is **indistinguishable in shape** from the overlay stall the runbook
documents as normal and self-resolving (`leios-darwin2-operations.md:317-327`, "Twenty observed;
every one self-resolved in ~44–90 min"). The same log contains a textbook example on the previous
run, 2026-09-15T23:38–23:49Z, where every Leios counter is byte-identical across twelve consecutive
one-minute lines and the node was perfectly healthy.

The **discriminating field is not a Leios counter at all**. It is the node's own tip line:

```
// node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1340-1344
"📊 lat[30s] %s | tip %d (behind wall-clock %ds, network %s)"
   … Math.max(0, net - tip)      // net = best announced network tip slot
```

`network 0` means the network is quiet. `network 9123` means the network is 9,123 slots ahead of us
and we are the problem. The two states are never ambiguous, and they are one grep apart:

```
2026-09-16T21:06:41.956Z  tip 853590 (behind wall-clock   11s, network    0)   ← healthy
2026-09-16T21:07:11.957Z  tip 853590 (behind wall-clock   41s, network   24)   ← wedged, 26 s in
2026-09-16T23:38:43.148Z  tip 853590 (behind wall-clock 9133s, network 9123)   ← wedged, 2.5 h in
```

**The operator had been checking that field hourly and retired the check at 17:43Z on the grounds
that the lull pattern was established.** The wedge began at 21:06:45Z, three and a half hours
later. Stated plainly: the one check that would have caught this inside 30 seconds was the check
that had just been dropped, and it was dropped because the *other* signals kept saying everything
was fine. The signal that discriminates is not the signal that is noisy; retiring a check because
the phenomenon it distinguishes has been benign so far is retiring it for the wrong reason.

The runbook is complicit here: it documents the canary at `:314` and the stall pattern at
`:317-327`, and **never mentions the `tip … network N` line at all**.

### 4.3 The one watchdog that did fire was blinded by the incident's own output

`~/bean/leios-stall-dump.sh` is a jstack watchdog: if no `vote cast pool=` line has appeared for
480 s, dump the JVM. It fired correctly at 21:23:55Z (`STALL age=498s`) — 17 minutes into the
wedge. Then it stopped, and has not fired since, through two and a half hours of total silence.

The reason is measured, not guessed. The detector reads a **bounded 12 MB tail** of a log it
believes is over 5 GB:

```bash
lc=$(tail -c 12000000 "$NODELOG" | grep -a "vote cast pool=" | tail -1 | …)
if [ -n "$lc" ]; then … fi          # empty ⇒ the whole detector is skipped
```

- last `vote cast pool=` line: 2026-09-16T21:15:37.356Z, at byte offset **155,095,525**
- log size at 23:56Z: **212,411,614** → **57.3 MB appended since**
- `tail -c 12000000 | grep -c "vote cast pool="` → **0**

The 12 MB window passed the last vote line at byte 167,095,525, which the log timestamps at
**21:44:50.883Z** — 38 minutes into the wedge. From that moment `lc` is empty, the guard is false,
and the watchdog is a no-op forever. The retry storm roughly tripled the log rate (≈21.5 MB/h
during the wedge against ≈6.5 MB/h before it), so **the failure mode erased its own alarm**. A
"no event for N seconds" detector that looks for the event in a fixed-size window is only correct
while the log rate is bounded — and the log rate is exactly what a wedge changes.

Two further notes for whoever fixes the monitoring:

- The watchdog only captures a dump. It never alerts and never escalates. Even had it kept firing,
  nothing would have paged anyone.
- `leios-darwin2-operations.md:305` asserts `node.log` "exceeds 5 GB". It is **213 MB** and has been
  rotated since; the watchdog's 12 MB window was sized against the stale figure.

### 4.4 One counter was screaming and nobody was reading it

`RBs announced` was the opposite of frozen — it ran away: 1,439 at 21:06Z → 12,060 at 21:48Z →
23,813 at 22:30Z → **64,570** at 23:44Z, a 45× rise while the tip did not move one slot. (Bean runs
`-Dcardano.bean.leios.announce.fromHeader=true`, so it re-registers the announcement of every
header re-offered on every retry.) `unknown-rb` rose 46 → 6,238 in step. A monitor comparing
`RBs announced` against `votes cast` would have seen the divergence immediately.

---

## 5. Fix direction

1. **Contain at the block-body decoder (the actual fix).** `ConwayBlockBody.decodeNonSegregated`
   must not fail a whole block for one transaction it cannot type. The per-transaction loop
   (`ledger-conway/.../ConwayBlockBody.java:314-365`) should record the decode failure against that
   transaction and continue, so the block applies and the undecodable transaction is skipped,
   counted and loud — the shape `UtxoBlockDiff.of:113-124` and `LedgerStateTracker:452-497` already
   use for the EB and σ routes. This is genuinely a *fail-open on the follow path* decision, and it
   is the same one the codebase has already made twice, for the same stated reason.
   *(Work on exactly this was in flight in the working tree while this report was written: an
   uncommitted change to `ConwayBlockBody.java` adds a `decodeFailure` component to
   `BlockTransaction` and a `decoded()` predicate. Its completeness was not assessed here.)*

2. **Teach the apply path key 23 (the real fix, larger).** Containment keeps the node alive with a
   divergent UTxO and σ; it does not make bean correct on this chain. The decoder that already
   understands `sub_transactions` (`DijkstraTx` / `DijkstraLedgerValidator`) has to reach the fold.
   A design for this exists in the working tree at `lode/plan/dijkstra-sub-transaction-fold.md`
   (untracked at the time of writing); it was not reviewed for this report.

3. **Break the retry loop regardless.** Even with containment, a block that fails to apply for any
   *other* reason still produces an unbounded, backoff-free rollback/refetch loop at
   `ReorgCoordinator.java:208-250` → `MultiPeerFollower.java:4499`. It needs a poison-block memory
   and exponential backoff, and — since the loop also bans the honest peers that serve the block —
   it must not ban on an intersection that is only unreachable because of our own stuck tip.

4. **Raise `BODY_DUMP_MAX_BYTES`, or dump the id.** The wedge transaction's id is unrecoverable from
   the log because the dump truncates at 512 bytes (`ConwayTx.java:354-355`, applied at `:326`). Emitting
   `blake2b-256(body)` alongside the (truncated) hex costs nothing and would have identified the
   offending transaction on-chain immediately.

5. **Monitoring, in priority order.** (a) Alert on `network > 300` for two consecutive tip lines —
   one grep, zero ambiguity, catches this class in under a minute. (b) Alert on any
   `sink apply FAILED` or `selection tick failed`. (c) Fix the stall watchdog to seek backwards
   until it finds the event, or to track the file offset, rather than trusting a fixed tail. (d) Add
   the `tip … network N` check to `leios-darwin2-operations.md` §6 next to the canary, and correct
   the 5 GB figure.

---

## 6. Recovery procedure

**Do not restart on the current binary.** The restart is futile, and the reason is structural
(*inference, grounded in code, not observed — no restart was attempted*):

- σ/CertState is rebuilt from the whole local chain at every boot —
  `FullNodeMain.java:3891` → `FromGenesisCertStateReplay.rebuild(chainDb, tracker, bootEbTxs, …)`,
  with EB closures resolved from the durable `eb-txs/` sidecar (#193). The EB at slot 846253 is in
  that sidecar, so its key-23 transaction is re-decoded and re-dropped, the census returns to 1, and
  `composeSigmaReadiness` (`node-app/.../ProducerWiring.java:779-797`) re-vetoes forging and
  `Mempool.admitInternal` (`ledger-conway/.../Mempool.java:1785-1791`) re-closes admission.
- The follow then re-fetches block 39059 at slot 853600 from the canonical chain and re-wedges.

**The order is: fix, deploy, then wipe.** Reversing it makes things worse — see the caveat below.

### 6.1 Verified selective wipe

Verified against `node-diagnostics/.../snapshot/SnapshotUtxoStores.java:238-254`:

```java
Path overlayDir   = dbDir.resolve("utxo-overlay-lsm");
Path lsmPointFile = dbDir.resolve("utxo-overlay-lsm-point");
overlayResumed = matchingIdentity && isRegularFile(lsmPointFile) && isDirectory(overlayDir);
if (overlayResumed) { LsmUtxoStore.open(...); }
else { removeCheckpoint(...); LsmUtxoStore.create(...); writeOverlayIdentity(...); }
LedgerPoint lsmBase = tablesFile != null ? basePoint : genesisPoint;   // from-genesis ⇒ genesisPoint
```

```bash
# on aarch64-darwin-2.lan, with the producer STOPPED
rm -rf ~/bean/leios/db/leios/utxo-overlay-lsm ~/bean/leios/db/leios/utxo-overlay-lsm-point
```

**KEEP** — each one is a replay source, and together they are 3.6 GB that would otherwise be
re-fetched over the network:

| keep | why (verified) |
|---|---|
| `immutable/` (600 MB) | the settled chain the UTxO rebuild walks |
| `volatile-fragment` (85 MB) | the last-k tail of the same walk |
| `eb-txs/` (3.0 GB) | the EB closures the rebuild folds (`EbTxStore`, #193) |
| `praos-nonce` | η checkpoint; re-derived independently by `FromGenesisEpochNonce` |
| `utxo/`, `utxo-overlay-generation` | the genesis-seeded raw base and its generation identity — deleting them forces an unnecessary genesis re-seed |

**Mechanism, traced end to end.** Without the point file, `overlayResumed` is false → a fresh
overlay is created based at `genesisPoint` = `LedgerPoint(0, 0×32)`
(`node-app/.../FullNodeMain.java:327`, passed through `StorageWiring.buildLiveUtxo:52-66`). This is
a snapshot-less node (no `--snapshot` in the launch line), so the from-genesis resume block at
`FullNodeMain.java:3432-3437` fires with `lsmResume.currentPoint()` = slot 0 and calls
`ResumeUtxoReplay.rebuild(chainDb, foldedUtxoSink, GENESIS_POINT)`
(`node-app/.../ResumeUtxoReplay.java:71-88`) → `SettledSinkReplay.rebuild`
(`node-app/.../SettledSinkReplay.java:117-177`), which walks the **entire** local ChainDb, oldest
block to tip, into the EB-fold-wrapped UTxO sub-sink — at disk speed, with no network re-follow.
σ and η are re-folded from the same local chain by their own boot replays and are not fed twice.

**Caveat — this is why the order matters.** `SettledSinkReplay` catches a per-block apply throw and
*stops at the last good point* (`SettledSinkReplay.java:161-172`). Run the wipe on an unfixed
binary and the rebuild halts silently at the first undecodable block, leaving a truncated UTxO — and
the node re-wedges at 853600 within seconds anyway.

**Do not `rm -rf db/leios`.** That is what `leios-supervisor.sh:885` does on a genesis change, and
it costs a full re-sync of 600 MB of chain plus 3 GB of EB closures. Nothing here requires it.

### 6.2 Recognising this next time (operator card)

```bash
ssh aarch64-darwin-2.lan 'tail -c 2000000 ~/bean/leios/node.log \
  | grep -a "behind wall-clock" | tail -3'
# network 0      → quiet network, nothing wrong
# network > 300  → WE are behind. Next:
ssh aarch64-darwin-2.lan 'tail -c 2000000 ~/bean/leios/node.log \
  | grep -a "sink apply FAILED" | tail -2'
# a repeating slot number = this wedge. Note the slot, and do NOT restart before the fix is deployed.
```

---

## 7. Open, separate, and deliberately not tied in: a 1,649,986-lovelace reward shortfall

At 2026-09-16T10:05:51.147Z and 10:06:04.125Z, Gate B refused two certified EBs over transaction
`638ab6b11062102e4cf1e92fa2add46fd852ad1409c28621f4a93a812a05bd03`:

```
withdrawal does not drain its reward account (IncompleteWithdrawals):
declared 5028167676 but the account holds 5026517690
```

5,028,167,676 − 5,026,517,690 = **1,649,986 lovelace**. `LEIOS GATE-B DISAGREEMENT (#1)` followed at
10:06:30.182Z.

The theory that σ-fold drops caused this is **refuted**, on two independent grounds:

1. **Wrong sign.** A dropped withdrawal leaves bean's reward balance *too high*. Bean is *low*.
2. **Wrong order.** The σ-fold census was 0 at 10:05Z — the first drop in this run is at
   19:04:35.616Z, **nine hours later**.

This is a distinct, unresolved reward-accounting divergence. It is recorded here only because it
appears in the same log, and it should be investigated on its own.

**Also unexplained, also not tied in:** vote casting stopped between 19:04:16Z and 20:04:08Z — a
60-minute gap beginning 19 seconds *before* the σ drop. It is not the quarantine: only two call
sites consult `sigmaDependentStateReady` — `ProducerWiring.java:785` (leadership) and
`FullNodeMain.java:4331` → `Mempool` (admission). Vote casting is not gated by it. The gap is
consistent with the documented recurrent overlay stall, but that was not established.

---

## 8. Corrections to the prior RCA

Every file:line citation in the prior RCA was re-opened. They are accurate; the corrections are
small, and two are worth knowing about.

| prior claim | verified |
|---|---|
| `ConwayTx.java:533` | **correct**, at HEAD and in the deployed commit |
| `SigmaFoldCensus.java:97` | correct as a pointer to `dropped.incrementAndGet()`; the method is `recordDropped` at **`:95-99`** |
| `LedgerStateTracker.sigmaDependentStateReady():572-574` | **correct** |
| `ProducerWiring.composeSigmaReadiness:775-797` | the method is **`:779-797`**; `775` is inside its Javadoc |
| `Mempool.java:1786-1791` | the guard opens at **`:1785`** |
| `ConwayBlockBody.decodeNonSegregated:361` | **correct** at HEAD `1eb641db0` and in the deployed commit. It reads `:362` in the working tree only because of the in-flight containment change |
| `MultiForkUtxoSink.diffOf:439` | **correct** |
| `EbFoldingBlockSink.applyBlock:722` | **correct** |
| `MultiPeerFollower.selectAndMaybeSwitch:4499` | **correct** at HEAD and in the deployed commit; it reads differently in the dirty working tree |
| blake2b-256 of the 383-byte body = `69c700d4…` | **reproduced independently**, full digest `69c700d45ba4a2f77dc50e53f996c2ab4fa6ea730e510322fdee4db4246bcd39`, and matched to two vote-refusal lines |
| "490+ `sink apply FAILED` retries" by 23:38Z | **wrong by an order of magnitude — 6,032** by 23:38:43Z, 6,310 by 23:44:59Z |
| the stack `ConwayBlockBody → MultiForkUtxoSink → EbFoldingBlockSink → ReorgCoordinator → MultiPeerFollower` | correct but abridged; it omits `ConwayShapedBody`, `MultiForkUtxoSink.applyForward/applyBlock`, three `CompositeBlockSink` hops, `LeiosAnnouncementBlockSink`, `AdoptionSinkCoordinator` and `ChainDbReorgExecutor.executeReport:625` |
| "every APPLY path is Conway-only" | true of the five block/tx apply paths enumerated in §2.1; state it that way rather than universally — `LedgerHandleTxApplier` and `LeiosEbValidatingGate` do use `DijkstraTx` |
| "restart is futile" | not observed (no restart was attempted); the code path supports it — labelled as inference in §6 |

Additions the prior RCA did not have: the vote-refusal cascade at 20:53/20:57Z (§2.4), the 14 peer
bans and the 19→1 consumer decay (§3), the stall-watchdog self-blinding at ~21:44:51Z (§4.3), the
45× `RBs announced` runaway (§4.4), and the end-to-end trace of what the selective wipe actually
triggers (§6.1).

---

## 9. What could not be verified

- **The hourly monitor's own output** — `canary=0`, `certified=90/468 gap=79` at 21:48Z and 23:38Z.
  No such string exists in `node.log`, in `scripts/`, or in any checked-in artifact; the monitor is
  an ad-hoc operator loop with no retained output. The *underlying mechanism* is verified:
  `UNOBTAINABLE` and `closure-gap` are both 0 across the whole log, and the node's Leios counters
  did freeze at their last good values during the wedge.
- **The operator's last manual tip check at 17:43Z, and the "~75 minutes unnoticed" figure.** Both
  are operator recollection; nothing on the node records them. What *is* measured: the wedge began
  at 21:06:45Z and was still unremediated at 00:01Z, 2 h 54 min later.
- **The wedge transaction's id.** Unrecoverable — the body dump truncates at 512 of its 618 bytes
  (`ConwayTx.java:354-355`, applied at `:326`). Its block is 39059 at slot 853600.
- **That the block at 853600 is canonical, and that every bean node wedges on it.** Inferred from
  the network tip being 9,600+ slots past it and from 6,310 identical re-fetch failures; no second
  bean node was available to confirm.
- **Whether the restart would in fact re-wedge.** Traced through the boot code (§6), never executed.
- **The completeness of the in-flight containment change** to `ConwayBlockBody.java`, and of
  `lode/plan/dijkstra-sub-transaction-fold.md`. Both were being written by other agents while this
  report was produced; neither was reviewed.
- **The 60-minute vote gap at 19:04–20:04Z.** Ruled out as a quarantine effect; otherwise open.
- **The 1,649,986-lovelace shortfall itself** (§7) — the σ-drop theory is refuted; no cause found.

---

## Appendix: reproducing the measurements

Read-only. `node.log` was 213 MB at the time of writing, not the 5 GB
`leios-darwin2-operations.md:305` claims — but keep reads bounded anyway.

```bash
N=~/bean/leios/node.log
grep -an "unknown transaction_body key" $N | head -5        # first key-23, 19:04:35.599Z
grep -an "sink apply FAILED"            $N | head -1        # the wedge, 21:06:45.642Z
grep -a  "sink apply FAILED"            $N | cut -c1-14 | uniq -c   # retries per hour
grep -a  "behind wall-clock"            $N | tail -3        # tip / network — THE discriminator
grep -ac UNOBTAINABLE $N ; grep -ac closure-gap $N          # both 0 through the whole incident
grep -a  "vote cast pool=" $N | tail -1                     # 21:15:37.356Z
tail -c 12000000 $N | grep -ac "vote cast pool="            # 0 — the watchdog's blind spot
```

The 383-byte body's digest, from the dumped hex (`python3` is not available on darwin-2; run this
on the workstation):

```python
import hashlib
print(hashlib.blake2b(bytes.fromhex(BODY_HEX), digest_size=32).hexdigest())
# 69c700d45ba4a2f77dc50e53f996c2ab4fa6ea730e510322fdee4db4246bcd39
```

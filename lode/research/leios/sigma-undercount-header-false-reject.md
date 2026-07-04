---
type: Research
title: "Leios σ under-count → HEADER_CRYPTO leadership false-reject + fork wedge (#114/#158)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Leios σ under-count → HEADER_CRYPTO leadership false-reject (#114/#158)

**Status:** **RCA proven live (2026-07-05); mitigated in production, real fix deferred.** The
leios (magic-164 [Musashi](https://www.musashi.network/), Dijkstra / pv-12) producer 100 %-orphaned
and **froze** because it **false-rejected a canonical block on the leader-stake (σ) threshold** — the
same #158 σ-under-count class as on Preview, surfacing on the leios follow path. Mitigated by the
`-Dcardano.bean.peer.leadership.off=true` kill-switch the Preview producer already runs (deployed
`d19882820`, verified re-adopting the canonical chain). The **real fix — correct the σ under-count so
leadership enforcement can stay ON — is deferred to #158 / #114**.

**One-line:** bean's stake distribution σ **under-counts** the registered Musashi SPO
`crimsonpool.com` (pool `6f33bff1…`), so `HeaderValidator.verify` asserts that pool's Praos leader
threshold `1 − (1 − f)^σ` against a **too-small σ** and rejects the pool's **valid** VRF leader value
— a canonical block. Under per-header enforce this bans every peer and wedges the follow; as a
`--producer` bean then forges its own fork and strands itself.

## Symptom

The leios producer could not follow the network **past slot 3043010** and stalled 100 %-orphaned:

- **False-rejected the canonical Dijkstra block 130853 @ slot 3043010** (issuer `crimsonpool.com`,
  pool hex `6f33bff1…`, a registered Musashi SPO **with pledge**) — **~20,280×** — each with:

  ```
  [violation] type=HEADER_CRYPTO detail=header slot 3043010 failed KES/VRF/op-cert crypto chain
  ```

  The `HEADER_CRYPTO` label is deliberately coarse (`PeerHeaderValidator` attributes any
  ocert/KES/VRF/leadership failure to the issuing pool so it is countable with the diag trace off —
  the owner directive). It does **not** by itself say *which* sub-check failed.

## Root cause — the diag trace pins it to LEADERSHIP, not crypto

Enabling `-Dcardano.bean.header.diag=true` makes `HeaderValidator.verify` name the exact failing
sub-check (see the `[hdr-diag]` lines in `HeaderValidator` steps 1–4). For slot 3043010 it printed:

```
[hdr-diag] REJECT slot 3043010 LEADERSHIP
```

i.e. the failure is **step 4, the leader-σ threshold** — **not** the VRF/η check (step 3), **not** the
KES signature (step 2), **not** the operational cert (step 1). The ocert/KES/VRF chain all **pass**:
`crimsonpool`'s header is cryptographically sound and its VRF leader value is genuinely below the
threshold **for its real stake**. bean rejects it only because it evaluates the threshold against an
**under-counted σ**:

- `HeaderValidator.verify` step 4 computes
  `leaderValue = bytesToNatural(Blake2b256("L" ‖ vrfOutput))` and asks
  `LeaderElection.isLeader(leaderValue, σ, f)` ≡ `leaderValue/2²⁵⁶ < 1 − (1 − f)^σ`.
- σ is bean's per-epoch relative stake for the issuing pool. When bean's σ pipeline under-counts the
  pool's active stake, the threshold `1 − (1 − f)^σ` is **too small**, so a leader value that clears
  the *true* threshold does **not** clear bean's, and the canonical block is rejected.

This is the **#158 σ stake-undercount class** (see [sigma-drift-saga](../consensus/sigma-drift-saga.md)
and [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md)). The threshold arithmetic
itself (`NonIntegral.taylorExpCmp` over `FixedPoint` Digits34, and `leaderValue`) is **bit-exact vs
cardano-ledger and never a cause** — every divergence is a wrong *input* σ, never wrong math.

## The fork cascade — how one false-reject strands the producer

Because bean could never follow past 3043010, running as a `--producer` it forged its **own**
continuation on top of the last block it *did* hold (slot 3043001 = canonical block 130852):

- **204 orphaned blocks** — bean 130847 → 132979, all `ORPHANED` in
  `~/bean/leios/forge-adoption-decided-leios.csv` — stranded on bean's own fork.
- `findIntersect` correctly offered the **deepest common ancestor** (slot 3043001 = canonical block
  130852), but every peer re-hit the 3043010 reject on the next header → **deadlock**.
- The follow froze **33 h stale**, so the forge loop then also refused with `net signal STALE`.
- The multi-peer intersect / fast-evict fixes (`aa25fb6c`, `dcf920bae`) **could not help** — they fix
  *which peer / which intersection* the follow uses; they do **not** touch `crypto.verify`, and every
  peer serves the same canonical 3043010 that bean rejects.

So a sub-percent σ error is not "rare and harmless": under per-header enforce it escalates to a
network-wide ban → follow wedge → producer self-fork. Same coupling as #149/#158 on Preview.

## Mitigation (deployed) — do not enforce leadership on followed headers

`-Dcardano.bean.peer.leadership.off=true` (the `PeerHeaderValidator.ENFORCE_LEADERSHIP` kill-switch,
read once at load) disables **only** the leader-σ threshold on **followed** headers — the
ocert/KES/VRF chain still runs, so forgery resistance is unchanged. It is the **same #156/#158
mitigation the Preview producer already runs** via `JAVA_TOOL_OPTIONS`; leios now runs it too
(deployed `d19882820`).

With it on, verified working:

- **0 rejects** of slot 3043010.
- bean **followed forward and re-adopted the CANONICAL chain**, reaching canonical block **132979 @
  slot 3158345 hash `2330fc9c…`** — byte-identical to KleioScan — instead of its own fork's slot
  3158330 / `c66d2d31…`.

This protects nothing while σ is wrong (the threshold only false-rejects canonical blocks on a broken
σ); it lets the producer catch up and forge on the network's real tip.

## The real fix (deferred #158 / #114)

Fix the σ **under-count** so bean's stake distribution matches the network's for `crimsonpool` and
every Musashi SPO, then leadership enforcement can be turned back ON (drop the kill-switch). The σ
pipeline defects and fixes are catalogued in [sigma-drift-saga](../consensus/sigma-drift-saga.md);
the leios net needs its own σ verification (from-genesis fold of RB-carried Dijkstra delegations),
tracked under #114 (re-enable leadership enforcement) and the #158 σ class.

## The diagnostic — `-Dcardano.bean.header.diag=true`

This flag is the tool that turned a coarse `HEADER_CRYPTO` violation into a pinned root cause. Off by
default (zero hot-path cost; read once at load). When on:

- `HeaderValidator.verify` prints `[hdr-diag] REJECT slot N {OCERT|KES-WINDOW|KES-SIG|VRF|LEADERSHIP}`
  — the exact failing sub-check, and for `LEADERSHIP` the full `σ`, `f`, `leaderValue`, `vrfOutput`
  so a marginal false-reject is localisable offline.
- `PeerHeaderValidator` prints a companion `[hdr-diag] peer-validator REJECT slot N …` with the
  `opcertOk`/`cryptoOk` split, σ, `leadershipChecked`, the snapshot phase (set/mark), header vs ledger
  epoch, the settled frontier, and η — so a false-reject that bans a peer is attributable.

Always reach for `-Dcardano.bean.header.diag=true` first when a followed canonical block is rejected:
it separates a σ/η *input* bug (LEADERSHIP / VRF) from a genuine forgery (OCERT / KES).

## Synthetic ground truth — no external oracle

The σ→leadership-verdict coupling is pinned **offline, deterministically**, with **no cardano-node
oracle** — the CLAUDE.md "synthetic ground truth" principle — by
`Regression_114_leios_sigma_undercount_leadership_false_reject` (consensus). It forges a **real** header
(valid VRF/KES/ocert) whose VRF leader value lands, **by construction**, in the band between the
under-counted and true σ thresholds, then asserts the full triple against `HeaderValidator.verify`:

- **negative (the bug):** leadership ON + **under-counted** σ → **false-reject** (the leader value does
  not clear the too-small threshold — exactly the 3043010 reject).
- **positive (mitigation):** the **same** header with leadership OFF (`checkLeadership=false`, the
  `peer.leadership.off` path) → **accepted** (VRF + KES sound).
- **positive (correct σ):** the **same** header with the **true** σ + leadership ON → **accepted**,
  proving the reject is **purely** the under-count, not crypto.

The peer-path leadership gating (settled-frontier, live vs snapshot distribution, the canonical-block
not-false-rejected-while-unsettled case) is covered separately by `PeerHeaderValidatorTest`
(node-app), including `regression149_canonicalBlockNotFalseRejectedWhileItsEpochIsUnsettled`.

## Cross-refs

- σ-undercount class + full saga: [sigma-drift-saga](../consensus/sigma-drift-saga.md),
  [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md)
- when leadership may be asserted at all (settled frontier / #149 wedge):
  [leadership-settled-frontier](../consensus/leadership-settled-frontier.md)
- σ exactness by construction: `SyntheticSigmaExactnessTest` (ledger-conway)
- code: `HeaderValidator.verify` steps 1–4 (consensus), `PeerHeaderValidator` (node-app,
  `ENFORCE_LEADERSHIP` gate + `HEADER_CRYPTO` violation), `LeaderElection.isLeader` (the threshold)
- leios follow context: [testnet-wire](testnet-wire.md), the #110 multi-peer follow of real Musashi SPOs

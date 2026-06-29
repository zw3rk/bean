---
type: Postmortem
title: "Postmortem: a Preview producer followed the Preprod chain on catch-up (incident #52)"
---

# Postmortem: a Preview producer followed the Preprod chain on catch-up (incident #52)

- **Date:** 2026-06-28 (detected + contained), fix deployed + verified 2026-06-29
- **Severity:** High (a producer silently switched networks; no funds at risk — Preview/Preprod are test networks, and the foreign chain was never *forged on*, only *followed*)
- **Status:** Fixed. Two genesis-anchor gates landed (`576b064d7` failing test → `4e27bbfc7` fix); deployed on bundle `55583fa5c` and proven live on Preview (no jump). A latent catch-up OOM uncovered during the fix-deploy was also integrated (`#174`).
- **Components:** `node-app` — `MultiPeerFollower` (the multi-peer fork-choice / chain-adopt path), surfaced on the darwin-2 Preview producer

## Summary

The darwin-2 **Preview** producer (network magic 2), restarted onto a metrics build and
left to **catch up from a snapshot**, adopted the **Preprod** chain partway through the
catch-up: it walked its Preview history normally (e.g. block 4 420 394 / slot 115 894 782),
then at run #3865 **adopted block 4 872 360 / slot 126 915 309** — a Preprod block (Preprod
was at epoch 293, slot ~126.9M; Preview was at epoch ~1341, block ~4.42M / slot ~115.9M).
A Preview node ended up following a Preprod chain ~11M slots ahead of where Preview actually was.

The bug was **not** in network-magic handshaking — magic *was* enforced, and enforce-mode
validation *was* on. It was a missing **genesis-descent (provenance) check on the chain-adopt
path**: longest-chain fork choice will follow any sufficiently long header chain a connected
peer serves, and nothing asserted that the chain we adopt actually **descends from our own
genesis**. Cross-testnet **pool-key reuse** (the same operator keys are registered on both
Preview and Preprod) means the Praos per-header crypto checks pass against the foreign chain
too, so the only thing that *should* have rejected it — "this isn't my network's history" —
was never asked.

## Impact

- The Preview producer stopped tracking Preview and began following Preprod, so it could not
  usefully forge on Preview while wedged. It never *forged* a block on the foreign chain
  (it was caught mid-catch-up, below any leader slot), so no cross-network block was produced.
- Every restart re-triggered it (catch-up re-runs the vulnerable path), so the Preview
  producer was effectively **un-restartable** until fixed.
- **Preprod was never affected.** The Preprod producer (a separate process, separate port)
  ran untouched throughout detection, reproduction, and the fix.

## Timeline (UTC, 2026-06-28 → 06-29)

1. **Deploy of the metrics/enforce build (`3f9639f72`) to Preview.** On catch-up the node
   adopted Preview normally for thousands of runs, then **run #3865** adopted
   `block 4872360 @ slot 126915309` via peer `85.235.64.182:6000` — a Preprod block.
2. **Reproduced on the prior stable bundle (`ea3657c6c`)** — run #3893 adopted
   `block 4872388 @ slot 126916058` via `preprod-node.play.dev.cardano.org:3001` (an explicit
   Preprod bootstrap relay that had been gossiped into the peer set). So it was **not**
   `3f9639f72`-specific.
3. **Reproduced with `--peers preview-node…:3001` only (no `--ledger-peers`)** — run #3913
   adopted `block 4872408 @ slot 126916548` via `3.248.56.78:3001`. With only a Preview seed
   peer, **peer-sharing/gossip still discovered Preprod relays** and fork choice took their
   longer chain. So it was **not** a ledger-peers artifact either.
4. **Contained:** the Preview producer was cleanly stopped; `db/preview` moved aside. Preprod
   left running. Root-caused as #52.
5. **Fixed + redeployed (2026-06-29)** on bundle `55583fa5c`: the producer caught up from a
   fresh near-tip snapshot to the **live Preview tip** (`block 4424825 @ slot 116040144`,
   `behind wall-clock 1s`) and is following Preview — `max_slot_seen` stayed at ~116.04M over
   the verification window, **never 126.9M**.

In all three reproductions the boot banner showed `phase-1 block validation: ENFORCE mode`
and `header … enforce is DEFAULT-ON` — i.e. enforce mode did **not** prevent the foreign
*adopt*. Enforce rejects headers/blocks that fail validation; a Preprod header with reused
operator keys *passes* validation, so there was nothing to reject.

## Root cause

`MultiPeerFollower` curates a set of peers, builds a candidate header fragment per peer, and
runs longest-chain fork choice across them. When a peer first connects, the follower:

1. asks the peer for an intersection against a set of points **we offer** (`findIntersect`),
2. seeds a fresh per-peer validator and **fast-forwards it through our settled headers up to
   that intersection anchor** so its nonce/opcert state is correct, then
3. extends + validates the candidate suffix and lets fork choice adopt the longest valid chain.

The defect was in steps 1–2: **we trusted the peer's `findIntersect` reply without checking
that the returned intersection was actually one of the points we offered**, and the bootstrap
fast-forward seeded a validator at *any* anchor — including one **not on our chain at all**.
A Preprod peer returns an intersection on the *Preprod* chain; bean seeded a validator there
and then happily adopted the long Preprod suffix as "the longest valid chain". No step ever
asserted **"does this chain descend from my genesis?"**

Why each existing defense was silent:

- **Network magic** is checked at the *handshake* (and is enforced on outbound — a wrong-magic
  peer is refused). But the Preprod relays speak magic 2 on Preview? No — they were reached as
  Preprod peers; the issue is that **once any peer is connected and serving a longer header
  chain, fork choice will follow it** regardless of which network's history it is. Magic gates
  *who we talk to*, not *which chain we adopt*.
- **Praos header crypto** (KES/VRF/opcert) validates each header against the pool's keys. Because
  the **same operator keys are registered on both Preview and Preprod**, the Preprod headers
  validate cleanly. Crypto can't distinguish networks when keys are shared.
- **Longest-chain fork choice** is doing exactly what it's told: the Preprod chain (slot 126.9M)
  is "longer" than Preview (slot 115.9M), so absent a provenance gate it wins.

The single missing invariant: **bean must only adopt a chain that intersects its own chain at a
point bean actually offered** (i.e. that descends from bean's genesis).

## The fix

Two fail-loud genesis-anchor gates in `MultiPeerFollower`, with the offending peer **banned**
(no reconnect), grounded by a failing test first (`576b064d7`) then the fix (`4e27bbfc7`):

- **Gate 1 — intersection membership** (`openFragment`, `MultiPeerFollower.java:976`): the
  intersection a peer returns from `findIntersect` **must be one of the points we offered**. If
  not, the peer is serving a chain that does not descend from ours → ban + reject the fragment
  (`[multipeer] peer … BANNED — foreign/non-descending chain`).
- **Gate 2 — anchor on our chain** (`fastForwardToAnchor`, `MultiPeerFollower.java:1027`): the
  fast-forward now returns a boolean. A non-empty, non-fallback anchor that is **absent from our
  chain store** is fail-loud (`false`) → the caller bans the peer rather than seeding a validator
  against a chain we don't have (`[multipeer] peer … BANNED — intersection … not on our chain`).

Regression coverage lives in `MultiPeerFollowerTest` (a peer offering a foreign-genesis chain is
rejected on bootstrap). The gate is **always on** — not flag-gated — so it protects monitor and
enforce mode alike.

### A latent catch-up OOM, uncovered and integrated during the fix-deploy

While preparing the fixed bundle we found that the `#174` catch-up-OOM fix
(`f451b8a36`, "stream settled headers in `fastForwardToAnchor`") had been **deployed to darwin-2
as a bundle but never integrated to master**. Master — and therefore the #52 work built on top of
it — still did the eager `ArrayList<BlockHeader>` whole-chain walk **per peer connect**, which
exhausts the heap on a far-behind catch-up with many concurrent connects (a heap dump had shown
~7 `ArrayList<BlockHeader>` retaining 2.6M+ headers). A "fixed" bundle that OOMs on the next
restart is not fixed. We cherry-picked it (and its RCA/tooling companion `8590b8cc8`) onto master,
**merged the lazy `trustedHeaderStream` with the #52 boolean gates** in `fastForwardToAnchor`, and
verified `Regression_174`. The redeploy also re-snapshotted Preview to a near-tip point, which makes
the per-connect walk a near no-op at start — belt and suspenders. See
[catchup-oom-rca.md](../research/performance/catchup-oom-rca.md).

## Verification

Deployed bundle `55583fa5c` (master: #52 gate + #174 lazy stream + #53 violation log + #46 metrics)
to the Preview producer only, from a fresh Mithril snapshot at slot 116 022 269 (~16.7k slots behind),
with `--ledger-peers 20` **kept** (peer-sharing is not the bug) and enforce **on**. The producer
caught up to the live Preview tip and followed it — `block 4424825 @ slot 116040144`,
`behind wall-clock 1s`, `heap_used 1.5G` (no OOM), all 20 pools forging, PV auto-detected 11.67.
Over the verification window `max_slot_seen` never exceeded ~116.04M (no jump to 126.9M) and the
gate's ban counter was 0 (no foreign peer was encountered to reject — the gate is armed, not yet
exercised live).

## Action items

- [x] Genesis-anchor gates + ban on the adopt path (`4e27bbfc7`), regression test (`576b064d7`).
- [x] Integrate the orphaned `#174` lazy-stream catch-up-OOM fix to master (task #57).
- [x] Structured protocol-violation logging with peer identity (#53) — foreign-chain rejects now
      surface as `[violation]` events, so a future occurrence (or an adversary probing it) is recorded.
- [ ] **Deployed-but-unintegrated-bundle hazard:** `f451b8a36` was live on the box but absent from
      master for days. Add a deploy-time guard that the bundle's git sha is an ancestor of `master`
      (or warns loudly otherwise), so a fix can't silently live only on a host.
- [ ] Consider asserting the **genesis hash** explicitly at follow start (belt to the
      intersection-membership suspenders), and surfacing a one-line "following network=<magic>
      genesis=<hash>" provenance banner.
- [ ] #50 (PeerSelectionGovernor) is outbound-hygiene, not this fix; tracked separately.

## Lessons

1. **Magic gates who you talk to; it does not gate which chain you adopt.** Network identity must
   be re-asserted on the *adopt* path (genesis descent), not only at the handshake.
2. **Shared keys defeat crypto-based network separation.** With operator keys reused across
   testnets, Praos header validation cannot tell Preview from Preprod — provenance must be checked
   structurally (does this chain descend from my genesis?), not cryptographically.
3. **Longest-chain fork choice is unconditionally obedient.** Any guard you rely on must run
   *before* fork choice gets to compare lengths.
4. **A fix that only ever shipped as a bundle is not a fix.** Integrate to master, or it rots —
   and worse, later work (here, #52) is built on the un-fixed code.
5. **Reproduce across configs before concluding the cause.** Re-running on the prior bundle and
   with peer-sharing disabled ruled out "it's the new build" and "it's ledger-peers", and pointed
   straight at the adopt path.

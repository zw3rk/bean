---
type: Report
title: "magic-164 certified a phase-1-invalid transaction — bean's Gate-B DISAGREEMENT is correct"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# LEIOS Gate-B DISAGREEMENT — bean vs. the magic-164 quorum (2026-08-28)

Investigation of the standing DISAGREEMENT on the live producer
(`aarch64-darwin-2.lan`, PID 66899, bundle `cardano-bean-7ac270382`):
certified EB `c8f3cbb3169f` (announce slot 1850602) carries tx
`beba64bbec6daeab97b7c6bad00b3cdf8ca1e95688e24b95176646b2cde87caf`, which bean
rejects with `missing required vkey witness(es) 318277a2…`.

## VERDICT

**bean is RIGHT. The network certified — and adopted on-chain — a transaction
that is phase-1-invalid under the ledger's own UTXOW rules
(`MissingVKeyWitnessesUTXOW`).** This is not a bean false reject and not a
Conway-vs-Dijkstra rule gap. The magic-164 prototype certifies Endorser Blocks
on *availability only*: voters vote once the closure is downloaded, and CertRB
apply folds the closure with `ValidateNone`. A defective load-generator ("bank"
chain) transaction missing its required witness therefore sailed through a
3/4-weight quorum and landed on-chain.

Two of the three post-rebuild DISAGREEMENTs (slots 1798479 and 1850679) are
this exact defect, on two consecutive steps of the same tx chain. The first
(slot 1128543, `IncompleteWithdrawals`) is a **different class and remains
undetermined** (plausibly a bean reward-balance divergence of 13,922,077
lovelace on one account — see §5).

## 1. Where the message comes from, and what bean requires

- Message site: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1628`
  (`requireWitnesses`). Required-key sources: (a) payment credential of every
  key-locked *spent input* resolved through the UTxO view, (b)
  `tx.requiredSigners()` (body key 14), (c) `tx.requiredKeyWitnesses()`
  (cert/withdrawal/pool-owner credentials collected at decode).
- Dijkstra path: `ledger-dijkstra/.../DijkstraLedgerValidator.java` *reuses*
  the Conway validator byte-for-byte for UTXOW; Dijkstra guards/sub-txs only
  ADD obligations. Gate B decodes with `DijkstraTx.decodeTransaction` and
  validates via `LedgerHandleTxApplier` against the live handle
  (`node-app/.../leios/LeiosEbValidatingGate.java:computeVerdict/foldClosure`).
- The flagged tx has only body keys 0/1/2 (inputs, outputs, fee) — so the only
  possible source of the requirement is the spent input's payment credential,
  i.e. bean's resolved UTxO entry for `9e804701…#1`.

## 2. The transaction (extracted from the node's own certified-EB store)

Source: `~/bean/leios/db/leios/eb-txs/eb-txs.dat` on darwin-2 (the sidecar
holding exactly the closures bean folded), record `(slot 1850602, EB
c8f3cbb3169fa6fd98dfbaf2ae6c1652d1d01ba2d3c4bf4b2e6ffdfb2ce27480)`, 2013 txs.
Flagged tx = closure index 0, 265 bytes, body blake2b-256 =
`beba64bb…` (verified).

```
body:
  inputs:   [ 9e80470113a19ce3ade08fee6d949ad6dacb5155744e76d71c1ba486c1256310 # 1 ]
  outputs:  #0  base 00|ea47f1e3…|6bc0a694…   1_000_000_000
            #1  enterprise 60|318277a2…       28_717_892_717_017_240
  fee:      250_000                            (value conservation: exact)
witnesses:  ONE vkey witness:
            vkey  c6f8c10edf70…debeebb1  → blake2b-224 = ea47f1e3…  (NOT 318277a2…)
            sig   30fb5c74…               VALID Ed25519 over the txid (verified
                                          with an independent RFC-8032 implementation)
```

## 3. The spent output's lock — the decisive fact

Parent tx `9e80470113a19ce3ade08fee6d949ad6dacb5155744e76d71c1ba486c1256310`
was located in the same store: EB `fb2ba66ee36d…` (announce slot 1798460),
closure index 0 — itself CERTIFIED (CertRB `5cca1806fb8c`, slot 1798479).
Its output **#1 is enterprise address `60|318277a23738a860d7b8f727b113236b2cd11cc413a5db0938241a27`**
— key-locked by exactly the credential bean names. The parent also carries
only the single `ea47f1e3` witness (it spends `b4e18a7e…#1` the same way),
which is disagreement #2.

Independent cross-check (network's own view): KleioScan
`GET /api/musashi/txs/beba64bb…` → on-chain, block 82961 = `704e395b723a…`
(the certifying RB from the DISAGREEMENT line), block_index 0,
input address `addr_test1vqccyaazxuu2scxhhrmj0vgnyd4je5gucsf6tkcf8qjp5fcl2gfqh`,
which bech32-decodes to `60318277a2…` — byte-identical to bean's view of the
lock. The network agrees on the lock and accepted the spend anyway.

The network's tooling *possesses* the key: vkey `6b09a7b27f78…60c739c3`
(blake2b-224 = `318277a2…`) signs other on-chain txs (`0d15959d…`,
`75812b5c…`, pool-reg `bc11b891…` for `leiosred2-bp-b-1.play.dev.cardano.org`).
The two flagged txs simply omit that witness — a generator defect (the
"bank"/funding chain of the tx-firehose flood; steps are rare, ~1 per several
hours, which is why bean disagrees only occasionally and not on every EB).

## 4. Why the network certified an invalid tx (upstream mechanism, pinned)

> **Provenance check, 2026-08-29.** The local `ouroboros-consensus-leios` checkout is
> `6dc84b8` (2026-08-09) in detached HEAD, and is **NOT an ancestor** of
> `origin/leios-prototype` (tip `6a9999d`, 2026-08-28) — that lineage diverged or was
> force-pushed, and one commit since (`63a1969`) touches a cited file. Both claims below
> were therefore re-verified against the CURRENT remote tip and are unchanged there;
> `Forker.hs` today is even more explicit ("without validation … so we trust it here").
> The mechanism spans both revisions, hence the window these disagreements fall in.
> **Still not established:** which revision the magic-164 nodes actually run.

- Voting: upstream votes once the closure is *acquired* — `AcquiredEbTxs` →
  pending → vote when tip == announcing RB, in window
  (`LeiosVoting.hs:139` in the local `ouroboros-consensus-leios` checkout;
  same in the live pin per `lode/research/leios/respin-wire-2026-07.md`).
  **No phase-1 validation in the vote path.**
- Apply: CertRB folds the closure with `ValidateNone` — the code comment says
  "txs were validated upstream when inserted into the LeiosDb"
  (`Forker.hs:~569-580`) — an assumption the generator's injection path
  evidently violates.
- So the only phase-1 gate in the entire upstream pipeline is mempool
  admission on whatever node first accepted the tx; these txs bypassed or
  predated it. Every honest node then certified availability, not validity.

## 5. The three post-rebuild DISAGREEMENTs (banners since offset 5718511694)

| # | cert RB (slot) | EB | tx | reason | verdict |
|---|---|---|---|---|---|
| 1 | cd59d107c9f7 (1128543) | 2f71f279d96c | 0d15959d… | IncompleteWithdrawals: declared 7,427,210,964 vs bean 7,413,288,887 | **undetermined** — different class |
| 2 | 5cca1806fb8c (1798479) | fb2ba66ee36d | 9e804701… | missing vkey witness 318277a2 | network certified invalid tx (proved) |
| 3 | 704e395b723a (1850679) | c8f3cbb3169f | beba64bb… | missing vkey witness 318277a2 | network certified invalid tx (proved) |

#2 and #3 are consecutive steps of one chain — ONE root cause.
#1: tx `0d15959d` (on-chain, KleioScan block 52037) withdraws the reward
account `e0|0eb262a3…` and unregs+re-regs it in one tx. bean's balance was
13,922,077 lovelace (0.19%) below the declared amount. Note a sibling
withdrawal in EB `328ef70a` (account `11c325d7…`, 4,267,038,515) passed bean
*exactly*, so bean's reward tracking is not systematically off. Because the
network provably does not validate EB txs, "generator declared a stale number"
and "bean under-credits that one account" are both still live.
**Smallest measurement:** query the reward balance of
`stake_test1uq8tyc4rl2a3ntaf8pcee67w7qw84ceh37te5w36xp2n6dgyaxy0w` around slot
1128543 from a stock leios-prototype node (LSQ) or upstream db-sync history.

## 6. Blast radius

- **Mode:** MONITOR, confirmed on the live process
  (`-Dcardano.bean.leios.eb.enforce=false`) and by the banner's monitor-route
  text. The closure **was folded** on the certificate's authority
  (`EbFoldingBlockSink.foldOnCertificate` → `applyCertifiedBlock` +
  `reuse.markFolded`), so bean's UTxO/CertState/σ **converge with the
  network**. Chain following is unaffected.
- **Voting:** `LeiosEbValidatingGate` is wired ONLY into the fold sinks
  (grep: referenced from `EbFoldingBlockSink`, `FullNodeMain`,
  `LedgerHandleTxApplier`, `LeiosParkFallbackTracker` — nothing in the vote
  path). Vote decisions gate on availability/timing/seat, mirroring upstream.
  `vote-skips no-closure=2` = closures not downloaded in-window; unrelated.
- **Certify:** the embed decision (`LeiosProducerService` ~2489-2553) gates on
  closure-gap / parent-not-announcer / gap>10 / closure-held / cert-ready /
  committee-epoch — never on Gate B. `certs ready=0, decisions=2, embeds=0,
  last-skip=no-cert-ready` means no quorum certificate had assembled for
  bean's own announcements at its 2 opportunities. **The disagreement is NOT
  why; it is monitor-only end to end.**
- **The one real operational consequence:** do **NOT** flip
  `cardano.bean.leios.eb.enforce` on magic-164. The network certifies
  phase-1-invalid txs by design (prototype), so ENFORCE would park bean on
  CertRBs the rest of the network accepts — reconnect churn until the
  park→fallback guard concedes, on every future generator hiccup.

## 7. Actions

1. **No bean fix.** bean's phase-1 verdict and the certificate-wins routing
   both behaved exactly as designed (the soak signal did its job).
2. **Report upstream** (ouroboros-leios / tx-firehose + certification
   pipeline): magic-164 chain contains certified txs missing required vkey
   witnesses — `beba64bb…` (block 82961) and `9e804701…`; the
   "validated when inserted into the LeiosDb" assumption (Forker.hs) is
   violated by the generator's bank chain, and votes attest availability only.
3. Optional cosmetic: the banner's "a bean bug or a hostile net" should name
   the third possibility — a prototype network that does not validate EB txs.
4. For disagreement #1: run the reward-balance measurement in §5 before
   claiming either side.

## Provenance / method

- Store scan: perl walkers over `eb-txs.dat` (2.05 GB, EBT2 records,
  big-endian), read-only; scripts staged at `/tmp/*-claude.pl` on darwin-2 and
  removed afterwards. Log reads bounded (`tail -c` from offset 5718511694).
- Local artifacts (this scratchpad): `eb-c8f3cbb3169f.txt` (full closure dump),
  `tx-beba64bb.txt`, `pat2-txs.txt` (all six 318277a2-paying txs incl. the
  parent), `cbordiag.py`, `findtx.py`, `hashall.py`, `ed25519verify.py`.
- Hashes: txid = blake2b-256 over the body bytes (verified for beba64bb and
  9e804701); keyhash = blake2b-224 over the vkey (verified ea47f1e3, 318277a2,
  0eb262a3, 11c325d7).

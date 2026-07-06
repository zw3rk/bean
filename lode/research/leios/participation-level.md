---
type: Research
title: "Leios participation level — bean forges RBs (nil-cert), not EBs or certificates (#159)"
date: 2026-07-06
---

# Leios participation level — bean forges RBs, not EBs or certificates

- **Status:** research (source-verified against the live magic-164 forge path).
- **Date:** 2026-07-06
- **Answers:** the owner's "for leios we never create EBs, only cert blocks?" (#159).

## The one-line answer — the framing is *inverted*

On the live **Musashi** net (magic-164, pv-12 Dijkstra; [testnet-wire.md](testnet-wire.md)) bean forges
**Ranking Blocks (RBs)** — the ordinary Praos-style chain blocks that *rank* and extend the chain — as
an SPO, and **every one of them carries a `nil` Leios certificate** (no EB certified). bean does **not**
create **Endorser Blocks (EBs)** and does **not** produce real **certificates** today.

So "we never create EBs, **only cert blocks**" is backwards on the second half:

- ✅ correct: bean never creates EBs.
- ❌ inverted: bean forges **empty / nil-cert RBs**, *not* cert blocks. A **cert-carrying RB** (a
  "CertRB" — one that references a certified EB via an aggregated-vote certificate) is exactly the
  thing bean does **not** produce yet. bean's RBs are the opposite: the certificate slot is `nil`.

## The three Linear-Leios artifacts, and which ones bean produces

Per CIP-0164 ([cip-0164.md](cip-0164.md) §2–§3) a Linear-Leios block cycle has three artifacts:

| Artifact | What it is | Who votes / certifies | bean produces it live? |
|---|---|---|---|
| **Ranking Block (RB)** | a normal Praos block + Leios header fields + a `leios_cert` slot that is *optionally* a certificate for an earlier EB | selected by ordinary Praos fork-choice | **YES** — arm-8 Dijkstra RB, `leios_cert = nil` |
| **Endorser Block (EB)** | a batch of `tx_hash → tx_size` references, forged separately and offered off-chain | committee-voted, then certified | **NO** (`--leios-produce` off) |
| **Certificate** | a BLS aggregate over a quorum of committee votes that *certifies one EB*; embedded in a later RB to anchor that EB's txs | produced by aggregating votes | **NO** — every bean RB's `leios_cert` is `nil` |

A cert-less RB is not a degenerate case — CIP-0164 keeps the Praos RB chain unchanged and makes EB
inclusion **opportunistic**, so "an RB that announces an EB but carries no certificate is a plain
transactions RB." KleioScan over a 2,000-block Musashi window reports **~14.9% cert blocks** ⇒ **~85% of
the canonical chain is cert-less** ([../../plan/leios-full-node-roadmap.md](../../plan/leios-full-node-roadmap.md)
§2). bean forges only into that cert-less 85%.

## What bean actually forges (the RB path, source-anchored)

- **Era-correct arm-8 RB.** `ForgeLoop.forgeSlot` takes its `forgeDijkstra` branch when the enacted
  protocol major resolves to Dijkstra (`Era.forProtocolMajor(12) == DIJKSTRA`), and assembles the
  Dijkstra `[8, [praos_header, 4 Conway body segments, leios_cert, peras_cert]]` union arm
  (`consensus/.../ForgeLoop.java`; `consensus/.../leios/DijkstraBlock.java`). Live since the pv-12 flip
  (`eb2fbe0bd`, bundle `cardano-bean-00e17ec4b`).
- **`leios_cert = nil` (0xf6), canonical (#158).** With no EB to certify, the `leios_cert` segment is
  `DijkstraBlock.absentLeiosCertSegment()` = CBOR `nil` (`0xf6`) — the `dijkstra.cddl`
  `leios_certificate/ nil` absent arm, the form every real magic-164 SPO emits and KleioScan reads as
  `has_leios_cert=false`. Before #158 bean emitted the empty array `[]` (`0x80`), which explorers
  mis-flagged as a *present* cert; #158 (`04d9aa749`) makes the nil canonical
  (regression `Regression_158_leios_nil_cert`; [testnet-wire.md](testnet-wire.md) "On-chain Ranking
  Block"). `peras_cert` is likewise `nil` on every bean RB.
- **`peras_cert = nil`** too — bean does not produce Peras certificates either.

## What bean does NOT do live — and why it's *code-ready but off*, not missing

The distinction that resolves the owner's question is **capability-in-code (off / gated)** vs
**live behavior (RB-only, nil-cert)**:

- **EB production is OFF.** `LeiosProducerService` (EB forge from the mempool, announce + serve over the
  demo LeiosNotify/LeiosFetch mux 18/19) exists and is IT-proven, but the live producer runs **without
  `--leios-produce`**, so no EB is ever forged on-chain. This is the later Leios full-node endgame,
  tracked as **#115** ([../../plan/leios-full-node-roadmap.md](../../plan/leios-full-node-roadmap.md) §3
  Phase D).
- **Certificate aggregation is OFF.** The CIP Fait-Accompli committee/vote/cert machinery
  (`LeiosCommittee`, `FaEbCertifier`, `EbCertVerifier`, `BlsVote.genCertFa/verifyCertFa`) is
  implemented and unit-proven but not enabled — it is interop-blocked (the prototype cert is
  `trustNoVerify`, everyone-votes, cold-key-derived vote key) and freeze-gated, not code-blocked.
- Following (RB chain + EB bodies + EB txs), relaying the Leios layer, and casting/diffusing votes are
  all **bean code** already, but again separate from *producing* EBs/certs. See the four-level taxonomy
  in [../../plan/leios-participation.md](../../plan/leios-participation.md).

Mapping bean's **live** standing onto that taxonomy (which is capability-based, not live-based): bean
does Level 1 (relay, code) and Level 2 vote-*casting* (code, membership-gated), and on the live net it
runs the **RB-forge half of Level 3 only** — the EB + certificate half of Level 3 is **off (#115)**. In
plain terms bean is a **nil-cert RB-producing SPO**: the entry rung of block production, **not** a full
Linear-Leios producer. Do not read the Level-3 "EB forge DONE (bean code)" capability rows as "bean
forges EBs live" — they mean the code exists and is gated.

## Sources

- Code: `consensus/.../ForgeLoop.java` (`forgeDijkstra` branch),
  `consensus/.../leios/DijkstraBlock.java` (`absentLeiosCertSegment()` = `nil`, `strictMaybe`),
  `node-app/.../leios/LeiosProducerService.java` (EB producer, off),
  `consensus/.../leios/FaEbCertifier.java` + `EbCertVerifier` (cert path, off).
- Tests: `Regression_158_leios_nil_cert`, `DijkstraBlockTest`, `LeiosEbCertProducerGateTest`.
- Docs: [testnet-wire.md](testnet-wire.md) ("On-chain Ranking Block", #158 correction),
  [cip-0164.md](cip-0164.md) (§2–§3 RB/EB/cert), [../../plan/leios-participation.md](../../plan/leios-participation.md)
  (the four participation levels), [../../plan/leios-full-node-roadmap.md](../../plan/leios-full-node-roadmap.md)
  (#115 EB-production endgame; the cert-less 85% figure).
</content>
</invoke>

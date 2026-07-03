---
type: ADR
title: "ADR-0035: Ouroboros Leios (Linear, CIP-0164) architecture"
---

# ADR-0035: Ouroboros Leios (Linear, CIP-0164) architecture

- **Status:** Proposed — **M9.0 (foundation) starting**; M9.1+ (wire/ledger
  codecs) deferred until the Leios + Dijkstra CDDL freezes. Implementation plan
  [../plan/leios-implementation.md](../plan/leios-implementation.md); spec digest
  [../research/leios/cip-0164.md](../research/leios/cip-0164.md).
- **Date:** 2026-06-17
- **Related:** [ADR-0012](0012-era-agnostic-architecture.md) (era-agnostic
  foundation — Leios rides the Dijkstra era); [ADR-0008](0008-confine-native-access.md)
  (confine native access — the BLS scheme rides the existing `crypto-ffi-sodium`
  native leaf, which already hosts the blst-backed `Bls12381`);
  [ADR-0009](0009-extract-consensus-module.md) (consensus separation — the model for
  the `leios` sub-packages). Spec grounded upstream: CIP-0164
  (`cardano-foundation/CIPs`, merged 2026-01, **byte details pre-freeze**).

## Context

**Linear Leios (CIP-0164)** is the Dijkstra era's headline throughput feature
(protocol major 12, community-estimated Q1–Q2 2027). It is an *overlay* on Praos:
a VRF-elected block producer forges a normal **Ranking Block (RB)** plus a
secondary **Endorser Block (EB)** that references additional transactions; an
epoch-fixed **committee** BLS-votes on the EB, and a later RB embeds the resulting
**certificate** to anchor the EB's transactions. Praos security is preserved (the
RB chain is unchanged; EB inclusion is opportunistic).

Leios cuts across four of bean's layers — **network** (four new pull-based N2N
mini-protocols), **crypto** (BLS12-381 aggregate signatures + certificates),
**consensus** (committee selection, vote/cert verification, EB forging), and
**ledger** (a dual RB/EB state, an enlarged mempool). Two facts force decisions:

1. **bean has the BLS12-381 *primitives* but no BLS *signature scheme*.**
   `crypto-ffi-sodium/Bls12381.java` is blst-backed (it replaced an earlier
   hand-rolled pure-Java tower-field — see the rule-10 entry in CLAUDE.md) and
   exposes the Plutus builtins: G1/G2 add/neg/scalar-mul/MSM, compress/uncompress
   with subgroup checks, **hash-to-curve with a DST**, and the optimal-ate pairing
   (`millerLoop`/`finalVerify`). What it does *not* expose is a signature scheme —
   `sign`/`verify`/`aggregate`/`fast-aggregate-verify`/proof-of-possession — which
   Leios voting needs. Rule 10 forbids rolling our own *primitive*, but composing a
   signature scheme **over** these vetted blst primitives is exactly the sanctioned
   pattern (KES over Ed25519, Schnorr over BC EC).
2. **The byte formats are pre-freeze.** CIP-0164's CDDL, the four mini-protocols'
   mux IDs, the BLS ciphersuite/DST/PoP, and the voting-key registration are not
   final; the Dijkstra block-body composition (Leios `eb_certificate` + Peras
   `peras_certificate` + CIP-176) — and thus the block-body-hash preimage — is the
   single highest-risk detail.

## Decision

1. **Module shape — split along existing seams, not a monolith** (mirrors how
   `consensus` was extracted, ADR-0009):
   - **`crypto-ffi-sodium` (no new module)** — a `BlsVote` class composes the Leios
     BLS *scheme* (sign / verify / aggregate / fast-aggregate-verify /
     proof-of-possession) **over** the existing blst-backed `Bls12381` primitives,
     exactly as `Sum6Kes` composes over Ed25519 and `SchnorrBip340` over BC EC. blst
     is already a dependency here and native access is already **confined** to this
     leaf (ADR-0008) — so Leios adds **no new native module and no flake change**, a
     simplification over the originally-planned `crypto-ffi-blst` leaf.
   - **`network-protocols/leios/`** — the wire value types (`EndorserBlock`,
     `LeiosVote`, `LeiosCertificate`, the RB-header extension) + their CBOR codecs +
     the four mini-protocol state machines, alongside the other mini-protocols.
   - **`consensus/leios/`** — the Fait-Accompli `LeiosCommittee`, the cert/quorum
     verifier, and the EB/vote/cert forge orchestration (consensus already owns
     forge/verify and can read the stake distribution).
   - **the era ledger module** (`ledger-dijkstra`, sharing `ledger-conway`) — EB
     application, the dual RB/EB ledger state, the reuse-set, mempool sizing.
2. **Certificate verification is consensus-relevant.** An RB whose `eb_certificate`
   fails BLS-verify / committee-membership / quorum (τ) / EB-hash binding is
   **invalid** and rejected (fail-loud), exactly like a bad KES/VRF header. So the
   read/follow path (M9.1) carries cert verification + committee selection, and most
   correctness value lands before any SPO feature.
3. **Staged, owner-gated rollout** (plan §5): **M9.0** foundation (freeze-independent
   crypto + value types) now; **M9.1** follow → **M9.2** validate (the relay/wallet
   role); **M9.3** vote → **M9.4** produce, **owner-gated** like M3.x/M4.5; **M9.5**
   hardening. **No Leios byte codec is committed against a moving CDDL** — gate M9.1+
   on the freeze, re-pin to an upstream commit at build, golden-test positive +
   negative (rules 4/8), with the block-body-hash as its own pinned-vector task.

## Consequences

- **+** bean gains the full Leios role (follow → validate → vote → produce) without a
  rewrite; each new surface sits in the module that already owns its concern; the BLS
  primitive (blst) is reused — the scheme is the only new crypto, shared with any future
  Mithril signer.
- **+** M9.0 (BLS scheme over existing blst, committee, quorum, value types) is decoupled
  from the spec freeze, so safe progress starts immediately — and needs no new module or
  nix change.
- **−** New sub-packages across `crypto-ffi-sodium`/`network-protocols`/`consensus`/
  `ledger` are real surface area; the BLS scheme, the four mini-protocols, the dual
  ledger state, and the block-body hash are each non-trivial and must be golden-tested
  against upstream before byte formats are claimed correct.
- **−** Pre-freeze: the wire/ledger codecs must be (re-)pinned at implementation time,
  not now; provisional codecs written for M9.0 carry round-trip tests only (encode∘
  decode = id) until upstream golden vectors exist.

Does **not** cover full (decoupled-IB) Leios, SNARK/DAS scaling, or CIP-118 grouping —
those remain future work (digest §12). Linear Leios only.

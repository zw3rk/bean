---
type: ADR
title: "ADR-0013: Genesis sync vs hardening snapshot-bootstrap trust"
---

# ADR-0013: Genesis sync vs hardening snapshot-bootstrap trust

- **Status:** **Superseded by [ADR-0018](0018-genesis-sync-full-historical-validation.md)**
  — the owner pulled the "maximally-trustless reference verifier" trigger this ADR
  named (2026-06-17), so full genesis sync is now pursued. Originally Accepted —
  decision-framing ADR; its recommended **track 1** (in-node snapshot verification)
  **shipped and remains in force** — it hardens the fast "turbodaedalus" path that
  ADR-0018 keeps as the default (see Update)
- **Date:** 2026-06-15

> **Update (2026-06-16).** Track 1 — the in-node Mithril snapshot *verification* this
> ADR recommends — is **implemented** (`node-app/.../mithril/` +
> `MithrilSnapshotVerification`, wired into `FullNodeMain`: STM aggregate-BLS, the
> certificate chain to the pinned genesis vkey, the AVK Merkle tree, the ancillary
> Ed25519, and the cardano-database Merkle-root content binding). The in-node
> *download* followed in [ADR-0014](0014-in-node-mithril-download.md). Genesis sync
> (the trustless cold-start) remains **not** pursued, per this ADR.
- **Related:** [ADR-0004](0004-conway-snapshot-bootstrap.md) (the bootstrap
  decision this revisits), [ADR-0011](0011-bean-index-component.md) (where the
  "full history" angle lives), [ADR-0012](0012-era-agnostic-architecture.md)
  (the era model genesis-sync would extend),
  [../research/genesis-sync/README.md](../research/genesis-sync/README.md)
  (the four-pass research digest), [../research/mithril/](../research/mithril/),
  [../research/reference-nodes/amaru-rust.md](../research/reference-nodes/amaru-rust.md)

## Context

[ADR-0004](0004-conway-snapshot-bootstrap.md) decided bean bootstraps from a
Conway ledger-state snapshot, validates forward, and **never** implements Byron
or the intermediate eras — accepting "we depend on a trusted snapshot source
(Mithril) for genesis-of-trust." Two questions have since pressed on that:

1. **Could/should bean sync from genesis** (the fully trustless cold-start)?
2. **Do we need genesis sync to support full history / a full indexer** — would
   we otherwise "lack history we could never recover"?

A four-pass research effort ([digest](../research/genesis-sync/README.md),
grounded in current upstream) settled the facts:

- **Genesis sync and the no-Byron design are mutually exclusive on mainnet.** You
  cannot validate from slot 0 without Byron. Adding genesis sync is *first* a
  **Byron node** — a separate PBFT consensus + ledger + crypto + genesis-format
  stack (~20k LOC upstream; double-hash `Blake2b224(SHA3-256)`, CRC32 addresses,
  canonical-JSON, EBBs), *then* the **TPraos** consensus discontinuity (a
  distinct 2-VRF-cert header + overlay/`d` leader election that bean's Praos code
  cannot reuse), *then* the five intermediate-era codecs + HFC translations.
  Babbage is near-free off Conway; Alonzo is "Conway tx + TPraos header";
  Shelley/Allegra/Mary are real structural variants. **Two milestones, not a
  sprint** — comparable to a large fraction of the original M1–M6.
- **Nothing is permanently lost by snapshot-bootstrapping.** Raw historical
  blocks are re-fetchable from peers and from Mithril (incremental, by
  immutable-file range). What *requires* forward replay is *derived* historical
  state (point-in-time UTxO, per-epoch stake/rewards/pparams).
- **A full indexer needs all-era *decode*, not genesis *validation*.** db-sync
  omits crypto-signature validation; the Java Yaci-Store / Ledger-Sync follows
  the same consume-decode-derive pattern. "Full history index" ⇒ all-era
  **decoders** (a bounded subset of the genesis-sync surface), fed to
  [`bean-index`](0011-bean-index-component.md) — *not* PBFT/TPraos consensus.
- **Mithril is a *performance* substitute for genesis sync, not an unconditional
  *security* equivalent.** Its stake-threshold multi-signature covers the
  **immutable block files**; the ledger-state ("ancillary") files are covered by a
  *separate IOG key*, and there is today a single trusted aggregator. IOG's own
  advisory warns a tampered snapshot could enable long-range attacks "even if
  [nodes] sync from genesis." When this ADR was written, **bean did not verify the
  Mithril certificate in-node** — it trusted the downloaded snapshot outright. bean
  already ships BLS12-381 (blst), so the multi-signature is verifiable in-process —
  and track 1 below now does exactly that (see the Update at the top).

The decision space is therefore **not** "genesis sync yes/no" — that is
off-mission per ADR-0004 and structurally precluded by no-Byron. The live
choices are how much to *harden the snapshot trust*, and whether/when to grow
*all-era decoders for history*.

## Decision

**Reaffirm ADR-0004 (Conway-snapshot bootstrap; no Byron; no genesis sync), and
narrow the open work to two bounded tracks:**

1. **Harden the snapshot trust in-node (recommended, near-term).** Verify the
   **Mithril certificate chain** in bean before trusting a snapshot: the BLS
   aggregate-verification-key chain (each AVK signed in the prior epoch, rooted in
   the pinned genesis verification key) against a locally recomputed message, plus
   the IOG ancillary-key signature over the ledger-state files. This closes most
   of the trust gap ADR-0004 accepted, reuses existing blst, and needs no new era
   code. (Trust moves from "trust the download" → "honest-stake-majority + pinned
   genesis vkey".)

2. **All-era decoders for history are a `bean-index` concern, gated and separate
   (ADR-0011), not a node-core/consensus change.** If full queryable history
   becomes a goal, `bean-index` grows **decoders** for Byron…Conway blocks/txs and
   indexes the (re-fetchable) historical stream. This is validation-free and must
   not pull PBFT/TPraos consensus or genesis-from-slot-0 validation into the node
   core.

**Full genesis sync (Byron + TPraos + intermediate eras) is explicitly deferred**
and would only be reconsidered if bean's mission changes to being a
maximally-trustless reference verifier (trusting nothing but the genesis files).
If ever undertaken, it is scoped as two milestones — *M(Byron)* (a standalone
consensus+ledger+crypto module triple behind the HFC) and *M(intermediate-eras)*
(TPraos + Shelley/Allegra/Mary/Alonzo codecs + boundary translations) — never as
an incremental tweak to the Conway path.

## Consequences

- bean stays minimal-state and tip-focused; the large legacy surface stays out.
- After track 1, a snapshot is trusted under "honest majority of signing stake +
  the pinned Mithril genesis vkey," not "whoever served the bytes" — a materially
  stronger, still-cheap posture, and the honest framing of ADR-0004's trade-off.
- "Full history" is reframed correctly: it is an **indexer/decoder** problem
  (ADR-0011), decoupled from consensus validation. No history is unrecoverable;
  only *derived historical state* needs replay, which an all-era-decode indexer
  can recompute from the re-fetchable block stream.
- Trustless historical *ledger-state* derivation (without trusting any snapshot)
  remains the one capability genuinely requiring full genesis sync — and is
  knowingly forgone.
- The era-agnostic foundation (ADR-0012) is the right seam if genesis sync (or
  all-era decode) is ever pursued: new eras are union arms, not rewrites — but
  TPraos and Byron PBFT are *consensus* additions that arm-registration alone
  does not cover.

## Alternatives considered

- **Full genesis sync now** — rejected: off-mission (ADR-0004), structurally
  requires a Byron node + TPraos, ~two milestones, and Mithril already gives a
  fast bootstrap that track 1 can make nearly-as-trustless for bean's purposes.
- **Shelley-genesis cold start (skip Byron, validate from the Shelley genesis
  against a trusted Byron→Shelley boundary state)** — rejected as a primary path:
  the research found **no precedented, deployed instance** of this (the ecosystem
  pattern is snapshot-from-recent-state, à la Amaru/Mithril); it still costs
  TPraos + the intermediate-era codecs, for a partial trust gain. Recorded as a
  theoretical middle option only.
- **Status quo — trust the downloaded snapshot, no in-node verification** —
  rejected: leaves the ADR-0004 trust gap wider than necessary when in-node
  Mithril verification is cheap and bean already has blst.
- **Mithril-only with no hardening** — same as status quo; superseded by track 1.

## Open questions / follow-ups

- Scope track 1 (in-node Mithril certificate verification) as its own small
  ADR/plan — what exactly to verify (cert chain, AVK transitions, ancillary key),
  and where it sits relative to `make snapshot`.
- Confirm point-in-time figures before any external write-up (chain size, block
  count, Byron replay-time split — flagged low-confidence in the digest).

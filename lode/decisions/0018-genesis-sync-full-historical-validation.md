---
type: ADR
title: "ADR-0018: Sync from genesis — full historical validation"
---

# ADR-0018: Sync from genesis — full historical validation

- **Status:** Accepted — **supersedes [ADR-0004](0004-conway-snapshot-bootstrap.md)
  and [ADR-0013](0013-genesis-sync-and-bootstrap-trust.md).** Decision-framing;
  implementation staged as M8 ([../plan/sync-from-genesis.md](../plan/sync-from-genesis.md)),
  not started.
- **Date:** 2026-06-17
- **Related:** [ADR-0004](0004-conway-snapshot-bootstrap.md) (the no-Byron
  bootstrap this reverses), [ADR-0013](0013-genesis-sync-and-bootstrap-trust.md)
  (which deferred this and named the trigger), [ADR-0012](0012-era-agnostic-architecture.md)
  (the `Era` seam genesis sync extends — *backward*), [ADR-0011](0011-bean-index-component.md)
  (all-era decoders synergy), [ADR-0014](0014-in-node-mithril-download.md) (the
  in-node snapshot verification that hardens the *fast* path), [ADR-0006](0006-off-heap-storage.md)
  (genesis-scale storage). Grounded in the four-pass
  [genesis-sync research digest](../research/genesis-sync/README.md).

## Context

[ADR-0004](0004-conway-snapshot-bootstrap.md) made bean bootstrap from a Conway
ledger-state snapshot and **never** implement Byron or the intermediate eras —
accepting a dependency on a trusted snapshot source for the genesis-of-trust.
[ADR-0013](0013-genesis-sync-and-bootstrap-trust.md), after a four-pass research
effort, **reaffirmed** that and **deferred** full genesis sync as off-mission and
structurally large (Byron ≈ a second node; TPraos a distinct consensus). But it
recorded the precise condition under which the decision flips:

> *"Full genesis sync … would only be reconsidered if bean's mission changes to
> being a maximally-trustless reference verifier (trusting nothing but the genesis
> files)."*

**The owner has changed bean's mission to exactly that** (2026-06-17). The driver
is trust: a snapshot-bootstrapped proof-of-stake node cannot, by itself,
distinguish the real history from a plausible adversarial one — the **long-range /
weak-subjectivity** attack. IOG's own Mithril advisory warns a tampered snapshot
could enable *"long-range attacks … even if [nodes] sync from genesis,"* and the
ledger-state ("ancillary") files are covered by a *single IOG key* with today a
*single aggregator*. bean's shipped in-node Mithril verification (ADR-0014) closes
much of that gap — trust is now *"honest-stake-majority + pinned genesis vkey"* —
but only genesis sync removes the snapshot producer from the trust root entirely.

ADR-0013 also established what genesis sync is **not**: it is not an incremental
toggle. It is *first* a **Byron node** (Permissive-BFT consensus + ledger + new
hashing/encoding + genesis format, ~20k LOC upstream), *then* the **TPraos**
consensus discontinuity (an 11-field, two-VRF-cert header + overlay/`d` leader
election that bean's Praos code cannot reuse), *then* the intermediate-era codecs +
HFC boundary translations. The era-agnostic foundation (ADR-0012) is the right seam,
but **arm-registration alone does not cover consensus**.

## Decision

**Pursue full sync from genesis with full historical ledger validation.** bean will
re-derive the entire ledger/UTxO state from slot 0 under each era's real consensus
and ledger rules (Byron → Conway), trusting only the genesis files and their pinned
hashes. Specifically:

1. **Three bootstrap modes behind one `Bootstrap` seam** — `snapshot`
   (turbodaedalus; the verified Mithril path, **stays the default**), `genesis`
   (trustless slot-0 replay), and `verify` (replay from genesis *and* cross-check a
   snapshot before trusting it — the long-range-attack defence, and the natural
   home of the replay gate). **turbodaedalus is preserved and never regressed.**
2. **Extend the `Era` registry backward** (`BYRON, SHELLEY, ALLEGRA, MARY, ALONZO,
   BABBAGE`) with sibling era modules under a new `ledger-api`, and add a
   **consensus protocol dimension** (`ByronObftValidator`, `TPraosHeaderValidator`
   alongside the existing Praos). Forging stays Conway/Dijkstra-only.
3. **No new *native* crypto primitive** (rule 10). Every era reuses primitives bean
   already binds; Byron's `Blake2b224(SHA3-256)` double-hash, canonical-JSON, and
   Base58 are library/pure-Java, with no new native dependency.
4. **The snapshot is the replay oracle.** Each era is gated by replaying its span
   between trusted snapshot brackets and matching the result field-for-field — which
   is exactly the `verify` mode shipped as a feature.
5. **Stage as M8.0–M8.11** (the plan), realizing what ADR-0013 scoped as two
   deferred milestones (M(Byron) + M(intermediate-eras)): testnets before mainnet,
   consensus-before-ledger, phase-1 before phase-2-exact.

## Consequences

- **+** bean becomes a maximally-trustless reference verifier: it can validate the
  whole chain from genesis and defeat the long-range attack, while keeping the
  <30-min Mithril fast path. It moves from the "Amaru row" toward the
  cardano-node/Dingo row of [comparison.md](../research/reference-nodes/comparison.md).
- **+** The all-era **decoders** built here double as the substrate for full
  *queryable* history via [`bean-index` (ADR-0011)](0011-bean-index-component.md) —
  one decoder set, two consumers (validated history *and* indexed history).
- **+** The era seam (ADR-0012) is validated in both directions — forward (M7,
  Dijkstra) and backward (M8).
- **−** A second-node-scale surface: Byron (Permissive-BFT + ledger + new
  hashing/encoding, ~20k LOC upstream) and **TPraos** (the highest-risk single line
  item — a new protocol, not a delta). Multi-milestone, comparable to a large
  fraction of the original M1–M6.
- **−** Byte-exact replay from Alonzo onward **depends on M5** (Plutus phase-2
  conformance + exact cost models); the reward formula's era-gating depends on the
  rewards stream; mainnet replay forces ADR-0006 off-heap storage + a real
  performance budget.
- The fail-loud guard for any **unregistered** era remains correct (as with M7).

Supersedes ADR-0004's "never implement Byron / no genesis sync" thesis and
ADR-0013's reaffirmation/deferral. The trust-hardening (ADR-0013 track 1 = in-node
Mithril verification, ADR-0014) is **not** discarded — it is what keeps the
turbodaedalus fast path strong; genesis sync is the additional, trustless mode.

## Alternatives considered

- **Keep ADR-0013 (defer genesis sync; harden the snapshot only)** — rejected by
  the owner: the mission changed to maximally-trustless verification, the exact
  trigger ADR-0013 named.
- **Header-provenance only** (verify the header chain from genesis but don't
  re-derive ledger state) — rejected: gives chain provenance but still trusts the
  snapshot for *state*; the owner wants self-derived state.
- **All-era *decode* only (no consensus validation), feeding `bean-index`** —
  rejected as the *primary* goal (it answers "queryable history," not "trustless
  validated state"), but **retained as a by-product** — the decoders are shared.
- **Shelley-genesis cold start** (skip Byron, start from a trusted Byron→Shelley
  boundary state) — rejected: the research found no precedented deployed instance,
  it still costs TPraos + intermediate-era codecs, and it reintroduces a trusted
  checkpoint, defeating the point.

---
type: Plan
title: "Leios block-adoption milestone (B3) — get a bean-forged magic-164 block adopted"
---

# Leios block-adoption milestone (B3)

**Goal:** a **bean-forged magic-164 (Leios) block is validated and extended by the network** — the
Leios equivalent of the M3.5 gate (a stock cardano-node adopting a bean Conway block). This is the
"real lever" the [relay/sentry leios extension](relay-sentry-leios-extension.md) is only the last hop
of: the fly relay diffuses our block, but *adoption* is a producer + ledger + operator problem.

Verified against **leios-m8** (2026-07-02). Companion docs: [multi-bean-devnet-recipe.md](multi-bean-devnet-recipe.md),
[leios-implementation.md](leios-implementation.md), [leios-participation.md](leios-participation.md),
[../research/leios/from-genesis-utxo-eb-gap.md](../research/leios/from-genesis-utxo-eb-gap.md),
[../research/leios/testnet-wire.md](../research/leios/testnet-wire.md),
[../research/leios/bls-vote.md](../research/leios/bls-vote.md),
[../research/leios/cip-0164.md](../research/leios/cip-0164.md).

## What "adopted" means — three magic-164s, four tiers

Do **not** conflate the three "magic-164"s (a recurring trap):
1. **Deployed IOG Leios testnet** — `leios-node.play.dev.cardano.org:3001`. The real adoption target;
   **owner-gated** (faucet stake + registration + peering). Runs ch1bo's Leios **prototype** node.
2. **Local proto-devnet** — `ouroboros-leios/demo/proto-devnet`, committed keys, reproducible. The
   **offline oracle** for correctness gates (a leios-capable node we control).
3. **bean magic-42 devnet** — bean-only mesh where the bean↔bean adoption gate already passed.

**Adoption tiers** (the milestone ladder):

| Tier | "Adopted" by | Net | Gate style |
|---|---|---|---|
| **0** | another **bean** | magic-42 mesh | offline — **DONE** (multi-bean-devnet-recipe §gate) |
| **1** | the **leios prototype node** | local proto-devnet | offline/local cross-check |
| **2** | the **deployed testnet** (RB-only) | real magic-164 | live, owner-gated |
| **3** | the deployed testnet **incl. our EB** (certified) | real magic-164 | live, prototype interop |

## Gating doctrine — synthesize offline, reserve live for the residue

Per CLAUDE.md (§"Synthesize soaks", §"Synthetic ground truth"): **do not default to a live testnet run.**
- **σ/η correctness** → a *hand-computable* synthetic genesis (known stake ⇒ known σ; known block
  history ⇒ known η) driven through the **production** from-genesis path, plus a whole-system cross-check
  vs a stock node on the *same* genesis. Reserve the real testnet only for the genuinely non-synthesizable
  residue.
- **Adoption** is inherently a live interaction, so we *localize* it: a **local** proto-devnet with the
  prototype node (Tier 1) is the repeatable gate; the **deployed** testnet (Tier 2/3, real peers + real
  diffusion timing + the live cert scheme) is the residue.
- **EB→UTxO** → replay a magic-164 segment (RB+EB) through `applyBlock` and assert UTxO parity offline;
  reserve the live mux-19 fetch for the real-net residue.

## Current state — the blocker stack

**2026-07-05 source refresh:** the older leios-m8 blocker snapshot below is now reconciled with
current `master`. EB fetch/fold and mempool drain are source/test-backed offline landings; live
adoption on the deployed magic-164 net remains owner-gated.

| # | Blocker | Status | Evidence |
|---|---|---|---|
| 6-8 | RB forge (Dijkstra arm-8, protocol-major **12**), N2N handshake v14 + follow magic-164 | **DONE** | #47/#48; `testnet-wire.md`; `ForgeLoop` |
| 3 | From-genesis **σ + η + CertState** (leader election) | **PARTIAL** — built, magic-42-proven, **not stock-verified** | `FromGenesisCertStateReplay` / `FromGenesisEpochNonce` / `GenesisStakeDistribution` |
| 1 | **Stock/prototype node adopts** a bean Dijkstra RB (M3.5-inverse) | **OPEN** — only bean↔bean proven | `multi-bean-devnet-recipe.md:118-119` |
| 4 | **EB→UTxO fetch/fold for adopted RBs** — non-`none` Leios wires resolve EB tx bodies by slot and fold them through the UTxO/ledger-state sinks | **DONE (offline)**; live tx-carrying adoption remains owner-gated | `EbFoldingBlockSink`; `FullNodeMain` by-slot EB source; `Regression_leios_eb_fetch_folded_at_adoption`; `EbFoldingBlockSinkTest` |
| 9 | **Mempool drain on adopted blocks** — adopted RB txs and referenced EB txs are pruned from the shared mempool before future forge attempts | **DONE (offline)**; live non-empty adoption remains owner-gated | `NodeBootstrap.composeFollowSink` wires `MempoolPruneBlockSink`; `MempoolPruneBlockSinkTest`; `Regression_133_dijkstra_followed_block_drains_mempool` |
| 5 | **EB/vote/cert interop** (bean has Fait-Accompli **and** demo wire; live prototype = everyone-votes + `trustNoVerify`) | **PARTIAL** | `testnet-wire.md`; `bls-vote.md` |
| 2 | **Operator gating** — faucet stake, pool registration, peering on the real net | **OPEN** (owner-gated, not code) | `leios-participation.md:120-135` |

**The key simplification:** a Linear-Leios RB with an **empty `leios_cert` is a valid standalone block**
(EB inclusion is opportunistic, CIP-0164). So the *minimal* adopted block is an **empty, RB-only** block:
it needs **only** correct election (#3) + a peer that adopts it (#1/#2) — **no** UTxO completeness (#4,
only matters when the RB carries spends), **no** mempool drain (#9, an empty block has no txs to
double-spend), and **no** EB/vote/cert (#5). That is the critical path.

## Increments

Flags (all on leios-m8, verified): `--producer`, `--listen`, `--protocol-major 12`, `--leios-produce`,
`--leios-wire {CIP|DEMO|NONE}`. The magic-164 supervisor currently runs `--leios-wire none` (forge plain
Dijkstra RBs, open no Leios mini-protocol — the #115 mux-teardown fix).

### B3.1 · σ/η exactness + stock cross-verify — *closes #3 to "verified"* (offline)
- **Do:** (a) a `SyntheticLeiosSigmaExactnessTest` — a hand-computed Dijkstra/leios genesis (each
  credential's stake/deleg known) driven through bean's real from-genesis σ pipeline (`GenesisStakeDistribution`
  → `FromGenesisCertStateReplay` → `poolDistributionForEpoch`), asserting per-pool σ by construction
  (extend the existing `SyntheticSigmaExactnessTest` pattern). (b) a synthetic η enforce-soak over the
  proto-devnet history (extend `SyntheticEnforceSoakIT`: inject duplicate/out-of-order re-delivery +
  rollbacks; assert η at each boundary). (c) **whole-system residue:** run a stock/prototype node on the
  **same** proto-devnet genesis and diff bean's σ (`poolDistributionForEpoch`) + η vs its `query
  stake-distribution` / `protocol-state`.
- **Accept:** synthetic σ/η byte-exact by construction; live cross-check 0 divergence over ≥1 boundary.
- **Gate:** synthetic (CI-able) + one local cross-check. **Regression:** `Regression_leios_from_genesis_sigma`.

### B3.2 · Prototype node adopts a bean-forged **empty** Dijkstra RB — *closes #1* (local)
- **Do:** stand up a **local** magic-164 devnet with the **leios prototype node** as oracle + a bean
  producer (`--producer --leios-produce --listen --leios-wire none`, staked so bean is elected via B3.1).
  bean forges an **empty** arm-8 RB; the prototype node must **decode + validate + extend** it (0 decode/
  validation errors; the prototype's tip advances onto bean's block hash). The M3.5-inverse.
- **Accept:** the prototype node's selected chain contains bean's forged RB hash; byte-identical re-encode.
- **Gate:** local (no real testnet). **Dependency to confirm:** a locally-runnable leios node (build
  `ouroboros-leios`, or reuse the proto-devnet node image). *If unavailable, B3.2 folds into B3.3 (live).*
- **Also fixes the known `--producer/--listen` break** (#115) if it recurs off `--leios-wire none`.

### B3.3 · Deployed testnet — bean RB lands + is extended (RB-only) — *closes #2 for RB* (live, owner-gated)
- **Prereqs (owner):** faucet stake to a bean pool; register it (bean's N2C path — see
  `leios-participation.md`); get peered/dialed on the deployed net (the fly leios relay `:3003/:4003`
  from [relay-sentry-leios-extension.md] is the diffusion vehicle).
- **Do:** bean produces an **empty** RB on the deployed magic-164 chain; confirm peers extend it.
- **Accept:** a bean-forged RB appears in the deployed chain and ≥k confirmations extend past it (oracle:
  the prototype node's chain / a public explorer). **This is the milestone's headline result.**
- **Gate:** live. Non-synthesizable residue (real diffusion, real peers).

### B3.4 · Tx-carrying RB — forge a *valid* non-empty block — *closes #9 + #4* (offline gate + live residue)
The moment bean forges a **non-empty** RB, two independent ways exist to forge an **invalid** block that
the network orphans. Both must close before a tx-carrying bean block is adopted:

- **B3.4a · Mempool drain on adopted blocks — *closes #9 offline*.** The original defect was that the
  multi-peer follow path pruned the mempool only on bean's own forge, so between leader slots it could
  accumulate txs other pools already confirmed on-chain; the forge then dumped already-spent inputs and
  produced an invalid block. **Status: DONE (offline).** `NodeBootstrap.composeFollowSink` now inserts
  `MempoolPruneBlockSink` after the UTxO sink, so every adopted block drops confirmed tx ids and
  revalidates the rest; the Leios path uses the same by-slot EB tx-body source that
  `EbFoldingBlockSink` folds into UTxO. Tests: `MempoolPruneBlockSinkTest` and
  `Regression_133_dijkstra_followed_block_drains_mempool`. Residue: a **live non-empty** RB adopted on
  the deployed net (owner-gated).
- **B3.4b · EB→UTxO live fetch — *closes #4*.** Even a drained mempool double-spends if the producer's
  UTxO misses **EB-carried** spends. Apply-layer is done (`UtxoBlockDiff`/`applyBlock(rb, ebTxBodies)`);
  the **fetch** (announced/certified EB bodies over the Leios fetch protocol — demo mux 19 / CIP mux 18 —
  feeding `applyBlock`) is not wired, and `--leios-wire none` fetches nothing. **Do:** wire EB-body fetch
  under a non-`none` wire. **Accept (offline):** replay a magic-164 segment with EB-only spends through
  the fetch→fold path; the producer UTxO equals the oracle UTxO (no phantom-unspent). **Regression:** the
  EB-only-spend double-spend. **Status: DONE (offline).** Wired via `EbFoldingBlockSink` (a decorator on
  the UTxO sink): the follow loop's plain `applyBlock` resolves the RB's fetched EB txs
  (`LeiosProducerService.ebTxsForSlot`, by announce slot) and folds them through the EB-aware
  `applyBlock(rb, ebTxBodies)` (added to `BlockSink`; overridden by `SnapshotUtxoLsm` +
  `MultiForkUtxoSink`); wired into `FullNodeMain` when `--leios-wire != none`, inert otherwise. An
  independent decorator, so it composes with the mempool-prune sink (`fix/leios-mempool-drain`) around
  the same UTxO sink. Residue: a **live** tx-carrying RB adopted on the deployed net (owner-gated).
- **Then (live):** a bean **tx-carrying** RB adopted on the deployed net.
- **Gate:** both sub-items synthetic/offline first; the live tx-carrying adoption is the residue.

### B3.5 · Full leios — EB production + vote/cert interop — *closes #5* (live prototype)
- **Do:** bean produces an **EB**, gathers **BLS votes**, forms a **certificate**, references it from its
  RB; the network **certifies + adopts** it. bean has both wires: `--leios-wire demo` (the prototype's
  everyone-votes + `trustNoVerify` — for interop **now**) and `cip` (Fait-Accompli — the end-state).
- **Accept:** an EB bean produced is certified (quorum of votes bean gathered/relayed) and referenced by
  an adopted RB. **Vote *acceptance* by the live prototype is the key unknown** (no committee-key registry
  exposed — `leios-participation.md:74-79`).
- **Gate:** live prototype (demo wire). **Freeze risk:** the demo wire is pre-freeze; expect churn.
- **Precede** with a synthetic bean↔bean quorum→cert→verify gate (`genCertFa`/`verifyCertFa`).

## Implementation status — offline gates landed (2026-07-02, leios-m8)

The offline / CI-able portion of every increment is implemented and green; the live and
teammate-coordinated pieces are the residue.

| Increment | Landed (offline, green) | Residue |
|---|---|---|
| B3.1a σ | `SyntheticLeiosSigmaExactnessTest` (node-app) — distinct multi-pool σ (7/10, 3/10) by construction from a magic-164 genesis; undelegated + enterprise funds excluded | stock-node σ cross-check (owner-gated — needs a leios node) |
| B3.1b η | `SyntheticLeiosEtaReorgFoldTest` (node-app) — η exact under duplicate/out-of-order redelivery + rollback, with forward progress across a 2nd boundary (adds to the comprehensive `FromGenesisEpochNonceTest`, #119) | — |
| B3.2 RB adoption | `DijkstraRbAdoptionProxyTest` (self-consistency: `HeaderValidator.verify` accepts a forged Dijkstra header; rejects wrong-η/wrong-era) **+ `BeanAdoptsForgedDijkstraRbTest`** — automated **bean↔bean adoption**: bean A forges a Dijkstra RB chain, bean B validates (header + body-hash + chain link) and extends its own ChainDb, converging on A's tip; adversarial blocks rejected | **Tier-1** (an *external* leios prototype node adopts) owner-gated (see decision below) |
| B3.4a mempool drain (#9) | **DONE (offline):** `NodeBootstrap.composeFollowSink` wires `MempoolPruneBlockSink` after the UTxO sink; `MempoolPruneBlockSinkTest` covers drop-on-adopt and revalidation; `Regression_133_dijkstra_followed_block_drains_mempool` pins Dijkstra block pruning | a **live non-empty** RB adopted on the deployed net (owner-gated) |
| B3.4b EB→UTxO (#4) | **DONE (offline, BOTH wires)**: `EbFoldingBlockSink` folds fetched EB txs at RB adoption (BlockSink 3-arg → `SnapshotUtxoLsm` + `MultiForkUtxoSink`), sourced by `LeiosProducerService.ebTxsForSlot` (CIP wire) **or** `LeiosRelayStore.txsForSlot` fed by the `NodeFollower` demo-wire EB consumer (demo wire); wired into `FullNodeMain` (`--leios-wire != none`). Tests: `EbFoldingBlockSinkTest`, `Regression_leios_eb_fetch_folded_at_adoption`, `LeiosProducerServiceEbCaptureTest`, `LeiosRelayStoreTxsForSlotTest` | a **live tx-carrying** RB adopted on the deployed net (owner-gated) |
| B3.5 vote/cert | `LeiosEbCertProducerGateTest` (consensus) — producer path EB.id()→quorum votes→cert→verify + sub-quorum/tampered negatives (adds to `EbCertVerifierTest`/`FaEbCertifierTest`/`BlsCertFaTest`) | live-prototype interop (demo wire), owner-gated |
| B3.3 real-net RB | — | **owner-gated headline**: faucet stake + registration + peering, then forge on the deployed net |

**Node-availability decision (B3.2).** There is no locally-runnable leios prototype node in the tree
(`ouroboros-leios` is not checked out; `scripts/devnet` fetches a **Conway-only** stock node that cannot
decode Dijkstra arm-8). So the true Tier-1 cross-node gate is **owner-gated** on building
`ouroboros-leios` locally (or the deployed net, Tier 2/3). `DijkstraRbAdoptionProxyTest` is the runnable
CI substitute; `db/dev2bean-run.sh` is the Tier-0 bean↔bean mesh (already passing).

**Owner-gated residue — no remaining CODE gap.** Everything up to the operator action is implemented and
tested offline. What remains is not code: **B3.2 Tier-1** (build + run a leios prototype node — not in the
tree; requires cloning/building `ouroboros-leios`), **B3.3** (faucet stake + pool registration + peering,
then forge on the deployed magic-164 net), and **B3.5 live** (vote acceptance by the live prototype, whose
committee-key registry is not exposed). These are operator/infrastructure actions on external systems, not
implementation; the offline gates above are the CI-able substitutes that the operator run would confirm.
The **operator harness** — the exact commands (`make leios-follow LEIOS_ARGS="--magic 164 --listen …
--vote-key … --voter-id …"`, `make leios-keygen`) and the per-level registration / stake / peering
steps — is [leios-participation.md](leios-participation.md) (Levels 1–4, with the bean-code-vs-owner-gated
gate table) plus [multi-bean-devnet-recipe.md](multi-bean-devnet-recipe.md) for a local devnet. No bean
code stands between the offline gates and those operator actions.

## Critical path & parallelism

```
B3.1 (σ/η verified) ──▶ B3.2 (local prototype adopts empty RB) ──▶ B3.3 (real-net RB adopted) ★ headline
                                                                     │
                                    B3.4 (mempool drain #9 + EB→UTxO #4) ┤ (adds valid tx-carrying blocks)
                                    B3.5 (EB + vote + cert) ─────────────┘ (adds full leios participation)
```
- **Minimal "adopted"** = B3.1 → B3.2 → B3.3 with **empty RB-only** blocks. Ship this first.
- B3.4 and B3.5 are **enhancements** (tx throughput, then EB participation), not prerequisites for the
  empty-block headline. B3.4a (mempool drain #9) and B3.4b (EB fetch→fold via `EbFoldingBlockSink`) are
  now **wired offline**; only a live tx-carrying adoption remains owner-gated. B3.5 is the hardest and
  gated on the live prototype.

## Risks & unknowns

- **Local leios node availability** (B3.2) — must confirm we can run the prototype node locally; else the
  first stock-node gate is forced onto the live net.
- **σ/η on the real net** — B3.1 proves the mechanism on a *controlled* genesis; the real net's stake is
  IOG's, so B3.3 still needs bean to be genuinely elected there (stake-dependent).
- **Demo-wire pre-freeze churn** (#5) — the prototype's wire/cert may change; bean tracks both wires.
- **Cert-scheme divergence** — bean's Fait-Accompli is the *correct end-state*, not what the prototype
  speaks today; interop uses `--leios-wire demo` until the CIP freezes.
- **PV** — Dijkstra major 12 confirmed; watch for a testnet PV bump.

## Owner-gated steps
Faucet stake, pool registration, peering/being-dialed on the deployed net, and any real-net forging
(B3.3/B3.5). The agent prepares everything up to these and stops.

## Definition of done
Per increment: red→green→refactor · +/- tests · regression on any bug · `lode/` updated · offline gate
CI-able where the doctrine allows. **Milestone exit (headline):** B3.3 — a bean-forged magic-164 RB
adopted on the deployed testnet, with B3.1/B3.2 as the offline correctness foundation underneath it.

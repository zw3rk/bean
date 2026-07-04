---
type: Plan
title: "Leios full-node roadmap (#115) — gap analysis + phased path to an adopted magic-164 block"
date: 2026-07-04
---

# Leios full-node roadmap (#115)

Gap analysis + phased roadmap for turning bean's magic-164 ("Musashi Dojo", CIP-0164 Linear Leios)
producer from **0% adopted** into a full Linear-Leios producer whose blocks the network extends.
This is a **design/research pass** — no production code changes here. It reconciles the live evidence
(2026-07-04) with the code, verifies the "pv-12 first" hypothesis against CIP-0164's RB-validity
rules, and lands one concrete, implementable first step.

Read-first companions: [leios-block-adoption-milestone.md](leios-block-adoption-milestone.md) (the B3
tier ladder — this roadmap re-centres it on the era-version defect), the node-runner handoff
[../handoff/2026-07-03-leios-node-runner.md](../handoff/2026-07-03-leios-node-runner.md), the pre-telemetry
provenance snapshot [../handoff/2026-07-04-forge-provenance-snapshot.md](../handoff/2026-07-04-forge-provenance-snapshot.md),
and the specs [../research/leios/cip-0164.md](../research/leios/cip-0164.md) +
[../research/leios/testnet-wire.md](../research/leios/testnet-wire.md).

---

## 0. The root cause, in one line

The live darwin-2 leios producer runs `--protocol-major 11 --leios-wire demo` (no `--leios-produce`),
so it forges **Conway (pv 11) arm-7** blocks and injects them onto a **Dijkstra (pv 12) arm-8**
network. Every forged block is the **wrong era by construction** — a Dijkstra peer's decoder expects
the `[8, dijkstra_block]` union arm, not `[7, conway_block]`, and the header carries protocol major 11
< the network's enacted 12. So **100% orphan is guaranteed**; it is not a diffusion/topology problem
at the point where bean's block is rejected.

The corrective code **already exists and is tested offline**. `ForgeLoop.forgeSlot` has a complete
`forgeDijkstra` branch, gated on `Era.forProtocolMajor(protocolMajor) == DIJKSTRA` (i.e.
`--protocol-major 12`). The gap between "0% adopted" and "eligible for adoption" is a **deliberate,
reversible one-flag flip**, not new code.

### Verified live command line (2026-07-04)

From [ops/darwin-2/leios-supervisor.sh](../../ops/darwin-2/leios-supervisor.sh) and the provenance
snapshot:

```
FullNodeMain --network leios --target leios-node.play.dev.cardano.org:3001:164 --db-dir db/leios
  --shelley-genesis <musashi> --producer --pool-keys BEAN1..JAVA9
  --leios-wire demo --protocol-major 11 --listen 3003 --forge-spin-to-boundary ...
```

`--protocol-major 11` and the **absence** of `--leios-produce` are the two facts the #172 forge-RCA
comparison deliberately holds fixed. **Do not flip them incidentally** — the flip is a first-class,
owner-gated experiment (§5), not a side effect of unrelated work.

---

## 1. Capability gap table

Legend: **Done** = implemented + tested; **Off** = implemented but not enabled on the live node;
**Partial** = works but with a residual gap; **Gap** = missing.

| # | Capability | State | Evidence (source) | What is missing for adoption |
|---|---|---|---|---|
| 1 | **pv-12 Dijkstra RB forge** (arm-8: 4 Conway body segs + `leios_cert=[]` + `peras_cert=nil`) | **Done (off)** | `ForgeLoop.forgeSlot` `forgeDijkstra` branch; `DijkstraBlock.encode/bodyHash/emptyLeiosCertSegment`; golden `DijkstraBlockTest` (rb-81117), `DijkstraRbAdoptionProxyTest`, `BeanAdoptsForgedDijkstraRbTest`, `Regression_125` | **Enable it** — the live node runs `--protocol-major 11` (forges Conway arm-7). Flip to `12`. This is the single necessary correctness fix. |
| 2 | **Era registry / hard-fork refuse gate** | **Done** | `Era.DIJKSTRA(forge=true, codecs=false)`, `highestForgeableProtocolMajor()=12`; `ProducerWiring.refuseForgeForEnactedMajor` | — (already treats Dijkstra as a forge era) |
| 3 | **from-genesis CertState + σ** (leader election, no snapshot) | **Partial** | `ProducerWiring` `fromGenesis` path drives σ from `tracker.poolDistributionForEpoch`; `FromGenesisCertStateReplayTest`, `SyntheticLeiosSigmaExactnessTest`; live: epoch-36 schedule shows `nonzero_sigma_pool_count=2`, 156 leader slots | Only **2 of 20 pools funded** (faucet stake, owner-gated); not stock-oracle cross-verified live; #114 schedule-build defers on churning σ. **Not a blocker for an empty RB** — 2 funded pools already give leader slots. |
| 4 | **from-genesis η (Praos nonce)** | **Done** | `FromGenesisEpochNonce`, `SyntheticLeiosEtaReorgFoldTest`, `FromGenesisEpochNonceTest`; live node folds η, forges, reorgs | — |
| 5 | **RB header protocol-version stamping** | **Done** | `ForgeLoop.headerBody(...protocolMajor, protocolMinor)`; header KES-signed over `serialize'(pvMajor, header_body)` | pv value is whatever `--protocol-major` says — correct once flipped to 12 |
| 6 | **Dijkstra RB *decode*** (follow the chain) | **Partial** | `Era.DIJKSTRA.codecsImplemented=false` but bean follows via the Praos header layout + `DijkstraBlock.decode`; `LeiosFollowTestnetIT` | Follows fine ("Conway-shaped", 0 CborException). Full ledger-level Dijkstra tx decode awaits the **CDDL freeze** — best-effort. Not on the empty-RB path. |
| 7 | **EB production** (`--leios-produce`) | **Off** | `LeiosProducerService` (EB forge from mempool via `LeiosProducerNotifier`, announce+serve via `LeiosProducerStore`/`LeiosRelayStore` mux 18/19); `FullNodeMain.buildLeiosProducerService`; `LeiosProducerServiceTest`, `LeiosT2ProductionIT` | Not enabled (`--leios-produce` absent). Requires pv-12 first (EB/cert only ride Dijkstra RBs). **Tier-3, not on the empty-RB critical path.** |
| 8 | **Committee vote + BLS cert aggregation** (CIP Fait-Accompli) | **Done (off)** | `LeiosCommittee.select`, `LeiosVotingLoop`, `LeiosVoter`, `LeiosSortition`, `BlsVote.genCertFa/verifyCertFa`, `LeiosCertificateAggregator`, `EbCertVerifier.verifyFa`, `FaEbCertifier`; `LeiosEbCertProducerGateTest`, `LeiosVoteBlsTest` (real 48B G1 min-sig, subgroup-checked) | Interop-blocked, not code-blocked: prototype cert is **`trustNoVerify` (mocked)**; prototype committee is **everyone-votes** (not σ_c FA); vote key **derived from pool cold key** (not bean's standalone `make leios-keygen`); committee-key registry per `voter_id` **not exposed**. Tier-3. |
| 9 | **EB→UTxO fold** (apply EB-carried spends) | **Done** | `EbFoldingBlockSink`, `UtxoBlockDiff.of(rbBody, ebTxBodies)`, `LeiosEbApplicator`; `Regression_129`, `EbFoldingBlockSinkTest`; wired under `--leios-wire demo` | Matters only for **tx-carrying** RBs; empty RB has no spends. |
| 10 | **Mempool drain on adopted blocks** | **Done** | `MempoolPruneBlockSink` (+`Test`) | Matters only for tx-carrying RBs (double-spend orphan avoidance). |
| 11 | **Diffusion / reachability** | **Partial** | `#170` single-peer reorg, `#171` adopt-best-before-forge, `#172-B` EB-decode fix; relay forward RL8 (`x.zw3rkpool.com:3003`) | The **#172 "topology frontier"** — a single NAT'd edge producer loses the 1-vs-1 propagation race. **See §3: this was measured under the pv-11 era defect and is confounded.** |

**The critical-path subset for a *single adopted block* is just #1 + #3 + #4** (era-correct forge +
non-zero σ + correct η) — every other row is either already done, tier-3 (EB/vote/cert), or only
relevant to tx-carrying blocks (#9, #10).

---

## 2. The "pv-12 first" hypothesis — VERIFIED against CIP-0164

**Hypothesis (from #115):** even a *cert-less* pv-12 RB is adoptable, whereas a pv-11 RB never is.

**Verdict: confirmed.** Three independent lines of evidence:

1. **CIP-0164 §2–§3 (spec).** Linear Leios keeps the **Praos RB chain unchanged**; EB inclusion is
   **opportunistic**. "An RB that announces an EB but carries no certificate is a plain transactions
   RB." A missing EB/cert never invalidates or stalls an RB. The RB is selected by ordinary Praos
   fork-choice; the `leios_cert` does not add fork-choice weight. So a well-formed arm-8 RB with an
   **empty** `leios_cert` is a valid standalone block.
   ([../research/leios/cip-0164.md](../research/leios/cip-0164.md) §2, §3, §9)

2. **On-chain byte evidence.** The live Musashi chain carries RBs with `leios_cert = []` (`0x80`,
   empty) **and** `leios_cert = nil` (`0xf6`) — both are "no cert". The golden capture `rb-81117`
   (an adopted, real RB) is exactly this cert-less shape, and bean's `#125` fix already emits the
   `0x80` placeholder a stock leios-node's `decodeListLen` accepts (a `0xf6` there made a stock node
   `ShutdownPeer` — that specific decode bug is fixed).
   ([../research/leios/testnet-wire.md](../research/leios/testnet-wire.md) "On-chain Ranking Block")

3. **KleioScan aggregate (the decisive one).** KleioScan's `/api/leios/leios/summary` over a 2,000-block
   window reports **14.9% cert blocks** — i.e. **~85% of the adopted Musashi chain is cert-less**. A
   cert-less RB is not merely *permitted*; it is the *common case* of the canonical chain.
   ([../reports/2026-07-03-kleioscan-kalxas-comparison.md](../reports/2026-07-03-kleioscan-kalxas-comparison.md))

Therefore the `has_leios_cert=true` seen on the specific blocks the operator inspected is **not a
validity requirement** — it just reflects which producers happened to certify an EB that slot. A
cert-less pv-12 RB from bean is a first-class chain candidate.

### Necessary vs sufficient — and a confound to re-test

- **pv-12 is *necessary*:** at pv-11, bean's block is the wrong era arm and is rejected before
  fork-choice ever runs. 100% orphan is structural.
- **Whether pv-12 is *sufficient* is the open question** the flip answers. The #172 RCA concluded the
  residual is a **topology frontier** (a NAT'd single edge producer losing the propagation race). But
  that RCA was measured **while bean forged pv-11 arm-7 blocks** — so "13 consumers parked at bean's
  header, zero fetched the body" is *equally consistent* with peers declining a **wrong-era** block at
  the header. The pv-12 flip is the **controlled experiment that disambiguates** the era-correctness
  variable from the topology variable. Do not treat "topology frontier" as settled until it is
  re-measured at pv-12.

---

## 3. Phased roadmap (ordered by what unlocks adoption soonest)

```
Phase A ──▶ (measure) ──▶ Phase E (topology, if A alone doesn't adopt)   [ops, runs in parallel]
  pv-12 empty cert-less RB          │
  (THE headline; code exists)       ├──▶ Phase B  σ/η robustness + more stake  (widens adoption chances)
                                    ├──▶ Phase C  tx-carrying RB (EB→UTxO + drain)
                                    └──▶ Phase D  full Leios (EB + vote + cert)  [tier-3, CDDL-gated]
```

### Phase A — era-correct forging (pv-12 empty RB) · THE headline · **code done, flip gated**
Flip the producer to `--protocol-major 12` so `ForgeLoop.forgeDijkstra` fires: arm-8 RB, four Conway
body segments, `leios_cert=[]`, `peras_cert=nil`, ns8 telescope index 7, header pv 12. Forge **empty**
RBs first (no #9/#10 exposure). This alone moves bean from "orphan by construction" to "adoption
candidate", and it produces the first data that separates era-correctness from topology.
**Gate:** owner-gated flip (§5) + KleioScan adoption predicate (§5). **Exit:** a bean-forged arm-8 RB
hash appears in KleioScan's canonical Leios chain at its block height (ADOPTED), *or* it is orphaned
with body-fetch telemetry proving a genuine topology loss (⇒ Phase E).

### Phase E — topology / diffusion (ops, parallel) · unblocks the residue if A is insufficient
Only relevant *after* A proves era-correctness. Levers are operational, not code: a 2nd magic-164
upstream (bean follows only `leios-node.play…:3001` today), a direct/low-latency peer or co-location
with a real producer, and a magic-164 relay swarm. Do **not** loosen the #171 equal-height
self-abandon to "win" — it wedged the live node before.
([../handoff/2026-07-03-leios-node-runner.md](../handoff/2026-07-03-leios-node-runner.md) §"#172 residual")

### Phase B — σ/η robustness + stake · widens the adoption surface
More funded pools ⇒ more leader slots ⇒ more adoption attempts. (a) Owner: faucet-stake more of the 20
magic-164 pools. (b) Fix the #114 schedule-build deferral so a churning σ distribution doesn't starve
leader slots. (c) Stock/prototype-oracle cross-verify σ (`poolDistributionForEpoch`) + η on the live
net (the residue `SyntheticLeiosSigmaExactnessTest` cannot cover). **Not a blocker for A** — 2 funded
pools already forge.

### Phase C — tx-carrying RB · adds throughput once empty RBs adopt
The moment a bean RB carries txs, two orphan classes open: EB-only spends missing from bean's UTxO
(#9, closed offline by `EbFoldingBlockSink` under `--leios-wire demo`) and stale mempool txs dumped at
forge (#10, `MempoolPruneBlockSink`). Both are implemented; the residue is a **live** tx-carrying RB
adopted on the deployed net. **Do not enable tx-carrying RBs before Phase A adopts an empty one.**

### Phase D — full Linear-Leios (EB + vote + cert) · the end state, CDDL-gated
Enable `--leios-produce`: forge an EB per RB from the mempool, gather BLS votes, aggregate a
certificate, and reference it from a later RB (`certified_eb`). All machinery exists (#7, #8). The
blockers are **interop + freeze**, not bean code: the prototype's `trustNoVerify` cert, everyone-votes
committee, cold-key-derived vote key, and unexposed committee-key registry (bean must speak the demo
wire's vote scheme to have votes *accepted*), and the un-frozen Dijkstra CDDL. This is what makes bean
a *full* Linear-Leios producer rather than an RB-only one — but it is **not** required for the headline
adopted block.

---

## 4. Concrete FIRST implementable step

**Goal:** de-risk the Phase-A flip so it is provably era-correct *before* it goes live, and give the
operator an unambiguous adoption predicate — without disturbing the pv-11 RCA node.

### Step 4.1 — a forge-shape guard test (test code, implementable now)

Add a characterization/regression test that pins the pv-11↔pv-12 forge-shape split, so the flip is a
proven, reversible toggle rather than a leap of faith. This is **test-only** (no production change),
which is what makes it safe to land during a design pass.

- **File:** `consensus/src/test/java/com/zw3rk/bean/consensus/ForgeLoopProtocolMajorArmTest.java`
  (new), beside the existing `ForgeLoopTest` / `DijkstraBlockTest`.
- **Fixtures already present:** golden `consensus/src/test/resources/leios/rb-81117-dijkstra.cbor`;
  helpers `DijkstraBlock.emptyLeiosCertSegment()` (`0x80`), `DijkstraBlock.absentPerasCertSegment()`
  (`0xf6`), `DijkstraBlock.bodyHash(...)`.
- **Assertions:**
  1. Drive `ForgeLoop.forgeSlot` with `protocolMajor = 11` → the forged `cardanoBlock` is the Conway
     union arm **`[7, conway_block]`** (`Era.CONWAY.blockArm()==7`, telescope index 6) and carries **no**
     `leios_cert` segment. (Guards the RCA: pv-11 stays exactly what #172 compares.)
  2. Drive it with `protocolMajor = 12` → the forged block is the Dijkstra arm **`[8, [praos_header,
     4 body segs, leios_cert, peras_cert]]`** (telescope index 7), `leios_cert == 0x80`,
     `peras_cert == 0xf6`, and the recomputed `DijkstraBlock.bodyHash` matches the header's declared
     `block_body_hash` byte-for-byte (self-consistency), matching the `rb-81117` segment shape.
  3. The forged pv-12 header's protocol version reads major **12**, minor 0.
- **Why this and not more:** the arm-8 *encode* path is already proven by `DijkstraBlockTest` /
  `BeanAdoptsForgedDijkstraRbTest`; what is *not yet* explicitly pinned is the **branch selector**
  (`protocolMajor` → arm) as a single, reversible guard. TDD: assert (1) first (green today), then (2)
  — both pass on current code, so this is a **characterization** test that locks the flip's contract
  and fails loudly if a future change perturbs either era's forged bytes.

### Step 4.2 — the live-verification procedure (owner-gated)

A reversible operator flip + a KleioScan adoption predicate. **This is owner-gated** because it costs
the pv-11 RCA measurement window; the agent prepares it and stops.

- **Reversible flip:** in [ops/darwin-2/leios-supervisor.sh](../../ops/darwin-2/leios-supervisor.sh),
  change `--protocol-major 11` → `--protocol-major 12` for a bounded measurement window. The supervisor
  already keeps the prior bundle for instant rollback; revert the flag to restore the RCA baseline.
  (Alternatively run a *separate*, time-boxed pv-12 producer, but the 16 GB box already hosts 3 JVMs at
  `-Xmx3g` — a bounded flip of the existing node is lighter than a 4th JVM.)
- **KleioScan adoption predicate** (oracle: magic-164 is not on Koios). For each forged block, resolve
  its `block_no` in KleioScan's canonical Leios chain and compare the hash:
  - Endpoint: `https://kleioscan.com/api/leios/blocks/<block_no>` (or paginate
    `…/api/leios/blocks?before=<id>`, 50/page — note KleioScan's internal `id ≈ block_no + ~460`, and
    that `?hash=`/`?slot=` filters are **ignored**, so paginate + compare the hash).
  - **ADOPTED** iff KleioScan's canonical block at bean's forged height carries **bean's forged hash**
    (and the next block extends it). **ORPHANED** iff a different hash occupies that height. Reuse the
    box's `watch-forge-adoption-leios.sh` verdict cache; the CSVs (`forge-metrics-leios.csv`,
    `forge-diffusion-leios.csv`) are node-owned — read-only.
- **Success signal:** ≥1 bean-forged pv-12 RB ADOPTED ⇒ the era-version defect was the root cause and
  Phase A is the fix. **Null signal:** all pv-12 RBs orphaned *with* `forge-diffusion` showing peers
  fetched the body (a real fork-choice loss) ⇒ the topology frontier (Phase E) is genuine and next.
  Either outcome is decisive; today's pv-11 data can prove neither.

---

## 5. Non-negotiables & risks

- **Do not break the pv-11 RCA incidentally.** The pv-11 + no-`--leios-produce` config is the #172
  forge-RCA baseline ([../handoff/2026-07-04-forge-provenance-snapshot.md](../handoff/2026-07-04-forge-provenance-snapshot.md)).
  Any pv-12 flip is a **deliberate, reversible, owner-gated experiment** (§4.2), never a side effect.
- **Empty RBs before tx-carrying RBs.** Phase A forges empty blocks; enabling txs before an empty RB
  adopts re-opens #9/#10 orphan classes for no adoption benefit.
- **Leios is best-effort / pre-freeze.** The Dijkstra CDDL, Leios mux IDs, BLS DST/ciphersuite, and the
  cert scheme are **not frozen**; the Musashi net resets periodically (the supervisor wipes + re-syncs
  on a `systemStart` change). Treat every byte-format detail as pin-at-build. Phase D especially chases
  a moving target.
- **`--leios-produce` needs pv-12.** The EB/cert path only rides Dijkstra RBs, so Phase D presupposes
  Phase A. Enabling `--leios-produce` at pv-11 does nothing on-chain.
- **KES expiry (ops).** magic-164 opcerts (period 23) expire ~early Oct 2026 — forging silently stops.
  Orthogonal to this roadmap but the one scheduled maintenance that would zero the adoption experiment.

---

## 6. Sources

- Code: `network-protocols/.../era/Era.java`, `consensus/.../ForgeLoop.java`,
  `consensus/.../leios/DijkstraBlock.java`, `node-app/.../ProducerWiring.java`,
  `node-app/.../leios/LeiosProducerService.java`, `node-app/.../FullNodeMain.java`,
  `ops/darwin-2/leios-supervisor.sh`.
- Tests/fixtures: `DijkstraBlockTest` + `rb-81117-dijkstra.cbor`, `DijkstraRbAdoptionProxyTest`,
  `BeanAdoptsForgedDijkstraRbTest`, `Regression_125_dijkstra_leios_cert_definite_list`,
  `FromGenesisCertStateReplayTest`, `SyntheticLeiosSigmaExactnessTest`, `SyntheticLeiosEtaReorgFoldTest`,
  `LeiosEbCertProducerGateTest`, `EbFoldingBlockSinkTest`, `Regression_129_...eb_spend_not_applied`.
- Specs/research: [../research/leios/cip-0164.md](../research/leios/cip-0164.md),
  [../research/leios/testnet-wire.md](../research/leios/testnet-wire.md),
  [../research/leios/from-genesis-utxo-eb-gap.md](../research/leios/from-genesis-utxo-eb-gap.md),
  CIP-0164 (`cardano-foundation/CIPs`), `input-output-hk/ouroboros-leios`, leios.cardano-scaling.org.
- Live evidence: [../reports/2026-07-03-kleioscan-kalxas-comparison.md](../reports/2026-07-03-kleioscan-kalxas-comparison.md)
  (KleioScan Leios API + the 14.9%-cert-block figure),
  [../handoff/2026-07-03-leios-node-runner.md](../handoff/2026-07-03-leios-node-runner.md),
  [../handoff/2026-07-04-forge-provenance-snapshot.md](../handoff/2026-07-04-forge-provenance-snapshot.md).
</content>
</invoke>

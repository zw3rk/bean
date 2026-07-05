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
[../research/leios/testnet-wire.md](../research/leios/testnet-wire.md). For the crisp "what does bean
*produce* on Musashi today?" answer — bean forges **nil-cert RBs**, not EBs or certificates (EB
production is this roadmap's Phase D / #115) — see
[../research/leios/participation-level.md](../research/leios/participation-level.md) (#159).

---

> **UPDATE 2026-07-04 — the pv-12 flip has since LANDED (Phase A is live).** The
> owner-gated experiment this design pass prepared was executed: the leios producer was flipped to
> `--protocol-major 12` (commit `eb2fbe0bd`), `bean-node.sh`/supervisor reconciled to the live pv-12
> config (`bc65627f9`), and the current live bundle `cardano-bean-00e17ec4b` ships **pv-12 Dijkstra RB
> forge + the #124 single-peer-follow watchdog + the EB-fetch/decode fixes** (`b9b0f7fae`). So bean now
> forges **era-correct arm-8 Dijkstra RBs at pv 12** — the correct era for the Musashi net (KleioScan
> confirms Musashi runs Dijkstra / pv-12). The pv-11-is-live framing below is **historical**: read §0 as
> "the defect we fixed," not the current state.
>
> **The adoption residual is NOT a topology frontier that needs a 2nd magic-164 node to exist.** Musashi
> is a **real multi-SPO Leios testnet** — other SPOs register pools on-chain and forge blocks. bean's gap
> was a **single-peer, fragile `--target` follow** of one known relay, which loses currency the moment
> that link stalls or the network builds off a sibling bean never saw. The fix is (1) the #124 follow
> watchdog (landed — force-reconnect a keepalive-masked stall) and (2) **multi-peer follow of the real
> Musashi SPOs** via `--ledger-peers`/`--peers` (discover magic-164 SPO relays on-chain), tracked as
> **#110** — so bean always forges on, and extends, the network's current tip. EB production (**#115**) is
> the later end-state. Re-read §§1–5 through this lens: "topology frontier / 2nd upstream" is superseded by
> "multi-peer follow the real SPOs + watchdog."

---

## 0. The root cause we fixed, in one line

*(Historical — the flip described here has landed; see the UPDATE banner above.)* The live darwin-2
leios producer **was** running `--protocol-major 11 --leios-wire demo` (no `--leios-produce`), so it
forged **Conway (pv 11) arm-7** blocks and injected them onto a **Dijkstra (pv 12) arm-8** network.
Every forged block was the **wrong era by construction** — a Dijkstra peer's decoder expects the
`[8, dijkstra_block]` union arm, not `[7, conway_block]`, and the header carried protocol major 11 <
the network's enacted 12. So **100% orphan was guaranteed** at the point where bean's block was
rejected — independent of diffusion/topology.

The corrective code **already existed and was tested offline**. `ForgeLoop.forgeSlot` has a complete
`forgeDijkstra` branch, gated on `Era.forProtocolMajor(protocolMajor) == DIJKSTRA` (i.e.
`--protocol-major 12`). The gap between "0% adopted" and "eligible for adoption" was a **deliberate,
reversible one-flag flip**, not new code — and that flip is now **live** (see the UPDATE banner).

### Live command line (post-flip, 2026-07-04)

From [ops/darwin-2/leios-supervisor.sh](../../ops/darwin-2/leios-supervisor.sh), reconciled to the live
pv-12 config (`bc65627f9`):

```
FullNodeMain --network leios --target leios-node.play.dev.cardano.org:3001:164 --db-dir db/leios
  --shelley-genesis <musashi> --producer --pool-keys BEAN1..JAVA9
  --leios-wire demo --protocol-major 12 --listen 3003 --forge-spin-to-boundary ...
```

`--protocol-major 12` is now live (bundle `cardano-bean-00e17ec4b`); `--leios-produce` (EB production,
#115) is still **absent** — that stays a later, first-class experiment (§5). The single-peer `--target`
of one relay is the **fragile follow** the adoption reframe replaces with multi-peer follow of the real
Musashi SPOs (`--ledger-peers`/`--peers`, #110) + the #124 watchdog.

---

## 1. Capability gap table

Legend: **Done** = implemented + tested; **Off** = implemented but not enabled on the live node;
**Partial** = works but with a residual gap; **Gap** = missing.

| # | Capability | State | Evidence (source) | What is missing for adoption |
|---|---|---|---|---|
| 1 | **pv-12 Dijkstra RB forge** (arm-8: 4 Conway body segs + `leios_cert=[]` + `peras_cert=nil`) | **Done (LIVE)** | `ForgeLoop.forgeSlot` `forgeDijkstra` branch; `DijkstraBlock.encode/bodyHash/emptyLeiosCertSegment`; golden `DijkstraBlockTest` (rb-81117), `DijkstraRbAdoptionProxyTest`, `BeanAdoptsForgedDijkstraRbTest`, `Regression_125`; forge-shape guard `a943d67c3` | **Done** — flipped to `--protocol-major 12` on 2026-07-04 (`eb2fbe0bd`; live bundle `00e17ec4b`). The single necessary correctness fix is shipped; bean now forges era-correct arm-8 RBs. |
| 2 | **Era registry / hard-fork refuse gate** | **Done** | `Era.DIJKSTRA(forge=true, codecs=false)`, `highestForgeableProtocolMajor()=12`; `ProducerWiring.refuseForgeForEnactedMajor` | — (already treats Dijkstra as a forge era) |
| 3 | **from-genesis CertState + σ** (leader election, no snapshot) | **Partial** | `ProducerWiring` `fromGenesis` path drives σ from `tracker.poolDistributionForEpoch`; `FromGenesisCertStateReplayTest`, `SyntheticLeiosSigmaExactnessTest`; live: epoch-36 schedule shows `nonzero_sigma_pool_count=2`, 156 leader slots | Only **2 of 20 pools funded** (faucet stake, owner-gated); not stock-oracle cross-verified live; #114 schedule-build defers on churning σ. **Not a blocker for an empty RB** — 2 funded pools already give leader slots. |
| 4 | **from-genesis η (Praos nonce)** | **Done** | `FromGenesisEpochNonce`, `SyntheticLeiosEtaReorgFoldTest`, `FromGenesisEpochNonceTest`; live node folds η, forges, reorgs | — |
| 5 | **RB header protocol-version stamping** | **Done** | `ForgeLoop.headerBody(...protocolMajor, protocolMinor)`; header KES-signed over `serialize'(pvMajor, header_body)` | pv value is whatever `--protocol-major` says — correct once flipped to 12 |
| 6 | **Dijkstra RB *decode*** (follow the chain) | **Partial** | `Era.DIJKSTRA.codecsImplemented=false` but bean follows via the Praos header layout + `DijkstraBlock.decode`; `LeiosFollowTestnetIT` | Follows fine ("Conway-shaped", 0 CborException). Full ledger-level Dijkstra tx decode awaits the **CDDL freeze** — best-effort. Not on the empty-RB path. |
| 7 | **EB production** (`--leios-produce`) | **Off** | `LeiosProducerService` (EB forge from mempool via `LeiosProducerNotifier`, announce+serve via `LeiosProducerStore`/`LeiosRelayStore` mux 18/19); `FullNodeMain.buildLeiosProducerService`; `LeiosProducerServiceTest`, `LeiosT2ProductionIT` | Not enabled (`--leios-produce` absent). Requires pv-12 first (EB/cert only ride Dijkstra RBs). **Tier-3, not on the empty-RB critical path.** |
| 8 | **Committee vote + BLS cert aggregation** (CIP Fait-Accompli) | **Done (off)** | `LeiosCommittee.select`, `LeiosVotingLoop`, `LeiosVoter`, `LeiosSortition`, `BlsVote.genCertFa/verifyCertFa`, `LeiosCertificateAggregator`, `EbCertVerifier.verifyFa`, `FaEbCertifier`; `LeiosEbCertProducerGateTest`, `LeiosVoteBlsTest` (real 48B G1 min-sig, subgroup-checked) | Interop-blocked, not code-blocked: prototype cert is **`trustNoVerify` (mocked)**; prototype committee is **everyone-votes** (not σ_c FA); vote key **derived from pool cold key** (not bean's standalone `make leios-keygen`); committee-key registry per `voter_id` **not exposed**. Tier-3. |
| 9 | **EB→UTxO fold** (apply EB-carried spends) | **Done** | `EbFoldingBlockSink`, `UtxoBlockDiff.of(rbBody, ebTxBodies)`, `LeiosEbApplicator`; `Regression_129`, `EbFoldingBlockSinkTest`; wired under `--leios-wire demo` | Matters only for **tx-carrying** RBs; empty RB has no spends. |
| 10 | **Mempool drain on adopted blocks** | **Done** | `MempoolPruneBlockSink` (+`Test`) | Matters only for tx-carrying RBs (double-spend orphan avoidance). |
| 11 | **Stay-current follow of the network** | **Partial** | `#170` single-peer reorg, `#171` adopt-best-before-forge, `#172-B` EB-decode fix, `#124` follow watchdog (landed); relay forward RL8 (`x.zw3rkpool.com:3003`) | bean follows Musashi over a **single, fragile `--target` link** to one relay. Musashi is a **real multi-SPO net** — the fix is **multi-peer follow of the real SPOs** (`--ledger-peers`/`--peers`, **#110**) + the #124 watchdog, so bean forges on the network's current tip. *(Not a "topology frontier that needs a 2nd node to exist" — other SPO nodes already exist.)* |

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

### Necessary vs sufficient — and the corrected residual

- **pv-12 was *necessary*:** at pv-11, bean's block is the wrong era arm and is rejected before
  fork-choice ever runs. 100% orphan is structural. The flip landed (§0 UPDATE), so this defect is gone.
- **Whether pv-12 is *sufficient* is now measurable** post-flip. The earlier #172 RCA labelled the
  residual a "topology frontier" (a single edge producer losing the propagation race) — but that RCA was
  measured **while bean forged pv-11 arm-7 blocks**, so "13 consumers parked at bean's header, zero
  fetched the body" is *equally consistent* with peers declining a **wrong-era** block at the header. That
  "topology frontier" framing is **superseded**: Musashi is a real multi-SPO net (other producers exist),
  so the residual is not "no one to adopt us" but **currency** — a single fragile `--target` follow lets
  bean forge on a stale/sibling tip the network already extended. The corrective levers are code, not a
  plea for a 2nd endpoint: the #124 follow watchdog (landed) and **multi-peer follow of the real SPOs**
  (`--ledger-peers`/`--peers`, #110), so bean always forges on the network's current tip. Re-measure
  adoption at pv-12 *with multi-peer follow*, not against a "topology frontier" assumption.

---

## 3. Phased roadmap (ordered by what unlocks adoption soonest)

```
Phase A ──▶ (measure) ──▶ Phase E (multi-peer follow, if A alone doesn't adopt)  [code + ops]
  pv-12 empty cert-less RB          │
  (THE headline; LANDED)            ├──▶ Phase B  σ/η robustness + more stake  (widens adoption chances)
                                    ├──▶ Phase C  tx-carrying RB (EB→UTxO + drain)
                                    └──▶ Phase D  full Leios (EB + vote + cert)  [tier-3, CDDL-gated]
```

### Phase A — era-correct forging (pv-12 empty RB) · THE headline · **LANDED 2026-07-04**
Flipped the producer to `--protocol-major 12` so `ForgeLoop.forgeDijkstra` fires: arm-8 RB, four Conway
body segments, `leios_cert=[]`, `peras_cert=nil`, ns8 telescope index 7, header pv 12 (commit
`eb2fbe0bd`; live bundle `00e17ec4b`). Forging **empty** RBs first (no #9/#10 exposure). This moved bean
from "orphan by construction" to "adoption candidate" and produces the data that separates
era-correctness from currency. **Gate (met):** the flip + the KleioScan adoption predicate (§5).
**Exit:** a bean-forged arm-8 RB hash appears in KleioScan's canonical Leios chain at its block height
(ADOPTED), *or* it is orphaned with body-fetch telemetry showing the network extended a **sibling bean's
stale follow never saw** (⇒ Phase E — stay-current multi-peer follow).

### Phase E — stay-current multi-peer follow of the real SPOs · **code + ops**
The corrected residual (not a "topology frontier that needs a 2nd node to exist" — Musashi is a real
multi-SPO net, other producers already forge). bean follows Musashi over a **single, fragile `--target`
link** to one relay, so a stall or a sibling it never saw lets it forge on a stale tip the network
already beat. Levers, in order:
1. **The #124 follow watchdog (landed)** — force-reconnect a keepalive-masked single-peer follow stall,
   so a silently-dead link doesn't strand bean at a stale tip.
2. **Multi-peer follow of the real Musashi SPOs** (`--ledger-peers`/`--peers`, **#110**) — discover
   magic-164 SPO relays on-chain and follow several, so bean always sees and extends the network's
   current tip (the same `MultiPeerFollower` path preview/preprod use). This is the primary lever.
3. A magic-164 relay swarm for reach/redundancy (secondary, ops).

Do **not** loosen the #171 equal-height self-abandon to "win" — it wedged the live node before.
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

## 4. Concrete FIRST implementable step — **DONE**

*(Both steps below have landed: the forge-shape guard test is `a943d67c3`; the pv-12 flip is `eb2fbe0bd`
/ bundle `00e17ec4b`. Kept for provenance.)*

**Goal:** de-risk the Phase-A flip so it is provably era-correct *before* it goes live, and give the
operator an unambiguous adoption predicate.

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
  fetched the body (a real fork-choice loss) ⇒ bean is forging on a stale/sibling tip ⇒ stay-current
  multi-peer follow (Phase E: #124 watchdog + `--ledger-peers`/#110) is next. Either outcome is decisive.

---

## 5. Non-negotiables & risks

- **pv-12 is now the live config; `--leios-produce` is the next gated flip.** The pv-11 baseline the
  original #172 RCA held fixed ([../handoff/2026-07-04-forge-provenance-snapshot.md](../handoff/2026-07-04-forge-provenance-snapshot.md),
  now superseded) has been intentionally retired by the pv-12 flip (`eb2fbe0bd`). The remaining
  **deliberate, reversible, owner-gated experiment** is enabling `--leios-produce` (EB production, #115),
  which presupposes pv-12 — never a side effect of unrelated work.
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

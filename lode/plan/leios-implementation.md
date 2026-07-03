---
type: Plan
title: "Ouroboros Leios (Linear, CIP-0164) — implementation plan"
---

# Ouroboros Leios (Linear, CIP-0164) — implementation plan

> **Purpose.** A step-by-step, reasoned plan to add **Linear Leios** support to
> cardano-bean: first as a correct Leios **follower / relay / wallet-backend** that
> survives and tracks the throughput increase, then as a **validating** node, then
> (owner-gated) as a Leios **voter** and **block producer**. It is the headline
> feature of the **Dijkstra era**, so it **builds on** the Conway→Dijkstra plan.
>
> **Spec basis:** [../research/leios/cip-0164.md](../research/leios/cip-0164.md)
> (CIP-0164 digest — read it first). **Depends on:**
> [dijkstra-hardfork.md](dijkstra-hardfork.md) (M7.1+ Dijkstra wire/follow).
> **Crypto:** the BLS12-381 primitives already exist — `crypto-ffi-sodium/Bls12381`
> (blst-backed); Leios adds only the *signature scheme* over them.
> **Decision:** [ADR-0035](../decisions/0035-leios-architecture.md) (Leios architecture).
>
> **Status:** **M9.0 done; the freeze-independent logic + wire codecs of M9.1–M9.5 all
> landed.** Built + tested (real blst), all governance gates green: the `BlsVote` scheme;
> the wire value types + codecs; the four N2N mini-protocol codecs (`LeiosAnnounce`,
> `LeiosVotes`, `LeiosBlockNotify`, `LeiosFetch`) + RB-field codec; the Fait-Accompli
> `LeiosCommittee` + quorum; `EbCertVerifier` (cert verify), `LeiosVoter` (vote),
> `EbCertifier` (vote→cert); `LeiosParams` (timing); `FreshestFirstFetchPolicy` +
> `LeiosEquivocationGuard` (M9.5) + `LeiosSeenTxSet` (M9.2 reuse set). **What remains is
> the LIVE integration, gated not skipped:** the mux Client/Server drivers + follow-loop
> wiring, the Dijkstra header/block + `ledger-dijkstra` dual-state + mempool resize, the
> forge/vote loops, on-chain key registration, and the devnet/byte-for-byte interop + soak
> gates. These depend on the **CIP-0164/Dijkstra CDDL freeze**, **mux-ID assignment in
> `ouroboros-network`**, and **`ledger-dijkstra` (M7.1+, itself CDDL-gated)** — and on a real
> Leios peer to talk to. **That peer is now imminent:** the **Leios public testnet launches
> ~2026-06-23**, run by a **`cardano-node` 11.x+ Leios release** (IOG) with **Amaru** (PRAGMA)
> tracking (cip-0164.md §11). So the live wiring is gated on *pinning the testnet's published
> wire/CDDL*, not on a peer that doesn't exist — the interop target lands mid-2026; the **mainnet
> fork** is ~Q1–Q2 2027. All wire/ledger byte formats are **pin-at-build** (round-trip-tested
> only) until then; re-pin against the testnet node + golden vectors.

---

## 1. Framing — what "Leios support" means for bean, and the order of operations

bean is **downstream of enactment** (dijkstra plan §1): the network runs the hard fork
and the Leios pipeline; bean's job is to **recognise, fetch, verify, and apply** Leios
artifacts, and — only if operated as an SPO — to **vote** and **produce** them. That gives
a natural, value-ordered staging that mirrors bean's proven `follow → validate → vote →
produce → harden` cadence (M1→M2→M3→M3.x, and M4.5's owner-gating):

| Stage | Role bean gains | SPO-gated? | Hard dependency |
|---|---|---|---|
| **M9.0** Foundation | BLS crypto + Leios value types/codecs (no wire) | no | — (freeze-independent crypto) |
| **M9.1** Passive follow | follow + **verify certs** + apply certified EBs + serve merged N2C | no | M7.1 (Dijkstra follow), M9.0 |
| **M9.2** EB phase-1 validation | full Dijkstra phase-1 of EB txs, dual ledger state, big mempool | no | M7.2, M9.1 |
| **M9.3** Voting | cast BLS committee votes | **yes** | M9.2 |
| **M9.4** Production | forge RB+EB, aggregate certs, serve Leios as responder | **yes** | M9.3 |
| **M9.5** Hardening | fetch-policy hybrid, DoS resilience, throughput soak | no | M9.4 |

**Why this order.** Following safely *already requires* certificate **verification** (an RB
with an invalid `eb_certificate` is invalid — it is consensus-relevant, exactly like the
KES/VRF checks bean does today), which requires the **committee** and **BLS verify**. So the
read-path (M9.0–M9.2) is substantial and delivers the bulk of correctness value (a node that
correctly tracks a 100+ TPS chain). Voting and producing (M9.3–M9.4) are additive SPO
features, owner-gated like M3.x/M4.5.

---

## 2. Spec deltas that drive the work (from cip-0164.md)

1. **RB header gains** `announced_eb` (hash), `announced_eb_size` (`uint32`), `certified_eb`
   (bit); **RB body** may carry an `eb_certificate`. (§3 digest)
2. **EB** = ordered map `tx_hash → tx_size` (`transaction_references`); **tx bodies diffuse
   separately** and are pulled by hash. (§2–3)
3. **Committee** = Fait Accompli, deterministic stake-truncation to `σ_c`, fixed per epoch;
   `voter_id` = descending-stake index; **no lottery**. (§4)
4. **Vote** = BLS sig over `slot_no ‖ eb_hash`; **certificate** = bitfield + aggregate BLS
   sig; **quorum** `Σ stake ≥ τ·total` (τ≈0.75). (§5)
5. **Four pull-based N2N mini-protocols** (LeiosAnnounce/Votes/BlockNotify/Fetch),
   FreshestFirst fetch, eager non-voter prefetch. (§7)
6. **Dual ledger state** (CertRB extends certified-EB state; TxRB extends predecessor-RB
   state), reuse-set `S`, mempool ≥ `2·(S_RB + S_EB-tx)`. (§9)
7. **Timing**: equivocation window `3·L_hdr`; cert deadline `3·L_hdr + L_vote + L_diff`. (§6)

> Every one of these is **pin-at-build** against a frozen CDDL/source commit, with positive
> **and** negative golden vectors (rules 4/8). The marketing wire snippets are prototype, not
> normative (digest §0).

---

## 3. Design — module shape & where Leios lives (→ ADR-0035)

Leios cuts across the network, crypto, consensus, and ledger layers. Keep the established
downward dependency flow and the "files < ~1000 lines / module per concern" discipline by
splitting along the existing seams rather than inventing a monolith:

- **Crypto (no new module — `crypto-ffi-sodium`)** — the BLS12-381 *primitives* already exist:
  `crypto-ffi-sodium/Bls12381` is **blst-backed** (G1/G2 ops, compress/uncompress with subgroup
  checks, hash-to-curve with a DST, the optimal-ate pairing) and native access is already
  **confined** to that leaf per [ADR-0008](../decisions/0008-confine-native-access.md). Leios adds a
  `BlsVote` class there that composes the BLS *signature scheme* (sign / verify / aggregate-sigs /
  aggregate-pks / fast-aggregate-verify / proof-of-possession) **over** those primitives — exactly
  as `Sum6Kes` composes over Ed25519 and `SchnorrBip340` over BC EC (rule 10: orchestrate
  primitives, never roll our own). **No new native module and no flake change.**
- **Wire types + codecs + the 4 mini-protocols → `network-protocols` (new `leios/` package)** —
  this is where every other mini-protocol *and its CBOR codec* lives (`chainsync/`, `blockfetch/`,
  `txsubmission2/`, …), and it depends only on `cbor`/`crypto`/`network-mux`. The wire value types —
  `EndorserBlock`, `LeiosVote`, `LeiosCertificate`, and the RB-header extension — are CBOR wire
  objects, so they belong here as records with `decode`/`encode`, mirroring `BlockHeader`/`BlockView`.
- **Committee + cert-quorum + EB forge/verify orchestration → `consensus` (new `leios/` sub-package)** —
  `consensus` already owns `BlockForge`/`ForgeLoop`/`HeaderValidator`/`LeaderElection` and can read the
  stake distribution (`PoolDistribution`/`StakeSnapshot`). Fait-Accompli `LeiosCommittee`, the vote
  verifier, the `EbCertifier` (aggregate + quorum), and the forge-side EB/vote/cert hooks live here.
- **EB ledger application + dual state + reuse-set + mempool sizing → the era ledger module**
  (`ledger-dijkstra` from M7, sharing `ledger-conway` bits) — `LedgerValidator` is already
  "UTxO in → UTxO out", the right shape for the dual-state pick.

This keeps each new surface inside the module that already owns its concern and preserves the
acyclic layering. **OPEN (ADR-0035):** confirm the four homes above vs. a single dedicated `leios`
module; the table mirrors how `consensus` was extracted (ADR-0009) and is the recommendation.

---

## 4. Integration map — file-level branch points

From the code survey (path → class · method → today → Leios change):

| Path | Class · method | Today | Leios change |
|---|---|---|---|
| **crypto** | new `crypto-ffi-sodium/BlsVote` | `crypto-ffi-sodium/Bls12381` (blst) exposes G1/G2 + pairing + hash-to-curve **primitives**, but no signature scheme | compose `BlsVote.sign/verify/aggregate/fastAggregateVerify/popProve/popVerify` over those primitives |
| **mux** | `network-mux/MiniProtocolId` | N2N IDs 0/2/3/4/8 | add `LEIOS_ANNOUNCE`, `LEIOS_VOTES`, `LEIOS_BLOCK_NOTIFY`, `LEIOS_FETCH` (**pin numbers from ouroboros-network**) |
| **header decode** | `network-protocols` `chainsync/BlockHeader` | Conway 10-field `header_body`; `requireConway()` | in the **Dijkstra** header path, decode `announced_eb`/`announced_eb_size`/`certified_eb`; preserve raw bytes for the hash (existing discipline) |
| **block decode** | `network-protocols` `blockfetch/BlockView` + ledger block body | Conway 4-segment body; Dijkstra CIP-176 body (M7) | parse the RB-body `eb_certificate` when `certified_eb` set |
| **new wire** | `network-protocols/leios/*` | — | `EndorserBlock`, `LeiosVote`, `LeiosCertificate` records + codecs; 4 mini-protocol state machines (Client/Server/Message), mirroring `txsubmission2/` (the relay/pull template) |
| **committee** | `consensus/leios/LeiosCommittee` | — | Fait-Accompli truncation over the epoch stake distribution; `voter_id` map; per-voter weight |
| **cert verify** | `consensus/leios/EbCertVerifier` | header KES/VRF in `HeaderValidator` | BLS aggregate-verify + committee membership + quorum τ + EB-hash binding; an RB with a bad cert is **invalid** |
| **follow** | `node-app` `NodeFollower` | follow RB headers, fetch bodies | on `announced_eb`: drive `LeiosFetch` for the EB + missing referenced txs (FreshestFirst); on a CertRB: verify cert, then apply the EB |
| **EB apply** | `ledger-dijkstra` `LedgerValidator` / new `EbApplicator` | apply RB txs to UTxO | **dual state**: CertRB → apply over the certified-EB state; maintain reuse-set `S` |
| **mempool** | `ledger-conway/Mempool` (4 MiB default) | single-state validation | size ≥ `2·(S_RB+S_EB-tx)`; validate against the EB/RB states; feed EB tx-references |
| **forge** | `consensus` `ForgeLoop`/`BlockForge` | forge a Praos block when VRF-elected | also forge an EB (references up to `S_EB-tx`), set header `announced_eb`; collect votes → `EbCertifier` → embed `eb_certificate` in a later RB before the deadline |
| **vote** | `consensus/leios/LeiosVoter` | — | if on committee & past `3·L_hdr`: validate EB, sign `slot_no‖eb_hash`, emit on `LeiosVotes` |
| **serve (responder)** | `node-app` (full node) + `network-protocols/leios/*Server` | N2N responder set | serve LeiosAnnounce/Votes/BlockNotify/Fetch to peers |
| **N2C merged view** | `node-app/localclient/*` (LocalChainSync, LocalStateQuery) | serve followed Conway chain/UTxO | reflect EB-included txs (merged-block client view); `query utxo`/`tip` already over the kept-current UTxO |
| **params** | `ledger-*/ProtocolParams` | Conway pparams (+Dijkstra 34–37) | add Leios pparams (`L_hdr`,`L_vote`,`L_diff`,`S_RB`,`S_EB`,`S_EB-tx`,`σ_c`,`τ`, per-EB Plutus budgets) |

---

## 5. Staged plan (M9.0 – M9.5) with quality gates

Every stage is **TDD red→green→refactor**, positive **+** negative tests, golden vectors
**ported from upstream** (rule 3: study, don't transliterate), regression test per bug
(rule 9), `make verify-rules` green. DoD = the stated gate **and** the standard
Definition-of-Done (CLAUDE.md).

### M9.0 — Foundation: BLS scheme + Leios value types + committee — ✅ DONE *(freeze-independent; codecs round-trip-only)*
**Goal:** the cryptographic + data substrate, with **zero** change to the running node.
1. **`crypto-ffi-sodium/BlsVote`** composes the BLS *signature scheme* (keygen, sign, verify,
   aggregate-sigs, aggregate-pks, fast-aggregate-verify, proof-of-possession) **over** the existing
   blst-backed `Bls12381` primitives — no new module, no flake change. **Pin the variant
   (min-pk/min-sig) + ciphersuite/DST from `crypto-benchmarks.rs` + cardano-base.** ✅
2. **Leios value types** as pure records + CBOR codecs (no wire yet) in `network-protocols/leios`:
   `EndorserBlock` (`transaction_references` ordered map — preserve insertion order + raw bytes for
   hashing), `LeiosVote`, `LeiosCertificate` (bitfield + agg sig), `LeiosRbFields`. ✅
3. **Fait-Accompli committee** in `consensus/leios`: `LeiosCommittee.select` (stake-truncation to
   `σ_c`) + the quorum check (`Σ stake ≥ τ·total`) — pure, freeze-independent.
4. **Tests:** real BLS via blst (keygen→sign→verify, aggregate verify, tamper/non-member negatives);
   committee selection + quorum (positive + adversarial); CBOR round-trip positive/negative for every
   value type. Golden vectors (blst / ethereum `bls12-381-tests` + crypto-benchmarks) pinned at the
   CDDL freeze.
- **Gate:** builds under the confined native flag; all BLS + committee + codec tests pass;
  **existing node behaviour byte-identical** (nothing is wired in yet); `verify-rules` green.
- **Risk:** lowest. blst is already integrated + stable; only the *codecs* depend on the CDDL freeze
  → kept round-trip-only and unused until M9.1.

### M9.1 — Passive Leios follow *(no voting/producing)* — ✅ **FOLLOW-COMPLETE & LIVE-PROVEN against the testnet.** bean speaks every testnet protocol and decodes/validates every message type it sends, byte-exact:
- **Base:** handshake (magic 164, N2N v14), chain-sync the tip, block-fetch (`LeiosTestnetIT`), keepalive.
- **RB chain:** follow forward + persist to `ChainDb`; the Dijkstra RB **header** parses (Praos layout, `BlockHeader`), and the RB **body** decodes — `DijkstraBlock` splits the 6-segment Dijkstra segwit block (arm 8 = `[praos_header, 4 Conway segs, announced_eb, certificate]`), surfaces the on-chain Leios fields, and **validates `block_body_hash` over all six segments** (`DijkstraBlockTest` golden + `LeiosRankingBlockIT` live, incl. blocks with txs).
- **EB layer (`LeiosNotify` 18 / `LeiosFetch` 19):** EB body download; **EB tx-body download** (`BlockTxsRequest`/`BlockTxs` with indefinite `TxBitmaps` — offer-driven: served only after a `BlockTxsOffer`); **byte-exact EB hashing** (`Blake2b256` of the verbatim eb-map bytes == the offered `ebHash`, verified live); committee-vote decode.
- **Votes are REAL BLS12-381 G1** (48-byte min-sig points), verified via `Bls12381.g1Uncompress` (`LeiosVoteIT` live + `LeiosVoteBlsTest` golden) — correcting the older "DSIGN" snapshot note.
- **Runnable follower** `make leios-follow` (`LeiosFollowMain`): live-follows + persists the RB chain, decodes each RB body (tx count, announce/certify, body-hash ok), downloads EB bodies + tx bodies with EB-hash verification, and tallies votes per EB.

Also: `EbCertVerifier`, `LeiosParams`, the CIP-faithful 4 mini-protocol codecs + drivers, `LeiosFollow` (flag-gated `NodeFollower` consumer, loopback-proven).

**Relay (serving) + keys — done as far as a non-peered node can prove (loopback):** bean serves the
Leios layer too — `DemoLeiosFetchServer` (mux 19) + `DemoLeiosNotifyServer` (mux 18) are IOG's
demo-wire responders; `LeiosRelayStore` is the store-and-forward state (serves by point, honours
`TxBitmaps` selection, feeds the push queue); `LeiosEbFollower` is the reusable follow-into-store
driver (verify-as-you-go). The full **follow → store → serve** pipeline is proven byte-exact across
two hops (`LeiosRelayChainLoopbackTest`: upstream A → bean B → downstream C). `make leios-keygen`
generates the BLS committee voting key (`LeiosVotingKey`), separate from the Preview SPO keys,
no-clobber. The live relay won't *dial* us (peering is owner-gated), so serving is loopback-proven,
not live.

**Still gated (external, not code):** *applying* EB transactions to ledger state needs a ledger
snapshot for the Leios network (magic 164 — none exists for this fresh prototype net) + the Dijkstra
tx codec at CDDL freeze; the *certificate*-quorum path's live leg needs the committee key registry
(not exposed) and an observed on-chain cert format (every sampled RB cert was `null`) — the cert is
`trustNoVerify` upstream anyway, and bean keeps the CIP-faithful `EbCertVerifier`/`EbCertifier`
ready. Block/vote *production* on the testnet is owner-gated (registered stake). The testnet wire is
a **pre-freeze prototype**; the CIP-faithful BLS path is the end state. See
[../research/leios/testnet-wire.md](../research/leios/testnet-wire.md).
**Goal:** bean correctly **follows** a Leios chain — the relay/wallet-backend role at high throughput.
1. **Header recognition:** extend the Dijkstra header codec to read the RB Leios fields.
2. **Mini-protocols (consumer side):** implement LeiosAnnounce, LeiosBlockNotify, LeiosFetch, and
   LeiosVotes as **clients**, mirroring `txsubmission2/` (pull/credit, blocking + non-blocking
   request-next). Register the 4 mux IDs.
3. **Fetch:** on an `announced_eb`, pull the EB body, then the referenced txs **by hash** (reuse
   mempool/seen-tx cache; fetch the gaps via `LeiosFetch` index-batching). **FreshestFirst** policy.
4. **Committee + cert verify:** `LeiosCommittee` (Fait Accompli over the epoch stake distribution
   bean already loads) + `EbCertVerifier`. An RB whose `eb_certificate` fails verify/quorum/binding
   is **rejected** (fail-loud), exactly like a bad header.
5. **Apply:** on a CertRB, after verifying the cert, apply the certified EB's txs to the UTxO via the
   **dual ledger state** (extend the certified-EB state). Keep the reuse-set `S`.
6. **N2C merged view:** LocalChainSync/LocalStateQuery reflect EB-included txs (the kept-current UTxO
   already feeds `query utxo`/`tip`).
- **Gate (DoD):** on a Leios devnet (§7), bean follows across EB-heavy traffic for **≥1 epoch with
  zero divergence** vs a stock-node oracle on `tip` / `query utxo` / applied-EB set; rejects forged
  bad certs; survives an equivocation burst without applying a split EB.

### M9.2 — Leios phase-1 validation of EB contents — ◑ reuse-set + **dual-state applicator logic** landed (`LeiosSeenTxSet`, `LeiosEbApplicator` — generic over the ledger state + a `TxApplier`, with work-reuse; `MergedBlockView` for the N2C view); **concrete `ledger-dijkstra` binding + mempool resize + EB phase-1 rules gated** on the testnet CDDL
**Goal:** don't merely trust a certified EB — **validate** its transactions.
1. **Full Dijkstra phase-1** (UTXO/UTXOW) of every EB-referenced tx against the **EB ledger state**;
   detect conflicts/double-spends (front-running threat); Plutus phase-2 stays deferred (M5), V4
   deferred-authorized (consistent with M7.2).
2. **Dual state + reuse:** finalise the RB-state/EB-state selection in `LedgerValidator`; use the
   reuse-set `S` to skip re-validation of already-seen txs.
3. **Mempool:** grow to ≥ `2·(S_RB+S_EB-tx)`; validate against the dual state; measure revalidation
   cost (the CIP's central cost) within the SPO hardware envelope (6 cores / SSD / 100 Mbps).
- **Gate:** **zero phase-1 divergence** vs the oracle across EB-heavy load for ≥1 epoch on the devnet;
  conflicting-tx scenarios resolve as the oracle does; memory/CPU stay within budget.

### M9.3 — Leios voting *(SPO; owner-gated)* — ◑ vote logic landed (`LeiosVoter`); registration + live voting loop gated
**Goal:** bean participates in the committee.
1. **Voting key:** generate + register the BLS voting key (**pin registration mechanics from upstream
   when defined** — deferred in the CIP).
2. **Vote:** when on the Fait-Accompli committee and past the `3·L_hdr` window, validate the EB (data
   availability + phase-1) and emit a BLS vote over `slot_no‖eb_hash` on `LeiosVotes` (now a vote
   **producer**). Honour equivocation rules (don't vote on / don't relay EBs equivocated ≥2×).
- **Gate:** on a multi-node Leios devnet, bean's votes are **accepted by stock nodes and counted into
  a quorum** that certifies an EB (cross-checked against a node oracle). Owner-gated activation, like
  M3.x.

### M9.4 — Leios block production *(SPO; owner-gated)* — ◑ aggregation + **EB-forge logic** landed (`EbCertifier`, `EbForge` — byte-budgeted EB packing + RB-header announcement) + producer-side mini-protocol servers; **M9 T2 producer wiring (tasks #53–#58) LANDED** (see below); **live RB block-body assembly + KES over the Dijkstra header + byte-for-byte interop gated** on the testnet CDDL/node

> **T2 — EB production + BLS voting + certificate quorum + cert-on-chain (tasks #53–#58, LANDED, offline-gated).**
> The producer-side wiring is complete and offline-proven (the "synthesize soaks" directive); a live
> multi-bean devnet run (magic-42) is the operational confirmation, owner-gated.
> - **T2.1 EB production (#53):** `Mempool.ebTxRefs()` (ordered `EndorserBlock.TxRef` snapshot —
>   `Blake2b-256(rawBody)` + size, mempool order) + `LeiosProducerNotifier` (node-app) — on a forge
>   tick forges the EB via `EbForge.forge(mempool.ebTxRefs(), maxEbTxBytes)` and publishes it.
> - **T2.2 committee from stake (#54):** `LeiosStakeLoader` (consensus) builds a `LeiosRegistry` via
>   `FaCommittee.select` from the active pool-stake map binding each pool's BLS voting key (pools
>   without a key are excluded).
> - **T2.3 EB diffusion (#55):** `LeiosProducerStore` (network-protocols) — the CIP-faithful producer
>   store-and-forward; the `LeiosBlockNotifyServer`/`LeiosFetchServer`/`LeiosVotesServer` serve off
>   it. Loopback-proven: a follower receives the announcement and fetches the EB body byte-identical
>   (`LeiosProducerStoreTest`). (Vote diffusion uses the dedicated CIP `LeiosVotes` protocol, not the
>   demo `LeiosNotify [4]`.)
> - **T2.4 vote loop (#56):** `LeiosVotingLoop` (consensus) — on an EB announcement, after the
>   `3·L_hdr` equivocation window opens, an on-committee pool votes once (via `LeiosVoter.vote`); the
>   vote verifies under `BlsVote.verifyPersistentVote`.
> - **T2.5 cert quorum (#57):** `LeiosCertificateAggregator` (node-app) feeds received votes to
>   `EbCertifier`/`FaEbCertifier`; on quorum finalises a `LeiosCertificate` that verifies under
>   `EbCertVerifier`.
> - **T2.6 cert on-chain (#58, the gate):** `ForgeLoop.setLeiosCertSource(...)` threads the latest
>   cert into the forged Dijkstra RB — replaces the null `leios_cert` (body segment 4) with the encoded
>   certificate when present + within the inclusion deadline, recomputes the body hash, and serves the
>   same bytes in the assembled block. Absent/expired ⇒ null segment (unchanged). The on-chain cert
>   verifies under `EbCertVerifier`.
> - **Gate (offline, first-class):** `LeiosT2ProductionIT` synthesises the full loop with **3 simulated
>   beans** — produce EB → diffuse over a real loopback mux → vote → quorum cert → forge a Dijkstra RB
>   carrying the cert → verify. Deferred (gated): a **live magic-42 multi-bean run**; on-wire header
>   `certified_eb`/`announced_eb` placement (M9.1 header-codec gated — the cert rides body segment 4
>   and the body hash binds it); the **non-persistent (sortition) producer path** end-to-end (the
>   `forRegistry` aggregator + `FaEbCertifier` exist and are unit-tested, but the IT exercises the
>   persistent-only committee).

**Goal:** bean forges Leios artifacts a stock node adopts byte-for-byte (the M3.5 analogue).
1. **Forge EB:** when VRF-elected, forge a Praos RB **and** an EB (references for mempool txs up to
   `S_EB-tx`); set `announced_eb`/`announced_eb_size` in the RB header.
2. **Certify:** collect votes for a previously-announced EB via `EbCertifier`; on quorum, build the
   `eb_certificate` (bitfield + aggregate) and embed it in the next RB body within the
   `3·L_hdr+L_vote+L_diff` deadline; set `certified_eb`.
3. **Responder side:** serve LeiosAnnounce/BlockNotify/Fetch/Votes to peers (eager non-voter prefetch).
- **Gate (M9.4 interop gate):** a stock `cardano-node` on a Leios devnet **adopts bean's RB+EB**, the
  stock committee **certifies bean's EB**, and the cert **lands on-chain** — byte-for-byte
  cross-checked (the inverse of M3.5 / M4.5).

### M9.5 — Hardening, performance, optimisation — ◑ fetch-policy hybrid + equivocation guard landed (`FreshestFirstFetchPolicy`, `LeiosEquivocationGuard`); **throughput soak + live DoS tests gated** on a cardano-node Leios devnet
1. **Fetch policy:** hybridise FreshestFirst to survive non-malicious **protocol storms** (§8 digest);
   tune token/credit flow-control; eager non-voter prefetch in parallel with voters.
2. **DoS resilience:** equivocation refusal, late-release quorum-failure, FA-voter masking topology.
3. **Throughput soak:** sustained ~100+ TPS, EB ~10 MB, against the oracle; resource budget held.
4. **Defer (future):** SNARK proofs, DAS, decoupled IBs, CIP-118 tx-grouping synergy (digest §12).
- **Gate:** sustained-throughput soak with zero divergence; resilience tests pass; resource use within
  the SPO envelope.

---

## 6. Cross-cutting concerns

- **Block-body hash (highest risk).** Whatever composition Dijkstra adopts for `eb_certificate` +
  `peras_certificate` + CIP-176, the **body-hash preimage** must match byte-for-byte (header verify
  *and* forge depend on it). Own it as a dedicated task with a pinned golden vector, exactly as the
  dijkstra plan §6 treats the CIP-176 body hash. **Do not infer it from CDDL comments.**
- **Handshake/versions.** Like the Dijkstra fork, all eras share the N2N version, so following Leios
  blocks needs no new handshake version — but the **Leios mini-protocols are new mux IDs** that both
  peers must support; negotiate, don't assume. Keep N2N support current (toward V16+), N2C toward V23+.
- **Preserve original bytes (CBOR-in-CBOR discipline).** EB hash, tx ids, and the cert's bound message
  hash over **original** bytes, never a re-encode — extend bean's existing tag-24 discipline to EBs/votes.
- **Virtual threads.** The overlapping Leios pipelines (announce→fetch→vote→certify) map onto bean's
  virtual-thread mini-protocol model; keep mutable state (vote pools, reuse-set, in-flight fetches)
  confined behind documented contracts (CLAUDE.md functional-style rules).
- **Era registry.** Add a `leiosEnabled()` (or per-era Leios codec facade) to the `Era` model so the
  follow/serve/forge seams dispatch Leios behaviour by era tag, not a hard-coded flag — the same
  pattern M7.0 established for Conway/Dijkstra.

---

## 7. Testing & cross-check strategy

- **Golden vectors from upstream** (rules 4/8): BLS from blst / ethereum `bls12-381-tests` +
  `crypto-benchmarks.rs`; EB/vote/cert/merged-block CBOR from CIP-0164 Appendix B + `ouroboros-leios`;
  header/body/translation from `ouroboros-consensus` once Dijkstra+Leios examples exist. Pin the
  upstream commit in each vector.
- **Leios testnet + devnet.** The **public Leios testnet (~2026-06-23)** runs a `cardano-node` 11.x+
  Leios release (IOG) with **Amaru** (PRAGMA) tracking — the first real wire peer + cross-check oracle
  (cip-0164.md §11). Pull that release's CDDL + observe its wire to **re-pin** bean's pin-at-build
  codecs, then run bean as a follower against the testnet. For controlled tests, also extend the
  Conway/Dijkstra `create-testnet-data` recipe to a local multi-node Leios devnet; run bean as
  follower → voter → producer.
- **Oracle cross-check.** Reuse the soak harness ([m6-soak-crosscheck](../runbooks/m6-soak-crosscheck.md)):
  bean vs a stock node, gating ≥1 epoch of zero divergence on tip/pparams/utxo **and** on the
  applied-EB / certificate set under EB-heavy load.
- **Adversarial suite.** Port the `sim-rs` attack scenarios (equivocation, late-release, tx-withholding,
  protocol-storm) as negative tests; assert bean refuses split/late/withheld EBs and never applies an
  uncertified or under-quorum EB.
- **Interop gates.** M9.4 = a stock node adopts bean's RB+EB+cert (M3.5/M4.5 inverse).

---

## 8. Risks & the in-flux discipline

1. **CDDL/wire pre-freeze** → build M9.0's *crypto* now (blst is stable); **gate all codecs** on the
   Leios+Dijkstra CDDL freezing; re-pull + re-pin immediately before each codec; positive+negative
   golden tests always.
2. **Mux IDs unassigned** → pin from `ouroboros-network` `NodeToNode` when published; don't invent.
3. **BLS variant/ciphersuite/DST/PoP unspecified** → pin from `crypto-benchmarks.rs`/cardano-base; the
   `BlsVote` API (over the existing blst `Bls12381`) is stable regardless, only the scheme parameters move.
4. **Block-body composition (Leios+Peras+CIP-176)** → the body-hash task (§6) is the single
   highest-risk detail; golden-vector it before any forge/verify code.
5. **Voting-key registration deferred in spec** → M9.3 tracks upstream; structurally decode/verify
   first, register second.
6. **Mempool/ledger cost** → the dual-state revalidation is the CIP's known cost centre; measure early
   (M9.2) against the SPO hardware envelope; lean on the off-heap UTxO (ADR-0010) to keep the enlarged
   mempool/state off-heap.
7. **Linear vs full Leios** → scope is **Linear only**; decoupled IBs are explicitly deferred (digest §12).

---

## 9. Sequencing & timing

1. **Now (freeze-independent):** M9.0's **`BlsVote` scheme (over the existing blst `Bls12381`) +
   value types + committee** — high value, zero spec risk, unblocks every later stage.
2. **Near the Dijkstra/Leios CDDL freeze:** M9.1 (follow) → M9.2 (validate), against pinned frozen
   CDDL, on a Leios devnet. These are the survive-and-track-throughput core for bean's relay/wallet role.
3. **As an SPO, owner-gated:** M9.3 (vote) → M9.4 (produce) → M9.5 (harden).

The mainnet Dijkstra fork is ~Q1–Q2 2027 (community estimate), so the runway goes to M9.0 and to
tracking the spec to freeze — **not** to chasing a moving CDDL.

---

## 10. Open questions / decisions for ADR-0035

- **Module shape (§3):** the four-home split (crypto-ffi-sodium·BlsVote / network-protocols·leios /
  consensus·leios / ledger-dijkstra) vs a single `leios` module — recommendation is the split; confirm.
- **Follow-only acceptance:** is M9.1+M9.2 (follow + validate, no voting/producing) the acceptable
  "bean survives & tracks Leios" milestone for the relay/wallet role, deferring M9.3/M9.4 indefinitely?
- **Cert verification on the read path:** confirm bean must fully verify the `eb_certificate` to accept
  an RB (treated here as consensus-relevant — recommended), vs. trusting the chain like a light client.
- **Peras co-shipping:** if CIP-140 lands with Leios in Dijkstra, the header/body + cert surface grows;
  track the Dijkstra shortlist outcome and fold Peras header/cert work into M9.1/M9.4 if so.
- **Mempool architecture:** simple enlargement vs split-mempool / DAG (digest §9) — start with
  enlargement + reuse-set, revisit if M9.2 measurements demand it.

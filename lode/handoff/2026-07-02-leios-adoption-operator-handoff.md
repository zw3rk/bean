---
type: Report
title: "Handoff — leios block-adoption: operator + node-operator pickup (B3.2 Tier-1 / B3.3 / B3.5)"
date: 2026-07-02
---

# Handoff — leios block adoption: what a leios-node operator needs to do

The bean-side of [leios-block-adoption-milestone.md](../plan/leios-block-adoption-milestone.md) is
implemented and tested offline; leios-m8's full `gradle test` is green. This note tells the operator
(who has a **leios prototype node**) exactly what remains — one bean-code item + the live/operator
gates — and how to run them. It is a pickup note, **not** a new capability claim: nothing below is
"proven on the real net" — those are the gates the operator run confirms.

## Landing state
- **Branch:** `leios-m8` (worktree `.claude/worktrees/wobbly-tumbling-treasure`). Not pushed.
- **Key commits (this workstream):** offline gates `79b50f573`/`3895e0e4c`/`e4b86567b`/`7aac98f4d`;
  B3.4b wiring `6c3dfa0a5`/`718b34efc`; automated adoption `a2499c4b1`; leios-m8 test fix `b7611ecf4`.
- **Verification run:** full `gradle test` across every module on leios-m8 = **0 failures**; the
  offline leios gates below are green.

## Read first
- [leios-block-adoption-milestone.md](../plan/leios-block-adoption-milestone.md) — the tiered plan +
  status table.
- [../plan/leios-participation.md](../plan/leios-participation.md) — the participation levels + the
  bean-code / owner-gated / freeze-gated gate table + the `make leios-*` commands.
- [../plan/multi-bean-devnet-recipe.md](../plan/multi-bean-devnet-recipe.md) — the local magic-164
  devnet + the Tier-0 bean↔bean mesh (`db/dev2bean-run.sh`).
- [../research/leios/testnet-wire.md](../research/leios/testnet-wire.md) — the deployed prototype's
  demo wire vs bean's CIP wire (this is why the item below matters).
- [../research/leios/from-genesis-utxo-eb-gap.md](../research/leios/from-genesis-utxo-eb-gap.md) — the
  EB→UTxO gap B3.4b closes.

## Accepted state (bean code, done + tested offline)
- **Election (σ/η):** from-genesis σ + η reconstructed + gated — `SyntheticLeiosSigmaExactnessTest`,
  `SyntheticLeiosEtaReorgFoldTest`, `FromGenesisEpochNonceTest`.
- **RB forge + adoption:** bean forges Dijkstra arm-8 RBs; a peer's Praos header check accepts them
  (`DijkstraRbAdoptionProxyTest`) and a **second bean adopts a forged RB chain** in-process
  (`BeanAdoptsForgedDijkstraRbTest`).
- **EB→UTxO fold (CIP wire):** fetched EB tx bodies are captured + folded at RB adoption
  (`EbFoldingBlockSink`, `Regression_leios_eb_fetch_folded_at_adoption`,
  `LeiosProducerServiceEbCaptureTest`).
- **EB/vote/cert:** producer path EB→quorum→certificate→verify (`LeiosEbCertProducerGateTest`, plus
  `EbCertVerifierTest`/`FaEbCertifierTest`/`BlsCertFaTest`).
- **Mempool drain (#9):** `MempoolPruneBlockSink` (on `fix/leios-mempool-drain`; verified, not
  duplicated).

## The ONE remaining bean-code item (be honest about it)
**Demo-wire EB consumer → fold bridge.** The B3.4b fold triggers on the **CIP** wire (mux 16-19):
`NodeFollower` runs `LeiosFollow.start` → `ebFetched` → `LeiosProducerService` capture →
`EbFoldingBlockSink` fold. But the deployed prototype speaks the **demo** wire (mux 18/19), where
`NodeFollower` only **serves** (`DemoLeiosFetchServer`) and never **consumes** — `FullNodeMain` passes
the sink only for CIP (`leiosSink = shouldOpenCipLeios(...) ? leiosProducer.sink() : null`). So a
`--leios-wire demo` producer does not fetch peers' EBs, `ebFetched` never fires, and the EB→UTxO fold
does not run on the live magic-164 path.

- **What to add:** run the demo EB consumer inside the producer's follow (the pattern in
  `LeiosFollowMain.startEbLayer` / `LeiosEbFollower.followInto`, mux `DemoLeiosNotify` 18 +
  `DemoLeiosFetch` 19) and feed each fetched `(eb, txs)` to `LeiosProducerService.sink().ebFetched(...)`
  (or back `EbFoldingBlockSink`'s `ebTxsForSlot` with the demo `LeiosRelayStore` keyed by slot).
- **Scope:** bounded; touches `NodeFollower` (coordinate with `fix/leios-mempool-drain`, same follow
  seam) + `FullNodeMain`. Offline-testable via a loopback (a demo producer serves an EB → the demo
  consumer fetches → assert `ebTxsForSlot` populated → `EbFoldingBlockSink` drops the input), using
  `DemoLeiosRelayLoopbackTest`/`LeiosEbFollowerLoopbackTest` as templates. Full correctness is
  confirmed only against the live prototype.
- **Interim:** run the producer with `--leios-wire cip` if the peer speaks CIP; on the demo-only
  prototype, forge **empty** RBs (no EB spends ⇒ the fold is not needed) until this bridge lands.

## Operator runbook

### Prereqs (the operator provides)
- The **leios prototype node** (you have it) reachable, and bean peered to it (topology i or dial).
- bean pool keys: cold + VRF + a fresh **KES + opcert** for magic-164 (own key-period counter — do
  not reuse preview/preprod opcerts) + a **BLS vote key** (`make leios-keygen`). Keys policy: share
  cold+VRF across testnets, separate hot keys per net (see `keys/README.md` / the milestone plan).
- **Faucet stake** delegated to the bean pool on magic-164, and the pool **registered on-chain**
  (cold/VRF/KES + the BLS vote key). This is the gate for VRF election + committee membership.

### B3.2 Tier-1 — the prototype node adopts a bean RB (local devnet, no public stake)
1. Stand up a local magic-164 devnet (your prototype node + bean); or point bean at the prototype.
2. Run bean as a producer, forging **empty** Dijkstra RBs:
   `nix develop -c make node NETWORK=<magic-164 target>` with `--producer --leios-produce --listen
   <port> --leios-wire demo --protocol-major 12` (bean is elected via the from-genesis σ/η once it has
   stake on the devnet).
3. **Accept:** the prototype node **decodes + validates + extends** bean's forged RB (its selected
   chain contains bean's block hash; no decode/validation error). This is the M3.5-inverse.

### B3.3 — real-net RB adopted (the ★ headline; live, owner-gated)
1. With faucet stake + registration + peering on the **deployed** magic-164 net, run the same producer.
2. **Accept:** a bean-forged RB appears on the deployed chain and ≥k confirmations extend past it
   (oracle: the prototype node's chain / an explorer). Start with **empty** RBs (no EB-fold dependency);
   move to tx-carrying RBs only after the demo-wire bridge above lands.

### B3.5 — full leios (EB + votes + cert; live prototype)
1. `--leios-wire demo` for prototype interop; bean produces an EB, casts + gathers BLS votes, forms a
   certificate, references it from its RB.
2. **Accept:** an EB bean produced is certified (quorum) and its RB adopted. **Key unknown:** the live
   prototype's vote acceptance (its committee-key registry is not exposed — `leios-participation.md`
   §Level 2). bean's cert is the CIP Fait-Accompli scheme; the prototype uses everyone-votes +
   `trustNoVerify` — interop is via the demo wire.

## Verification already run (offline)
- `gradle test` (all modules, leios-m8): 0 failures. The specific leios gates:
  `SyntheticLeiosSigmaExactnessTest`, `SyntheticLeiosEtaReorgFoldTest`, `DijkstraRbAdoptionProxyTest`,
  `BeanAdoptsForgedDijkstraRbTest`, `EbFoldingBlockSinkTest`,
  `Regression_leios_eb_fetch_folded_at_adoption`, `LeiosProducerServiceEbCaptureTest`,
  `LeiosEbCertProducerGateTest` — all green.

## Do NOT claim
- Do **not** claim bean produces adopted blocks on the real magic-164 net — that is B3.3, unrun (no
  faucet stake / live peering yet).
- Do **not** claim EB-carried spends fold on the **demo** wire until the consumer bridge above lands —
  today it folds on the **CIP** wire only (offline-tested).
- Do **not** reuse a preview/preprod opcert for magic-164 (KES period mismatch → 0 blocks).

## Next safe move
Implement the demo-wire EB-consumer→fold bridge (the one bean-code item), with a loopback test; then
the operator runs B3.2 Tier-1 on a local devnet (empty RBs first, then tx-carrying) before the
deployed-net B3.3.

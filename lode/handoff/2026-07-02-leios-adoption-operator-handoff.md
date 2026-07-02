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
- **EB→UTxO fold (both wires):** fetched EB tx bodies are folded at RB adoption via `EbFoldingBlockSink`
  — sourced by `producer.ebTxsForSlot` (CIP) or `demoLeiosStore.txsForSlot` (demo). Tests:
  `Regression_leios_eb_fetch_folded_at_adoption`, `LeiosProducerServiceEbCaptureTest`,
  `LeiosRelayStoreTxsForSlotTest`.
- **EB/vote/cert:** producer path EB→quorum→certificate→verify (`LeiosEbCertProducerGateTest`, plus
  `EbCertVerifierTest`/`FaEbCertifierTest`/`BlsCertFaTest`).
- **Mempool drain (#9):** `MempoolPruneBlockSink` (on `fix/leios-mempool-drain`; verified, not
  duplicated).

## Bean-code status: COMPLETE — the demo-wire bridge landed (2026-07-02, commit `6e065f9f1`)
The demo-wire half of B3.4b is now implemented. On `--leios-wire demo`, `NodeFollower` **consumes**
the peer's EBs (`LeiosEbFollower.followInto`, initiator mux 18/19) into the `LeiosRelayStore` it also
serves from (follow → store → {serve, fold}); `LeiosRelayStore.txsForSlot` exposes the fetched tx
bodies by the EB's announce slot; and `FullNodeMain` backs `EbFoldingBlockSink` with
`producer.ebTxsForSlot` (CIP) **or** `demoLeiosStore.txsForSlot` (demo). So the EB→UTxO fold now runs
on **both** wires. Guarded by `--leios-wire demo`, so no change off the demo path; full
`network-protocols` + `node-app` test suites are green.

**No remaining bean-code item.** The only residue is operator/infrastructure execution (below) —
including the **live confirmation** that the demo consumer fetches + folds correctly against the real
prototype. Offline coverage: `LeiosRelayStoreTxsForSlotTest` (the fold source) + `EbFoldingBlockSinkTest`
+ `Regression_leios_eb_fetch_folded_at_adoption` (the fold) + the existing demo loopback tests (the
consumer); the live wire is what the operator run confirms.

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
2. Run bean as a producer — the harness is `make node` + `NODE_EXTRA_ARGS` (forwarded verbatim to
   FullNodeMain by `run-node.sh`):
   `nix develop -c make node NETWORK=<leios-host:3001:164> NODE_EXTRA_ARGS="--producer --leios-produce
   --leios-wire demo --listen <port> --protocol-major 12"` — start with **empty** RBs (bean is elected
   via the from-genesis σ/η once it has stake). See `leios-participation.md` for the magic-164
   from-genesis specifics.
3. **Accept:** the prototype node **decodes + validates + extends** bean's forged RB (its selected
   chain contains bean's block hash; no decode/validation error). This is the M3.5-inverse.

### B3.3 — real-net RB adopted (the ★ headline; live, owner-gated)
1. With faucet stake + registration + peering on the **deployed** magic-164 net, run the same producer.
2. **Accept:** a bean-forged RB appears on the deployed chain and ≥k confirmations extend past it
   (oracle: the prototype node's chain / an explorer). Start with **empty** RBs; tx-carrying RBs are
   supported too now (the EB→UTxO fold is wired on both wires).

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
- The EB→UTxO fold is wired on **both** CIP and demo wires (code, offline-tested); its live behaviour
  against the real prototype is operator-verified, not yet observed on-chain.
- Do **not** reuse a preview/preprod opcert for magic-164 (KES period mismatch → 0 blocks).

## Next safe move
The bean-code is complete. The operator runs **B3.2 Tier-1** on a local devnet (empty RBs first, then
tx-carrying — the demo EB→UTxO fold is now wired), then the deployed-net **B3.3** (the headline), then
**B3.5** live vote/cert interop.

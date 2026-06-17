---
type: Plan
title: "Block-producer readiness — what's missing, and the plan to get there"
---

# Block-producer readiness — what's missing, and the plan to get there

> Status: plan (2026-06-14). Supersedes the implicit "M3 done ⇒ we are a block
> producer" reading of the roadmap. Cross-refs: [roadmap](../roadmap.md),
> [audit-2026-06-12](../audit-2026-06-12-security.md),
> [audit-2026-06-13](../audit-2026-06-13-security.md),
> ADR-[0009](../decisions/0009-extract-consensus-module.md)/[0010](../decisions/0010-off-heap-ledger-storage.md)/[0012](../decisions/0012-era-agnostic-architecture.md).

## 1. The honest gap

The roadmap marks **M3 — Block-producing SPO** *done* and the M3.5 gate
*passed*. That is true but narrow. What M3/M3.5 actually proved:

- `ForgeServeMain` can **forge** a Conway block — VRF leader election, KES
  signature, operational cert, body hash, `[7, conway_block]` envelope — that a
  stock `cardano-node` **adopts byte-for-byte** on a private devnet, and over N2N
  diffuses a tx submitted through our N2C socket (M4.5).

What M3 did **not** build is the *validating substrate* a node needs to forge
**safely** on a live network. Reading the code confirms three structural facts:

- **Forge and follow are two separate programs with separate state.**
  `ForgeServeMain` (`node-app/.../forge/ForgeServeMain.java`) creates a throwaway
  temp `ChainDb`, hardcodes `sigma = 1/1` ("the sole pool holds all active
  stake"), takes the epoch nonce as a **static CLI argument**, and runs a
  ledger-less `Mempool.witnessesValid`. `FullNodeMain` follows + serves N2C but
  **does not forge**. Neither maintains the consensus/ledger state a producer
  must derive from the chain itself.
- **The follow path validates in *monitor mode* only.**
  `NodeFollower.persistRolledForwardBlock` calls `HeaderMonitor.check()` and
  `BlockValidator.check()` to **log** divergences and **never reject**
  (`NodeFollower.java:287-306`). `HeaderMonitor`'s Javadoc is explicit: it
  validates *within the snapshot epoch* and **pauses at the first epoch
  boundary** because per-block nonce evolution + per-epoch pool-distribution
  refresh are "the next increment" (CONS-1 / CONS-9).
- **There is no chain selection.** `ChainDb` extends the chain only if a block's
  `prevHash` matches the current tip and rolls back only inside the volatile
  fragment (`ChainDb.java:27-38`). Fork choice is **delegated entirely to the one
  peer** we follow.

### Target definition

A **proper block-producing node** is one continuously-running process that:

1. **follows and validates** every header and block (Praos header validation +
   ledger phase-1 + phase-2 **enforced**, not logged);
2. **maintains the full consensus + ledger state** across epoch boundaries
   (epoch nonce η, stake-distribution snapshots, pots/rewards, cert/pool/DRep/
   governance state) **derived from the chain**, not frozen at a bootstrap
   snapshot;
3. **selects the best chain** among multiple peers (Praos longest-chain + the
   tiebreak), reorging to a common ancestor when needed; and
4. **forges on that validated tip** when its pool is elected — with the *live*
   η and σ, KES key evolved to the right period, and a valid operational-cert
   counter — safely enough to run **unattended** on a live network.

Everything below is the distance between "(1)–(4)" and where we are.

## 2. What's missing (gap list)

Grouped, with severity and current status. IDs in parentheses are the audit
findings that already track a slice of the gap.

| # | Gap | Sev | Status today |
|---|-----|-----|--------------|
| **G1** | **Live consensus state across epochs** — nonce evolution (`PraosNonces.applyBlock/tickEpoch`, candidate freeze at the randomness-stabilisation window) wired into the follow loop; epoch nonce η recomputed at each boundary. (CONS-9) | CRIT | Machinery exists (`PraosNonces`, `Nonce`); follow path uses the **snapshot's** η and **pauses at the epoch boundary**. Not maintained live. **Soak-confirmed 2026-06-15:** 0 header-validation divergences in the snapshot epoch, **100% past the first boundary** across 5 epochs — the boundary-precise, all-producers signal of a wrong self-evolved η ([g1-nonce-soak](../research/consensus/g1-nonce-soak-2026-06-15.md)). Gates G3. |
| **G2** | **Full ledger state beyond UTxO** — `CertState`: stake credentials, delegations, pools, deposits; DRep + governance state; pots + rewards; the stake-snapshot rotation (mark→set→go) that feeds the per-epoch pool distribution `pd`. (TX-5, TX-7) | CRIT | Only UTxO is tracked (from the Mithril snapshot). Governance **enactment** is code-complete + real-data-verified (increment 6); the rest of CertState is absent. Rewards math is bit-exact **offline** ([rewards.md](../research/ledger/rewards.md)); live across epochs once a bootstrap **`nesBcur`-seed** bug was fixed — it discarded the snapshot epoch's per-pool block counts, collapsing `nesBprev` at the first boundary and under-crediting rewards → a sporadic σ-too-low drift ([g1c-rewards-block-count-seed](../research/consensus/g1c-rewards-block-count-seed.md)). |
| **G3** | **Header validation *enforced*** (CONS-1/5/10) — extend validation past the epoch boundary; add per-pool **operational-cert counter** state (`m ≤ n ≤ m+1`); reject future **protocol-version** headers; flip monitor → enforce behind a zero-divergence gate. | CRIT | Monitor-only, snapshot-epoch-only. Depends on G1+G2 (σ needs the live pool distribution; ocert validity needs the registered-pool set). |
| **G4** | **Phase-1 ledger validation completed + *enforced*** (CONS-2) — finish the missing rules: `maxTxExUnits`/`maxValSize`/`maxCollateralInputs` (TX-8), script-witness presence/absence (TX-9/TX-10), reference-script fee + 200 KB cap (TX-3); flip monitor → enforce. | HIGH | Monitor-only; several phase-1 rules unmodelled. Reject-divergence risk until each is oracle-checked. |
| **G5** | **Plutus phase-2 in the ledger (M5)** — wire the conformance-complete UPLC/CEK engine into validation: build the `ScriptContext` (V1/V2/V3), budget against per-tx/per-block `ExUnits`, collateral-on-failure, **recompute** `is_valid` instead of trusting it; admit script txs to the mempool. Fix the phase-2-gated crypto edges (CRY-3 uncompressed ECDSA key, CRY-4/CRY-5 BLS/Schnorr subgroup + native binding). | HIGH | UPLC engine is 999/999 conformance + byte-exact vs canonical `uplc`, but **not wired into ledger validation**. Mempool currently **refuses** all script txs (TX-1). A node that can't evaluate scripts cannot validate any real Preview/mainnet block. |
| **G6** | **Chain selection + multi-peer** — Praos fork choice (longest chain by `BlockNo`, then the tiebreak: same-issuer higher opcert no., then lower leader-VRF), bounded by k; reorg to common ancestor with ledger rewind + re-apply; follow **multiple** peers with peer selection and **robust reconnect**. | HIGH | None. Linear extension + single-peer follow; the Preprod soak already surfaced a **no-reconnect** stall on relay drop. |
| **G7** | **Unified validating producer** — one process that follows + validates + maintains state + **forges on the validated tip** with the live η and σ, KES evolution across a KES-period boundary, and operational-cert counter lifecycle. Subsume `ForgeServeMain`'s devnet driver into the real node behind a `--producer` flag. | HIGH | Forge is a separate devnet cross-check driver with hardcoded σ=1, static η, ledger-less mempool, throwaway ChainDb. |
| **G8** | **Scale + operability (mainnet)** — off-heap UTxO to RSS < 1 GB (ADR-0010, M6a in progress); correct **restart/resume** (STOR-2 fast resume, the overlay-gap postmortem); KES rotation + opcert-renewal runbook; metrics/health endpoint; idle/keepalive timeouts (MUX-3). | MED | Off-heap UTxO Stage 1 done; restart has a safety-net (reset-to-snapshot) but no fast resume; ops surface thin. Preview/Preprod don't need off-heap; mainnet does. |

Module boundaries (ADR-0008 `crypto-ffi-sodium`, ADR-0009 `consensus`) are a
**precondition** for reasoning cleanly about G1–G7 — the consensus code (header
validation, leader election, forge) still lives inside `ledger-conway`, and the
two must layer correctly (consensus → ledger, native confined to leaves) before
we grow them.

## 3. The plan (phases + gates)

Ordered by dependency. Each phase ends at a **gate** — an objective,
oracle-anchored check — and no phase flips a validator from monitor to enforce
before its zero-divergence soak is green (enforcing early risks a self-inflicted
chain split — `HeaderMonitor`'s Javadoc already warns this).

### Phase 0 — Foundations: module boundaries
Execute [module-boundaries-refactor](module-boundaries-refactor.md): extract
`crypto-ffi-sodium` (native confined to one leaf, ADR-0008) and `consensus`
(header validation + leader election + forge out of `ledger-conway`, ADR-0009).
Behaviour-preserving.
**Gate:** all existing tests green; `--enable-native-access` granted only to the
native leaf + app; dependency graph flows downward (consensus → ledger → crypto).

### Phase 1 — Live consensus + ledger state across epochs *(the keystone)*
The single largest piece; G3–G7 all gate on it.
- **1a — nonce live:** wire `PraosNonces.applyBlock` per followed header and
  `tickEpoch` at the boundary; freeze the candidate nonce at the
  randomness-stabilisation window; recompute η at each epoch boundary. Remove
  `HeaderMonitor`'s "pause at boundary."
- **1b — stake distribution live:** build `CertState` (stake-cred
  registration, delegation, pool registration/retirement, deposits) from the
  snapshot + followed blocks; maintain the **mark→set→go** snapshot rotation and
  derive the per-epoch pool distribution `pd` used for leader election (the
  ~2-epoch-delayed *active* stake — exact mark/set/go wiring per
  [snapshot-format.md](../research/ledger/snapshot-format.md)).
- **1c — pots/rewards live:** apply the epoch-boundary reward update + deposit
  refunds (wire the offline-verified [rewards.md](../research/ledger/rewards.md)
  math into the live tick).
- **1d — governance live:** integrate the increment-6 governance enactor +
  DRep/committee state and parameter enactment into the maintained state.

**Gate — epoch-boundary state cross-check (new harness §4.3):** across ≥2 real
epoch boundaries on Preview *and* Preprod, bean's derived η, per-pool stake
distribution `pd`, pots, and reward update match the cardano-node oracle and the
snapshot-stored `headerState`/`epochState` values. This is the make-or-break
correctness gate for the whole producer.

### Phase 2 — Enforce header validation (CONS-1/5/10)
With live η + σ from Phase 1: extend `HeaderMonitor`/`HeaderValidator` past the
epoch boundary; add per-pool operational-cert counter state (`m ≤ n ≤ m+1`,
matching `NoCounterForKeyHashOCERT`); reject headers whose declared protocol
version exceeds the active major version.
**Gate:** zero header-validation divergences over ≥N epochs in monitor mode on
Preview + Preprod (the leadership-schedule cross-check, §4.4, is green every
epoch) → flip to **enforce** behind a flag; the mutated-header chaos corpus
(§4.5) is rejected.

### Phase 3 — Complete + enforce phase-1 ledger validation (CONS-2)
Finish TX-3/TX-8/TX-9/TX-10 (and the residual set-typed dup checks beyond
TX-14); run the phase-1 monitor-mode soak to zero divergences; flip to enforce.
**Gate:** zero phase-1 divergences over ≥N epochs; the invalid-tx chaos corpus
(§4.5) is rejected with the right error class; no false-reject of any real tx.

### Phase 4 — Plutus phase-2 in the ledger (M5)
Wire the UPLC engine into validation: `ScriptContext` builder (V1/V2/V3), cost
budgeting vs per-tx/per-block `ExUnits` (the variant-E cost model already
vendored), collateral-on-failure, recompute `is_valid`; fix CRY-3/4/5; admit
script txs to the mempool.
**Gate — phase-2 differential (§4.3 extension):** replay every script tx in a
corpus of real Preview/Preprod blocks; bean's `is_valid` *and* `ExUnits` match
the chain over ≥N epochs, zero divergence. (Backed by the existing 999/999
conformance + canonical-`uplc` oracle.)

### Phase 5 — Chain selection + multi-peer
Implement candidate-chain fork choice (longest `BlockNo`; tie → same-issuer
higher opcert no. → lower leader-VRF), bounded by k; reorg to common ancestor
with ledger rewind + re-apply; follow multiple peers with peer selection and
robust reconnect (fixes the Preprod no-reconnect stall). Research-first with a
[REVIEW.md](../research/) reconciliation (rule 11) before coding the tiebreak —
get the exact ordering from ouroboros-consensus, don't infer it.
**Gate — fork-choice harness (§4.6):** on synthetic competing chains and
replayed real reorgs, bean selects the **same tip** as cardano-node; a
multi-peer soak survives a deliberate peer drop without stalling.

### Phase 6 — Unified validating producer
One process: follow + validate + maintain state + forge on the validated tip
with live η/σ, KES evolution across a KES-period boundary, opcert counter
lifecycle. Fold `ForgeServeMain` into the real node behind `--producer`.
**Gate — multi-node producing devnet (§4.7):** a private Conway devnet with bean
**and** a stock node both producing runs ≥2 epochs including a KES-period
boundary and an epoch boundary; both converge on one chain; every bean block is
adopted with **zero orphans** attributable to bean; the leadership-schedule
cross-check matches every epoch.

### Phase 7 — Scale + mainnet operability *(parallels 1–6; mainnet-only)*
Off-heap UTxO to RSS < 1 GB (M6a ladder, ADR-0010); fast restart/resume
(STOR-2); KES rotation + opcert-renewal runbook; metrics/health; idle/keepalive
timeouts (MUX-3).
**Gate:** M6b mainnet zero-divergence soak (sampled UTxO), RSS budget met, clean
restart-resume verified against the overlay-gap postmortem scenario.

**Critical path:** 0 → 1 → {2, 3} → 4 → 5 → 6. Phase 7 runs in parallel and only
gates **mainnet** — Preview/Preprod producer operation needs 0–6, not 7.

## 4. The verification harness

Layered and oracle-anchored. The principle: **never assert consensus
correctness from reasoning alone — pin it to a stock cardano-node (or canonical
`uplc`) oracle, and make the check deterministic and replayable so it lands in
CI.** Layers 1–2 and 6 exist today; 3–7 are the new work this plan requires.

**4.1 Unit + property (extend).** Consensus laws already covered
(`LeaderElectionProperties`); add: nonce algebra (`combine` associativity +
neutral identity), snapshot-rotation invariants (mark→set→go conservation), and
**fork-choice as a total preorder** (antisymmetry/transitivity of the Praos
chain order) as a jqwik property.

**4.2 Conformance + differential (exists; extend to phase-2-in-ledger).**
`ConformanceTest` (999/999, result + budget), `make pluc-diff`, `make
onchain-diff`, canonical `uplc` oracle. Phase 4 extends this from "evaluate a
term" to "validate a tx's scripts in ledger context."

**4.3 Replay differential *(new — the keystone harness)*.** A deterministic
driver that feeds a recorded stretch of real Preview/Preprod/mainnet blocks
(from the immutable DB or a captured ChainSync stream) through bean's **full**
validation pipeline and, at every block and every epoch boundary, cross-checks
bean's *internal derived state* against the oracle node:
- header acceptance (zero false-rejects) — the CONS-1 enforce gate;
- phase-1 acceptance (zero false-rejects) — the CONS-2 enforce gate;
- phase-2 `is_valid` + `ExUnits` match — the M5 gate;
- epoch-boundary η, `pd`, pots, reward update match oracle + snapshot values.

This generalizes today's `make soak` from *N2C-query equality* to *internal-state
equality at every step*, and because it replays a fixed corpus it is
deterministic and CI-able (not wall-clock-bound). New target: `make replay-diff
CORPUS=<dir>`.

**4.4 Leadership-schedule cross-check *(new — decisive for the producer)*.**
`cardano-cli query leadership-schedule --current|--next` for a pool/epoch vs
bean's schedule computed from the same η + stake. One exact match proves leader
election + nonce + stake are **jointly** correct — without waiting to actually be
elected. Run every epoch in the producer soak. New target: `make leadership-diff
POOL=<dir> EPOCH=<n>`.

**4.5 Adversarial / chaos corpora *(new)*.** Expected-reject vectors:
- **mutated headers** — tweaked VRF/KES/ocert/leader-value, future
  protocol-version, equivocation (two headers, one slot, one issuer);
- **invalid txs** — duplicate set members (TX-14 + siblings), bad/extraneous
  witnesses (TX-9/10), value-not-conserved, over-`ExUnits`, over-size, bad
  `script_data_hash`;
- **competing forks** — see 4.6.
Port upstream golden expected-failure vectors rather than reinventing — Amaru's
phase-one corpus, the ouroboros mock-conformance Imp-rule dump, pallas's
byte-identical `Sum6KES` `.bin` (catalog in
[test-fixtures](../research/test-fixtures/cross-client-test-inventory.md)).
Targets: `make chaos-headers`, `make chaos-txs`.

**4.6 Fork-choice harness *(new)*.** Construct competing chains (synthetic
forks + replayed real reorg windows) and assert bean selects the **same tip** as
cardano-node, including reorg-to-common-ancestor with correct ledger rewind.
Target: `make fork-choice-diff`.

**4.7 Interop gates (exist; one new).** M3.5 forge-adoption, M4.5 N2C-CLI, M6
soak — joined by the **multi-node producing devnet** (Phase 6 gate): bean + stock
node both forging, both converging, across KES + epoch boundaries. Target: `make
producer-devnet`.

**4.8 CI shape.**
- *Fast lane (every change):* unit + property (4.1) + conformance (4.2) +
  `replay-diff` on a small captured corpus (4.3) + chaos corpora (4.5) +
  `verify-rules`.
- *Slow lane (nightly / pre-gate):* live `soak` on Preview + Preprod (4.3 state
  equality + 4.4 leadership-schedule), `fork-choice-diff` (4.6), and
  `producer-devnet` (4.7).

## 5. Risks

- **Phase 1 is the long pole** and everything gates on it. Mitigation: the math
  is already independently verified offline (rewards.md bit-exact,
  praos-nonce.md, snapshot-format.md) and governance enactment is code-complete
  (increment 6) — Phase 1 is mostly *wiring verified pieces into a live tick*,
  pinned by the §4.3 epoch-boundary cross-check.
- **Enforcing before zero-divergence = self-inflicted chain split.** Every
  monitor→enforce flip is gated on a green soak and sits behind a flag.
- **Phase-2 cost-model exactness** is the M5 risk; mitigated by 999/999
  conformance + the canonical-`uplc` oracle already in place, and pinned by the
  §4.3 phase-2 differential on real on-chain scripts.
- **Fork-choice tiebreak** is easy to get subtly wrong; Phase 5 is research-first
  (rule 11 REVIEW.md) and the exact ordering is taken from ouroboros-consensus,
  then pinned by §4.6 against the node.

## 6. Progress snapshot — assessed 2026-06-15 (+117 master commits since §2)

Where each gate actually stands now (the §2 table is the 2026-06-14 baseline; this
layers the delta rather than rewriting it). One sentence per gate: *what moved* and
*what still blocks the flip*.

| # | Δ since 2026-06-14 | Now | Still blocks |
|---|--------------------|-----|--------------|
| **G1** | `HeaderMonitor` now `tickEpoch`s + takes a live per-epoch stake distribution (`LedgerStateTracker`); the "pause at boundary" is gone when the tracker is wired. | **Machinery live, η still wrong.** The 2026-06-15 soak ([g1-nonce-soak](../research/consensus/g1-nonce-soak-2026-06-15.md)) is boundary-precise 100%-divergent past the first boundary → bean's **self-evolved epoch nonce η** is wrong. | **The η root-cause fix + a green re-soak.** This is *the* enforce-flip gate. |
| **G2** | `LedgerStateTracker` (BlockSink + PoolDistributionSource) now maintains **CertState/pools, mark→set→go snapshot rotation, pots, and the epoch reward update** live — not just UTxO. Governance enactment (increment 6) wired. | **Substantially live** (was "only UTxO"). | Cross-check its derived `pd`/pots/reward-update vs the oracle at a boundary (the §4.3 keystone harness). |
| **G3** | Two `HeaderMonitor` enforce-prep gaps closed; producer now consults header-divergence before forging (validate-before-forge). | **Monitor-only still.** | G1 (the σ/η it validates against is wrong past the boundary). |
| **G4** | TX-8 (maxValSize) + TX-9 (native-script witnesses, 6 sources) + TX-10 (ref-script-guarded / extraneous) landed; per-tx GOV rule started; `BlockValidator` has an `enforce` flag (default monitor). | **Enforce path EXISTS (flag), default monitor.** | A clean phase-1 monitor-mode soak before flipping the flag (false-reject halts the follow). |
| **G5** | UPLC engine 999/999 + byte-exact vs canonical `uplc`; ScriptContext encoder V1/V2/V3 ~complete + oracle-gated; intra-block phase-2 UTxO view; **mempool phase-2 enforcement ACTIVE** (reversible). Live preprod re-soak drove phase-2 error-terms down (multi-mint pairing, V3 SPEND inline-datum, etc.). | **Engine + mempool enforce done.** | **Block-follow still _trusts_ `is_valid`** (`BlockValidator` does not yet run phase-2) — gated on the same G1 soak (enforcing a recomputed `is_valid` on the follow can reject a real block). |
| **G6** | Chain selection landed (`ChainOrder` raw-VRF tiebreak, `switchToFork`, `ReorgCoordinator` + precise governance rollback, `CandidateFragment`, `ChainSelection`); **multi-peer follow** + the **full P2P stack** — PeerSharing(10), peer-selection governor, stake-weighted ledger peers, DNS, churn cadence, metrics, connection-manager, async loop — and the **live ledger-peer source** (snapshot relays decoded, `--ledger-peers` with **live churn**). | **Most of G6 built.** | Remaining fork-choice phases C2/E/F + a multi-peer soak surviving a deliberate peer drop (the Preprod no-reconnect stall fix needs the soak). |
| **G7** | `--producer` folded into the full node; `BlockProducer` maintains live Praos nonces across epochs and forges with the follow's η (not a self-evolved one); multi-pool keys; leadership-schedule cross-check harness (§4.4). | **Unified producer wired.** | Gated on G1 (forges with the follow's η, which is the soak-suspect value) + a producing-devnet gate (§4.7). |
| **G8** | Per-protocol mux ingress caps, RelayServer per-IP cap + handshake timeout, outbound steady-state read timeout (soaked), **CDDL conformance gate** (9/9: 4 N2N protocols + Conway value), in-node **Mithril cert-chain + ancillary verification** (ADR-0013, fail-closed). Off-heap UTxO Stage 1. | **Per-peer hardening + CDDL gate + Mithril verify COMPLETE.** | Off-heap RSS<1 GB ladder + fast restart/resume + per-protocol-state timers (NodeFollower + a live soak) — mainnet-only. |

### The one gate everything funnels through

**G1's epoch-nonce η is the single blocker for every monitor→enforce flip.** The soak
is boundary-precise: clean inside the snapshot epoch, 100%-divergent the instant the
first boundary is crossed, across every producer — the signature of a wrong
*self-evolved* η (KES/ocert state would not flip 100% at a boundary). Until that is
root-caused and a re-soak shows **0 divergences across ≥2 boundaries**, none of
G3 (header enforce), G4 (phase-1 block-follow enforce), or G5 (phase-2 block-follow
`is_valid` recompute) can flip — each would otherwise reject 100% of real headers/blocks
past the boundary and **halt the follow**.

### Tomorrow's item 3 — the enforce-flip soak — is gated *behind* the η fix

The deferred "enforce-flip soak" is the **verification** of G1's η fix, not an
independent task: (1) root-cause the self-evolved η (the soak note's diagnostic plan —
diff bean's evolved η against the snapshot-stored `headerState` η at the boundary; the
suspect is the candidate-freeze window or the `candidate ⭒ lastEpochBlockNonce`
boundary combine); (2) fix it; (3) re-run the ≥2-boundary soak to **0** header
divergences; (4) *only then* flip G3 monitor→enforce behind its flag, with G4/G5
block-follow following on their own clean phase-1/phase-2 soaks. The soak runs on
darwin-1 (SSH granted) against a cardano-node oracle — but darwin-1 is already running
two heap-heavy soaks, so rotate/repoint an existing one rather than stacking a third
(OOM risk).

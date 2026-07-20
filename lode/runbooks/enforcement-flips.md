---
type: Runbook
title: "Enforce-flip runbook — soak-gate each validation layer, then default-on"
---

# Enforce-flip runbook

The operational companion to [../plan/honest-enforcing-node.md](../plan/honest-enforcing-node.md).
It is the **executable procedure** for turning a validation layer from *monitor* (logs divergences,
adopts anyway) to *enforce* (rejects), without ever false-rejecting a valid chain. It covers the
gated steps the code cannot do for itself: the **accept-side soaks** (HE-A4, HE-B6, HE-C4),
the **from-genesis / reject-side differentials** (HE-C5, HE-D6), the **kill-switch** (HE-A5, HE-E3),
and the **mainnet sequence** (HE-E5, HE-E6).

> **Why a runbook and not just code.** A false-reject halts the follower on a *valid* chain — worse
> than monitoring. So every default-on flip is gated on a live, multi-day, zero-divergence soak
> against the real chain (the accept-side oracle) **and** a green reject corpus (the reject-side
> oracle, `make verify-rejects`). The soaks need a live testnet/mainnet host and run for days — they
> are **owner/infra-gated**; this runbook is the procedure an operator runs, not something CI does.

---

## 0. The two oracles (never flip without both green)

| Oracle | Proves | How |
|---|---|---|
| **Accept-side** = the real chain | bean does **not** reject valid blocks | follow in `--enforce-validation` for ≥N epochs; **0 rejects** |
| **Reject-side** = adversarial corpus + a stock node | bean **does** reject invalid blocks | `make verify-rejects` green; HE-D6 pins a subset to a stock node's verdict |

The live chain has no invalid blocks, so it can only prove the accept side — the reject corpus is the
other half. A layer is eligible for default-on only when **both** are green for it.

### 0.1 The accept-side soak — **synthesize it where possible** (don't default to a wall-clock run)

The accept-side oracle (the canonical chain) can be exercised **offline, at disk speed**, instead of
via a multi-day live follow — and that is the **preferred** form. Settled history is canonical, so any
reject of a settled block is by definition a **false-reject**. So: replay settled blocks through the
**production enforce path** and **inject the adversarial live-delivery patterns a live follower would
produce** — duplicate / out-of-order re-delivery (the G1 nonce double-fold class), rollbacks — then
assert **0 false-rejects across the boundaries crossed**. This crosses **far more** boundaries than a
wall-clock-bounded live run, in minutes, and yields a reusable, CI-able artifact instead of a one-off
operational result.

- **Header (HE-A4):** `SyntheticEnforceSoakIT` drives the production `HeaderMonitor` in enforce mode
  over the settled ImmutableDB (seeded from a snapshot's nonces), injecting duplicate re-delivery —
  **validated: 40 622 Preview headers across 12 boundaries, 1 082 duplicates, 0 false-rejects**.
  Complemented by the from-genesis VRF + nonce chain (`GenesisVrfReplay`, all ~296 preprod + preview
  boundaries) and the G1 idempotency regression (`Regression_nonce_duplicate_block_double_fold`).
  - **Mainnet (HE-E5):** `SyntheticMainnetEnforceSoakIT` is the mainnet-parameterized generalization
    (magic 764824073, k=2160 ⇒ ⌈4k/f⌉=172800, Byron-prefix schedule, 10·k=21600-slot chunks); it
    drives the same production `HeaderMonitor` enforce path over a real mainnet ImmutableDB + mainnet
    snapshot (operator-gated). The *synthesizable* half runs offline in CI: `SyntheticMainnetEtaPredicateTest`
    drives the production `PraosNonces` fold at mainnet params over known-answer chains — η-idempotency
    across ≥3 boundaries is green, and it surfaces the **open #198 HeaderMonitor gap** (see §5.1).
- **Phase-1 (HE-B6):** the from-genesis cert (`make genesis-ratify`) replays phase-1 + governance from
  genesis; plus the prior live `--enforce-validation` runs (Preprod e293→tip incl. the PV10→PV11 hard
  fork, Preview e1325→tip; oracle-match report, 0 real rejects).
- **What a synthetic soak does NOT cover:** genuine real-time network events — relay drops/reconnects,
  live forks. That is **network-layer resilience**, orthogonal to the consensus enforce gate; treat it
  as a separate concern, **not** a blocker on the flip.

**Therefore:** a layer's accept-side is satisfied when its **synthetic soak + reject corpus** are green.
A live multi-day run is **belt-and-suspenders for the real-time-network residue**, not the consensus
gate — useful, but not a prerequisite. With both oracles green, the default-on flip is an informed
**owner judgment**, not a ~3-day wait. **Always reach for the synthetic form first; reserve live runs
for the genuinely non-synthesizable residue.**

---

## 1. The kill-switch (HE-A5, HE-E3) — always available

`BEAN_ENFORCE_VALIDATION=1` (or `--enforce-validation`) turns on **header + phase-1** enforce; unset
(default) is monitor. The flag reaches the single-peer `HeaderMonitor` (HE-A1) and `BlockValidator`
(CONS-2); the multi-peer `PeerHeaderValidator` always enforces structurally (a reject de-peers, it
does not halt — see §4). The startup `EnforcementPosture` banner prints the live posture.

```bash
# enforce (header + phase-1); instant revert by unsetting and restarting
BEAN_ENFORCE_VALIDATION=1 nix develop -c make node NETWORK=preview
# revert
BEAN_ENFORCE_VALIDATION=0 nix develop -c make node NETWORK=preview
```

Phase-2 block-path enforce now **follows the flag too** (HE-C6 flipped 2026-06-27):
`BEAN_ENFORCE_VALIDATION` enables header **+ phase-1 + phase-2**, with
`-Dcardano.bean.phase2.enforce=false` to keep phase-2 monitor alone. The mempool enforces phase-2
regardless.

---

## 2. Per-layer soak gates

For each layer: (a) reject corpus green; (b) accept-side soak — **synthetic first (§0.1)**, live only
for the non-synthesizable residue; (c) default-on. The synthetic soak runs offline from the settled
ImmutableDB; a live run additionally needs a host with a Mithril snapshot (`make snapshot`) + a stock
`cardano-node` oracle (the methodology proven in [../reports/2026-06-16-oracle-match-validation.md](../reports/2026-06-16-oracle-match-validation.md)).

### 2.1 Header (HE-A4 → HE-A5)
- **Reject corpus:** `make verify-rejects` (the `HeaderRejectCorpusTest` family).
- **Soak — synthetic (preferred, §0.1):** `SyntheticEnforceSoakIT` — production `HeaderMonitor` in
  enforce mode over the settled ImmutableDB + injected duplicate re-delivery; **done: 40 622 Preview
  headers / 12 boundaries / 1 082 dupes / 0 false-rejects**. With the from-genesis VRF chain
  (`GenesisVrfReplay`) + the G1 idempotency regression, the **consensus** accept-side is satisfied.
- **Soak — live (belt-and-suspenders for the real-time-network residue):** follow Preprod **and**
  Preview in `--enforce-validation` across **≥3 epoch boundaries**, including a hard-fork crossing;
  **0 false-rejects**. The G1 cross-boundary nonce precondition is already met (confirmed live:
  5 Preview boundaries, 0 header divergences — oracle-match report §2).
  Watch for `header rejected at slot …` (a `HeaderValidationException`); any on the canonical chain
  is a false-reject → stop, do not flip.
- **Default-on:** once green, make `--enforce-validation` the default for header on the multi-peer
  topology; keep the kill-switch.

### 2.2 Phase-1 (HE-B6)
- **Reject corpus:** `Phase1RejectCorpusTest` (extend per rule class as HE-B3/B4 land).
- **Soak:** Preprod + Preview to tip in `--enforce-validation`, incl. a hard-fork crossing; **0 real
  rejects**. (Already validated once on testnet — oracle-match report §summary — re-run with the
  governance carve-out closed, HE-B1, and CertState checks on, HE-B3/B4.)
- **Default-on:** flip phase-1 enforce default after the carve-outs are closed and the soak is clean.

### 2.3 Phase-2 (HE-C4 → HE-C5 → HE-C6)
- **Eval tails (HE-C4) — DISCHARGED OFFLINE (synthesize-first, per §0.1).** The tails the live
  preprod soak surfaced (`Encountered error term` ≈10010× = the V3-SPEND *datum* class;
  `HEAD_LIST` = the *multi-mint* class; the memory-budget false-exhaust = serialiseData / a
  context shape) were each root-caused, fixed, and locked by **offline oracles** rather than a
  re-soak: `onchain-diff` (CEK eval + budget byte-exact vs canonical `uplc` on ~150 real
  scripts), `TranslationGoldenTest` (ScriptContext byte-exact per-field on 100 real Conway txs —
  the datum mechanism), `Phase2RejectCorpusTest` (the reject direction), and 10 per-class
  regressions. All green on master 2026-06-24. (`BEAN_PHASE2_CAPTURE` from a fresh snapshot
  remains the *live* fallback for any class an oracle can't reach.)
- **is_valid aggregate (HE-C5) — DISCHARGED 2026-06-27.** Recompute `is_valid` over real contiguous
  traffic and match the chain's flag **both directions** (0 mismatches) — the gate that lets bean
  stop trusting `is_valid`. **Done via from-genesis, now a TRUE oracle:**
  - **From-genesis** *was* a false oracle — bean hardcoded the variant-E/PV11 cost model. **FIXED:**
    per-epoch deployed cost models (`EpochCostModelTable`) + enacted protocol version
    (`EnactedProtocolVersion`) feed each replayed block its deployed cost model + PV, so older PVs no
    longer falsely diverge. The **all-era from-genesis soak is byte-exact**: `safeDirection=0,
    dangerous=0, threw=0` over **5.7M redeemers / 3,625,313 script txs** across Alonzo+Babbage+Conway
    (preprod, full history). 11 real phase-2 bugs were found+fixed along the way, each with a
    regression. Report: `lode/reports/2026-06-27-phase2-enforce-flip-hec6.md`.
  - **Windowed** (a fresh snapshot + a settled forward window; single current-PV cost model) is
    the clean form. Harness: `corpus-export --from-snapshot <bean-snapshot>` (aligned-bootstrap-aware)
    then `bench-replay --validate monitor` + grep `⚠ block phase-2 divergence`. The aligned
    snapshot+immutable comes from a **deep-bootstrap catch-up**: bootstrap a bean from a snapshot
    `> k` behind the tip, let the catch-up settle blocks into its own immutable, then export + replay.
  - **RAN 2026-06-24 (A6):** 4246-block Preview window, `correct:true`. First run: 0 dangerous +
    1394 safe-direction divergence blocks — root-caused (ctxdump showdata) to a **harness** bug:
    `ReplayBenchmarkMain` never wired `setSlotTime`, so it built `txInfoValidRange` from RAW SLOTS
    (production wires POSIX), flipping every DEX deadline check (+99 mem / error term). **Fixed
    (`8b228174`) + re-ran: 0 divergences (1394→0).** phase-2 is byte-exact on the window via the
    production path; the 1394 was a measurement artifact. It also first caught + fixed a critical A4
    bug (V1/V2 maxBound cost → false exhaust → enforce halt; `1558d0da`). **Confirmed on a SECOND
    network:** a preprod deep-bootstrap (snapshot 126378758) — 12247-block live catch-up (phase-1
    enforce + phase-2 monitor) + a 10087-block `corpus-preprod` bench-replay — **0 phase-2
    divergences, 0 phase-1 halts**. The gate is **SAFE and byte-exact on two networks** (Preview A6 +
    Preprod, ~14 k blocks). Report: `lode/reports/2026-06-24-hec5-windowed-phase2-differential.md`.
- **Block-path enforce (HE-C6) — FLIPPED 2026-06-27, default-on under the posture.** A
  recompute-vs-`is_valid` disagreement now **rejects** the block, and phase-2 **follows the enforce
  posture by default** alongside header + phase-1 (`EnforcementPosture.resolvePhase2Enforce` →
  `FullNodeMain` → `BlockValidator.setPhase2Enforce`). Per-layer override:
  `-Dcardano.bean.phase2.enforce=false` keeps phase-2 monitor while header/phase-1 enforce (its
  kill-switch); `=true` forces it on in a monitor-mode soak. Justified by the discharged HE-C5
  (from-genesis byte-exact, all-era) — the same synthesize-first accept-side standard as
  header/phase-1. **Multi-peer keeps a reject recoverable** (de-peer, not halt); the **mempool
  enforces phase-2 throughout** (admission can't fork). Residual belt-and-suspenders (not a gate):
  a Preview from-genesis phase-2 confirmation + a live multi-epoch enforce follow.
  - **Preview from-genesis is now oracle-grade (2026-06-27).** A Preview soak first reported a
    Babbage V2 SPEND safe-direction divergence (~11k CPU over-count) — a *harness* false oracle, not
    a bean bug: Preview had **no vendored per-epoch cost-model table**, so the soak fell back to the
    gov-derived `Phase2CostModelTracker`, which can't reconstruct **pre-Conway** cost-model history
    (it predates on-chain governance) — the documented systematic safe-direction over-charge
    (`EpochCostModelTable` javadoc). **Fixed:** vendored `preview-epoch-cost-models.json` (koios
    `epoch_params` e0-1341, 7 change points; Preview launched directly in Alonzo pv6 at e0) +
    `resourceFor("preview")`; the bounded replay (chunks 0-200) cleared **safeDir 1→0**, the divergent
    tx (`1689b017…`, epoch 10) byte-matches koios. `GenesisReplayMain` also **warns** on any still
    non-vendored network (`EpochCostModelTable.isVendored`; regression
    `Regression_preview_costmodel_not_vendored_preconway_false_oracle`). **The live Preview-Conway
    enforce was never affected** (the follower validates Conway only, deployed cost models, correct by
    construction). **In progress (#127):** a chain-derived pre-Conway PPU fold to eliminate the
    per-network vendored tables entirely — derive cost models from the chain's own `update` PPUs on
    any network, cross-checked to equal the vendored preprod table.

### 2.4 Leios EB — Gate B (M9.2 P2, `-Dcardano.bean.leios.eb.enforce`) — **CONDITIONAL GO (2026-07-16)**

The certified-EB fold gate (`EbFoldingBlockSink` + `LeiosEbValidatingGate`): monitor banners +
folds body-only on a divergent certified EB; **enforce PARKs the CertRB**
(`LeiosCertRbParkedException`). Default MONITOR; owner-gated flip via
`-Dcardano.bean.leios.eb.enforce=true` (leios args in `ops/darwin-2/bean-node.sh`).

- **Accept-side soak (synthetic, §0.1) — GREEN.** `SyntheticLeiosEbEnforceSoakIT`
  (`node-app` integrationTest) drives the **production enforce seam** over 512 known-answer
  certified-EB boundaries → **0 false-parks**, plus the two Gate-B park classes and the #131
  Option-E below-frontier fold-not-park.
- **Reject corpus — GREEN.** `LeiosEbAdversarialSuiteTest` (invalid tx / double-spend / bad witness
  park in enforce; under-quorum = Gate A; split/uncertified = structural registry).
- **Realign under Option E — CLEAN (proven live).** On a `REALIGN_TO_TIP` restart the durable
  overlay checkpoint sits ahead of the chain-store tip and the node re-follows the `(tip,
  checkpoint]` window. **`highestFlushedSlot` IS that checkpoint** — the top of the window
  (`SnapshotUtxoLsm.highestFlushedSlot` javadoc: "leave the bug unfixed across the realign window
  (tip, checkpoint]"; the realign only fires *because* `highestFlushedSlot` > tip). So Option E's
  frontier (`durableSettledFrontier = lsm::highestFlushedSlot`) skips Gate B across the **whole**
  window. Live evidence (bundle `f458bfa57`, 2026-07-16): the Option-E realign restart at slot
  1259271→1322110 (a ~63k-slot window) produced **0 divergences**; the only divergence burst in the
  log (30, at the 1250589→1314023 realign) was a **pre-Option-E** restart (its slots are all ≤ its
  checkpoint, so Option E would have skipped every one). Steady-state and a full from-genesis rebuild
  are both 0. **So enforce will NOT false-park canonical history** (realign or steady-state).
- **The real residual — trustNoVerify + no park-recovery.** Musashi's `leios_certificate` is
  `trustNoVerify` (a stake attestation, not a validity proof), so a **genuinely-invalid** certified
  EB *could* appear on-chain. Enforce would correctly PARK it (don't fold invalid state) — but there
  is **no park-recovery**: `LeiosCertRbParkedException` has no catcher / no fallback-to-monitor / no
  timeout, so the follow loop rolls back, reconnects, re-fetches the same CertRB, and PARKs again →
  **permanent wedge** if the network keeps building on it. Today's only recovery is a manual restart
  with the flag off. (Not yet observed: 0 steady-state divergences ⇒ every certified EB bean has seen
  is phase-1-valid — but it is a non-zero tail on a trustNoVerify net with a severe, no-auto-recovery
  failure mode.)
- **Condition for GO.** Add a **park→monitor auto-fallback after N slots** (or park-then-alert with an
  operator kill-switch) in the follow loop, so a park degrades to the current safe monitor behaviour
  (banner + body-only) instead of a permanent wedge — preserving enforce's benefit (refuse to fold
  invalid state during the park window) without a fail-*dead*lock. With that guard, flip. An
  unconditional flip is acceptable only if the owner accepts manual-restart as the recovery path and
  watches for the first `LEIOS ENFORCE PARK`.

---

## 3. Reject-side differential pinning (HE-D6) — DONE (tx-level), verified live

`make verify-rejects` proves bean rejects each manufactured-invalid vector with the expected verdict
*class*. **`make reject-diff` pins that to the node's actual verdict** (so bean's reject set is the
node's, not our opinion):

1. Stand up a stock `cardano-node` with an N2C socket — fastest is the M3.5 Conway devnet
   (`scripts/devnet/setup.sh` + `run.sh`, instant, no chain sync; the HE-D6 vectors are rejected
   regardless of chain state).
2. `make reject-diff REJECT_SOCKET=<node.sock> REJECT_MAGIC=<n>` submits each `RejectVectors`
   manufactured-invalid tx over N2C `LocalTxSubmission` and asserts the node returns `RejectTx`
   (an `AcceptTx` is a fail-open gap → non-zero exit). The node's verdict CBOR is printed for
   class comparison.

**Verified live 2026-06-24** (stock cardano-node 11.0.1, devnet on darwin-3, N2C v23): the empty-
input-set and fabricated-unknown-input vectors are **both rejected** (2/2; verdict "All inputs are
spent" — the Conway UTXO-rule failure). Wire note: the GenTx era tx must be **CBOR-in-CBOR (tag 24)**
wrapped — a stock node fails `"expected tag"` on the raw form (bean's own N2C server is lenient).

Extend `RejectVectors` with more phase-1/phase-2 classes as the corpus grows; block-level
reject-pinning over N2N (a malformed block a stock node must reject) remains a follow-up. The
mutation source for richer vectors is the `tx-fuzzer` module (HE-D5).

---

## 4. Fail-closed, but recoverable (why multi-peer)

On a **single-peer** follow, "reject" can only mean **halt** — one false-reject kills the node. On
the **multi-peer** follow (`--ledger-peers`), `PeerHeaderValidator` excludes an invalid header from
that peer's candidate fragment and fork choice selects another peer's valid chain — a reject
**de-peers**, it does not halt. **So the recommended enforcing topology is multi-peer.** Single-peer
enforce is for soaks/diagnostics and halts-and-alerts deliberately.

---

## 5. Mainnet (HE-E5 → HE-E6) — last, one layer at a time

Nothing is enforced on mainnet until:

1. **Off-heap UTxO** (ADR-0006/0010) has landed — mainnet sync OOMs without the mmap'd UTxO ladder.
2. **Mainnet monitor soak (HE-E5):** follow mainnet from a mainnet Mithril snapshot in **monitor**
   mode per layer; confirm **0 divergences** against mainnet history. (Same harness as the testnet
   soaks, mainnet magic 764824073.)
3. **Mainnet enforce (HE-E6):** flip enforce **one layer at a time** (header → phase-1 → phase-2),
   each only after its testnet default-on *and* a clean mainnet monitor for that layer. Keep the
   kill-switch; alert on any production reject (HE-E1).

### 5.1 The synthetic mainnet header soak (HE-E5) — artifacts, result, and the open finding

**Synthesize-first (§0.1) applied to mainnet header enforce.** Two artifacts landed
(branch `mainnet-enforce-soak`):

- **`SyntheticMainnetEnforceSoakIT`** (`node-app` integrationTest) — the real-history soak.
  Drives the **production `HeaderMonitor` in enforce mode** over a **real settled mainnet
  ImmutableDB** (seeded from a mainnet Mithril snapshot's `PraosState`), injecting duplicate +
  out-of-order + rollback-window re-delivery, asserting **0 false-rejects across mainnet epoch
  boundaries** and η-idempotency on `HeaderMonitor.nonces()`. Mainnet-parameterized (magic
  764824073, k=2160, ⌈4k/f⌉=172800, the 208-Byron-epoch schedule, 10·k=21600-slot chunks).
  **Opt-in / Assumptions-gated** on `-Dcardano.bean.soak.mainnet.snapshot=<dir-or-state>` +
  `-Dcardano.bean.soak.mainnet.immutable=<dir>` — the **operator resource** (real KES/VRF/opcert
  crypto is the non-synthesizable HE-E5 residue). It is skipped-green in CI; the operator runs it
  against a synced mainnet DB. **Not yet run against real mainnet history** (no mainnet DB on the
  dev box; owner/infra-gated).
- **`SyntheticMainnetEtaPredicateTest`** (`node-app` unit test, **runs offline in CI, GREEN**) —
  the synthesizable half. Drives the production `PraosNonces` fold at **mainnet parameters** over
  chains whose η is **known by construction**: (1) the mainnet epoch schedule + ⌈4k/f⌉ window by
  construction; (2) **duplicate + out-of-order re-delivery is η-idempotent across ≥3 mainnet
  boundaries** (the G1 accept predicate) — **PASS**.

**FINDING (the soak doing its job) — HeaderMonitor's forward-only guard is NOT rollback-safe.**
The predicate test's third case reproduces the **#198** mechanism at mainnet parameters: a
**candidate-window reorg with a divergent sibling branch corrupts the next epoch's η** under
`HeaderMonitor`'s forward-only `lastFoldedSlot` guard (`HeaderMonitor.java:290`, and it has **no
`rollbackTo`**) — on mainnet the corrupted η would **false-reject every enforce-mode header from
the next boundary** (a boundary-exact wipeout, exactly the leios ep17 signature). The bounded
undo-log that fixed #198 for the producer (`GenesisVrfReplay.State` /
`FromGenesisEpochNonce`) keeps η correct folding the same reorg. This is **not** exercisable
from settled canonical history (an ImmutableDB has no sibling branches), so the real-history IT
cannot catch it — hence the by-construction demonstration.

**Gate consequence:** before **HE-E6 mainnet header enforce**, either (a) **port the
`GenesisVrfReplay.State` undo-log to `HeaderMonitor`** (add `state()`/`restore()`/`rollbackTo`,
wire it into the follow loop's `ReorgCoordinator.reorg` path), **or** (b) run mainnet header
enforce **only on the rollback-correct multi-peer `PeerHeaderValidator` path** (already
undo-log-correct, `PeerHeaderValidator.java:349-377`) and keep the single-peer/snapshot
`HeaderMonitor` in monitor mode. Tracks the #198 RCA's "Same-class exposure elsewhere (not
fixed here)" follow-up
([../reports/2026-07-18-leios-ep17-eta-divergence-rca.md](../reports/2026-07-18-leios-ep17-eta-divergence-rca.md)).

---

## 6. Checklist before any default-on flip

- [ ] `make verify-rejects` green for the layer.
- [ ] Accept-side soak green (≥N epochs incl. a boundary; 0 false-rejects) on Preprod **and** Preview.
- [ ] HE-D6 pinned a representative subset to a stock node's verdict.
- [ ] Reject telemetry + divergence alarm wired (HE-E1); kill-switch verified (HE-E3).
- [ ] The startup posture banner reflects the new default.
- [ ] (mainnet only) off-heap landed + clean mainnet monitor for the layer.

*Refs:* [../plan/honest-enforcing-node.md](../plan/honest-enforcing-node.md) ·
[../reports/2026-06-16-oracle-match-validation.md](../reports/2026-06-16-oracle-match-validation.md) ·
[phase2-divergence-forensics.md](phase2-divergence-forensics.md) ·
`BEAN_ENFORCE_VALIDATION` · `make verify-rejects` · `EnforcementPosture`.

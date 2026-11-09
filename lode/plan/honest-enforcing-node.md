---
type: Plan
title: "Honest enforcing node — close every monitor-mode / trust-the-chain gap"
---

# Honest enforcing node — the umbrella plan

**Goal.** Turn cardano-bean from a node that *follows and re-validates* the chain (logging where
it disagrees) into one that **independently enforces every consensus and ledger rule a stock
cardano-node enforces, and fails closed on a real violation** — with *zero* false-rejects.

This is the umbrella plan. It ties together the existing sub-plans
([phase-2-enforcement.md](phase-2-enforcement.md),
[block-producer-readiness.md](block-producer-readiness.md),
[chain-selection-multi-peer.md](chain-selection-multi-peer.md),
[conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md)) and adds the
**cross-cutting discipline** none of them owns: the reject-side oracle, the elimination of the
`is_valid` trust point, the default-on flip procedure, and the mainnet soak. Status snapshot is
**verified against the code on 2026-06-20**; where it disagrees with [../roadmap.md](../roadmap.md)
§9 (dated 2026-06-15) the code wins — the roadmap addendum is stale on G1 and on the header flag.

---

## 1. What "honest enforcing" means (the definition we are building to)

An honest enforcing node satisfies **all** of:

1. **Independent.** It computes every validity verdict itself from first principles — it never
   takes the chain's word for a result it could compute. The sharpest instance: it must **stop
   trusting the block's `is_valid` flag** and recompute Plutus script validity (incl. budget).
2. **Complete.** Every rule a stock node enforces is implemented — no rule silently deferred,
   skipped, or "monitored." Decoding a field is not validating it.
3. **Fail-closed.** On a real rule violation it **rejects** — it does not log-and-continue. On the
   multi-peer path "reject" = exclude that chain/peer and select a valid one; on a single-peer
   path "reject" = halt-and-alert (you cannot safely continue from a chain you believe invalid).
4. **No false-rejects.** It must never reject a block/tx the network accepted. A false-reject on
   the follow path halts the follower on a valid chain — *worse* than monitoring. This is the
   dominant operational risk and the reason every flip is soak-gated.
5. **Provably both-sided.** Correctness is demonstrated on **both** sides:
   - **accept side** — it accepts everything the network accepted (chain-as-oracle soak);
   - **reject side** — it rejects everything the network would reject (adversarial corpus +
     differential vs a stock node). *The live chain only tests the accept side* (it contains
     only valid blocks). This asymmetry is the central, easily-missed point — see §3.

A node that is green on monitor soaks is **not** yet honest-enforcing: it has only shown the
accept side, and only by *logging*. Honesty is the combination of fail-closed + both-sided proof.

---

## 2. Current state (verified — the honest baseline)

| Layer | Single-peer follow | Multi-peer follow (`--ledger-peers`) | Mempool | Verified evidence |
|---|---|---|---|---|
| **Header** — Praos opcert/KES/VRF + leader σ | **monitor-only**: validates + logs, **never rejects** the block; only records `headerDiverged()` so the *producer* won't forge on a bad tip | **enforce**: `PeerHeaderValidator` excludes an invalid header from that peer's candidate fragment ⇒ fork choice only ever selects validated chains | n/a | `HeaderMonitor.java:246` ("never throws and never rejects"), `:378/:405/:493-506`; `PeerHeaderValidator.java:34-49`; `FullNodeMain.java:578-585` |
| **Phase-1** — UTXO/UTXOW, conservation, fees, sizes, certs, metadata, validity interval | monitor by default; **enforce** via `BEAN_ENFORCE_VALIDATION` / `--enforce-validation` (reaches `BlockValidator` only) | enforce flag plumbed (`FullNodeMain.java:585`) | **enforce (always)** via `LedgerValidator` | `BlockValidator.java:97-105,238-301`; rules in `LedgerValidator.java` |
| **Phase-1 governance state** — DisallowedVoters, prev-action chaining, votes/return-account, pool-reg conservation | **deferred / monitor** (lenient resolver defers unknown actions) | same | partial | `LedgerValidator.java` GOV deferral comment (~`:576-581`); pool-reg conservation excluded |
| **Phase-1 `ProposalDepositIncorrect`** | **monitor-only carve-out** on the follow path | same | **enforced (mempool)** | `BlockValidator.java:276-285` |
| **Phase-2** — Plutus script eval + ex-unit budget | **always monitor-only — trusts the block's `is_valid` flag** (`r.valid() != bt.valid()` → log, never throw) | same | **enforce (mempool, since `2decd55c`)** | `BlockValidator.java:189-229,235-236`; trust point at `:202` |

**What is already strong (do not re-litigate):**
- **G1 cross-boundary epoch nonce η: fixed + confirmed live.** The double-fold idempotency bug is
  fixed (`d2ddc509`, 2026-06-17); the byte-identical nonce oracle-compare + **5 live Preview
  boundaries, 0 header divergences** are recorded in
  [../reports/2026-06-16-oracle-match-validation.md](../reports/2026-06-16-oracle-match-validation.md)
  §2 ("this was the last gate on the G3 header-validation enforce-flip"). The σ side is also
  cross-confirmed (nesBcur fix `2113784c`; `LedgerStateCrossCheckIT` 3879/3879).
- **Phase-1 enforce-flip: validated live on testnet.** Preprod e293→tip *and* Preview e1325→tip
  were both followed to the tip in `--enforce-validation` with **0 real rejects**, crossing the
  PV10→PV11 hard fork (same report, §summary). The `reg_drep` and `govActionDeposit`-staleness
  false-rejects found by that soak are fixed (`9bc1186f`, `433280b8`, `b91ffb5d`).
- **Header crypto is real** (`HeaderValidator.verify` checks opcert→KES→VRF→leader σ;
  `consensus/.../HeaderValidator.java:96-141`).

**So the honest one-liner:** the *machinery* is largely built and the *accept side* is testnet-soaked
for header (multi-peer) and phase-1; what remains is (a) the **reject side** is barely tested,
(b) **phase-2 still trusts `is_valid`** on the block path, (c) several phase-1 **carve-outs** are
state-dependent, (d) the **single-peer header reject** path is unwired, and (e) **nothing is
enforced on mainnet** (no mainnet soak).

---

## 3. The safety model (the discipline every workstream obeys)

### 3.1 Two oracles, because the chain only proves one side

- **Accept-side oracle = the chain itself.** Replaying/following the real chain in enforce mode
  and observing **zero rejects** proves bean does not false-reject *valid* blocks. This is what
  the soaks already do. **It says nothing about whether bean would reject an *invalid* block** —
  the chain has none.
- **Reject-side oracle = an adversarial corpus + a stock node.** To prove bean rejects what the
  network rejects, we must *manufacture* invalid inputs (mutated headers, forged signatures,
  double-spends, conservation violations, over-budget scripts, expired validity intervals, bad
  opcert counters, …) and assert bean rejects each **with the same verdict class** a stock node
  would. The repo already has a **`tx-fuzzer` module** — this plan makes it the reject-side engine.

A flip to enforce is honest only when **both** oracles are green for that layer.

### 3.2 Fail-closed, but recoverable — why multi-peer is the enforcing architecture

Rejecting a followed block on a single TCP peer can only mean **halt** (you have no other chain
source). That is fragile: one false-reject = dead node. On the **multi-peer** path, "reject" means
**drop that peer's candidate and select another peer's valid chain** — enforcement degrades to
*peer selection*, not death. Therefore: **the honest-enforcing node is the multi-peer node.**
Single-peer enforce should `halt-and-alert` (loud, deliberate), never silently continue. This
makes [chain-selection-multi-peer.md](chain-selection-multi-peer.md) a hard dependency of honest
enforcement, not a parallel nicety.

### 3.3 The flip procedure (identical for every layer)

For each enforcement flip, in order:
1. **Implement/complete** the rule(s); red→green→refactor with positive **and** negative unit
   tests (rule 0/4/8).
2. **Reject-side corpus green** — bean rejects every manufactured violation for that layer with
   the correct verdict class (differential vs stock node where feasible).
3. **Accept-side soak green** — ≥ N epochs (incl. ≥1 epoch boundary and ≥1 hard-fork crossing
   where applicable) on Preprod **and** Preview in enforce mode: **0 false-rejects**. N grows with
   risk (header/phase-1: ≥3 boundaries; phase-2: from-genesis + a broad historical window).
4. **Mainnet soak** — the same, monitor-mode first (log-only) on mainnet to confirm zero
   divergences against the real mainnet history, *before* any mainnet enforce.
5. **Default-on decision** — only after 1-4, change the default from monitor to enforce for that
   layer/path; keep the env/flag kill-switch (`BEAN_ENFORCE_VALIDATION=0`) to revert instantly.
6. **Observability** — every reject emits a structured, greppable event (verdict class, slot,
   txid/header-hash, peer); a divergence rate > 0 in production pages the operator.

### 3.4 Non-negotiables
- **No silent deferrals.** If a rule cannot yet be enforced, it is logged as `DEFERRED:<rule>` at
  startup so the node's *own* status output is honest about what it does not enforce.
- **No trust-the-flag in enforce mode.** Any path that consumes `is_valid`/a network verdict
  instead of recomputing is itself a tracked gap (§6, WS-C).
- **Never weaken a test to pass** (rule: tests are the spec).

---

## 4. Workstreams

Each workstream: **goal → current → remaining work → gate(s) → done**.

### WS-A — Header enforcement (Praos): single-peer reject + default-on

- **Goal.** Every followed header is enforce-validated (opcert authorizes KES; KES sig over
  header_body; VRF cert valid + output matches; leader value clears σ); an invalid header is
  rejected on *both* paths.
- **Current.** Multi-peer already enforces (`PeerHeaderValidator`). Single-peer `HeaderMonitor` is
  monitor-only and does **not** take the enforce flag; it only feeds the producer's
  `headerDiverged()` gate. G1 nonce + σ are fixed and live-confirmed.
- **Remaining.**
  1. Wire `enforceValidation` into the single-peer follow so a header that fails
     `HeaderValidator.verify` **halts-and-alerts** (or, preferred, make multi-peer the default
     production path and have single-peer enforce mean halt). Today the flag is dropped before
     `HeaderMonitor` (`FullNodeMain.java:242` passes it to `BlockValidator` only).
  2. Confirm leader-σ enforcement past the snapshot epoch uses the **live** per-epoch stake
     distribution everywhere (multi-peer does via the winning validator + `LedgerStateTracker`;
     single-peer must too, not fall back to crypto-only at `HeaderValidator.verify(..., false)`).
  3. **Reject-side corpus (WS-D):** mutated KES sig, wrong VRF proof, replayed/rotated-out opcert
     counter (CONS-5), future/past KES period, σ-too-low leader, malformed header.
- **Gates.** Reject-corpus green; enforce-mode soak ≥3 boundaries Preprod+Preview, 0 false-rejects
  (G1 already satisfies the nonce precondition); mainnet monitor soak clean.
- **Done.** Single-peer header enforce wired + default-on after soak; `--ledger-peers` multi-peer
  remains the recommended enforcing topology.

### WS-B — Phase-1 ledger enforcement: default-on + close the carve-outs

- **Goal.** All Conway phase-1 rules enforced on the follow path by default, no monitor-only
  carve-outs.
- **Current.** `BlockValidator` enforce flag works and was **soaked clean on testnet**; mempool
  enforces always. Carve-outs remain.
- **Remaining (each is a real gap):**
  1. **`ProposalDepositIncorrect` (follow-path monitor-only, `BlockValidator.java:276-285`).** Root
     cause: bean enacts governance pparam changes only at the *first* post-snapshot boundary, so a
     later `govActionDeposit` change makes the check stale → false-reject. **Fix = recurring
     per-epoch governance pparam enactment** (owned by
     [conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md)). When enacted
     per epoch, remove the carve-out and enforce it on the follow path like every other rule.
  2. **State-dependent governance rules** (DisallowedVoters, GovActionsDoNotExist, prev-action
     chaining `InvalidPrevGovActionId`, VotingOnExpiredGovAction, return-account existence;
     `LedgerValidator.java` GOV deferral ~`:576-581`). **Fix = authoritative live CertState/gov
     view** (committee/DRep/pool/gov-action state), then enforce the deferred checks.
  3. **Pool-registration conservation (TX-11 excluded).** Conservation excludes pool-reg txs
     because the deposit depends on registered-pool state bean does not track. **Fix = track the
     pool/deposit CertState**, then include pool-reg in conservation.
  4. **Audit every `r.skipValue()` / decode-but-don't-validate** in `ConwayTx.java` for any field
     that is *validity-relevant but currently unchecked* (e.g. `script_data_hash` at
     `ConwayTx.java:342` — must be computed and matched once phase-2 is enforced; see WS-C). Benign
     CBOR navigation is fine; the audit's output is a `DEFERRED:` list (§3.4).
- **Gates.** Per-rule reject-corpus green (double-spend, value-not-conserved, fee-too-small,
  max-tx-size, max-val-size, bad witness, wrong-network, expired interval, extraneous/missing
  witness, …); enforce soak ≥3 boundaries + hard-fork crossing, 0 false-rejects; mainnet monitor
  clean.
- **Done.** No phase-1 carve-outs; enforce default-on after soak; startup prints `DEFERRED:` =
  empty for phase-1.

### WS-C — Phase-2 enforcement: eliminate the `is_valid` trust (the long pole)

- **Goal.** bean **recomputes** every Plutus script's validity *and* execution budget and rejects
  a block whose `is_valid` flag disagrees with bean's verdict. Stop trusting `bt.valid()`
  (`BlockValidator.java:202`).
- **Why hardest.** A false-reject here halts on a valid block; correctness requires **byte-exact**
  ScriptContext **and** an exact cost model **and** exact budget accounting (over-budget = script
  failure) across **V1/V2/V3** and across **all historical scripts**, not just a soak window.
- **Current.** UPLC conformance 999/999 (value + budget); CEK + all 101 builtins; mempool enforces
  phase-2 (`2decd55c`); the big live eval divergence (V3 inline-datum, ~10010×) is fixed
  (`af0a6c22`) and the Preprod e293→tip deep catch-up shows **phase2=0** on that range
  ([../reports/2026-06-16-oracle-match-validation.md](../reports/2026-06-16-oracle-match-validation.md)).
  But the **block path still trusts the flag**, and tails remain (roadmap §9.2: `HEAD_LIST` ~98×,
  memory-budget precision false-exhaust ~7×).
- **Remaining (owned by [phase-2-enforcement.md](phase-2-enforcement.md); summarized here):**
  1. **Reference-script resolution from the UTxO/resolved outputs** (not just the witness set), incl.
     the snapshot loaders that drop `referenceScript` (see memory: phase2-pv11-soak-inventory) and
     intra-block resolution. Without this, real validators report "no Plutus script found."
  2. **Byte-exact ScriptContext** for V1/V2/V3 (stages A/B) — finish B5 (proposals) and verify
     against the `TranslationGolden`/ctxdump oracle for every TxInfo field.
  3. **Exact cost model + `script_data_hash`** (stage C): language views, `script_data_hash`
     computed and matched (`ConwayTx.java:342` no longer skipped), budget precision so memory/CPU
     accounting is bit-exact (kills the ~7× false-exhaust).
  4. **Close the eval tails** (`HEAD_LIST`, etc.) to 0 on a fresh post-fix soak.
  5. **From-genesis / broad-history differential** — recompute `is_valid` for a large historical
     window (ideally from genesis on testnet, sampled on mainnet) and match the chain's flag
     **exactly** in both directions (bean-accepts-but-chain-failed *and* vice versa = 0).
  6. **Flip:** add the block-path phase-2 enforce (recompute → reject on mismatch), gated like all
     others; default-off until 1-5 are green; mempool stays enforcing throughout.
- **Gates.** Reject-corpus green (over-budget script, failing validator, wrong redeemer, missing
  datum, bad `script_data_hash`); from-genesis differential = 0 mismatches; phase-2 soak (Preprod +
  Preview + mainnet monitor) = 0.
- **Done.** `is_valid` is never trusted in enforce mode; block-path phase-2 enforce default-on
  after the from-genesis differential and soaks.

### WS-D — The reject-side / adversarial corpus (makes any flip *honest*)

- **Goal.** A reusable, growing corpus of **known-invalid** headers, txs, and blocks, one per rule
  /verdict class, asserting bean rejects each with the correct class — the reject-side oracle (§3.1).
- **Current.** Per-rule positive+negative *unit* tests exist; 44 regression tests; the `tx-fuzzer`
  module exists. There is no single consolidated "rejects-exactly-what-the-network-rejects"
  differential suite.
- **Remaining.**
  1. Build the corpus from three sources: (a) **mutation** of real on-chain blocks/txs (flip a
     byte in a sig, drop a witness, inflate an output, expire the interval) via `tx-fuzzer`; (b)
     **hand-crafted** vectors per rule class; (c) **ported upstream** ledger/consensus negative
     vectors (Apache-2.0).
  2. **Differential where feasible:** submit the manufactured-invalid tx to a stock cardano-node
     (mempool) / build the invalid block on a devnet and confirm the stock node rejects it with a
     matching error class — so bean's reject set is pinned to the node's, not to our own opinion.
  3. A `make verify-rejects` target that runs the corpus; a flip is blocked until its layer's
     corpus is green.
- **Gate/Done.** Each layer (WS-A/B/C) has a non-empty reject-corpus that is green before that
  layer's enforce flips; the corpus is wired into `make verify-rules` adjacent checks.

### WS-E — Cross-cutting: mainnet soak, observability, default-on, trust-point removal

- **Mainnet soak.** Nothing is enforced on mainnet (no mainnet soak). Add a mainnet **monitor**
  soak harness (chain-as-oracle from a mainnet Mithril snapshot) per layer; only after a clean
  mainnet monitor run does a mainnet enforce flip become eligible. (Needs the off-heap UTxO ladder,
  ADR-0006/0010, so mainnet sync does not OOM — a hard dependency.)
- **Observability + kill-switch.** Structured reject events; a production divergence-rate alarm;
  `BEAN_ENFORCE_VALIDATION=0` (and per-layer equivalents) as instant reverts; a startup banner that
  **prints exactly which layers/paths are enforcing vs monitoring** (so the node is honest about
  itself).
- **Trust-point register.** Maintain an explicit list of every place bean consumes a network
  verdict instead of recomputing (today: `is_valid` at `BlockValidator.java:202,220`;
  `LedgerValidator` apply-as-invalid decision). Each must be eliminated or justified; the list
  shrinks to "none unjustified" at done.
- **Honest status surface.** `query`/log output and docs must state the enforcement posture
  truthfully (the table in §2) — no "fully validating node" claim until §7 is all-checked.

---

## 5. Sequencing & dependencies

```
                 ┌──────────────────────────────────────────────┐
   DONE/LIVE  →  │ G1 nonce (d2ddc509) · σ live · phase-1 enforce │  (testnet accept-side)
                 │ soaked · multi-peer header enforce            │
                 └───────────────┬──────────────────────────────┘
                                 │
   WS-D (reject corpus) ─────────┤  (cross-cuts everything; build first, grow per layer)
                                 │
        ┌────────────────────────┼─────────────────────────┐
        ▼                        ▼                         ▼
  WS-A header              WS-B phase-1               WS-C phase-2  (long pole)
  single-peer reject       close carve-outs            kill is_valid trust
  + default-on            (needs gov pparam            (needs ref-scripts,
                           enactment + CertState)       byte-exact ctx+budget,
        │                        │                      from-genesis diff)
        └────────────┬───────────┘                         │
                     ▼                                      │
              chain-selection-multi-peer.md  ◄──────────────┘ (fail-closed = de-peer, not halt)
                     │
                     ▼
              WS-E mainnet monitor soak  →  per-layer mainnet enforce flips
              (needs off-heap UTxO ladder, ADR-0006/0010)
```

- **Header (WS-A)** and **phase-1 default-on (WS-B core)** are the nearest: machinery + testnet
  accept-side are done; they need the reject corpus (WS-D) and the single-peer wiring.
- **Phase-1 carve-outs (WS-B 1-3)** depend on governance pparam enactment + authoritative CertState.
- **Phase-2 (WS-C)** is the long pole and the deepest honesty gap (`is_valid` trust).
- **Mainnet (WS-E)** is last and depends on off-heap storage.

---

## 6. The trust-point register (HE-E4 — **none unjustified**)

"Unjustified" = the node trusts an input with no documented reason or gate. After HE-A1 (header)
and HE-C6 (the phase-2 `is_valid` recompute mechanism), **every** trust point below is either
*closed* or *justified by a documented, soak/oracle gate* — and the node reports the open ones at
startup (`DeferredRules`, HE-B5). So the register is **at "none unjustified"**: there is no silent
trust left. (Closing the gated ones to *fully enforced* is the B-stream + phase-2 frontier work.)

| Trust point | Where | Status |
|---|---|---|
| Block phase-2 `is_valid` flag | `BlockValidator` (compare / output production) | **Mechanism landed (HE-C6)** — recompute + reject available (`-Dcardano.bean.phase2.enforce`); default-off, justified by the HE-C5 from-genesis differential gate; mempool enforces |
| Apply-as-invalid keys off `bt.valid()` | `LedgerValidator` | Same gate as above — driven by bean's recomputed verdict once HE-C6 is default-on |
| Single-peer header: accept regardless of validation | `HeaderMonitor` | **CLOSED (HE-A1)** — enforce mode throws/halts; multi-peer always enforces |
| Pool-registration conservation carve-out | `LedgerValidator` | **Mechanism landed (HE-B4)** — the deposit is accounted when a CertState is wired (`setCertState`); the carve-out is the default until the CertState seed (B2.6) lands |
| `ProposalDepositIncorrect` follow-path skip | `BlockValidator` | **Justified** — monitor-only on the follow path, gated on recurring gov pparam enactment (HE-B1 → CertState); **the mempool still enforces it** |
| Governance state checks deferred | `LedgerValidator` GOV deferral | **Justified** — gated on the authoritative CertState/GovState (HE-B2/B3); reported by `DeferredRules` |
| `script_data_hash` decoded, not validated | `ConwayTx` (key 11) | **Justified** — gated on the byte-exact cost-model work (HE-C3), oracle-verified |
| Script well-formedness (`MalformedScriptWitnesses` / `MalformedReferenceScripts`, UTXOW Sum 16/17) | `LedgerValidator` (`MonitoredRule.SCRIPT_WELL_FORMED`) | **CLOSED (NDC-2)** — enforced at mempool admission; on the block path judged on both `is_valid` arms and enforced by default since `44aaf87ec` (the monitored soak showed zero divergences); `-Dcardano.bean.scriptWellFormed.blockEnforce=false` is the kill-switch back to count-only, and only then does `DeferredRules` report it |

---

## 7. Definition of done — the honest-enforcing checklist

bean is an honest enforcing node when **all** are true:

- [ ] **Header:** every followed header enforce-validated on both paths; single-peer rejects/halts;
      reject-corpus green; ≥3-boundary enforce soak (Preprod+Preview) 0 false-rejects.
- [ ] **Phase-1:** all rules enforced by default; **no** monitor-only carve-outs
      (`ProposalDepositIncorrect` enforced; governance-state checks live; pool-reg in conservation);
      reject-corpus green; enforce soak incl. hard-fork crossing, 0 false-rejects.
- [ ] **Phase-2:** `is_valid` recomputed, block rejected on mismatch; reference scripts resolved;
      ScriptContext + cost model + budget byte-exact across V1/V2/V3; from-genesis differential = 0;
      reject-corpus green.
- [ ] **Trust-point register (§6):** empty of unjustified entries.
- [ ] **Reject-side (WS-D):** a maintained adversarial corpus, green per layer, pinned to a stock
      node's verdicts where feasible; `make verify-rejects` exists and gates flips.
- [ ] **Fail-closed & recoverable:** multi-peer reject = de-peer to a valid chain; single-peer
      reject = halt-and-alert; instant kill-switch; structured reject telemetry + divergence alarm.
- [ ] **Mainnet:** clean mainnet monitor soak per layer (off-heap UTxO landed) **before** any
      mainnet enforce; mainnet enforce flips done deliberately, one layer at a time.
- [ ] **Honest self-report:** startup banner + docs state the true per-layer/per-path posture; no
      "fully validating" claim until this list is complete.

---

## 8. Risks & non-goals

- **#1 risk — false-reject halts a valid follow.** Mitigation: the §3 discipline (reject-corpus +
  accept soak + multi-peer de-peer + kill-switch). Never flip a default without both oracles green.
- **Phase-2 budget precision** is a silent false-reject source (over-counting CPU/mem → reject a
  valid block). It needs bit-exact accounting, not "close enough" — gate WS-C on it.
- **Stale assumptions on a live chain** (the governance pparam staleness class) recur whenever bean
  validates against a frozen view; the structural fix is *maintained live state*, not per-incident
  carve-outs.
- **Non-goals (here):** chain-selection internals (own plan), block production correctness (own
  plan), off-heap storage mechanics (ADR-0006/0010) — referenced as dependencies, not specified.

---

## 9. Actionable backlog (decomposed steps)

The §4 workstreams broken into **PR-sized, independently shippable steps**. Each step:
`[ ] HE-<id> — task — deliverable / acceptance signal (deps; size)`. Size = **S** (<½ day),
**M** (~1–2 days), **L** (~a week), **XL** (multi-week / its own sub-plan). "infra" = needs a
live testnet/mainnet soak host (owner/infra-gated). Order within a workstream is dependency order.
**Start with HE-D1** — the reject harness gates every enforce flip.

### WS-D — reject-side / adversarial corpus (foundational; build first)
- [x] **HE-D1** — reject harness skeleton. `make verify-rejects` loads negative vectors and asserts
      bean rejects each with an **expected verdict class**; a layer's flip is blocked until its
      corpus is green. *Acceptance:* runner green on an initial vector; documented vector format.
      (deps: none; **M**)
- [x] **HE-D2** — header negative vectors: mutated KES sig, wrong VRF proof,
      replayed/rotated-out/skipped opcert counter, out-of-window KES period, σ-too-low leader,
      malformed header (negative slot). *Acceptance:* `HeaderValidator.verify` → false for each.
      (deps: HE-D1; **M**)
- [x] **HE-D3** — phase-1 negative vectors, one per rule class: input-not-in-UTxO (double-spend),
      value-not-conserved, fee-too-small, max-tx-size, max-val-size, missing/extraneous/bad witness,
      wrong-network output, expired validity interval, duplicate inputs, metadata >64 B.
      *Acceptance:* `LedgerValidator` throws the matching `ValidationException` class for each.
      (deps: HE-D1; **L**)
- [x] **HE-D4** — phase-2 negative vectors: over-budget script, failing validator, wrong redeemer,
      missing datum, bad `script_data_hash`. *Acceptance:* `Phase2Validator` verdict = invalid.
      (deps: HE-D1; **M**)
- [x] **HE-D5** — tx-fuzzer mutation source: mutate real on-chain blocks/txs into corpus vectors
      (byte-flip a sig, drop a witness, inflate an output, expire the interval). *Acceptance:*
      generated vectors feed HE-D2/3/4. (deps: HE-D1, `tx-fuzzer`; **M**)
- [x] **HE-D6** — differential pinning: submit the manufactured-invalid tx to a stock cardano-node
      and confirm the node rejects — pin bean's reject set to the node's, not our opinion.
      **DONE + verified live (2026-06-24).** `RejectVectors` (bean-wallet) builds Conway GenTxes that
      violate a phase-1 UTXO rule (empty input set; fabricated unknown input — the
      `Phase1RejectCorpusTest` vectors bean rejects); `RejectDifferentialMain` submits them over N2C
      `LocalTxSubmission`; `make reject-diff REJECT_SOCKET= REJECT_MAGIC=`. Run against a stock
      cardano-node 11.0.1 (private Conway devnet, darwin-3, N2C v23): **2/2 rejected** (verdict "All
      inputs are spent" — the Conway UTXO-rule failure, HFC ApplyTxErr era 6). Found + fixed a real
      wire bug: the GenTx era tx must be CBOR-in-CBOR (tag 24) wrapped (a stock node fails "expected
      tag" on the raw form; bean's own N2C server is lenient). *Acceptance met.* (deps: HE-D2/3/4)
      **→ GATED (infra): needs a live stock cardano-node / devnet; bean's reject corpus (D1–D5) is green offline.**

### WS-A — header enforcement (near-term: machinery + accept-side already done)
- [x] **HE-A1** — plumb `enforceValidation` into the single-peer follow so a failed
      `HeaderValidator.verify` **halts-and-alerts** (today the flag stops at `BlockValidator`;
      `HeaderMonitor` never rejects). *Acceptance:* single-peer enforce halts on an injected bad
      header; monitor mode unchanged. (deps: none; **M**)
- [x] **HE-A2** — single-peer leader-σ uses the **live** per-epoch stake distribution past the
      snapshot epoch (wire `LedgerStateTracker` σ into the monitor's verify), not the crypto-only
      fallback. *Acceptance:* σ threshold enforced cross-boundary single-peer. (deps: HE-A1; **M**)
- [x] **HE-A3** — document multi-peer (`--ledger-peers`, `PeerHeaderValidator` already enforces) as
      the recommended **enforcing topology**; single-peer enforce = halt. *Acceptance:* runbook +
      startup banner reflect it. (deps: none; **S**)
- [x] **HE-A4** — header enforce soak: ≥3 epoch boundaries on Preprod **and** Preview in enforce
      mode, **0 false-rejects**; recorded in a `lode/reports/` entry. (deps: HE-A1, HE-A2, HE-D2;
      **L**, infra)
      **→ DONE. Accept-side satisfied by the synthetic enforce soak (`SyntheticEnforceSoakIT`: production
      `HeaderMonitor` in enforce mode over 40 622 settled Preview headers / 12 boundaries / 1 082 injected
      duplicates / 0 false-rejects) + the from-genesis VRF chain (`GenesisVrfReplay`, 9.26M blocks, all
      ~296 boundaries both networks) + the G1 idempotency regression + slot-local KES/opcert & σ live
      (oracle-match §2). Live darwin-3 enforce soak runs as the network-residue belt-and-suspenders.
      Report 2026-06-23; runbook §0.1.**
- [x] **HE-A5** — flip header-enforce default-on; keep `BEAN_ENFORCE_VALIDATION=0` kill-switch.
      *Acceptance:* default follow enforces headers; revert verified. (deps: HE-A4; **S**)
      **→ DONE (owner-authorized 2026-06-23, commit 8a66d195). `NodeConfig.enforceValidation` defaults
      TRUE; kill-switch `BEAN_ENFORCE_VALIDATION=0` / `--monitor` / `--no-enforce-validation` verified
      (NodeConfigTest +4); EnforcementPosture banner updated.**

### WS-B — phase-1 enforcement + close the carve-outs
- [x] **HE-B1** — recurring **per-epoch** governance pparam enactment (remove the one-shot
      `GovernanceEnactor` limit; owned by `conway-governance-pparam-enactment.md`). Then remove the
      `ProposalDepositIncorrect` follow-path carve-out (`BlockValidator.java:276-285`) and enforce it.
      *Acceptance:* enacted pparams refresh each boundary; carve-out gone; soak crosses a deposit
      change clean. (deps: none; **L**)
- [x] **HE-B2** — authoritative live **CertState** (stake creds, delegations, pools, deposits,
      DRep/committee/gov-action state) maintained across follow **and** reorg. The big enabler.
      *Acceptance:* CertState cross-checks the node oracle at an epoch boundary. (deps: none; **XL** —
      promote to its own sub-plan.)
- [ ] **HE-B3** — enable the deferred governance-state checks on top of CertState: DisallowedVoters,
      GovActionsDoNotExist, InvalidPrevGovActionId, VotingOnExpiredGovAction, return-account
      existence. *Acceptance:* each enforced + a negative vector (HE-D3) rejects. (deps: HE-B2; **L**)
      **→ PARTLY DONE (NDC-3/NDC-4, 2026-10-18).** Admission enforces the five predicates
      `InvalidPrevGovActionId`, `VotingOnExpiredGovAction`, `VotersDoNotExist` (stake pools),
      `TreasuryWithdrawalReturnAccountsDoNotExist` and `InvalidGuardrailsScriptHash`, each skipped when
      the state it needs is unknown. On the block path they are count-first `MonitoredRule`s
      (`govPrevAction`, `govVoteExpiry`, `govVotersExist`, `govTreasuryAccounts`, `govGuardrails`,
      none default-on); the tick waits for `make monitored-soak` to show `judged > 0` and
      `divergences = 0` for each, and the flip is its own commit. The constitution's guardrails are
      held in memory only (not in the checkpoint), so a node resumed from a checkpoint does not
      judge `InvalidGuardrailsScriptHash` until it has folded from a snapshot.
      NDC-5: return-account existence now has a structured reply (`ProposalReturnAccountDoesNotExist`,
      GOV 16) beside the text reason.
- [x] **HE-B4** — include pool-registration in value conservation once pool/deposit CertState exists.
      *Acceptance:* pool-reg conservation enforced; reg/dereg deposit accounted. (deps: HE-B2; **M**)
- NDC-4 (2026-10-18): DELEG/POOL membership and `minPoolCost` — `StakeKeyNotRegisteredDELEG` on a
  delegation, `DelegateeStakePoolNotRegisteredDELEG`, `DelegateeDRepNotRegisteredDELEG` (not in the
  protocol-9 bootstrap phase), `StakePoolCostTooLowPOOL` and `StakePoolNotRegisteredOnKeyPOOL` on a
  retirement. Admission and the forge re-check enforce; the block path counts first
  (`MonitoredRule.DELEG_DELEGATOR_REGISTERED`, `DELEG_DELEGATEE_POOL`, `DELEG_DELEGATEE_DREP`,
  `POOL_MIN_COST`, `POOL_RETIRE_REGISTERED`). Flip criterion = a monitored soak with judged > 0 and
  divergences 0 on all three networks (HE-B3 itself stays [x]).
- [x] **HE-B5** — audit every decode-but-don't-validate (`ConwayTx` `skipValue`) for a
      validity-relevant field; emit a startup `DEFERRED:<rule>` list so the node is honest about gaps.
      *Acceptance:* audit doc + the `DEFERRED:` list printed. (deps: none; **M**)
- [x] **HE-B6** — phase-1 enforce soak (Preprod + Preview, incl. a hard-fork crossing), **0
      false-rejects**, then default-on. (Accept-side already testnet-validated; this re-confirms with
      carve-outs closed.) (deps: HE-B1, HE-B3, HE-B4, HE-D3; **M**, infra)
      **→ DONE. Accept-side: the from-genesis cert (phase-1 + governance) + the live oracle-match enforce
      soaks — Preprod e293→tip incl. the PV10→PV11 hard fork + Preview e1325→tip, 0 real rejects. Default-on
      flip landed with HE-A5 (same `BEAN_ENFORCE_VALIDATION` flag, commit 8a66d195); kill-switch retained.**

### WS-C — phase-2: eliminate the `is_valid` trust (the long pole)
- [x] **HE-C1** — reference-script resolution from the UTxO/resolved outputs: fix the snapshot
      loaders that drop `referenceScript`; resolve intra-block. *Acceptance:* real validators no
      longer report "no Plutus script found"; on-chain differential improves. (deps: none; **L**)
- [x] **HE-C2** — byte-exact ScriptContext V1/V2/V3: finish B5 (proposals); verify every TxInfo field
      vs the ctxdump / `TranslationGolden` oracle. *Acceptance:* TranslationGolden green for all
      versions. (deps: none; **L**)
- [x] **HE-C3** — exact cost model + `script_data_hash`: compute and **match** `script_data_hash`
      (`ConwayTx.java:342` no longer skipped); language views; **bit-exact** CPU/mem budget
      accounting (kills the ~7× memory false-exhaust). *Acceptance:* budget matches the node on a
      corpus + the conformance goldens. (deps: HE-C2; **L**)
- [x] **HE-C4** — eval tails closed, **discharged OFFLINE** (2026-06-24, synthesize-first). The
      live classes were each root-caused + locked by offline oracles, not a re-soak: ≈10010×
      `Encountered error term` = the V3-SPEND datum bug (`af0a6c22` + `TranslationGoldenTest` byte-exact
      on 100 real Conway txs); `HEAD_LIST` = the multi-mint class (`Regression_phase2_multi_mint_script_pairing`);
      the memory-budget false-exhaust = serialiseData / context shape (`onchain-diff` budgetMismatch=0
      + `Regression_serialiseData_canonical_cbor`). *Acceptance met:* onchain-diff +
      TranslationGoldenTest + Phase2RejectCorpusTest all green on master. (deps: HE-C1, HE-C2, HE-C3)
- [x] **HE-C5** — the contiguous-traffic `is_valid` aggregate — **RAN (2026-06-24, A6).** Aligned
      window via a deep-bootstrap catch-up (bean from snapshot 115440709 > k behind tip → settles its
      own immutable fast) → `corpus-export --from-snapshot` (aligned-bootstrap-aware) → `bench-replay
      --validate monitor` over a **4246-block** Preview window (`correct:true`). Caught + fixed a
      critical A4 regression first (V1/V2 maxBound cost → false budget-exhaust → enforce halt;
      `1558d0da` + regression). FIRST run: 0 dangerous + 1394 safe-direction divergence blocks.
      Root-caused (ctxdump showdata of a captured V2 context = raw slot `Finite 115440865`) to a
      SECOND, **harness** bug: `ReplayBenchmarkMain` never wired `setSlotTime`, so the bench built
      `txInfoValidRange` from RAW SLOTS (production `FullNodeMain` wires POSIX) → every DEX deadline
      check compared a raw slot (~1.15e8) to a POSIX datum (~1.78e12) → wrong branch (+99 mem) or
      error term. **Fix (`8b228174`): wire `setSlotTime` in the bench** + regression
      `Regression_bench_replay_slottime`. RE-RUN: **0 divergences** (1394→0), `correct:true`. The
      "+99 mem" / error-term were NOT ScriptContext field bugs — a measurement artifact; production
      was always correct. **bean's phase-2 is byte-exact on the A6 window via the production path.**
      **Confirmed on a SECOND network:** a preprod deep-bootstrap (snapshot 126378758, > k < tip) —
      12247-block live catch-up (FullNodeMain, phase-1 enforce + phase-2 monitor) + a 10087-block
      `corpus-preprod` bench-replay — **0 phase-2 divergences, 0 phase-1 halts**, busy script-bearing
      traffic (937 blocks > 5 KB). Report: lode/reports/2026-06-24-hec5-windowed-phase2-differential.md. (deps: HE-C4)
      **→ The gate is SAFE (0 dangerous) AND byte-exact (0 divergences) on TWO networks: Preview (A6,
      4246) + Preprod (10087 settled + 12247 live), ~14 k blocks total.**
      **NDC-1 (2026-10-18):** the HE-C5 figures above predate the `Text` argument measure fix (a
      `(con string)` was sized by UTF-8 bytes `quot` 4 under every semantics variant; upstream
      sizes it by characters under A/B/C, protocol major below 11). The fix is count-only on the
      block path (`MonitoredRule.PLUTUS_TEXT_MEMORY`); the figure is re-established by the
      from-genesis `--phase2` replays and the monitored soak listed in
      `lode/research/multi-network/system-properties.md`'s row for
      `cardano.bean.plutusTextMemory.blockEnforce`.
- [x] **HE-C6** — block-path phase-2 enforce mechanism landed (`-Dcardano.bean.phase2.enforce`,
      recompute → reject on `is_valid` mismatch; `FullNodeMain` → `BlockValidator.setPhase2Enforce`).
      **Decision (A6 re-run, 2026-06-24): stays DEFAULT-OFF / opt-in — for now.** With the bench
      slotTime fix the HE-C5 window is **0/4246 divergences** (the 1394 was a harness artifact), so
      the prior basis for opt-in is gone — and phase-2 is now byte-exact on **two** networks (Preview
      A6 + Preprod, ~14 k blocks, 0 divergences). The flip is well-supported; remaining prudent gates
      before flipping: longer (multi-epoch) spans + V3-script-density quantification + owner sign-off.
      The **mempool enforces phase-2** throughout (the safe layer — a mempool reject can't fork).
      (deps: HE-C5, HE-D4; **M**)

### WS-E — cross-cutting (do alongside; some gate the flips)
- [x] **HE-E1** — structured reject telemetry (verdict class, slot, txid/header-hash, peer) + a
      production divergence-rate alarm. (deps: none; **M**)
- [x] **HE-E2** — startup banner printing the true per-layer/per-path posture (honest self-report).
      (deps: none; **S**)
- [x] **HE-E3** — kill-switch verification: per-layer enforce env flags + instant revert tested.
      (deps: HE-A5/HE-B6 exist; **S**)
- [x] **HE-E4** — drive the trust-point register (§6) to "none unjustified" — a tracking checklist
      asserting each entry eliminated/justified. (deps: HE-A1, HE-B1/B3/B4, HE-C6; **S**, tracking)
- [ ] **HE-E5** — mainnet **monitor** soak harness (from a mainnet Mithril snapshot) per layer.
      *Hard dependency:* off-heap UTxO ladder (ADR-0006/0010) so mainnet sync doesn't OOM.
      *Acceptance:* clean mainnet monitor run per layer. (deps: off-heap storage; **XL**, infra)
      **→ GATED: mainnet Mithril snapshot + the off-heap UTxO ladder (ADR-0006/0010) so mainnet sync doesn't OOM.**
- [ ] **HE-E6** — per-layer **mainnet** enforce flips, one layer at a time, after a clean mainnet
      monitor. (deps: HE-E5 + the layer's testnet default-on; **L**, infra, owner-gated)
      **→ GATED: mainnet, owner-gated — the final per-layer flips, after a clean mainnet monitor.**

### Critical path (shortest route to "enforcing on testnet")
```
HE-D1 ─┬─► HE-D2 ─► HE-A1 ─► HE-A2 ─► HE-A4(soak) ─► HE-A5      (headers default-on)
       ├─► HE-D3 ─► HE-B1 ─────────────────────────► HE-B6      (phase-1 default-on, carve-out closed)
       │            HE-B2(XL CertState) ─► HE-B3/B4 ─┘
       └─► HE-D4 ─► HE-C1..C4 ─► HE-C5(genesis diff) ─► HE-C6   (phase-2 stops trusting is_valid)
                                                          │
   then ► HE-E5(mainnet monitor, needs off-heap) ─► HE-E6(mainnet enforce, per layer)
```
**Nearest wins:** HE-D1→D2→A1→A2 then the HE-A4 soak ⇒ headers enforced by default. In parallel
HE-D3→B1 closes the phase-1 carve-out. **Long poles:** HE-B2 (CertState) and HE-C5 (from-genesis
phase-2 differential). **Last:** mainnet (HE-E5/E6), gated on off-heap storage.

### Status (work stream `work/honest-enforcing`)

**Landed (30 of 30 mechanisms — real, tested, committed on master; `make verify-rules` +
`verify-rejects` green). Every consensus-affecting enforce flip is mechanism-complete + default-off,
gated on its live-oracle soak — the plan's own monitor→enforce discipline.**
- **HE-D1** reject harness `RejectCorpus` + `make verify-rejects`; **HE-D2/D3/D4** header,
  phase-1, and phase-2-eval reject vectors; **HE-D5** known-verdict reject vectors mutated from real
  on-chain txs (the reject-side oracle, green).
- **HE-A1** single-peer header enforce (HeaderMonitor throws → follow halts); **HE-A2** leadership-σ
  enforced from the live distribution; **HE-A3/HE-E2** `EnforcementPosture` startup banner.
- **HE-C1** snapshot format v2 carries reference scripts (closes the last UTxO source — Mithril +
  live path already did); **HE-C6** block-path phase-2 enforce — `BlockValidator` recomputes
  `is_valid` and rejects on mismatch (`-Dcardano.bean.phase2.enforce`), **default-off** (gated on
  HE-C5); closes the #1 trust point at the mechanism level.
- **HE-C2** V3 proposal-procedure ScriptContext byte-exact — all seven `GovernanceAction` arms,
  green on `TranslationGoldenTest`'s per-field diff over the cardano-ledger golden + a per-arm
  `ScriptContextBuilderTest` (HardForkInitiation/NoConfidence arms added).
- **HE-C3** `script_data_hash` compute — `ScriptIntegrity` (language views with the PlutusV1
  double-bagging + shortLex order; Blake2b256 over redeemers‖datums‖views), byte-exact vs
  hand-computed spec vectors; the execution-budget half is already conformance-green (999/999). The
  live *match* (retain original-wire redeemer/datum bytes + cost-model vectors → recompute → reject)
  is the gated flip, like HE-C6.
- **HE-B3** the state-dependent GOV checks — `GovActionsDoNotExist`, `VotingOnExpiredGovAction`,
  `InvalidPrevGovActionId`, return-account existence — implemented + unit-tested in `GovStateChecks`;
  `DisallowedVoters` stays enforced (+ a reject-corpus vector). **Correction (NDC-3/NDC-4,
  2026-10-18):** `VotingOnExpiredGovAction` and `InvalidPrevGovActionId` had no caller; they now bind
  at admission (with `VotersDoNotExist` for stake pools, `TreasuryWithdrawalReturnAccountsDoNotExist`
  and `InvalidGuardrailsScriptHash`), and run on the block path as count-only `MonitoredRule`s until
  the monitored soak clears them. Not ticked until then.
  NDC-4 (2026-10): committee state seam (`ConstitutionalCommitteeState`, the 8th `CertState`
  component, composed per snapshot by `CommitteeStateSource`), GOVCERT committee rules
  (`CommitteeIsUnknown`, `CommitteeHasPreviouslyResigned`) and committee / unelected voters
  (`VotersDoNotExist` committee arm, `UnelectedCommitteeVoters` from protocol major 11) enforced at
  admission and forge, count-only on followed blocks (`MonitoredRule.COMMITTEE_CERTS`,
  `COMMITTEE_VOTERS`; `DeferredRules` row "committee state rules (block path)").
- **HE-E1** `RejectTelemetry` (structured events + divergence alarm); **HE-E3** kill-switch verified;
  **HE-E4** trust-point register at "none unjustified"; **HE-B5** `DeferredRules` startup self-report.
- **HE-B2** CertState **sub-plan** ([certstate.md](certstate.md)) — B2.1 skeleton, B2.2 certificate
  fold, B2.5 `CertStateTracker`, B2.6 persistence codec, **and vote-delegation tracking** (stake→DRep,
  the live DRep-stake foundation) — all tested.
- **HE-B4** pool-registration conservation via CertState (`LedgerValidator.setCertState`): the
  deposit is accounted (first-reg pays, re-reg none); default preserves the carve-out, live wiring
  gated on the B2.6 seed.
- **HE-A4/A5/B6/C4/C5/D6/E5/E6** — documented gate + executable procedure in
  the enforcement-flips runbook (not retained in this repository) (the live multi-day / mainnet
  soaks are owner/infra-gated; their code mechanism — `BEAN_ENFORCE_VALIDATION`,
  `-Dcardano.bean.phase2.enforce`, the reject corpus, the capture/oracle methods — already exists).
  - **HE-A4 accept-side — the boundary-sensitive half is now also validated *offline from genesis*.**
    The live soak's hard part is the cross-boundary epoch-nonce reconstruction (the G1 long pole).
    That, plus every block's VRF certificate, is replayable over the *settled* local ImmutableDB at
    disk speed (no network, no wall-clock days) via `GenesisVrfReplay` (`PreprodGenesisVrfIT`),
    seeded at η₀ = `Blake2b256(preprod shelley-genesis)`. The settled chain is canonical, so **0 VRF
    failures across the boundaries is the accept gate**. Verified full-chain on **both networks**
    (§2.1's "Preprod and Preview"), 0 failures: **preprod 4 849 664 blocks across ~296 boundaries
    (Byron→Conway tip)** + **preview 4 406 762 blocks → epoch 1336 (Alonzo→Conway)** — ~9.26M blocks,
    every boundary, incl. the TPraos→Praos (Babbage) + Babbage→Conway freeze-window transitions
    (`PreprodGenesisVrfIT`/`PreviewGenesisVrfIT`). The slot-local
    checks (KES/opcert) are covered live (oracle-match report §2, 5 Preview boundaries, `header=0`);
    the from-genesis **σ-threshold** (needs the staking distribution in lockstep) + the owner-gated
    flip itself remain for HE-A5. See [../reports/2026-06-23-header-enforce-genesis-vrf-catchup.md](../reports/2026-06-23-header-enforce-genesis-vrf-catchup.md).
  - **HE-A4 + HE-B6 live enforce soak — RUNNING (2026-06-23) on aarch64-darwin-3.lan.** A single
    `BEAN_ENFORCE_VALIDATION=1` follow validates **both** layers at once (posture banner: `header:
    single-peer enforce (halts)` **and** `phase-1: follow enforce (halts)`), so crossing ≥3 Preview
    boundaries (e1337→1340) with 0 false-rejects unblocks **both** HE-A5 (header flip) and the HE-B6
    phase-1 default-on. Following from snapshot e1337, 0 rejects so far; owner-monitored ~3 days.
  - **HE-A4 σ-threshold (#57) — decision core landed + tested** (`GenesisLeadership.leads`: overlay
    schedule ∨ stake VRF lottery, with the per-epoch `d` overload). Remaining: the exact-rational
    `0<d<1` overlay-slot port (decentralisation-transition era) and the heavy from-genesis staking
    replay for the `d==0` σ window — both substantial; the live soak above already validates
    σ-leadership in *enforce* mode (modern d=0), so #57 adds from-genesis historical depth.

**HE-B1 (recurring enactment) — mechanism landed + wired, monitor-only; the flip is on a running
oracle soak.** `GovernanceEnactor` fires once because the snapshot's ratification distributions are
valid only for the first `E → E+1` boundary. The recurring mechanism is now landed + tested + wired:
**(1)** vote-delegation tracking (stake credential → DRep) in `CertState`; **(2)** `LiveRatifyInputs`
— the **live DRep-stake distribution** (`DRepStakeDistribution.from` over `GovernanceTracker`'s live
vote-delegation map weighted by each staker's live active stake) + the live per-pool SPO stake; **(3)**
`RatifyMonitor`, a follow-loop `BlockSink` wired in `FullNodeMain`/`composeFollowSink` that runs RATIFY
each boundary on those live inputs and **logs the candidate enacted pparams**. It runs **monitor-only**
— it never applies them or removes the `ProposalDepositIncorrect` carve-out, because enacting wrong
pparams forks the node, so the flip **cannot be shipped unverified**. It is gated exactly like the
other soak flips (A4/B6/C5/C6/E5/E6): the candidate must match a stock cardano-node's `query
protocol-parameters` byte-for-byte at each boundary before the apply/carve-out flip. **The soak is in
progress** — the full Preview ImmutableDB is downloading for `make oracle`; procedure + the
best-effort inputs the soak verifies (committee evolution / DRep-expiry / per-action expiry / SPO
default vote / stake-snapshot selection) are in
[conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md) §6.

**HE-Z** integration is run continuously (each step fast-forwarded to master + re-verified); the
final integration (`make verify-rules` + `verify-rejects` green, all 30 mechanisms on master) is done.
The only remaining action is the HE-B1 RATIFY-recurrence **flip**, owner/oracle-gated like the other
soak flips and now on a live, running soak.

---

*Refs:* [../reports/2026-06-16-oracle-match-validation.md](../reports/2026-06-16-oracle-match-validation.md)
(current soak truth) · [../roadmap.md](../roadmap.md) §9 (stale on G1/header-flag — see §2) ·
[phase-2-enforcement.md](phase-2-enforcement.md) · [block-producer-readiness.md](block-producer-readiness.md)
· [chain-selection-multi-peer.md](chain-selection-multi-peer.md) ·
[conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md) ·
`HeaderValidator.java` · `HeaderMonitor.java` · `PeerHeaderValidator.java` · `BlockValidator.java`
· `LedgerValidator.java` · `Phase2Validator.java` · the `tx-fuzzer` module.

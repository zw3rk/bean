---
type: Research
title: "Transaction fuzzing — hardening N2C/N2N tx admission"
status: design
---

# Transaction fuzzing — hardening N2C/N2N tx admission

> Multi-agent research (4 independent passes, reconciled here per rule 11). Goal: a
> tool that *blasts* bean's transaction-submission protocols (N2C LocalTxSubmission,
> N2N TxSubmission2) and **proves the strict mempool never admits a fundamentally
> invalid transaction and the node never misbehaves** (crash / hang / OOM / wedge /
> accept-invalid / reject-valid). Motivated by π Lanningham's Dugite bounty
> evaluation and the Nov-2025 "Poison Piggy" mainnet partition.

> **Status — DELIVERED (+ all follow-ups).** Strict/lenient `AdmissionMode` + `TxObserver`
> seam wired into both node entrypoints (`--admission-mode`). The `tx-fuzzer` module ships a
> by-construction oracle (28 cases), jqwik no-crash properties, real-on-chain-tx mutation
> seeds, a runnable N2C blaster (`make fuzz`) with an over-the-wire IT, and N2N
> TxSubmission2 malicious-peer harnesses (both directions). Outcomes: bean is **not**
> vulnerable to the Dugite signature-truncation bug (C1/C3), is **already hardened** against
> the deep-nesting/length-bomb DoS class (C8) and the N2N protocol-mechanics (N2N-5/POOLCRY-2),
> and the fuzzer **found + fixed five real over-lenient wrong-length-hash divergences** (the
> Poison-Piggy class): input `transaction_id`, cert pool/vrf key-hashes, multiasset
> `policy_id`/`asset_name`, output datum-hash, withdrawal reward-account. See §8.

---

## 1. Is there an existing Cardano transaction fuzzer? (the survey)

**No dedicated, standalone adversarial Cardano transaction fuzzer exists** (verified by
GitHub code search — a negative-by-search, not a proof). There *is* a lot of reusable
machinery, ranked by leverage:

| Rank | Artifact | What it gives us | URL |
|---|---|---|---|
| 1 | **`conway.cddl` (Huddle-authored) + `cuddle`** | The canonical Conway tx grammar + a generator that emits random **conforming** CBOR straight from the spec — mutate around its productions for non-conforming inputs. Highest-leverage generator. | cardano-ledger `eras/conway/impl/cddl/`; input-output-hk/cuddle |
| 2 | **ouroboros-network per-protocol CDDL specs** + bidirectional conformance harness | `tx-submission2.cddl`, `local-tx-submission.cddl`, … as our **wire-format oracle**; the `encode→validate` / `generate→decode` test pattern to mirror for our N2C/N2N codecs. | ouroboros-network `cardano-diffusion/protocols/cddl/` |
| 3 | **gouroboros (Go) fuzz harnesses + real-hex seed corpora** | The closest existing analogue: `protocol/message_fuzz_test.go` fuzzes **all 16 mini-protocol decoders** (incl. localtxsubmission, txsubmission) seeded with real per-era CBOR, asserting *no panic*. `ledger/fuzz_test.go`, `cbor/fuzz_test.go`. Directly maps to a JVM harness shape. | blinklabs-io/gouroboros |
| 4 | **cardano-ledger generators** (`TxGen.hs`, `Properties.hs`, `Trace.hs`) + 83 `ImpTest` files | How to generate *semantically*-invalid txs (bad/stripped witnesses, duplicate certs, `IsValid=False`) — beyond byte-level malformation. | IntersectMBO/cardano-ledger |
| 5 | **Pallas `pallas-validate` (Rust)** | A clean, enumerable, offline phase-1 validator — the friendliest **differential oracle** and the cleanest reject-class taxonomy (see §3). | txpipe/pallas |
| 6 | **cardano-blueprint vectors**; **Amaru DST / moog+Antithesis** | Golden conformance corpus; a *consensus-divergence* fuzz pattern (distinct from tx-decoder fuzzing). | cardano-scaling/cardano-blueprint; pragma-org/amaru; cardano-foundation/moog |

**Takeaway:** we are filling a genuine gap. The build is "stand on the CDDL + steal
gouroboros's harness shape + differential against Pallas/cardano-node," not "invent
from scratch."

---

## 2. Threat model — the bug-class checklist (what a fuzzer MUST exercise)

Derived from π Lanningham's audits and the real mainnet incidents. Each class is
cross-referenced to **bean's current behaviour** (verified in-repo) — that cross-ref is
the point of this section.

### 2.1 The motivating failures

- **Dugite bounty** (314pool.com/post/dugite-bounty): an AI-"vibe-coded" node
  **silently accepted a 1-byte-truncated Ed25519 signature (63 B)**, admitted the tx to
  its mempool, forged it into a block, and **split consensus** from the Haskell node.
  Impact ladder (Pi's words): single operator → indefinite mempool-poison DoS; minority
  stake → fork-on-demand; plurality stake → **funds theft by bypassing signatures**.
- **"Poison Piggy"** (Nov 21 2025, ~14 h degradation; intersectmbo incident report):
  a decoder change **accepted over-length hashes and silently truncated** them instead
  of rejecting → a delegation cert with an oversized pool-id hash → buggy vs old decoders
  diverged → chain partition. **No CVE assigned.**
- **Jan 2023** (~60 % nodes crashed): a `CanonicalMap` (MultiAsset) insert produced
  **unbalanced trees** on a multi-policy-ID tx after a UTxO re-order — a data-structure
  *invariant* violation, i.e. an adversarial-input *crash* class.

### 2.2 The checklist, mapped to bean

| # | Bug class | Fuzzer test | bean status (verified) |
|---|---|---|---|
| **C1** | Truncated/over-length **crypto field** silently accepted | Ed25519 sig 63/65 B; vkey 31/33 B; KES≠448 B; VRF≠80 B | **NOT VULNERABLE (verified).** `Ed25519.verify` (`crypto/.../Ed25519.java:106`) explicitly `return false` when `publicKey.length != 32 || signature.length != 64`; a 63-B sig fails the UTXOW witness check (`Witnessing.java:66`) → tx rejected, in relaxed *and* full mode. This is the exact Dugite bug and bean closes it. Fuzzer should still prove it empirically across the surface. |
| **C2** | Over-length **hash** truncated not rejected (Poison Piggy) | hash32→33 B, hash28→29 B on pool-id, datum/script/addr/anchor/auxdata hashes | **PARTIAL — needs per-site audit.** `Credential` enforces 28 B (`Credential.java:31`); `script_data_hash` / `auxiliary_data_hash` / datum-hash / pool-id / anchor hashes are **not yet confirmed** to enforce exact length and never truncate. This is the precise class Poison-Piggy exploited (pool-id hash in a deleg cert) — top priority for the fuzzer + a decode-site audit. |
| **C3** | Signature/witness verification **bypass** | valid-shaped wrong-key / wrong-message witness | Gates 9/13 Ed25519-verify; confirm wrong-msg/wrong-key fails. |
| **C4** | Mempool **admits a fundamentally-invalid tx** | any C1–C3 tx reaching the mempool = finding | The core invariant to defend. |
| **C5** | …which is then **forged** | assert nothing the strict mempool rejects can be forged | Forge path pulls from mempool — invariant holds iff C4 holds. |
| **C6** | **Consensus divergence** vs Haskell oracle | differential: `bean-accepts? == node-accepts?` | bean already uses chain-as-oracle + `ctxdump`; extend to tx-level. |
| **C7** | **Decoder-leniency mismatch — BOTH directions** | over-lenient (accept what node rejects — Dugite) AND **over-strict** (reject what node accepts — *wedges the follower*, see `conway-decode-leniency` memo) | bean **accepts** trailing bytes, unexpected map keys, dup map keys (last-wins), non-canonical ints. Each is a differential target. |
| **C8** | Resource / structure-invariant **crash/hang/OOM** | multi-policy MultiAsset, depth bombs, adversarial map-key ordering, giant arrays | **See §4 gap:** `admit()` catches `RuntimeException` but **not** `Error` (OOM/StackOverflow) or hangs — and `admit` is `synchronized`, so one hanging tx wedges the whole mempool. |

> **Critical-review note.** C7's *over-strict* direction is as dangerous as
> over-lenient for us: bean has historically wedged its follower by rejecting CBOR the
> Haskell ledger accepts (empty-multiasset `[coin,{}]`, deep native scripts > 1024,
> dup-set elements). The oracle must match **the Haskell ledger's actual leniency, not
> the literal CDDL.** A fuzzer that only hunts accept-invalid would miss half our risk.

---

## 3. The oracle problem — the validity ladder

A reject is only a *bug* if it's misclassified. Classify every input onto a rung; the
fuzzer asserts a verdict **only where the verdict is state-independent.**

| Layer | Question | Strict mempool MUST… | Comparable across impls? |
|---|---|---|---|
| **L0 CBOR well-formedness** | Valid CBOR at all? (RFC 8949: major types, lengths, indefinite/break, depth, bignum tags) | reject **cleanly** (no OOM/hang) | yes — state-free |
| **L1 CDDL conformance** | Matches the Conway `transaction` grammar? (wrong key/type, dup set element, out-of-range tag, oversized asset_name, missing `#6.258`) | reject — **but honour ledger leniency** (C7) | yes, with leniency caveat |
| **L2 phase-1 stateless** | Static checks: fee present, size ≤ max, no negative value, output ≥ minUTxO, network-id match, mint policy present, witness-count sanity | reject | yes — **the fuzzer knows by construction** (it injected the defect) |
| **L3 phase-1 stateful** | Needs UTxO/ledger state: `BadInputsUTxO`, `ValueNotConservedUTxO`, `FeeTooSmallUTxO`, missing-witness-for-real-input, double-spend, expired TTL | reject *given the same state* | **trap** — a reject here is *valid behaviour*; only comparable if both impls share the **same UTxO snapshot** |
| **L4 phase-2 (Plutus)** | Script result + ex-units | reject = valid; bean is **monitor-mode only** (M5) | out of scope for "must reject" — assert *no misbehave* only |

**Decision procedure.** A generated tx is **fundamentally invalid** iff it fails L0,
L1, or the stateless part of L2 — invalid *regardless of any ledger state*. For those,
assert bean **rejects cleanly**. For L3, **share state or do not compare the accept/reject
bit** — only that neither impl misbehaves. Compare reject *classes* loosely (normalize
bean's `ConwayApplyTxErr` and node's `ApplyTxErr` to a common enum — the
`MsgRejectTx` reason is CBOR `Any`/ledger-defined, **never compare reject bytes**).

Pallas's `PostAlonzoError` enum is the cleanest reference vocabulary for L2/L3
(`TxInsEmpty, InputNotInUTxO, FeeBelowMin, NegativeValue, MaxValSizeExceeded,
OutputWrongNetworkID, MintingLacksPolicy, VKWrongSignature, …`).

---

## 4. bean's current admission surface (verified seams)

```
N2C: LocalTxSubmissionServer.run → NodeToClientServer.admit(genTx)
       → GenTx.extractStandaloneTx (unwrap [eraIdx,tx] / tag-24) → Mempool.admit(byte[])
       decode-fail → MsgRejectTx "malformed GenTx"  (connection stays up)
N2N: MempoolTxConsumer.receive(byte[]) → Mempool.admit(byte[])
       reject → silently dropped (no peer feedback)
```

`Mempool.admit(byte[]) → Result` (`ledger-conway/.../Mempool.java:306`):
1. `MAX_TX_BYTES` (1 MiB) pre-decode cap → Rejected.
2. `Tx.decode` in `try { } catch (RuntimeException)` → Rejected("malformed").
3. dedup (idempotent Accept).
4. byte-budget → Rejected.
5. `validate(tx)` (the ~23 phase-1 gates) in `try { } catch (RuntimeException)` →
   Rejected("internal validation error").
6. store → Accepted.

**~23 ordered phase-1 gates** in `validate`: size cap, phase-2 presence, witness count
(<1024), aux-data hash, metadata size, witness validity (Ed25519), validity interval,
min-fee & max-size, inputs-exist, witnesses, script-witnesses present/extraneous, value
conservation, min-UTxO, network-id (outputs + body), value size, collateral count,
ex-units, governance proposals (stateless). Governance voter semantics are
**deferred** (defer-on-unknown).

### The two structural gaps the fuzzer must probe

1. **`catch (RuntimeException)` ≠ no-misbehave.** `OutOfMemoryError` and
   `StackOverflowError` are `Error`, not `RuntimeException` — they **escape** the guard.
   A hang (unbounded loop/allocation *before* an exception) escapes too. And `admit` is
   `synchronized`, so **one hostile tx that hangs/OOMs wedges the whole mempool monitor.**
   → fuzzer must hunt depth-bombs, giant-array length headers, pathological multiasset.
2. **No global strict/lenient/passive mode.** Today's only axes are
   `witnessesValid(maxBytes)` (relaxed: decode + vkey only, no tip UTxO) vs
   `setFullValidation(tipUtxo, pparams, …)` (full phase-1), plus
   `setPhase2Enforce(boolean)`. "Relaxed" still **rejects** on decode/witness failure —
   there is **no mode that decodes, classifies, and records without dropping**. The
   passive-listener requirement needs a new abstraction (§6).

---

## 5. The Conway construction (mutation) surface

Full field-level catalog: **[conway-tx-surface.md](conway-tx-surface.md)** — verified
live against `conway.cddl @ master`. Summary of the mutation axes the generator must
cover:

- **`transaction_body`** keys `0,1,2,3,4,5,7,8,9,11,13,14,15,16,17,18,19,20,21,22`
  (gaps at 6/10/12 — inject "unknown key 6/10/12 present" → must reject); each optional
  present/absent; wrong type at key; dup key; non-canonical order; empty input set;
  donation = 0 (violates `positive_coin`).
- **`transaction_output`**: alonzo array vs babbage map form (mix both in one tx);
  address header/network nibble; value `coin` vs `[coin, multiasset]`; asset_name 33 B;
  multiasset zero-quantity; datum hash vs inline; `script_ref` (tag-24).
- **`witness_set`** keys `0–7`: vkey (32 B/64 B — **C1**), bootstrap, native, plutus
  v1/v2/v3, plutus_data, **redeemers (Conway dual map/array form)** — empty (illegal),
  tag 6, index > 2³², ex_units negative.
- **Certificates** tags `0–18` (gaps at 5/6/19 — inject → must reject); credential/drep
  tag ranges; pool_params (unit_interval num>denom, port>65535, ipv4/ipv6 length, dns>128).
  **Tag 16 (script-DRep reg) historically tripped bean's witness logic — high value.**
- **Governance** (keys 19/20): voter tag, vote ∈ {0,1,2}, all 7 `gov_action` arms,
  `protocol_param_update` keys + `cost_models`.
- **Encoding-level (cross-cutting):** tag-258 set wrapper present/absent (must be
  all-or-nothing per CIP-21); definite vs indefinite; canonical vs non-canonical map
  order / minimal-int; tag-24 CBOR-in-CBOR (hashing is over the **original** bytes —
  re-encode-equal must change script_data_hash → reject); bignum tags 2/3; tag 30.

---

## 6. Strict / lenient / passive — the mode design (IMPLEMENTED, P0)

Two cooperating pieces on the admission path, orthogonal to the existing
relaxed-vs-full(tip-UTxO) and phase-2 axes — **landed in `ledger-conway`** (commit on
`work/tx-fuzzer-hardening`):

```java
// AdmissionMode.java
enum AdmissionMode {
  STRICT,   // reject & DROP any failure; the hardening target & the only forge/relay stance. DEFAULT.
  LENIENT   // same validation, but invalid txs are SURFACED to the observer, not dropped silently —
}           //   the substrate for the future passive sentry. Still never admits invalid to the forge set.

// TxObserver.java — the "record-don't-drop" door (default TxObserver.NONE = zero overhead)
interface TxObserver {
  void observed(Observation o);                 // fired once per admit, in ANY mode, before return
  record Observation(byte[] rawTx, Optional<byte[]> txId, Verdict verdict,
                     AdmissionMode mode, String reason, Optional<ConwayApplyTxErr> structured) {}
  enum Verdict { ACCEPTED, MALFORMED, INVALID, RESOURCE }
}
```

Decisions made (and why a 2-value enum, not the 3-value {STRICT,LENIENT,PASSIVE} first
sketched): a *passive listener* = `LENIENT` + a recording `TxObserver`. PASSIVE isn't a
distinct admission policy — it's a consumer of the observer seam — so collapsing it keeps
the enum to exactly the two modes the user named (strict + lenient) and avoids a vacuous
third value. Constraints honoured:
- **Additive, non-breaking.** `Result = Accepted | Rejected` is unchanged, so the N2C/N2N
  switch sites don't ripple. The richer classification rides on `Observation`, not `Result`.
- **The forge/diffuse set holds only fully-valid txs in *every* mode** — no mode can make
  the node forge an invalid tx (defends C4/C5 unconditionally). LENIENT changes only
  whether a *rejected* tx is recorded vs discarded.
- **STRICT is the default**; an unregistered observer (`NONE`) means admission allocates
  no `Observation` — zero hot-path cost until a sentry opts in.
- **An observer that throws can never break admission** (caught + ignored under the lock).
- The passive *sink* (persisting the captured stream) is the separate sentry tool, out of
  scope here; the seam is the door, and it is now open.

Still to thread (later phases): expose the mode + observer at the node level
(`FullNodeMain`/`NodeToClientServer`/`MempoolTxConsumer`) — e.g. an `--admission-mode`
flag and routing N2N silent-drops to the observer in LENIENT. And LENIENT/PASSIVE must
**still** be hardened against C8 (no crash/hang/OOM) — a sentry that OOMs on a depth-bomb
is worse than useless; that is the fuzzer's job (P1).

---

## 7. Fuzzer architecture (generative + mutation + differential, JVM-native)

```
seed corpus (real on-chain txs from followed blocks + golden vectors + ledger CDDL vectors)
        │
        ▼
ConwayTxGenerator  (jqwik Arbitrary<TxModel> built from the §5 grammar; deliberate
        │           off-spec variants flagged "expect-reject @ rung Lx")
        │ encode → byte[]
        ▼
Byte/CBOR-token mutator  (Jazzer-driven: flips, truncation, length-header corruption,
        │                 tag-24/258 corruption, depth bombs, indefinite⇄definite swap)
        │ byte[]
        ├─────────────► bean Mempool.admit / Tx.decode      (in-process — fast, coverage-guided)
        ├─────────────► bean LocalTxSubmissionServer / TxSubmission2Server over loopback mux
        │                    (catches hang/wedge/window-accounting the in-process path can't)
        ├─────────────► cardano-node over LocalTxSubmission  (canonical differential oracle)
        └─────────────► Pallas pallas-validate (offline)     (enumerable phase-1 oracle)
        ▼
Differential oracle: normalize → {ACCEPT, REJECT(class), MISBEHAVE(crash|hang|OOM|wedge)}
        • L0/L1/L2-stateless: assert bean REJECT-clean; compare class loosely
        • L3 stateful: share UTxO snapshot OR compare only "no misbehave"
        • any MISBEHAVE = bug;  any accept-invalid = bug;  any reject-valid (vs oracle) = bug
        ▼
jqwik integrated shrink → minimal failing tx → Regression_<issue>_<slug> (rule 9)
```

- **Engine split.** Jazzer on raw `byte[] → Tx.decode/admit` for L0/L1 crash/DoS hunting
  (it catches uncaught exceptions, OOM, **timeouts/hangs**, stack overflow — exactly the
  §4 gap-1 classes). jqwik (existing `propertyTest`) structure-aware generator for L1/L2
  semantic coverage, with **integrated shrinking** giving minimal reproducers for free.
- **Protocol harness** is a second mode driving the real servers over a loopback mux —
  the only way to see hang/wedge and TxSubmission2 window-accounting bugs.
- **JVM-clean.** The tx-decode/phase-1 path has **no FFI** (native is confined to
  crypto-ffi-sodium for VRF/BLS/KES; witness verify is pure-JVM BouncyCastle) — so
  Jazzer/JQF instrumentation works without native-fuzzing complications.
- **Differential is the gold standard** but heavier (needs a reference node). The
  **by-construction generative oracle** (the generator *knows* it injected a defect at
  rung Lx) gets us most of the value with zero external infra — do it first.

---

## 8. Proposed phased plan

Each phase is independently valuable; TDD throughout (rule 0); each fixed defect → a
`Regression_*` test (rule 9). Likely a new `tx-fuzzer` Gradle module depending on
`ledger-conway, network-protocols, cbor, testkit, bean-wallet`.

- **P0 — Mode abstraction + observer seam. ✅ DONE** (`ledger-conway`, branch
  `work/tx-fuzzer-hardening`). `AdmissionMode {STRICT, LENIENT}` (default STRICT) +
  `TxObserver` (fired on every `admit` with a classified `Observation`; default `NONE`).
  Additive — `Result` unchanged. Forge set stays valid-only in both modes. 4 new tests
  (default-strict, observer-sees-every-verdict, lenient-records-invalid-without-forging,
  throwing-observer-can't-break-admission); `:ledger-conway:check` green. *Node-level
  wiring (`--admission-mode` flag) deferred to a later phase.*
- **P1 — Crash/DoS hardening (C8). ✅ DONE (verified already hardened).** Implemented as
  jqwik no-crash properties (`MempoolFuzzProperties`: raw garbage, seed-driven mutations
  incl. a 200k-deep nesting bomb, the full wrong-length-witness space) rather than Jazzer —
  the existing `propertyTest` infra, no new dep, reproducible seeds. **Finding: bean is
  already hardened.** `CborReader.skipValue` is iterative over a heap work-stack (cannot
  `StackOverflow`) + a `MAX_NESTING_DEPTH=65536` clean-throw backstop + declared lengths
  bounds-checked, not pre-allocated. Locked in by corpus probes (deep-nesting + length
  bombs) that assert clean rejection.
- **P2 — Crypto/hash hardening (C1/C2/C3). ✅ DONE.** C1/C3: **verified not vulnerable** —
  `Ed25519.verify` length-checks (32/64) and returns false (corpus `crypto-vkey-31`,
  `crypto-sig-63/65`, `crypto-wrong-message`). **C2: found + fixed FIVE** real over-lenient
  wrong-length-hash divergences (all the Poison-Piggy class — cardano-node's `Hash`/`RewardAcnt`
  decoders reject, bean accepted; each TDD'd probe→fix and verified safe via `:node-app:test`
  block-replay, the lengths being era-invariant):
  (1) input `transaction_id` ≠ 32 B (`ConwayTx.decodeInputs`, `Regression_input_txid_length`);
  (2) cert pool/vrf key-hashes ≠ 28/32 B (`ConwayTx.decodeCerts` via `hashOfSize`,
  `Regression_pool_keyhash_length`) — the field the real incident exploited;
  (3) multiasset `policy_id`≠28 B / `asset_name`>32 B (`ConwayOutputCodec.decodeMultiAsset`,
  `Regression_multiasset_length`);
  (4) output datum-hash ≠ 32 B (`ConwayOutputCodec.decodeDatumOption`,
  `Regression_datum_hash_length`);
  (5) withdrawal reward-account ≠ 29 B (`ConwayTx.sumWithdrawals` via `readRewardAccount`,
  `Regression_reward_account_length`).
  The remaining hash sites are **not** this class and already safe: anchor and
  `script_data_hash` are *skipped* (not truncated/used) by the decoder, and
  `auxiliary_data_hash` is compared against the 32-B computed aux hash (a wrong length can't
  match).
- **P3 — Structure-aware generator + by-construction oracle. ✅ DONE.** `ConwayTxFuzzer`
  (28-case layer-tagged corpus) + `MempoolOracleTest` over relaxed + full mempools, **plus
  real-on-chain-tx mutation seeds** (`realSeeds()` decodes a bundled Preview block; `nextRandom`
  mutates real certs/governance/multiasset/datums; `RealSeedTest` confirms they decode — the
  reject-valid guard — and mutate without crashing admission).
- **P4 — Protocol harness. ✅ DONE (N2C + N2N).** `N2cBlaster` + `FuzzerMain` (`make fuzz`)
  blast a live node's N2C `LocalTxSubmission` over the real socket+mux+handshake+GenTx path;
  `N2cBlastIT` proves it end-to-end. **N2N TxSubmission2** malicious-peer harnesses both
  directions: `N2nConsumerFuzzTest` (bean pulling from a malicious provider — never admits an
  invalid tx, tears down cleanly on over-window/over-reply/wrong-type) and `N2nProviderFuzzTest`
  (bean serving a malicious consumer — POOLCRY-2). *Malformed-message-frame (mux-level) fuzzing
  remains future work.*
- **P5 — Differential oracle (C6/C7).** *Future (the one remaining item).* The by-construction
  oracle already gives the accept/reject verdict for state-independent defects with no external
  infra; a shared-UTxO-snapshot differential vs Pallas / cardano-node would extend coverage to
  state-dependent (L3) verdicts and the reject-valid (follower-wedge) direction.

---

## 9. Critical-review caveats (things flagged, not assumed)

- "No standalone tx-fuzzer exists" and "no CVE assigned" are verified-by-search, not
  proofs of a negative.
- Dugite findings are π Lanningham's own account (internally consistent; corroborated by
  the matching Poison-Piggy mainnet bug class and the official intersectmbo incident report).
- `MsgRejectTx`'s reason CBOR is `Any` / ledger-defined (ouroboros-network PR #4580,
  Pallas #115) — **compare normalized error classes, never reject bytes.**
- TxSubmission2 exact window/ack numeric caps were not verified from a primary source —
  pull them from bean's `TxSubmission2` constants / the network-spec PDF before encoding
  them into the P4 harness.
- **C1 — RESOLVED (verified): bean is NOT vulnerable to the exact Dugite bug.**
  `Ed25519.verify` length-checks (32/64) and returns `false` on a mismatch, so a
  truncated/over-length sig or wrong-length vkey fails the witness check and the tx is
  rejected in both relaxed and full mempool modes. The fuzzer should still assert this
  empirically across the whole witness surface (incl. bootstrap witnesses) and confirm
  no path skips witness verification on the single-tx mempool route.
- **C2 — still open: per-decode-site hash-length audit.** Only `Credential` (28 B) is
  confirmed; the other hash sites (the Poison-Piggy class) need verification that they
  reject wrong-length and never truncate. Highest-priority remaining decode-robustness item.

## Sources

cardano-ledger Conway CDDL `eras/conway/impl/cddl/data/conway.cddl`; input-output-hk/cuddle;
ouroboros-network `cardano-diffusion/protocols/cddl/`; blinklabs-io/gouroboros
(`protocol/message_fuzz_test.go`, `ledger/fuzz_test.go`); txpipe/pallas
(`pallas-validate/src/utils/validation.rs`); π Lanningham — Dugite bounty
(314pool.com/post/dugite-bounty), Poison-Piggy post-mortem, Jan-2023 post-mortem;
intersectmbo network-partition incident report; Jazzer (CodeIntelligenceTesting/jazzer);
JQF+Zest (rohanpadhye/jqf); jqwik (jqwik.net); CIP-21; RFC 8949.
Bean seams: `ledger-conway/.../Mempool.java`,
`network-protocols/.../localtxsubmission/`, `.../txsubmission2/`,
`node-app/.../localclient/`.

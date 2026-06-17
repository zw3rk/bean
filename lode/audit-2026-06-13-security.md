---
type: Audit
title: "Deep Security Audit #2 — cardano-bean (2026-06-13)"
---

# Deep Security Audit #2 — cardano-bean (2026-06-13)

**Scope:** the network-facing node — transaction acceptance, block following, the
exposed N2N/N2C channels, the CBOR/mux substrate, crypto, and on-disk state.
**Primary concern (owner):** a *network split*. Bean must not accept a transaction
or block that cardano-node rejects, nor reject one cardano-node accepts (barring a
genuine node bug, which we flag separately). And no exposed channel may be exploited
to crash, wedge, or desync a bean node.

**This is the second pass.** The first audit (`lode/audit-2026-06-12-security.md`)
drove ~30 fix commits on `security/audit-2026-06-12-fixes`. This pass had three
jobs: (1) **verify** each landed fix, (2) hunt for **regressions** the fixes
introduced, and (3) find what the first pass **missed**. Six specialist passes ran
(CBOR/mux, N2N protocols, tx-acceptance parity, consensus/header/block parity,
mempool/diffusion+crypto, storage+N2C). The load-bearing findings below were then
**re-verified by hand against the current source and upstream cardano-ledger
`master`** (the local `iohk/cardano-ledger` checkout is from 2023 and is not
trusted for spec facts — see the in-repo memory note).

---

## TL;DR

The fixes are, in the main, **sound** — the DoS/bounds hardening (mux allow-list,
connection caps, blockfetch/txsubmission bounds, CBOR depth guard, witness/size
caps), the Ed25519-via-libsodium backend, the ChainDb lock-narrowing refactor, and
the tx-parity additions (withdrawal network check, aux-hash, empty-input reject,
pool-registration conservation skip) all hold up under scrutiny. Most are confirmed
byte- or behaviour-exact. See **§7 Verified-OK**.

But this pass found **three new HIGH issues** — two that are genuine
network-split / liveness risks, and one integrity regression — plus the
**critical consensus residuals are still open** from the first audit:

> **⚠ Status (read before the table):** the three new HIGH issues below
> (CBOR-DEPTH, TX-14, N2N-10b) **have since been FIXED** — see the *Remediation
> status* section at the end of this doc for the commits. The genuinely still-open
> items are **CONS-1 / CONS-5** (Praos header validation), which run **monitor-mode
> only** pending the G1 enforce flip ([roadmap §9.1](roadmap.md)).

| ID | Sev | Class | One-line |
|----|-----|-------|----------|
| **CBOR-DEPTH** | HIGH | reject-divergence (split/liveness) | Bean caps CBOR nesting at 1024; the Conway native-script decoder has **no** depth limit → bean rejects (and wedges block-following on) a deep-but-valid native script the node accepts. |
| **TX-14** | HIGH | accept-divergence (split) | Bean decodes inputs as a `List` with no duplicate check; Conway (decoder v9+) **fails** to decode a set with duplicate elements → bean admits a duplicate-input tx the node rejects. |
| **N2N-10b** | HIGH | integrity regression | The roll-*forward* path applies a block to the UTxO **before** `ChainDb.addBlock`, and discards `addBlock`'s boolean → a non-linking block mutates the ledger while the ChainDb refuses it (store/ledger desync). |
| **CONS-1** | CRITICAL | residual (unfixed) | Praos header validity (slot/KES/VRF/leader-VRF threshold) is still not enforced on the follow path; bean trusts peer headers. |
| **CONS-5 / CONS-9** | HIGH | residual (unfixed) | Header size / block-body size / protocol-version bounds and maintained chain-state (nonce evolution) not checked. |
| **TX-3** | HIGH/MED | accept-divergence | Reference-script min-fee surcharge always uses `refScriptsSize = 0` → bean under-charges and accepts a tx the node rejects as under-paid. |
| **TX-4** | MEDIUM | two-sided divergence | Validity-interval admission uses the **tip slot**, not the wall-clock current slot → rejects not-yet-expired-at-wallclock txs / accepts ones expiring soon, both diverging from the node's check. |
| **STOR-15** | MEDIUM | local DoS / robustness | LocalStateQuery tears down the whole N2C connection on an unknown/malformed query instead of replying `MsgFailure`. |
| **POOLCRY-2** | MEDIUM | DoS | TxSubmission2 provider's `outstanding` map is unbounded under a non-acking peer. |

Lower-severity and INFO items, plus the still-deferred consensus/ledger-state
subsystems, are in §5–§6. A dedicated **§8 — reject-divergences *introduced by the
fixes*** answers the owner's explicit "double-check and flag" instruction.

> **Bottom line for the team:** the network-channel hardening is in good shape, but
> **two parity bugs (CBOR-DEPTH, TX-14) and one integrity regression (N2N-10b) are
> exploitable split/wedge vectors that should be fixed before any wider rollout**,
> and the **CONS-1 critical residual** (no Praos header validation) remains the
> single largest correctness gap — bean still trusts the headers its peers send.

---

## 1. Methodology & confidence

- Each fix commit on the branch was read as a diff (`git log/show` over
  `merge-base master HEAD..HEAD`) and then against the *current* file state.
- Findings marked **Confidence: High (source-verified)** were read by the auditor
  in the cited file at the cited lines in this pass.
- Spec/parity claims were grounded in **upstream cardano-ledger `master`** via
  `raw.githubusercontent.com`, not the local checkout. The two that anchor the
  HIGH parity findings are quoted in §2.
- "Verified-OK" means the fix was confirmed to do what it claims *and* not to
  introduce a reject-divergence; it is not a proof of total correctness.

---

## 2. Part A — Accept/Reject divergences (network-split risk)

These are ordered by the owner's priority: anything where bean and cardano-node
disagree on whether to accept a tx or block.

### [HIGH] CBOR-DEPTH — bean rejects deep-but-valid native scripts; the same cap wedges block-following
- **Where:** `cbor/.../CborReader.java:218` (`MAX_NESTING_DEPTH = 1024`),
  `:230-233` (`skipValue` throws `CborException` past the cap); reached on the tx
  path via `ConwayTx.decodeWitnessSet:597` (`r.readRawItem()` → `skipValue()`)
  before `NativeScript.decode:600`; and on the **block** path via the identical
  witness-set decode during `ledger.applyBlock`.
- **Kind:** new (this pass) — a *re-frame* of the first pass's "CBORMUX-1
  StackOverflow". The StackOverflow angle is in fact **mitigated** (see note), but
  the depth cap is a parity bug.
- **Category:** reject-divergence → split / chain-follow liveness.
- **Evidence (both sides):**
  - *Bean:* `readRawItem` calls the depth-bounded `skipValue()`; a native script
    nested deeper than 1024 throws `CborException` *before* `NativeScript.decode`
    runs. On the mempool path `Mempool.admit` catches it (`RuntimeException`) and
    returns `Rejected("malformed transaction: CBOR nesting depth exceeds 1024")`.
    On the block-follow path it propagates out of `applyBlock`, the block fails to
    apply, and the follower re-fetches and fails again — **the node stalls at that
    block**.
  - *cardano-node:* the Conway native-script (`Timelock`) decoder has **no depth
    limit**. Verified on `cardano-ledger` master,
    `eras/allegra/impl/.../Allegra/Scripts.hs`:
    ```haskell
    decRaw 1 = Ann (SumD TimelockAllOf) <*! D (sequence <$> decCBOR)
    decRaw 2 = Ann (SumD TimelockAnyOf) <*! D (sequence <$> decCBOR)
    decRaw 3 = Ann (SumD TimelockMOf) <*! Ann From <*! D (sequence <$> decCBOR)
    ```
    Pure recursive descent, bounded only by `maxTxSize`. A `script_all` nests in
    3 CBOR bytes per level (`0x82 0x01 0x81 …`), so a 16 KB-max-size tx can carry
    a ~5 000-deep native script that cardano-node decodes and validates fine.
- **Impact:** In the band [1025, ~maxTxSize/3] bean and the node disagree. An
  adversary can craft such a tx (within the size limit), get any cardano-node SPO
  to forge it into a block (the node has no reason to reject it), and **every bean
  follower then wedges permanently at that block** — a network-wide liveness break
  for bean nodes, adversary-triggerable. Likelihood is low (no honest traffic nests
  scripts past single digits) but the failure is catastrophic and exactly the split
  class the owner is worried about.
- **Fix:** Match the node — the only real limit is `maxTxSize`. Raise the CBOR skip
  cap above the deepest structure a max-size tx can encode **and** make the
  recursive decoders (`skipValue`, `NativeScript.decode`/`decodeList`, and the
  later Plutus-data decoders) **iterative with an explicit work-stack** so the
  higher depth cannot StackOverflow on a platform thread. Equivalently: bound by
  *bytes consumed* (already bounded by `maxTxSize`/`MAX_TX_BYTES`), not by Java
  recursion depth. Add a regression tx/block with a ~4 000-deep `script_all`.
- **Confidence:** High (source-verified bean side; upstream-verified node side).
- **Note (StackOverflow downgrade):** the first pass flagged this as a HIGH
  StackOverflow that escapes `catch (RuntimeException)`. It does **not** in
  practice — `readRawItem` bounds the captured item to depth ≤1024 before
  `NativeScript.decode` re-parses it, so the recursion is capped at ~1024 (≈2 048
  frames) and the throw is a catchable `CborException`. The residual defense-in-depth
  concern (the native-script and Plutus-data re-parsers rely on the *upstream*
  `skipValue` guard rather than enforcing their own bound) is folded into the fix
  above. The *parity* problem, not the crash, is the real issue.

### [HIGH] TX-14 — duplicate set elements: bean admits what Conway rejects at decode
- **Where:** `ConwayTx.decodeInputs:447-460` — reads the optional 258 set tag
  (`:449-451`) then collects into an `ArrayList` with **no** duplicate detection.
  Same pattern for collateral inputs (`:160`) and reference inputs (`:166`).
- **Kind:** new (this pass). (First pass listed TX-14; this pass nails the
  direction and the upstream semantics.)
- **Category:** accept-divergence → split.
- **Evidence (both sides):**
  - *Bean:* `decodeInputs` builds a `List`; duplicates pass through. The tx then
    decodes successfully and proceeds to validation.
  - *cardano-node:* in the **Conway** decoder version (≥9) a set with duplicate
    elements **fails to decode**. Verified on `cardano-ledger` master,
    `libs/cardano-ledger-binary/.../Decoding/Decoder.hs`:
    ```haskell
    decodeSet v = ifDecoderVersionAtLeast (natVersion @9)
        (decodeSetEnforceNoDuplicates v) (Set.fromList <$> …)
    -- decodeListLikeEnforceNoDuplicates:
    when (len /= count) $ fail "Final number of elements … does not match the total count"
    ```
    i.e. if the de-duplicated size differs from the decoded element count, decoding
    **fails**. So a tx with duplicate transaction inputs is rejected at
    deserialization by every Conway node.
- **Impact:** Bean admits (and would diffuse / forge) a tx the network rejects
  outright — a clean accept-divergence. Beyond conservation effects, the duplicate
  may also be double-counted by bean's value computation, compounding the
  divergence. This generalises: **bean enforces set-no-duplicates *nowhere*** — the
  same gap applies to certificates, required-signers, withdrawals' set-typed
  neighbours, etc. The Conway "stricter sets" rule must be mirrored across all
  set-typed body fields.
- **Fix:** Decode every Conway set field with no-duplicate enforcement — reject on
  the first repeated element (mirroring `decodeSetEnforceNoDuplicates`). Cheapest:
  a `decodeSet` helper that tracks a `HashSet` of seen elements and throws on a
  repeat, used by `decodeInputs` and every other set field. Add positive (distinct)
  and negative (duplicate) decode vectors.
- **Confidence:** High (source-verified bean side; upstream-verified node side).

### [HIGH/MEDIUM] TX-3 — reference-script min-fee surcharge always computed with size 0
- **Where:** the min-fee computation reads `refScriptsSize = 0` because `UtxoEntry`
  carries no reference-script size; reached from `LedgerValidator`/`Mempool`
  min-fee enforcement.
- **Kind:** residual (first audit) — re-confirmed unfixed.
- **Category:** accept-divergence.
- **Evidence:** Conway adds a per-byte surcharge on the *reference scripts* a tx
  pulls in (the tiered `refScriptCostPerByte` schedule). Bean never resolves the
  byte-size of reference scripts attached to the resolved inputs, so the surcharge
  term is always 0; bean's `minFee` is therefore lower than the node's for any tx
  that references scripts. Bean accepts (as fee-sufficient) a tx the node rejects
  as under-paid.
- **Impact:** Accept-divergence for any tx using reference scripts (common with
  Plutus dApps). Currently masked because **TX-1 refuses all Plutus txs** — but a
  *native*-script reference input would still trip it, and it becomes live the
  moment phase-2 lands. Flag now, fix with the ref-script-size plumbing.
- **Fix:** Carry reference-script sizes on the resolved `UtxoEntry` (or resolve
  them at validation time) and apply the Conway tiered surcharge.
- **Confidence:** High (mechanism); reachability gated by TX-1 today.

### [MEDIUM] TX-4 — validity interval checked against the tip slot, not wall-clock
- **Where:** `Mempool` validity-interval admission uses `currentSlot` = the
  followed **tip** slot (set by `NodeFollower` via `mempool.setCurrentSlot(header.slot())`,
  `NodeFollower.java:295`), passed to `LedgerValidator.requireValidityInterval`.
- **Kind:** residual/partial-fix — TX-4 was wired to the tip slot in the first
  pass; this pass flags that the tip slot is the *wrong clock*.
- **Category:** two-sided divergence.
- **Evidence:** cardano-node validates `ttl`/`validity_interval_start` against the
  **current wall-clock slot** at admission, not the chain tip. Bean's tip slot lags
  wall-clock by up to the inter-block gap (and arbitrarily when not at tip). So bean
  can (a) **reject** a tx whose `invalid_before` is between tip-slot and now —
  which the node accepts — and (b) **accept** a tx that has already expired in
  wall-clock terms if the tip hasn't advanced past its `ttl`.
- **Impact:** Both directions diverge. Low frequency (only near interval
  boundaries) but two-sided, so it's a genuine parity bug.
- **Fix:** Drive the mempool's "now" from `SlotClock.currentSlot(wall-clock)`, not
  the tip header slot. (`SlotClock` already exists and is used by the forge loop.)
- **Confidence:** High.

### [MEDIUM] TX-MINUTXO — min-UTxO not enforced on the mempool path
- **Where:** min-UTxO (`coinsPerUTxOByte`) is checked on the block-application
  path but not on `Mempool.applyTransaction` (the admit path).
- **Kind:** residual.
- **Category:** accept-divergence.
- **Evidence:** A tx with an output below the min-UTxO value is rejected by
  cardano-node at the UTXOW/UTXO rule. Bean admits it to the mempool (the check is
  only on block apply), so bean would diffuse / forge a tx the node rejects.
- **Fix:** Apply the min-UTxO check in the shared `applyTransaction` so the mempool
  and block paths agree.
- **Confidence:** High.

### [MEDIUM] TX-21 — metadata 64-byte text/bytes limit not enforced
- **Where:** bean hashes auxiliary data (TX-12 fix, `checkAuxiliaryDataHash`) but
  never decodes the metadatum contents, so the per-item 64-byte limit is unchecked.
- **Kind:** new (this pass).
- **Category:** accept-divergence.
- **Evidence:** cardano-node's `InvalidMetadata` rule rejects any transaction
  metadatum text string or byte string longer than 64 bytes. Bean treats aux data
  as opaque bytes (hash only), so it admits a tx with an over-long metadatum that
  the node rejects.
- **Fix:** Decode the metadatum map (key 0 of aux data) and enforce the 64-byte
  bound on every text/bytes leaf. Add negative vectors.
- **Confidence:** Medium (mechanism clear; exact rule surface to confirm against
  the node's `validateMetadata`).

### [INFO] TX-1 — refusing Plutus txs is an *intentional* reject-divergence (assessed correct)
- `Mempool.validate` refuses any tx with `witnessSet().hasPlutus()`
  (`Mempool.java:405`, covering V1/V2/V3 scripts + redeemers). This is a deliberate
  reject-divergence: bean rejects (won't admit/forge) a class of tx the network
  accepts. **Assessed correct for the current milestone** — bean cannot compute
  `is_valid` without phase-2, so refusing is strictly safer than forging a block
  the network rejects. The effect is *degraded relay* (bean won't diffuse Plutus
  txs), **not a chain split**, because (a) bean is a non-forging follower in
  `FullNodeMain` and (b) other relays diffuse them. Must be retired at M5. Flagged
  here only because it is, technically, a reject-divergence the owner asked to see.

### [CHECK] maxTxSize / maxBlockBodySize consensus bounds
- `MAX_TX_BYTES = 1 MiB` (POOL-6) is a DoS pre-filter, **not** the consensus
  `maxTxSize` protocol parameter (16 KB on Preview/mainnet). Confirm the *consensus*
  `maxTxSize` check (tx size vs the protocol param) is enforced on the admit path —
  otherwise bean accepts a 17 KB–1 MiB tx the node rejects. Same for block-body
  size vs `maxBlockBodySize` (see CONS-3 residual, §4). Treat as a parity check item.

---

## 3. Part B — Integrity / state regressions

### [HIGH] N2N-10b — non-linking block mutates the UTxO before ChainDb rejects it
- **Where:** `NodeFollower.persistFollowedBlock:416-422`:
  ```java
  if (ledger != null) { ledger.applyBlock(point, raw); }  // :419  applies first
  chainDb.addBlock(block);                                 // :421  boolean DISCARDED
  ```
  `ChainDb.addBlock` returns `false` without changing anything if the block does
  not link to the current tip (`ChainDb.java:82-84`).
- **Kind:** regression — the apply-then-persist ordering was introduced to fix a
  *different* failure (don't advance the ChainDb past a block whose apply *throws*,
  per the method Javadoc). It opened the converse hole.
- **Category:** integrity / store-ledger desync.
- **Evidence:** If a (buggy or hostile) chain-sync peer sends a `RollForward` whose
  header does **not** link to bean's current tip — there is no prev-hash linkage
  check before apply — then `ledger.applyBlock` mutates the UTxO (spends/creates the
  block's tx effects) and *then* `addBlock` silently returns `false` and stores
  nothing. The UTxO/ledger now reflects a block the ChainDb does not contain →
  permanent desync; `query utxo` and mempool validation diverge from the actual
  stored chain. This is the exact mirror of the N2N-10 rollback fix (roll the
  ledger only if `rollBackTo` succeeded), which the first pass got right for the
  rollback direction but not the forward direction.
- **Impact:** A single non-linking RollForward from any N2N peer corrupts the live
  UTxO view for the rest of the run. N2N is the adversarial surface, so this is
  peer-triggerable.
- **Fix:** Gate the apply on linkage. Either check `block.prevHash()` against the
  current tip (or call `addBlock` first and apply only if it returned `true`), and
  keep the throw-safety: if `applyBlock` throws after a successful `addBlock`, roll
  the ChainDb back. The two operations must commit atomically (link-check → apply →
  store, with rollback on apply failure).
- **Confidence:** High (source-verified).

### [MEDIUM] STOR-15 — LocalStateQuery tears down the N2C connection on an unknown/malformed query
- **Where:** `LocalStateQueryServer.java:71-91` (the `catch (RuntimeException) →
  rethrow` kills the protocol thread); `LocalStateQueryDispatcher.java:80,93,108,127`
  throw `UnsupportedOperationException` for unknown tag / HardFork arm / non-Conway
  era / unhandled Conway query.
- **Kind:** new (this pass).
- **Category:** local DoS / robustness — inconsistent with the STOR-12 hardening.
- **Evidence:** A query bean doesn't serve (or malformed query CBOR) throws out of
  `answer`, the rethrow propagates out of `run()`, and via `stateQuery.join()`
  (`NodeToClientServer.java:212`) drops the *whole* N2C connection — including any
  in-flight submit on the same connection. The protocol has a first-class
  `MsgFailure` for exactly this; it is never sent. STOR-12 already fixed the
  analogous case for tx submission (malformed GenTx → `MsgRejectTx`, no teardown).
- **Impact:** A buggy/hostile local client forces a connection drop per unknown
  query. N2C is local-only (now 0600 + connection-capped per STOR-5), and the slot
  is freed in `finally`, so it is not a persistent DoS — but it is fragile and an
  honest cli that issues an unsupported query loses its session.
- **Fix:** Catch the handler exception in `LocalStateQueryServer` and reply
  `MsgFailure`, staying `Acquired` — mirror STOR-12.
- **Confidence:** High.

### [LOW] STOR-2 — restart UTxO/ChainDb skew (residual, mitigated by reset-to-snapshot)
- The block store fsyncs every settled block; the UTxO overlay is checkpointed
  every 200 blocks / clean shutdown. After a crash, `chainDb.tip()` can lead
  `snapshotUtxo.currentPoint()`. The follow loop resumes from `chainDb.tip()`, so
  the gap is **not re-applied** to the overlay; instead `FullNodeMain` detects the
  misalignment and either rolls the ChainDb back into the volatile fragment and
  replays, or falls back to `snapshotUtxo.reset(basePoint)` (full rebuild from the
  snapshot). So no silently-wrong UTxO is served — but fast crash-resume costs a
  re-follow. Remains deferred; the reset safety-net is intact.
  (`FullNodeMain.java:197-219`, `SnapshotUtxo.java:97-98,260-268`.)

### [LOW] STOR-3 — blocks read back from disk are served/applied without re-hashing (residual, by design)
- `ImmutableDb.read`/`VolatileDb.get` return stored bytes verbatim with no Blake2b
  recheck. Mitigated by on-ingress validation (CONS-3 body-hash check) and
  `rebuildIndex`'s bounds-checked tail-drop. Silent on-disk corruption would be
  served to clients undetected, but it is not a corruption *source*. Deferred per
  commit `14a7fa6` (serve-verify conflicts with the synthetic-block relay tests —
  an owner decision: rewrite those tests to forge real blocks, or add a
  storage-level checksum). The first pass's attempted serve-boundary verify was
  reverted for this reason; `ChainDbChainReader` is back to returning the stored
  body as-is (`ChainDbChainReader.java:72-74`).

---

## 4. Part C — Consensus residuals (still open from audit #1)

These were the largest gaps in the first audit and **remain unfixed**. They are not
regressions; they are unbuilt subsystems. They dominate the real-world
split/liveness risk and should head the roadmap.

### [CRITICAL] CONS-1 — Praos header validation not enforced on the follow path
- Bean follows headers from peers **without validating** the header body: KES
  signature over `serialize'(pvMajor, header_body)`, the VRF proof, the operational
  certificate, and the **leader-VRF threshold** (`vrfLeaderValue < f(σ)` via the
  `NonIntegral` math). The pieces exist (`consensus/HeaderValidator`, `LeaderElection`,
  the byte-exact KES/VRF/leader math the first pass verified) but are **not wired**
  into `NodeFollower`. Bean trusts whatever chain its peers feed it — it cannot
  distinguish the honest chain from a forged one and would follow an invalid chain
  a real node rejects (a split), and conversely has no basis to reject. This is the
  single most important correctness gap.
- **Fix:** wire `HeaderValidator` into the follow loop, maintain the Praos
  chain-state (epoch nonce evolution from the snapshot's `headerState`/`PraosState`),
  and validate every followed header before fetching/applying its block. Large; the
  building blocks are present and individually verified.

### [HIGH] CONS-5 / CONS-9 — header/block size, protocol-version, and maintained chain-state bounds
- Header size, block-body size vs `maxBlockBodySize`, and protocol-version bounds
  are not checked; the maintained nonce/chain-state needed for CONS-1 is not
  evolved. Same root cause as CONS-1.

### [MEDIUM] CONS-10 — protocol-version / era bound on followed headers
- Bean asserts the Conway arm but does not bound the header's declared protocol
  version against the active major version — a future-version header should be
  rejected (or trigger a hard-fork-aware path), not silently followed.

### [LOW] CONS-3 residual — `block_body_size` never validated
- The header's declared `block_body_size` is not checked against the actual fetched
  body length nor against `maxBlockBodySize`. CONS-3's body-*hash* check (verified
  OK, §7) catches corruption but not a size mismatch / oversize body. Cheap to add.

---

## 5. Part D — DoS / resource bounds

### [MEDIUM] POOLCRY-2 — TxSubmission2 provider `outstanding` map is unbounded
- **Where:** `TxSubmission2Client.java:65,107-143` — the provider trusts the
  consumer-supplied `ackNo`/`reqNo` (decoded as unbounded `(int) readUInt()`,
  `TxSubmission2.java:115`, not the spec's Word16) and `put`s every announced entry
  into `outstanding`, removed only by `ackNo`. A peer that requests with `ackNo=0`
  while bean's mempool churns grows the map without bound — one full-tx-bytes
  `Entry` per distinct tx ever announced, ×256 connections.
- **Fix:** cap `outstanding.size()` at the protocol window and treat over-window
  unacked state (or `ackNo`/`reqNo` > 65535) as a protocol violation → tear down.
  Mirrors the consumer-side N2N-5 bound.
- **Confidence:** High.

### [LOW] POOLCRY-4 — follow thread holds the mempool lock across full re-validation (now native Ed25519)
- `Mempool.revalidate()` is `synchronized` and re-runs full phase-1 validation —
  including every vkey-witness Ed25519 verify, now a native FFM call (CRY-1) — for
  every held tx on every adopted block, blocking all admit/query threads. Bounded
  (4 MiB mempool, 1024-witness cap) and self-recovering, but an attacker can
  maximise the stall by filling the mempool with max-witness fee-paying txs.
- **Fix:** cache per-tx witness validity (witnesses don't change once admitted) so
  revalidate re-checks only inputs/conservation; or revalidate off-lock against a
  snapshot and swap in.

### [LOW] POOLCRY-3 — rolled-back-block txs are not re-inserted into the mempool
- On `RollBackward`, bean rolls back the ChainDb/ledger but does not re-admit the
  disconnected blocks' still-valid txs (it `remove`d them on first confirmation).
  cardano-node re-adds them. No consensus impact for a non-forging follower; matters
  once bean forges on a public network. (`NodeFollower.java:210-227`, `:303` only
  revalidates on RollForward.)

### [LOW] N2N-10c — refused-rollback resync can livelock
- When a rollback is refused (below the volatile fragment), the resync re-intersects
  at the unchanged tip → potential reconnect livelock. Add backoff / treat a
  too-deep rollback as a terminal resync-from-snapshot.

### Confirmed bounded (verified-OK, see §7): mux protocol allow-list (MUX-1),
deliver-failure teardown (MUX-5), 256-connection cap (MUX-7), blockfetch batch
slot-span + 256 MiB budget (N2N-2), txsubmission provider/consumer caps
(N2N-4/5), handshake validation (N2N-7), CBOR depth/count/indefinite/canonical
guards (CBOR-1/2/4/5/6), witness cap (POOL-2), pre-decode size cap (POOL-6),
N2C socket 0600 + 64-cap (STOR-5).

---

## 6. Part E — Crypto

### [LOW] POOLCRY-1 — libsodium Ed25519 fallback is silent
- **Where:** `NativeCrypto.installLibsodiumEd25519()` is best-effort: on any
  `Throwable` it prints one stderr line and keeps the default **BouncyCastle**
  backend (`Ed25519.java:66`). It does not force `SodiumVrf` init.
- **Evidence:** CRY-1's whole point is to match cardano-node's strict/cofactorless
  Ed25519 (libsodium `crypto_sign_verify_detached`) instead of BouncyCastle's
  cofactored verify, which accepts some small-order/torsion signatures libsodium
  rejects. A non-forging follower (`FullNodeMain`) never exercises VRF, so a missing
  libsodium fails *silently* and the node runs the whole witness-verification path
  on BouncyCastle — re-opening the exact accept-set divergence CRY-1 closed. The
  fix's "a real node needs libsodium for VRF anyway" rationale doesn't hold for the
  validating-follower config (which the darwin-1 soak runs).
- **Fix:** make libsodium Ed25519 **mandatory** (fail-fast) for node mains, or
  eagerly force `SodiumVrf` class-init in the same step so a missing native lib
  aborts loudly on every entrypoint.
- **Confidence:** High (behaviour); Medium (real-world reachability).

### [INFO] POOLCRY-6 — deferred phase-2 crypto has real binding/validation gaps but is unreachable
- `SchnorrBip340Native` passes a raw 32-byte x-only key straight to
  `secp256k1_schnorrsig_verify` (missing `secp256k1_xonly_pubkey_parse`); `Bls12381`
  skips subgroup checks on some deserialization paths (CRY-4); `-D`-based native-lib
  path injection persists (CRY-6); ECDSA low-S / Schnorr edge cases (CRY-3/5). All
  reachable only via the Plutus CEK, which the mempool refuses (TX-1). **Unreachable
  today; must be fixed before M5 enables phase-2** — the Schnorr binding bug in
  particular would mis-verify or throw.

---

## 7. Verified-OK (fixes confirmed correct, with file:line)

The following first-audit fixes were confirmed to do what they claim **and** not to
introduce a reject-divergence. This is the team's confidence list.

**Crypto / CRY-1**
- `Ed25519.verify` delegates to a `volatile Backend` (default BouncyCastle); length
  checks (pk=32, sig=64) precede the backend; signing stays BouncyCastle.
  `SodiumEd25519` FFM binding `crypto_sign_verify_detached(sig,m,mlen,pk)` —
  descriptor, arg order, `rc==0`, per-call `Arena.ofConfined()`, empty-message
  `allocate(max(1,len))`, and **fail-closed** `catch(Throwable)→false` all correct.
  Differential test asserts libsodium accepts every BouncyCastle-accepted honest sig.
- KES (`Sum6Kes`): bounds-checks 448 B signature + period range before recursive
  parse; `update`/`genKey` zeroize spent leaf secrets/seeds. `OperationalCert`
  uses the caller's `maxEvolutions` (62, CONS-7) with overflow handled.
- VRF (`SodiumVrf`): queries sizes from the lib and asserts draft-03 (80 B proof /
  64 B output); fail-closed; `System.mapLibraryName` (no `-D`).
- CONS-7 confirmed: forge stops at genesis `maxKESEvolutions=62`, not the structural
  64 — no off-by-one (`ForgeServeMain.java:116`).
- Leader-election math (`NonIntegral`/`FixedPoint`, σ≤0 guard before f≥1),
  OCert/KES/VRF wire encodings — re-confirmed byte-exact (first pass).

**Tx parity**
- TX-6 withdrawal reward-account network check (`account[0] & 0x0F`) on the mempool
  `applyTransaction` path; TX-11 ADA-conservation skip for pool-registration;
  TX-12 `checkAuxiliaryDataHash`; TX-13 empty-input-set reject. None introduces a
  false-reject (see §8).

**Mempool / diffusion**
- POOL-1 single live view: `snapshotUtxo.liveEntryView()` is the one base shared by
  submit-validation, `query utxo`, and block-apply (`FullNodeMain.java:167-168,218`;
  `Mempool.java:166,214,482`); the frozen `RawUtxoEntryView` path is gone.
- POOL-4 bounded overlay rebuild; POOL-9 forge releases the mempool lock across
  VRF/KES while snapshot-then-drain stays precise (`ForgeServeMain.java:167-187`);
  POOL-2 1024-witness cap; POOL-6 1 MiB pre-decode cap; POOL-8 monitor slot.
- N2N-4/5 diffusion bounds; tx evicted between announce and serve → clean omission.

**Network / mux**
- MUX-1 protocol allow-list, MUX-5 deliver-failure teardown, MUX-7 256-conn cap +
  SO_KEEPALIVE/TcpNoDelay; N2N-2 blockfetch batch bound; N2N-6 stream-by-block;
  N2N-7 handshake accept validation; N2N-11 query-reply.
- CBOR-1 depth guard, CBOR-2 high-bit count reject, CBOR-4/5/6 skip-path
  array/indefinite/non-canonical rejects.

**Storage**
- STOR-6 ChainDb lock-narrowing: **proven safe**. `addBlock` is fully `synchronized`
  across `recent.removeFirst()`+`immutable.append()`; every reader's `recent*` access
  is under the monitor, so a fragment-miss is always followed by an immutable-hit for
  a settled block (no false-miss, no transiently-absent block). `ImmutableDb` uses
  **positional** `channel.read/write(.., pos)` (don't touch the shared channel
  position) and fsyncs+publishes the index entry only after bytes are durable — so
  concurrent serve during a settling append is sound. Only new wrinkle: `size()` is
  non-atomic (can be off-by-one mid-settle) — cosmetic, not used for any decision.
- STOR-1/4/5/8/9/10/11/12/13 all confirmed (single live view; `byTxIn` synchronized
  with bounded off-heap lookup; socket 0600 + 64-cap with no slot leak; loadOverlay
  rebuilds on torn checkpoint; MmappedUtxo opt-in only; RawUtxoStore overflow-safe
  bounds; overlay fsync-before-rename; malformed GenTx → MsgRejectTx; one-line logs).
- N2C LocalChainSync backpressure holds no ChainDb monitor while a slow client
  stalls; LSQ `Acquire` copies no UTxO (materialised per-query only);
  `query utxo --whole-utxo` (empty address set) returns empty — bean does not dump
  the whole UTxO.

---

## 8. Reject-divergences *introduced by the fixes* (owner's explicit ask)

The owner asked specifically to double-check that the hardening did not start
rejecting txs/blocks the node accepts. Result of that targeted review:

- **No false-reject introduced** by TX-6, TX-11, TX-12, TX-13, POOL-2, POOL-6,
  MUX-1, the CBOR count/indefinite/canonical guards, or the storage fixes. Each was
  checked against the corresponding cardano-ledger rule and rejects only inputs the
  node also rejects (TX-13 empty-input-set, TX-6 wrong-network withdrawal,
  TX-12 wrong aux-hash) or only over-resource-limit *connections/blobs* (not txs the
  node would accept).
- **TX-1 (refuse Plutus)** is an *intentional* reject-divergence — assessed correct
  (degraded relay, not split; retire at M5). See §2.
- **TX-4 (validity interval on tip slot)** is a fix that *created* a two-sided
  divergence — see §2; it should use wall-clock.
- **CBOR-DEPTH (MAX_NESTING_DEPTH=1024)** is the most serious fix-induced
  reject-divergence: the depth guard added for CBOR-1 rejects deep-but-valid native
  scripts the node accepts, and wedges block-following. See §2 — this is the one to
  fix first among the fix-induced divergences.

---

## 9. Prioritised remediation

1. **CBOR-DEPTH** — make recursive decoders iterative / bound by bytes not depth, so
   bean accepts exactly what fits a max-size tx (HIGH; split + liveness).
2. **N2N-10b** — link-check before `applyBlock`; atomic store↔ledger commit (HIGH;
   integrity, peer-triggerable).
3. **TX-14** — enforce set-no-duplicates on every Conway set field (HIGH; accept-
   divergence). Also confirm the **consensus `maxTxSize`** check (§2 CHECK).
4. **CONS-1 (+5/9/10)** — wire Praos header validation + maintained chain-state into
   the follow loop (CRITICAL; the building blocks are verified, the wiring is not).
5. **TX-3 / TX-MINUTXO / TX-21 / TX-4** — close the remaining tx-parity gaps.
6. **STOR-15 / POOLCRY-2** — MsgFailure instead of teardown; bound the provider
   `outstanding` map.
7. **POOLCRY-1** — make libsodium Ed25519 fail-fast on node mains.
8. Lower/INFO: POOLCRY-3/4, N2N-10c, CONS-3 size check, deferred phase-2 crypto
   (POOLCRY-6) before M5.

---

*Audit performed against branch `security/audit-2026-06-12-fixes`. Spec facts
grounded in cardano-ledger `master` via raw.githubusercontent.com (the local
checkout is stale and not trusted). Load-bearing findings (CBOR-DEPTH, TX-14,
N2N-10b) were re-verified by hand in the current source; the quoted upstream
decoders are reproduced in §2.*

---

## Remediation status (2026-06-13)

Worked end-to-end the same session. Each fix is TDD (failing test → fix), runs
green across the affected module suites, and is a single focused commit. Spec
directions were grounded in cardano-ledger `master` (not the stale local
checkout) so no fix introduces the opposite (reject-the-node-accepts) divergence.

### Fixed and verified

| Finding | Sev | Commit | What landed |
|---|---|---|---|
| **CBOR-DEPTH** | HIGH | `6f1af87` | `CborReader.skipValue` rewritten iteratively (heap work-stack, byte-bounded); `NativeScript.decode` → iterative `NativeScriptDecoder`; `NativeScript.satisfied` → iterative post-order. Depth backstop raised to 65536 (clears the deepest `maxTxSize`/`maxBlockBodySize`-bounded structure, below the test bomb). No more reject-divergence on deep-but-valid native scripts, no StackOverflow. Regressions: 5 000-deep skip, 20 000-deep decode+eval. |
| **N2N-10b** | HIGH | `f2c7c07` | `persistFollowedBlock` adds to the ChainDb first; the ledger apply is gated on linkage and rolled back if it throws. A non-linking RollForward can no longer mutate the UTxO. Regression: non-linking block leaves the ledger untouched. |
| **TX-14** | HIGH | `0ec3ede` | `decodeInputs` rejects a duplicate `(tx_id, index)` (Conway sets enforce no duplicates, decoder v9+). Covers inputs/collateral/reference. |
| **TX-21** | MED | `44b2587` | `ConwayTx.requireValidMetadata` enforces the 64-byte metadatum text/byte-leaf rule via a depth-safe walk of only the metadata map; wired into mempool admission. |
| **TX-MINUTXO** | MED | `185f5c3` | `applyTransaction` (mempool path) now runs `requireMinUtxo` like the block path. |
| **TX-4** | MED | `4156d7b` | Mempool validity-interval judged against the wall-clock slot (`max(tip, wallClock)`); `FullNodeMain` wires a linear `SlotClock` for Preview/Preprod (mainnet keeps the tip-slot fallback — Byron offset). |
| **STOR-15** | MED | `e57b289` | LocalStateQuery ends gracefully (one log line) on a malformed/unsupported query instead of a stack-trace flood; the connection's other N2C protocols keep serving. (`MsgFailure` is an *acquire* failure only — not applicable to a query, so it is deliberately not used.) |
| **POOLCRY-2** | MED | `9d73667` | TxSubmission2 provider caps the unacknowledged `outstanding` set (1024) and bounds `ackNo`/`reqNo` to Word16. |
| **POOLCRY-1** | LOW | `60b0471` | `NativeCrypto.requireLibsodiumEd25519` aborts node startup if libsodium can't load, instead of silently running the BouncyCastle accept-set divergence; all four node mains use it. |

### Deferred — with rationale (not safely fixable in a surgical pass)

- **CONS-1 / CONS-5 / CONS-9 / CONS-10 [CRITICAL/HIGH] — Praos header validation
  on the follow path.** **Monitor-mode increment landed** (`d818537`, after merging
  master's M5/governance work, which brought the maintained state within reach):
  a new `HeaderMonitor` runs `HeaderValidator.verify` (operational cert + KES sig +
  VRF cert + leader-stake threshold) on each followed header and *logs* divergences,
  never rejecting — wired into `NodeFollower`, constructed in `FullNodeMain` from the
  snapshot's `PraosNonces` (epoch nonce) and `PoolDistribution` (per-pool σ + VRF
  key). It validates within the snapshot's epoch (where the nonce is fixed and
  correct) and **pauses, logging once, at the first epoch boundary** — so it never
  logs the stale-nonce false positives the pre-merge state would have. **Remaining:**
  (a) the per-block nonce evolution (`PraosNonces.applyBlock/tickEpoch`, already
  implemented) + per-epoch pool-distribution refresh to validate past the boundary;
  (b) run the monitor against the live cardano-node oracle soak (`make soak`, ≥2
  epochs on darwin-1) to confirm zero divergences across a boundary; (c) only then
  flip to enforce mode. Still the largest correctness gap until (c), but no longer
  unstarted. **Top of the roadmap.**
- **TX-3 [HIGH/MED] — reference-script min-fee surcharge.** Needs reference-script
  byte sizes plumbed onto the resolved `UtxoEntry` (the size lives in the stored
  Conway `TxOut`'s `script_ref`, but the off-heap `RawUtxoStore`/`UtxoEntry`
  abstraction doesn't surface it). Mostly masked today (reachable only via a
  reference input to a script UTxO, and the surcharge is small), and the change
  touches the off-heap decode path. Best done with **M5** reference-script support
  rather than destabilising the off-heap store now.
- **CONS-3 size check [LOW].** The declared `block_body_size` is not validated, but
  the existing body-**hash** check (`validateFetchedBlock`) already guarantees
  integrity; a wrong body-byte-boundary computation would risk a *false-reject
  stall* (a self-inflicted split) for no integrity gain. Deliberately not added.
- **POOLCRY-3/4, N2N-10c [LOW].** Rollback mempool re-admission, revalidate-under-
  lock, and refused-rollback reconnect backoff — no consensus impact for a
  non-forging follower; bounded and self-recovering. Behavioural polish, deferred.
- **STOR-2/3/7/14, POOLCRY-6 [LOW/INFO].** Re-confirmed as owner-gated / M6a-roadmap
  / M5-gated deferrals (crash-resume fast path, serve-read-back hashing, address
  index, snapshot provenance, phase-2 crypto) — unchanged from the report body.

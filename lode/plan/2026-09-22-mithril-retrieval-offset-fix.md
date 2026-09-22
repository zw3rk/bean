---
type: PLAN
title: "Mithril signer: load the signing key under the label it was registered with"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Mithril retrieval-offset fix — implementation plan

- **Status:** Proposed — plan only; no source file has been modified.
- **Date:** 2026-09-22
- **Branch / HEAD:** `fix/leios-vote-seed-on-subscribe` @ `22ca59b37`
- **Diagnosis (confirmed, not re-litigated here):**
  [2026-09-22 Mithril signing analysis](../reports/2026-09-22-mithril-signing-analysis.md), F1/F2.
- **Supersedes:** the `C − 2` retrieval claim in
  [bean-native-mithril.md §6.6.2](bean-native-mithril.md) (see §6.6 of this plan for the erratum).
- **Live node:** mainnet producer, `zw3rk-bean.service`, epoch 657 (began 2026-09-21 21:45 UTC);
  next boundary ≈ **2026-09-26 21:45 UTC**. Neither live node is touched by this plan.

Every claim below carries a `file:line` against HEAD `22ca59b37`. Line numbers shift once edits
land; the anchors are the quoted code, not the numbers.

---

## 0. Decisions, up front

| Question | Decision |
|---|---|
| What is wrong | `MithrilSignerLoop.java:527` and `:592` load the per-epoch BLS key under label `C − 2`; the key in force at signing epoch `C` is stored under label `C − 1` (`:415` stores under `aggregatorEpoch + 1`). |
| Is a bare `2 → 1` the fix | **No.** The same constant is also consumed by `LiveSignerContext.java:164` and `:264` for the aggregator *round* index, where `2` is **correct**. A bare change breaks the live context (§2.1). |
| Shape of the fix | Two named Mithril offsets (`SIGNER_RECORDING_OFFSET = 1`, `SIGNER_SIGNING_OFFSET = 2`) and three one-line pure helpers; the load label is **derived by composition** from the store label — there is no third number to drift (§2.2). |
| The guard | A behavioural regression that drives the loop through five aggregator epochs against a first-principles aggregator mock and asserts the loop signs with the exact key it POSTed two epochs earlier — no bean offset constant appears in the test (§3). |
| Tests that encode the bug | 4 files, 11 edit sites, 8 test methods whose expected outcome flips after the fix; each is classified and justified in §5. Seven further tests/sites in those files are legitimately correct and are **not** touched. |
| Migration | **None.** The on-disk labels (`bls-epoch-<aggregatorEpoch+1>.key`) are already right; only the reader changes (§6.3). |
| Scope | F1 + F2 + the misleading javadoc/plan text only. F3, F4, F5, F6, F7, F10 are separate changes (§9). |
| Rollout | Deploy ≥ 24 h before the 657→658 boundary; the pre-boundary smoke is "state leaves `NOT_ELIGIBLE`"; a certificate with bean's party is only observable at the boundary (§8). |

---

## 1. The model — two offsets, named once

Mithril (mithril-common `entities/epoch.rs`) defines three constants. bean needs two of them and
derives the third:

| Mithril name | Value | Meaning | Where bean applies it today |
|---|---|---|---|
| `SIGNER_RECORDING_OFFSET` | `+1` | A key POSTed while the aggregator advertises epoch `E` is registered **as** (and bean stores it **under**) `E + 1`. | `MithrilSignerLoop.java:112`, `:415`; custody key label `:478` → `MithrilSignerKeyCustody.java:250-251` |
| `SIGNER_SIGNING_OFFSET` | `+2` | A round registered **during** `E` signs at `E + 2` (`registered_at + 2 == signing_at`, stated by the aggregator on `/signers/registered/{E}`). | `LiveSignerContext.java:164` (`epoch − 2` → the round for the current AVK) and `:264` (`epoch − 2 + 1` → the round for next-AVK seed parts) — **correct**, but reached through the misnamed `SIGNER_RETRIEVAL_OFFSET` |
| `SIGNER_RETRIEVAL_OFFSET` | `−1` | At signing epoch `C`, the key/initializer to load is the one recorded under `C − 1`. | **Nowhere** — bean's constant of this *name* holds `2` and is applied to the key label at `:527`/`:592` |

The relationship that must hold, for every aggregator epoch `E`:

```
store label  = E + SIGNER_RECORDING_OFFSET                   = E + 1
signing epoch = E + SIGNER_SIGNING_OFFSET                     = E + 2
load label at signing epoch C = C − SIGNER_SIGNING_OFFSET + SIGNER_RECORDING_OFFSET = C − 1
```

Worked against the live evidence (keystore `/home/zw3rk/bean-db/node/mithril-signer/`, aggregator
GETs from the analysis report):

| Aggregator epoch during POST | Key file written | `/signers/registered/{E}` | Signs at | Key the loop loads today (`C − 2`) | Key it must load (`C − 1`) |
|---|---|---|---|---|---|
| 654 (Sep 6) | `bls-epoch-655.key` | `registered_at 654, signing_at 656` | 656 | 654 (absent) | **655** |
| 655 (Sep 11) | `bls-epoch-656.key` | `registered_at 655, signing_at 657` | 657 | 655 (16 days stale) | **656** |
| 656 (Sep 16) | `bls-epoch-657.key` | `registered_at 656, signing_at 658` | 658 | 656 | **657** |
| 657 (Sep 21) | `bls-epoch-658.key` | `registered_at 657, signing_at 659` | 659 | 657 | **658** |

Where the earlier reasoning went wrong (commit `da1caba8a`, 2026-08-30, and the javadoc at
`MithrilSignerLoop.java:128-135`): it read `registered_at + 2 == signing_at` and concluded the
**key label** offset is 2, on the belief that `registered_at` "is also the round number a signer
itself posted at registration". It is not. bean POSTs (and labels) `registered_at + 1`. The
aggregator's own `signer_routes.rs` says so: *"the given epoch is the epoch at which the signer
registered, the store works on the recording epoch, so we need to offset"*. The original plan
(§6.6.1, `bean-native-mithril.md:602-612`) had this right — `C − 1` — and §6.6.2 "corrected" it
to `C − 2` by conflating the round index with the key label.

---

## 2. The code change

### 2.1 Why a bare `1` is wrong, and why `2` cannot simply be deleted

`SIGNER_RETRIEVAL_OFFSET` (`MithrilSignerLoop.java:137`) has **four** consumers with **two**
meanings:

| Consumer | Uses it as | Needs |
|---|---|---|
| `MithrilSignerLoop.java:527` (`signMithrilStakeDistribution`) | key label | `1` |
| `MithrilSignerLoop.java:592` (`signCardanoDatabase`) | key label | `1` |
| `LiveSignerContext.java:164` (`registeredSignerSet`) | round index for `/signers/registered/{E}` | `2` |
| `LiveSignerContext.java:264` (`computeSeedParts`, as `− OFFSET + 1`) | round index | `2` |

Changing the constant to `1` makes `registeredSignerSet(C)` fetch `/signers/registered/{C − 1}`,
whose `signing_at` is `C + 1 ≠ C`; the guard at `LiveSignerContext.java:166-175` then throws
`IllegalStateException("recorded round … signs at epoch …, not the requested signing epoch")` on
**every tick** — the loop would go from permanent `NOT_ELIGIBLE` to permanent `ERROR`. Writing a
literal `1` at `:527`/`:592` and leaving `2` for the context keeps two independently plausible
numbers three hundred lines apart — exactly the condition that produced this defect.

### 2.2 The change (recommended)

**`node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilSignerLoop.java`**

1. `:112` — keep `private static final long SIGNER_RECORDING_OFFSET = 1;`. Its javadoc
   (`:102-111`) is correct; leave it.

2. `:114-137` — **delete** `SIGNER_RETRIEVAL_OFFSET` and its javadoc. In its place add, in this
   order:

   ```java
   /** Mithril's SIGNER_SIGNING_OFFSET (+2): a round registered DURING aggregator epoch E signs
    *  at E + 2 — the `registered_at + 2 == signing_at` the aggregator states on
    *  /signers/registered/{E}. Package-private for LiveSignerContext (the round index). */
   static final long SIGNER_SIGNING_OFFSET = 2;

   /** The registration (recording) epoch — the `epoch` bean POSTs, and the keystore label —
    *  for a key registered while the aggregator advertises {@code aggregatorEpoch}. */
   static long recordingEpoch(long aggregatorEpoch) {
     return aggregatorEpoch + SIGNER_RECORDING_OFFSET;
   }

   /** The aggregator epoch DURING which the round in force at {@code signingEpoch} was
    *  registered — the {E} of /signers/registered/{E} and of epoch-settings.current_signers. */
   static long registeredDuring(long signingEpoch) {
     return signingEpoch - SIGNER_SIGNING_OFFSET;
   }

   /** The keystore label of the key in force at {@code signingEpoch}: the label bean gave the
    *  key it POSTed registeredDuring(signingEpoch). Composition, not a third constant. */
   static long signingKeyLabel(long signingEpoch) {
     return recordingEpoch(registeredDuring(signingEpoch));
   }
   ```

   The full javadoc text for these (the part a future reader must not be able to misread) is in
   Appendix A. Sketch above is shape, not final wording.

3. `:415` — `long registrationEpoch = epochSettings.epoch() + SIGNER_RECORDING_OFFSET;`
   → `long registrationEpoch = recordingEpoch(epochSettings.epoch());`
   (behaviour-neutral; it makes the store side use the same function the load side composes.)

4. `:523-527` — replace the comment and `long retrievalEpoch = epoch - SIGNER_RETRIEVAL_OFFSET;`
   with `long keyLabel = signingKeyLabel(epoch);`; rename the two uses (`:528`, `:550`).

5. `:588-592` — same for `signCardanoDatabase`; uses at `:593`, `:635`.

6. `:84-90` (class javadoc, "Signing." paragraph) — rewrite. It currently states the key in use
   at `C` is "recorded two epochs earlier (`C−2`)". New text: at signing epoch `C` the loop loads
   the key labelled `signingKeyLabel(C) = C − 1` — the label it POSTed while the aggregator
   advertised `C − 2`; the round in force is `/signers/registered/{C − 2}` (`registeredDuring`).
   Keep the history sentence about the 2026-08-30 no-offset bug; add one sentence recording the
   2026-09-22 off-by-one and that both are pinned by the regression in §3.

**`node-app/src/main/java/com/zw3rk/bean/node/mithril/LiveSignerContext.java`**

7. `:164` — `long retrievalEpoch = epoch - MithrilSignerLoop.SIGNER_RETRIEVAL_OFFSET;`
   → `long registeredDuring = MithrilSignerLoop.registeredDuring(epoch);` (rename the three uses
   `:165`, `:169`, `:189`). Behaviour-neutral.

8. `:264` — `long nextRoundEpoch = epoch - MithrilSignerLoop.SIGNER_RETRIEVAL_OFFSET + 1;`
   → `long nextRoundEpoch = MithrilSignerLoop.registeredDuring(epoch + 1);`. Behaviour-neutral
   and now reads as what it is: the round that signs `epoch + 1`.

9. `:151-153` javadoc — the sentence *"The round retrieved is the SAME one
   `SIGNER_RETRIEVAL_OFFSET` keys bean's own custody lookup off"* becomes **false** after the fix
   (the round is `C − 2`, the custody label is `C − 1`). Rewrite: the round is
   `registeredDuring(epoch)`; the loop's own key is `signingKeyLabel(epoch)` = that round's
   recording epoch; the `signingAt() == epoch` assertion below is the aggregator-side pin.

10. `:255-256` javadoc — replace `epoch + 1 − SIGNER_RETRIEVAL_OFFSET = epoch − 1` with
    `registeredDuring(epoch + 1) = epoch − 1`.

**Gate for the rename:** after the change,
`grep -rn "SIGNER_RETRIEVAL_OFFSET" --include='*.java' . | grep -v "MithrilSignerLoop.java"` must
return **nothing**, and every remaining hit inside `MithrilSignerLoop.java` must be a comment line
(` * …`) belonging to the Appendix A javadoc block — which names mithril-common's
`SIGNER_RETRIEVAL_OFFSET = −1` and records that bean misused that name for the value `2`. No code
line anywhere may reference the old identifier; any hit in a test or in `LiveSignerContext` is a
stale comment to sweep.

### 2.3 Alternatives considered

| Option | Verdict | Reason |
|---|---|---|
| **A.** Keep `SIGNER_RETRIEVAL_OFFSET = 2`; add `KEY_LABEL_OFFSET = SIGNER_RETRIEVAL_OFFSET − SIGNER_RECORDING_OFFSET` | Acceptable fallback; smaller diff | Leaves mithril-common's *retrieval* name on the *signing* value — the exact mislabel that caused the defect. Only choose this if the reviewer vetoes the rename. |
| **B.** Rename to `SIGNER_SIGNING_OFFSET`, derive the label by composition (above) | **Recommended** | Each constant carries mithril's own name for its own value; the load label is a function of the store label, so the two cannot disagree; `LiveSignerContext` reads as "the round registered during …". ~15 lines of code churn. |
| **C.** Literal `1` at `:527`/`:592` | Rejected | Reintroduces two independent numbers (§2.1). |
| **D.** Store under `epochSettings.epoch()` (drop `+1`), keep `−2` on load | Rejected | Changes the on-disk label scheme: `bls-epoch-657.key` (posted during 656, in force at 658) would be looked up as label 656 at epoch 658 — a miss, another lost epoch, and a migration. Also diverges from the stock signer, which keys its protocol initializer by the recording epoch. The store is right; fix the reader. |
| **E.** Extract the two constants + three helpers into a new `MithrilEpochs` class | Optional | Cleaner SRP, one more file. Not needed for correctness; `LiveSignerContext` already depends on `MithrilSignerLoop` for this. Do it only if the reviewer prefers it. |

---

## 3. The invariant test — the most valuable artifact

**File:** `node-app/src/test/java/com/zw3rk/bean/node/mithril/Regression_mithril_signs_with_the_key_it_registered.java`

### 3.1 What it must prove

Not "`offset == 1`". It must fail whenever the store label and the load label disagree, for any
value of either, and whenever the round index and the key label are confused for one another. So:

> Drive the real loop and the real `LiveSignerContext` through consecutive aggregator epochs
> against an aggregator mock that models the live aggregator from first principles — it
> remembers **who POSTed while it advertised `E`** and serves them as `current_signers` at
> `E + 2` — and assert that at each signing epoch the loop (a) finds itself eligible and (b) the
> single signature verifies under the **verification key captured from the registration body
> it POSTed two aggregator epochs earlier**. The test never computes a key label; the only
> offset arithmetic in it models the aggregator, not bean.

### 3.2 The aggregator mock (`FirstPrinciplesAggregator implements SignerAggregatorClient`)

State: `long advertisedEpoch` (mutable), `Map<Long, String> vkHexByRegisteredDuring`, the
captured `/register-signatures` bodies.

| Method | Behaviour | Why this shape |
|---|---|---|
| `registerSigner(body)` | Parse `epoch`, `party_id`, `verification_key` (`DiagnosticsJson.parse`, field names from `MithrilSignerWire.registerSignerBody`, `:264-285`). **If `epoch != advertisedEpoch + 1`, throw `AggregatorHttpException("unexpected signer registration round epoch", 500)`.** Otherwise `vkHexByRegisteredDuring.put(advertisedEpoch, verification_key)`. | The live aggregator rejects any other epoch with HTTP 500 (`MithrilSignerLoop.java:107-110`; `MithrilSignerLiveWiringTest.java:389-400`). The `+1` here is the *aggregator's* rule, as in that existing test. Recording under `advertisedEpoch` is exactly what `registered_at` means. |
| `epochSettings()` | `EpochSettings(advertisedEpoch, params(1, 8, 0.99), currentSigners = [SignerEntry(partyId, vkHexByRegisteredDuring.get(advertisedEpoch − 2))], nextSigners = [… get(advertisedEpoch − 1)])`; the vk hex string is served back **verbatim** as POSTed (it is already `hex(vk‖pop)`, which `LiveSignerContext.java:182` parses); a missing round ⇒ empty list. | `current_signers` at epoch `E` is the round registered during `E − 2` — the aggregator's `registered_at + 2 == signing_at`. The literal `2` models the aggregator and is grounded by §3.4. |
| `registeredSigners(R)` | If `R` is a known round: `RegistrationRound(R, R + 2, [Registration(partyId, stake)])`; else throw `IOException` (the live 404). | What `LiveSignerContext.registeredSignerSet` fetches at `registeredDuring(C)` and asserts `signingAt() == C` on. |
| `features()` | `AggregatorFeatures("0.1.61", List.of("MithrilStakeDistribution"), "Concatenation")` | MSD only: no immutable digest, `observer.beacon()` is never called. |
| `latestCertificateMessage(epoch)` | Fixed seed parts (`ProtocolMessage` with `NEXT_AGGREGATE_VERIFICATION_KEY`, `NEXT_PROTOCOL_PARAMETERS`) | Keeps `openSeedParts` on the primary path; `computeSeedParts` is covered elsewhere. |
| `registerSignatures(body)` | Record `lastSignatureBody`; return `ACCEPTED`. | Captured for the verify step. |

### 3.3 Harness and sequence

- **Custody:** `MithrilSignerKeyCustody.forForgeKeys(kes, opcert, coldVk, partyId, new MithrilSignerKeyStore(tempDir.resolve("keys")))` — production custody with a **durable** store and **random** IKM. Determinism is not needed: the expected vk is read back from the POST body, never recomputed.
- **Observer / σ:** real `BeanMithrilChainObserver` over `LedgerStateTracker` + a one-block `ImmutableDb`, shaped like `MithrilSignerLiveWiringTest.trackerCrediting` (`:219-230`) and `pool()` (`:184-193`, so `party_id` is the bech32 of the same pool id the σ gate hashes). **Keep the `LedgerState` handle** (inline the helper rather than calling it): advance bean's epoch per phase with `ledger.seedSnapshots(empty, setCreditingPool, empty, E)` — `LedgerState.seedSnapshots` (`ledger-conway/.../LedgerState.java:1419-1422`) replaces the snapshot object, so `currentEpoch()` and the σ gate answer the new epoch immediately.
- **Context:** the real `LiveSignerContext` (constructor `LiveSignerContext.java:101-107`), so both offsets are exercised through production code.
- **Loop:** `new MithrilSignerLoop(observer, agg, custody, context, new Config(Duration.ofSeconds(1), true))`.

Phases (aggregator and bean advance together; `E` is both):

| Phase | Steps | Expected | Why |
|---|---|---|---|
| E = 999 | `tick()` | `REGISTERED` | POSTs label 1000; mock records round 999 → vk₉₉₉. |
| E = 1000 | `tick()`, `tick()` | `REGISTERED`, then `NOT_ELIGIBLE` | Warm-up: `current_signers(1000)` = round 998 = ∅. Correct before and after the fix. |
| E = 1001 | `tick()`, `tick()` | `REGISTERED`, then **`SIGNED`** | `current_signers(1001)` = round 999 = {vk₉₉₉}. The loop must load the key it stored as label 1000. |
| E = 1002 | `tick()`, `tick()` | `REGISTERED`, then **`SIGNED`** | round 1000 = {vk₁₀₀₀}; label 1001. |
| E = 1003 | `tick()`, `tick()` | `REGISTERED`, then **`SIGNED`** | round 1001 = {vk₁₀₀₁}; label 1002. |

After each `SIGNED`: decode the body (`MithrilSignerWire.parseHexJson(sig.get("signature"))` →
`sigma`), rebuild `msgp = signed_message ‖ MithrilAvk.build([Party(vkFromRegistrationBody, stake)]).root()`,
and assert `MithrilBls.verify(sigma, vkFromRegistrationBody, msgp)` — with `vkFromRegistrationBody`
= `MithrilSignerWire.verificationKeyFromHex(vkHexByRegisteredDuring.get(E − 2))[0]`. This is the
"store meets load" proof: the key that signed is byte-identical to the key that was registered two
aggregator epochs earlier, with no bean offset in the test.

Final assertion: the keystore directory contains exactly `bls-epoch-1000.key` … `bls-epoch-1004.key`
and **no** `bls-epoch-999.key` — the load-only lookup never mints (`be437afc4`), and the label set
mirrors the live listing pattern (`aggregatorEpoch + 1`).

Assertion messages must name the epoch and the label, e.g.
`"epoch 1001: the loop must sign with the key it POSTed while the aggregator advertised 999 (stored as label 1000)"`.

### 3.4 Secondary, structural pins (same class, separate `@Test` methods)

These are cheap and document the model; they are **not** the guard, §3.3 is.

1. **Aggregator-side grounding of the mock's `2`:** parse
   `src/test/resources/mithril/live-652/reg650.json` with `RegistrationRound.parse` and assert
   `signingAt() − registeredAt() == 2` (it is `registered_at 650, signing_at 652`). Ties the
   mock's literal to real mainnet data.
2. **Evidence pins through the production helpers:**
   `MithrilSignerLoop.signingKeyLabel(657) == 656` (live: the key in `current_signers(657)` is
   `bls-epoch-656.key`), `MithrilSignerLoop.registeredDuring(652) == 650` (live-652: the
   epoch-652 certificate's AVK is `/signers/registered/650`'s party set),
   `MithrilSignerLoop.recordingEpoch(644) == 645` (the 2026-07-20 register fix).
3. **Composition pin:** for `E` in `[0, 5)`,
   `recordingEpoch(E) == signingKeyLabel(E + MithrilSignerLoop.SIGNER_SIGNING_OFFSET)`. Under
   §2.2 this is true by construction; it exists so that replacing the composition with a literal
   later still has to keep it true, and so the invariant is stated in code, once.

### 3.5 Pre-fix behaviour of §3.3 (what RED looks like)

Against HEAD, keystore labels after the E = 1001 registration are {1000, 1001, 1002}. The loop
computes `1001 − 2 = 999` → `loadedVerificationKey(999)` is empty → `NOT_ELIGIBLE` via the
**first** branch (`MithrilSignerLoop.java:529-531`). JUnit stops there, so the RED run shows one
failure. The sequence nonetheless guards the **second** branch too (`:533-536`, the live
fingerprint: a key that exists but is not in the set): a regression to the pre-`da1caba8a`
no-offset lookup loads label 1001 at E = 1001 — minted at E = 1000, present, absent from
`current_signers(1001)` = {vk₉₉₉} — and fails the same assertion via that branch. The first
failing assertion against HEAD is:

```
org.opentest4j.AssertionFailedError: epoch 1001: the loop must sign with the key it POSTed while
the aggregator advertised 999 (stored as label 1000) ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>
```

### 3.6 Fallback if `LiveSignerContext` proves awkward

If re-seeding the ledger per phase fights the harness, drop to a hand-shaped
`MithrilSignerLoop.SignerContext` whose `registeredSignerSet(C)` returns the mock's
`current_signers` as `MithrilAvk.Party` list, and a trivial `MithrilChainObserver` with an
`AtomicLong` epoch (the shape `MithrilSignerLoopShutdownTest.ParkedObserver` uses, `:54`). The
proof in §3.3 is unchanged; the round-index offset is then pinned only by the corrected
`MithrilSignerLiveWiringTest.aggregatorFor` (§5, D1) and `MithrilSeedPartsTest:74`. Prefer the
`LiveSignerContext` variant.

---

## 4. Red-before-green — the exact order of work

TDD order is mandatory. Commit granularity is §10; this is the order in which the implementer
types.

| Step | Do | Run | Expect |
|---|---|---|---|
| 1 | Write `Regression_mithril_signs_with_the_key_it_registered` (§3) **against unchanged production code**. Note it cannot yet reference `signingKeyLabel`/`registeredDuring` for §3.4 — write §3.3 first, add §3.4 in step 3. | `nix develop -c gradle --no-daemon --offline :node-app:test --tests '*Regression_mithril_signs_with_the_key_it_registered*'` | **RED** with the message in §3.5. Record the exact text. |
| 2 | Correct the oracle fixture `Regression_mithril_signing_uses_retrieval_epoch_key` per §5 A1–A4 (label `C − 1`, decoys at `C − 2` and `C`). Production still unchanged. | `… --tests '*Regression_mithril_signing_uses_retrieval_epoch_key*'` | **RED**: `… ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` (second branch: the `C − 2` decoy exists and is not in the set). This is the written proof that the old fixture asserted the bug. |
| 3 | Apply §2.2 items 1–10. Add §3.4 pins. | the two tests above | **GREEN**. |
| 4 | Run the whole Mithril subset **before** touching any other fixture. | `nix develop -c gradle --no-daemon --offline :node-app:test :node-diagnostics:test --tests '*Mithril*' --tests '*mithril*'` | **RED in exactly 7 methods** (B1, C1, C2, D-fullyWired, D-msd, D-snapshot, D-seedParts — §5), each `expected: <SIGNED\|LOTTERY_LOST\|ALREADY_SIGNED> but was: <NOT_ELIGIBLE>`. Anything else red is unexpected — stop and investigate. |
| 5 | Correct B, C, D per §5, deriving labels from `MithrilSignerLoop.signingKeyLabel`. Sweep the comments (§5 E and the comment-only rows). | same as step 4 | **GREEN**, 205 → 205 + (new tests in §3; expect 4: one §3.3, three §3.4). 2 skipped as before. |
| 6 | Full suite. | `nix develop -c gradle --no-daemon test` | 8,913 + new, **0 failures**. |
| 7 | Format only the touched files. | `nix develop -c google-java-format -i <the ≤7 changed .java files>` | No diff outside those files (a bare `make format` rewrites ~198 files — do not run it). |
| 8 | Rename gate. | `grep -rn "SIGNER_RETRIEVAL_OFFSET" --include='*.java' .` | Exactly 1 hit (§2.2 gate). |

---

## 5. Fixture corrections — every site, classified

Legend: **(a)** encodes the bug → must be corrected; **(b)** legitimately tests something else →
must not be touched. "Derive" means `MithrilSignerLoop.signingKeyLabel(epoch)`; "literal" means a
hard-coded number with a comment saying why.

### A. `Regression_mithril_signing_uses_retrieval_epoch_key.java` — the oracle, (a)

| # | Lines | Today | Change | Justification |
|---|---|---|---|---|
| A1 | `:39-54` javadoc | Describes `C − 2` as the truth, cites the constant's "byte-exact proof". | Rewrite: the round in force at `C` is `/signers/registered/{C − 2}`; bean's key for it is stored under `C − 1` (the label it POSTed during `C − 2`). Record both historical bugs: no offset (`≤ da1caba8a`, looked at `C`) and off-by-one (`da1caba8a`…HEAD, looked at `C − 2`). | The test's **intent** — "the loop must find its own key in the epoch's signer set" — is right. Its **fixture** asserted the wrong label because the 2026-08-30 diagnosis conflated `registered_at` with the POSTed epoch. Correcting the fixture restores the intent; it does not weaken the test. Evidence: live keystore labels 655–658 = `aggregatorEpoch + 1`; at 657 the key in `current_signers` is label 656. |
| A2 | `:78-81` | `long retrievalEpoch = signingEpoch - 2; // 898` | `long keyLabel = signingEpoch - 1; // 899` — **keep it a literal**. Extend the comment: this test is the *oracle* for the label; it must not derive from the production helper it is checking. | Same reasoning as the existing comment at `:78-80` (must compile and fail at runtime against a wrong loop). |
| A3 | `:95-104` | Mints `retrievalEpochVk` (898) and a decoy at `C` (900); asserts they differ. | Mint three: `keyInForce = verificationKey(899)`, `decoyRegisteredDuring = verificationKey(898)` (what `da1caba8a` looked up), `decoyOwnLabel = verificationKey(900)` (what the pre-`da1caba8a` loop looked up). Assert all three pairwise distinct. | Both historical wrong lookups now hit an **existing, wrong** key (second `NOT_ELIGIBLE` branch), which is the live failure mode; a future regression to either is caught with the same message. |
| A4 | `:119`, `:196-202` | Set contains only the 898 key; message says "retrieval epoch (C-2)". | Set contains only `keyInForce`; message: "the signer must load its key under the label it registered it as (C−1) — not C (pre-2026-08-30) and not C−2 (2026-08-30…2026-09-22)". | — |

Class name unchanged (mithril's retrieval offset *is* `−1`; the name is accurate).

### B. `Regression_mithril_closed_message_submission_is_terminal.java` — incidental, (a)

| # | Lines | Today | Change | Justification |
|---|---|---|---|---|
| B1 | `:58-59`, `:76` | `long retrievalEpoch = epoch - 2; // SIGNER_RETRIEVAL_OFFSET`; `ownVk = custody.verificationKey(retrievalEpoch)` | `long keyLabel = MithrilSignerLoop.signingKeyLabel(epoch);` — **derive**. | The test's subject is 4xx-terminal handling (`:163-178`); the fixture only needs the loop to be eligible. It must follow production, not be a second independent oracle. At §4 step 4 (fixed loop, this fixture uncorrected) it fails `… ==> expected: <ALREADY_SIGNED> but was: <NOT_ELIGIBLE>` (in-memory custody, label 949 never minted) — proof it passed only with the defect. |
| — | `:279-311` (409 / 422 registration tests) | — | **(b) untouched.** Registration-only; never reach the label lookup. | — |

### C. `MithrilSignerOfflineLoopTest.java`

| # | Lines | Today | Change | Justification |
|---|---|---|---|---|
| C1 | `:194-197` (`offlineClosedLoopRegistersAndSignsWithSelfConsistentCrypto`) | `beanVk = custody.verificationKey(epoch - 2)` + comment | **derive**; rewrite comment. | (a) incidental: the gate tests the crypto pipeline end-to-end; the label is fixture plumbing. At §4 step 4: `second tick signs the open CardanoDatabase beacon … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>`. |
| C2 | `:412-414` (`offlineLoopReportsLotteryLostForANegligibleStakeSigner`) | `beanVk = custody.verificationKey(epoch - 2)` | **derive**; rewrite comment. | (a) incidental. At §4 step 4: `a 1-in-a-billion stake share … ==> expected: <LOTTERY_LOST> but was: <NOT_ELIGIBLE>`. |
| — | `:272-296` (registration label `epoch + 1`, `assertArrayEquals(custody.verificationKey(registrationEpoch), vk96)`) | — | **(b) code untouched** — the store-side truth. Comment `:290-292` ("keyed by the RETRIEVAL epoch, epoch − 2") is wrong → rewrite to `signingKeyLabel(epoch) = epoch − 1`. | — |
| — | `:470-546` (`offlineLoopIsNotEligibleWhenOurKeyIsNotInTheEpochSet`) | Set holds only a peer; no bean key minted anywhere. | **(b) untouched.** | Passes before and after via the *first* `NOT_ELIGIBLE` branch (no key). It never discriminated the label; making it sharper is F10, out of scope. |

### D. `MithrilSignerLiveWiringTest.java`

| # | Lines | Today | Change | Justification |
|---|---|---|---|---|
| D1 | `:237-269` `aggregatorFor` — `:239-245` mint vk/pop at `retrievalEpoch = epoch − 2` **and** `:263-267` `RegistrationRound(retrievalEpoch, epoch, …)` | One variable serves both the `current_signers` vk and the round's `registered_at`. | Split: `long keyLabel = MithrilSignerLoop.signingKeyLabel(epoch);` for the vk/pop (`:244-245`); `long registeredDuring = MithrilSignerLoop.registeredDuring(epoch);` for the round (`:265`). Rewrite the comment `:239-242`. | **(a) for the vk, (b) for the round.** This helper is where the two concepts were fused; un-fusing it is the test-side mirror of §2.2. The round stays `epoch − 2` because `LiveSignerContext.registeredSignerSet` asserts `signingAt() == epoch` (`:166`) and fetches `registeredDuring(epoch)`. Consumers that go red at §4 step 4 (fixed loop, this helper uncorrected): `fullyWiredLoopRegistersThenSignsAndTheCryptoVerifies` (`:296`), `mithrilStakeDistributionRegisterThenSignsAndTheCryptoVerifies` (`:569`), `snapshotBootstrappedNodeSignsMithrilStakeDistributionWhileCardanoDatabaseFailsSafe` (`:638`) — each `… ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` on tick 2. |
| D2 | `:368-369`, `:616-617`, `:692-693` | `beanVk = custody.verificationKey(epoch - 2)` for the verify-side AVK rebuild. | **derive**; the comment "signed WITH the retrieval epoch's key (epoch − 2)" → "the label it registered it as". | (a) incidental: the verify side must use the key the loop actually signed with. (Not reached pre-correction — tick 2 fails first.) |
| D3 | `:759-765`, `:785-793` (`computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch`) | `currentVk = verificationKey(epoch − 2)`, `nextVk = verificationKey(epoch − 1)`; rounds `(epoch−2 → epoch)`, `(epoch−1 → epoch+1)`. | `currentVk` → `signingKeyLabel(epoch)` (= `epoch − 1`); `nextVk` → `signingKeyLabel(epoch + 1)` (= `epoch`); **rounds unchanged** (use `registeredDuring(epoch)` / `registeredDuring(epoch + 1)` for readability). Rewrite comments `:759`, `:762`. | (a) for the two vk labels; (b) for the rounds. After the fix the coherent picture is: label `epoch−1` signs now, label `epoch` signs `epoch+1`, label `epoch+1` is what tick 1 registers. At §4 step 4: `no certificate exists yet … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>`. |
| — | `:387-442` `registerUsesAggregatorAdvertisedEpochNotLocalLedgerEpoch` (644 → 645) | — | **(b) untouched.** The store-side anchor the whole fix rests on. | — |
| — | `:444-499` `warmupKeySurvivesARestart` (label `epoch + 1`) | — | **(b) untouched.** | — |
| — | `:501-529`, `:531-566`, `:709-741` registration-only / σ-gate tests | Call `aggregatorFor` but never reach signing. | **(b) untouched** (they inherit D1 harmlessly). | — |

### E. `MithrilSeedPartsTest.java`

| # | Lines | Today | Change | Justification |
|---|---|---|---|---|
| E1 | `:65-67` comment, `:74` assertion | "651 = 653 − SIGNER_RETRIEVAL_OFFSET"; `assertEquals(653L, round.signingAt())`. | **(b) code untouched.** Comment → "651 = registeredDuring(653)". | This is about the **round** (`registered_at 651` signs 653) and is correct real-data evidence for `SIGNER_SIGNING_OFFSET = 2`. Only the constant's *name* in the comment changes. |

### F. Not touched, verified by grep

`MithrilSignerKeyCustodyTest`, `MithrilSignerKeyStoreTest` (`pruneBelow(303)` is a retention
test), `MithrilSignerKeyStoreTmpHardeningTest`, `MithrilSignerServiceTest`,
`MithrilSignerLoopShutdownTest`, `MithrilSignerTest`, `SignerAggregatorClientTest`,
`Regression_ar31_signer_client_body_cap_and_redirects`, and all of `node-diagnostics` — no epoch
offset arithmetic. **(b).**

**Totals.** Edit sites with a code change: **11** — A2, A3, A4 (3); B1 (1); C1, C2 (2); D1 (1);
D2 at `:368-369`, `:616-617`, `:692-693` (3); D3 (1). Test **methods** whose expected outcome
flips after the fix: **8** — A:1, B:1, C:2, D:4 (D1 drives three of them, D3 the fourth).
Comment-only corrections, no code: 5 — A1 javadoc, C `:290-292`, D1 `:239-242`, D3 `:759`/`:762`,
E1. Untouched-and-correct (b) items in the same files: 7 — B `:279-311`, C `:272-296` code,
C `:470-546`, D `:387-442`, D `:444-499`, D registration-only tests, E1 code.

---

## 6. Blast radius

### 6.1 What else reads the offsets

Only the four consumers in §2.1. `grep -rn "SIGNER_RETRIEVAL_OFFSET\|SIGNER_RECORDING_OFFSET"
--include='*.java'` (run 2026-09-22) shows no other production reader.

### 6.2 `MithrilSignerKeyCustody` / `MithrilSignerKeyStore` — no change

- `blsSecretKey(epoch)` (`MithrilSignerKeyCustody.java:147-170`) and `loadedVerificationKey(epoch)`
  (`:190-207`) are label-agnostic. The loop passes the label; they store/load it.
- **Retention:** `pruneBelow(e − 3)` at `:166` runs when a key is minted for label `L = E + 1`
  (aggregator epoch `E`), deleting labels `< E − 2`. Labels needed at that moment: `E − 1` (signs
  the current epoch after the fix), `E` (signs `E + 1`), `E + 1` (just minted). `E − 2` is one
  epoch of margin. Sufficient before and after; the comment at `:164-165` ("SIGNER_SIGNING_OFFSET
  = 2") is already the right name. **No change.**
- `MithrilSignerKeyStore.java:37` javadoc ("register in `e`, sign from `e+2`") is correct. **No
  change.**
- `MithrilSignerService.java:154-158` wires the keystore at `<db-dir>/mithril-signer`. **No
  change.**

### 6.3 On-disk migration — none, confirmed

The store side (`:415`, `:478`) is untouched, so the label scheme is unchanged. The live store
already holds `bls-epoch-655.key … bls-epoch-658.key`. After deploy at signing epoch 657 the loop
loads label 656 — present (written Sep 11). At 658 it loads 657 — present (Sep 16). At 659, 658
(Sep 21). `pruneBelow` on the next registration (label 659 at the boundary) deletes `< 656`, i.e.
`655` only. Nothing needs renaming, copying, or backing up.

A **restart within epoch 657** re-registers label 658: `registerSignerBody(658)` →
`blsSecretKey(658)` → `keyStore.load(658)` hits → identical body → aggregator `409` → treated as
registered (`MithrilSignerLoop.java:479-495`). The 658 registration is not disturbed.

### 6.4 `LiveSignerContext` — rename only, behaviour-neutral

`registeredDuring(epoch)` = `epoch − 2` = today's `epoch − SIGNER_RETRIEVAL_OFFSET`;
`registeredDuring(epoch + 1)` = `epoch − 1` = today's `epoch − SIGNER_RETRIEVAL_OFFSET + 1`. The
`signingAt() == epoch` guard (`:166-175`) is unchanged and remains the live aggregator-side check.
The javadoc sentence at `:151-153` must be rewritten (§2.2 item 9) — it becomes false.

### 6.5 Forging — unaffected

The signer is isolated: `tick()` never throws (`:389-400`), runs on its own virtual thread
(`:301-320`), touches no ledger/forge state. The change alters one `long` per signing attempt.

### 6.6 Documentation that carries the wrong claim

- `lode/plan/bean-native-mithril.md` **§6.6.2** (`:614-650`): the B1 bullet (`:622-632`) says
  *"The correct offset is `C − 2`, not `C − 1` — this corrects the residual paragraph immediately
  above"* and `:644` says *"Fixed (`SIGNER_RETRIEVAL_OFFSET = 2` …)"*. Add an **erratum
  paragraph** under §6.6.2 (do not rewrite history): §6.6.1's `C − 1` was right for the **key
  label**; `C − 2` is right for the **round index** (`/signers/registered/{E}`); §6.6.2 conflated
  them, `da1caba8a` shipped the conflation, and it cost 2026-08-30 → 2026-09-2x of `NOT_ELIGIBLE`.
  Point at this plan and the analysis report.
- `MithrilSignerLoop.java:84-90` and `:114-136` — §2.2 items 2 and 6, wording in Appendix A.
- This plan: set **Status** to *Implemented (commit …)* when done.

---

## 7. Verification — commands and what "green" means

| # | Command (run from the repo root) | Green |
|---|---|---|
| V1 | `nix develop -c gradle --no-daemon --offline :node-app:test --tests '*Regression_mithril_signs_with_the_key_it_registered*'` | Before §2.2: `FAILED`, message per §3.5. After: `BUILD SUCCESSFUL`, 4 tests (1 sequence + 3 pins). |
| V2 | `nix develop -c gradle --no-daemon --offline :node-app:test :node-diagnostics:test --tests '*Mithril*' --tests '*mithril*'` | `BUILD SUCCESSFUL`; 39 → 40 classes; 205 → 205 + N tests (N = the new class's `@Test` count; 4 as specified in §3.3–§3.4); 0 failures; 2 skipped (unchanged). Report XML under `node-app/build/test-results/test/`. |
| V3 | `nix develop -c gradle --no-daemon test` | `BUILD SUCCESSFUL`; 8,913 + N tests; 0 failures. (The brief's baseline: 8,913 / 0.) |
| V4 | `grep -rn "SIGNER_RETRIEVAL_OFFSET" --include='*.java' .` | Exactly 1 hit (the `signingKeyLabel` javadoc). |
| V5 | `nix develop -c google-java-format --dry-run <changed files>` | No output (already formatted). |
| V6 | `make policy-check` | **RED, pre-existing and unrelated** (stale gitleaks allow-list in `NodeConfigTest.java`). Do not fix here; record the failure text in the commit body so the reviewer can see it is the same failure as before this change. |
| V7 | `git diff --stat` | Only: `MithrilSignerLoop.java`, `LiveSignerContext.java`, the 4 test files in §5, the new test, `MithrilSeedPartsTest.java` (comment), `lode/plan/bean-native-mithril.md`, this file. Anything else is scope creep. |

`--offline` is safe when the Gradle cache is warm (the analysis run used it); drop it if
dependency resolution fails. `make check` is the stricter closure but is not required for this
change; if run, note it is `test` + `propertyTest` only (`Makefile:171-190`).

---

## 8. Rollout — a live mainnet block producer

### 8.1 Sequence

1. **Land** the commit(s) of §10 on the working branch; V1–V5 green; V6 recorded.
2. **Build** the deployable bundle with `make dist` (self-contained, no nix/JDK on the host).
3. **Deploy** using the existing `zw3rk-bean.service` procedure (out of this plan's scope; it is a
   node restart). **Timing:**
   - **≥ 24 h before** 2026-09-26 21:45 UTC — gives a day of ticks for §8.2 and leaves time to
     roll back before the boundary if §8.2 fails.
   - **Not within ±15 min of any epoch boundary** — the F7 lag window (bean at `C`, aggregator
     at `C − 1`) is when state is least readable.
   - Operator's call on forge impact: the restart itself is the only cost; the fix touches no
     forging path (§6.5).
4. **Pre-boundary smoke** (§8.2) within ~2 minutes of start.
5. **Boundary observation** (§8.3) at 2026-09-26 ~21:45–21:52 UTC.
6. **Certificate check** (§8.4) after ~21:52 UTC.

### 8.2 What CAN be verified before the boundary (within 2 ticks of restart)

Read a bounded tail of the journal (`journalctl -u zw3rk-bean -n 500 | grep 'mithril:'`). Expect,
in order:

| Tick | Log | Meaning |
|---|---|---|
| start | `mithril: signer started — aggregator=… keystore=…/mithril-signer` | wiring OK |
| 1 | `mithril: registration for epoch 658 already recorded (HTTP 409) — treating as registered` and `mithril: state null -> REGISTERED (epoch 657)` | re-registration is idempotent (§6.3) |
| 2 | one of: `mithril: submitted single signature for MithrilStakeDistribution beacon epoch=657 (…)` **or** `mithril: MithrilStakeDistribution beacon epoch=657 rejected by the aggregator (HTTP 410\|404) — treating the message as closed, not retrying` **or** nothing (lottery lost, ~20 %) | **the membership check passed** — the loop loaded label 656 and found it in `current_signers(657)` |
| 2 | `mithril: state REGISTERED -> CARDANO_DATABASE_UNAVAILABLE (epoch 657)` **or** `… -> LOTTERY_LOST` | see note |

Note on the state line: CardanoDatabase is advertised by the mainnet aggregator and the producer
is snapshot-bootstrapped, so `signCardanoDatabase` passes membership and then fails the digest →
`CARDANO_DATABASE_UNAVAILABLE` (rank 3, `:701-711`). MSD's post-4xx `ALREADY_SIGNED` is rank 2, so
the combined state reads **`CARDANO_DATABASE_UNAVAILABLE`** — which is reachable **only after
membership passes** (`:592-600` precede `:606-618`). `LOTTERY_LOST` (rank 5) shows when MSD lost.
Either is proof the fix took. The epoch-657 MSD certificate was sealed 2026-09-21 21:49:43, so a
`SIGNED`/201 is not expected; a 410 is the normal answer to a late signature and is benign (a stock
signer restarting mid-epoch does the same).

**Fail signal:** `mithril: state REGISTERED -> NOT_ELIGIBLE (epoch 657)`. Then: confirm
`bls-epoch-656.key` exists (it does as of 2026-09-22), confirm the deployed jar contains the fix
(`unzip -p … | javap` on `MithrilSignerLoop` for `signingKeyLabel`), and roll back by redeploying
the previous bundle — **the fix writes nothing to disk, so rollback has no data step**.

### 8.3 What CANNOT be verified before the boundary

- A **certificate carrying bean's `party_id`**. It needs an *open* MSD message, which exists only
  for ~1–2 minutes after the aggregator's epoch flips (`initiated_at` 21:47–21:50, `sealed_at`
  +60–120 s per the report's F6 table). Next chance: **2026-09-26 ≈ 21:47 UTC**.
- The **F6 timing margin** (registration costs a tick; in 1 of 4 recent epochs bean's first
  signing tick fell 6 s before `initiated_at`). If the signature is early and authenticates, the
  aggregator buffers it (`202 QUEUED`); if it does not authenticate, `404` → terminal under F5.
  Watch for `(QUEUED)` or `rejected by the aggregator (HTTP 404)` at the boundary.
- The **lottery**: P(≥ 1 index) ≈ 80 % per message at bean's stake. `LOTTERY_LOST` at 658 is
  **not** a defect; P(two consecutive losses) ≈ 4 %. Pass criterion for *this fix* is §8.2;
  "party in a certificate" is the end-to-end proof, expected within 1–2 epochs.

### 8.4 Boundary and certificate check (2026-09-26)

1. ~21:45 UTC bean's epoch → 658; for ≤ 2 min `state … -> NOT_ELIGIBLE (epoch 658)` is normal
   (F7 lag window, membership legitimately fails). Then `registered signer for epoch 659` →
   `REGISTERED`.
2. Next tick: `submitted single signature for MithrilStakeDistribution beacon epoch=658
   (ACCEPTED|QUEUED)` → `state … -> SIGNED`; or `LOTTERY_LOST`.
3. After `sealed_at`: `GET https://aggregator.release-mainnet.api.mithril.network/aggregator/certificates`
   → the item with `signed_entity_type.MithrilStakeDistribution == 658` → `GET /certificate/{hash}`
   → `metadata.signers[].party_id` contains
   `pool1utqhj9g53a5cwg7tyd8neky7jvjlgzuf470adc0e69cp5uuquzx`. Read-only GETs; no node touched.
4. Record the outcome in the analysis report's successor or the runbook; update this plan's
   status.

### 8.5 Abort / rollback

Any of: `NOT_ELIGIBLE` steady state after restart (§8.2 fail signal); `ERROR` steady state with
`IllegalStateException … refusing to build a divergent AVK` (would indicate the round offset was
changed — §2.1 — must not happen with §2.2); forge metrics regress after restart (unrelated to
this change, but the restart is the operator's exposure). Rollback = previous bundle, no data step.

---

## 9. Scope call

Default tight. In: what fixes the confirmed defect and what stops it recurring.

| Item | In / Out | Why |
|---|---|---|
| **F1** load-label off-by-one (§2) | **In** | The defect. |
| **F2** tests encode the bug (§3, §5) | **In** | Without it the fix is unguarded and the 8 fixtures fail. |
| Javadoc `:84-90`, `:114-137`; `LiveSignerContext:151-153`, `:255-256`; plan §6.6.2 erratum | **In** | The misleading text is how the defect was re-derived once already; leaving it invites a third round. Zero behaviour change. |
| **F3** `latestCertificateMessage` dead in production (`MithrilCertificate.fromJson` requires `multi_signature`) | **Out — separate** | No functional harm today (locally computed seed parts are byte-exact). Its fix needs a list-item-shape fixture and touches `node-diagnostics`; a different failure mode and review surface. |
| **F4** ~15 MB / 11 GETs per tick | **Out — separate** | Performance work: instrument (count GETs/bytes per tick) → measure → then fix. Also a different failure mode (traffic, not correctness). |
| **F5** any 4xx terminal (404 should retry, 410 terminal) | **Out — separate, but schedule next** | Behaviour change on the submit path. Becomes live only once F1 makes signatures flow; its risk window is the F6 race (≈ 1 in 4 epochs) **and** only if the early signature fails to authenticate. Land it before the 658→659 boundary if possible; do not couple it to F1's deploy so §8.2 attributes cleanly. |
| **F6/F7** sign in the registration tick; gate on `epochSettings.epoch() == signingEpoch` | **Out — separate** | Timing/robustness; F1's deploy first gives a clean baseline to measure them against. |
| **F10** log the label looked up, found/not, set size at `NOT_ELIGIBLE` | **Out — separate, small** | Would have made this a 5-minute diagnosis; but the §8.2 pass criterion does not need it, and adding log lines to the fix commit blurs the diff. Do it right after. |
| Extracting `MithrilEpochs` (§2.3 E) | **Out unless the reviewer asks** | Not needed for correctness. |

---

## 10. Commits

Run every commit inside the dev shell (`nix develop -c git commit …`) so the gitleaks pre-commit
hook finds its binary. The commit-msg hook (`.git/hooks/commit-msg:6`) rejects
`Co-authored-by|Signed-off-by|Generated (with|by)|Co-authored|🤖` anywhere in the message — do
not describe the fix as "generated" and add no co-author line. Copyright headers in any new file:
`zw3rk pte. ltd.` / `Moritz Angermann <moritz@zw3rk.com>`, Apache-2.0 (copy from
`MithrilSignerLoop.java:1-16`).

**Commit 1 — code + tests (suite green at this commit)**

```
fix(mithril): load the signing key under the label it was registered with

MithrilSignerLoop stored each epoch's BLS key under the recording epoch
(aggregator epoch + 1, the epoch it POSTs) but loaded it for signing under
signing epoch - 2. The key in force at signing epoch C is the one POSTed
during C - 2, i.e. stored under C - 1. The loop therefore compared last
epoch's key against this epoch's signer set and reported NOT_ELIGIBLE every
tick from 2026-08-30 (da1caba8a) until now; the mainnet producer registered
every epoch and never signed.

Root cause of the wrong constant: "registered_at + 2 == signing_at" is a
round-index relationship (/signers/registered/{E} is "registered DURING E");
it was read as the key-label relationship, but bean labels keys
registered_at + 1. The same constant was also (correctly) used for the round
index in LiveSignerContext, so a bare 2 -> 1 would have broken that.

Fix: name Mithril's two offsets (SIGNER_RECORDING_OFFSET = 1,
SIGNER_SIGNING_OFFSET = 2) and derive the load label by composition:
signingKeyLabel(C) = recordingEpoch(registeredDuring(C)) = C - 1. No third
number exists to drift. LiveSignerContext's round lookups use
registeredDuring(); behaviour there is unchanged.

Tests: Regression_mithril_signs_with_the_key_it_registered drives the loop
and the real LiveSignerContext through aggregator epochs 999..1003 against a
first-principles aggregator mock and asserts each signature verifies under
the key captured from the registration POSTed two epochs earlier. Before the
fix it failed at epoch 1001: expected <SIGNED> but was <NOT_ELIGIBLE>. Eight
existing test methods hand-minted the key under C - 2 and passed only with
the defect; each now derives the label from signingKeyLabel (the one oracle
regression keeps a literal C - 1 and decoys at C - 2 and C).

Evidence: live keystore bls-epoch-655..658.key = aggregatorEpoch + 1 at four
boundaries; /signers/registered/655 = epoch-settings(657).current_signers;
lode/reports/2026-09-22-mithril-signing-analysis.md F1/F2;
lode/plan/2026-09-22-mithril-retrieval-offset-fix.md.

make policy-check is RED for the pre-existing NodeConfigTest gitleaks
allow-list, unrelated to this change.

Claude-Session: https://claude.ai/code/session_01UGdQCuYB5mBug738wMzW3H
```

**Commit 2 — docs**

```
docs(mithril): erratum for the C-2 retrieval claim; mark the offset plan implemented

Claude-Session: https://claude.ai/code/session_01UGdQCuYB5mBug738wMzW3H
```

Why one code commit rather than a red test commit followed by a fix commit: after §4 step 3 the
suite is red in 7 methods until step 5, so any split leaves a non-green commit on the branch. The
RED evidence (exact messages, §3.5 and §5) is recorded in the commit body and in this plan, which
is the recoverable artifact. If the reviewer prefers the two-commit TDD trace, split as
`test(mithril): …` (steps 1–2, red) then `fix(mithril): …` (steps 3–5) and say so in both bodies.

**Do not push** without explicit permission. **Do not deploy** from this plan.

---

## Appendix A — javadoc wording a future reader must not be able to misread

Replace `MithrilSignerLoop.java:114-137` with the constant + helpers of §2.2 and this text (adapt
to Java comment form; keep the code identifiers exact):

> **Three epochs, two offsets, one composition.** Mithril time-points a signer with three
> mithril-common constants (`entities/epoch.rs`): `SIGNER_RECORDING_OFFSET = 1`,
> `SIGNER_SIGNING_OFFSET = 2`, `SIGNER_RETRIEVAL_OFFSET = −1`. bean keeps the first two and derives
> the third, because the third is the difference of the first two:
>
> - A signer that POSTs while the aggregator advertises epoch `E` registers **as** `E + 1`
>   (`recordingEpoch`). bean stores the BLS key under that label — the epoch in the POST body.
> - The aggregator files that registration in round `registered_at = E` and states
>   `signing_at = E + 2` on `/signers/registered/{E}` (`registeredDuring`, inverted). `{E}` in
>   that path means "registered **during** E", **not** the epoch the signer posted.
> - At signing epoch `C` the key in force is therefore the one posted during `C − 2`, stored as
>   `(C − 2) + 1 = C − 1` (`signingKeyLabel`). That is mithril-common's
>   `SIGNER_RETRIEVAL_OFFSET = −1` / `offset_to_signer_retrieval_epoch`.
>
> **Two historical bugs, both `NOT_ELIGIBLE` every tick:** until 2026-08-30 the loop looked its
> key up at `C` (no offset). From 2026-08-30 (`da1caba8a`) until 2026-09-22 it looked it up at
> `C − 2`, having read `registered_at + 2 == signing_at` as a key-label rule and having misnamed
> the value `2` `SIGNER_RETRIEVAL_OFFSET`. The round index and the key label are one apart by
> construction — never use one number for both. Live evidence (2026-09-22): keystore labels
> 655–658 written at aggregator epochs 654–657; at signing epoch 657 `current_signers` holds the
> label-656 key. Pinned by `Regression_mithril_signs_with_the_key_it_registered`.

For `:84-90` (class javadoc): two sentences — registration stores under `recordingEpoch(aggregator
epoch)`; signing loads `signingKeyLabel(C)` and builds the AVK from round `registeredDuring(C)`.
Point at the constant javadoc for the derivation and at the regression for the proof.

## Appendix B — pre-fix failure inventory (for the commit body / reviewer)

| Test | First failing assertion (pre-fix) |
|---|---|
| `Regression_mithril_signs_with_the_key_it_registered` (new) | `epoch 1001: … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `Regression_mithril_signing_uses_retrieval_epoch_key` (corrected fixture, old loop) | `… ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `Regression_mithril_closed_message_submission_is_terminal` (fixed loop, old fixture) | `a 4xx on submission is terminal … ==> expected: <ALREADY_SIGNED> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerOfflineLoopTest.offlineClosedLoopRegistersAndSignsWithSelfConsistentCrypto` | `second tick signs the open CardanoDatabase beacon … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerOfflineLoopTest.offlineLoopReportsLotteryLostForANegligibleStakeSigner` | `… ==> expected: <LOTTERY_LOST> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerLiveWiringTest.fullyWiredLoopRegistersThenSignsAndTheCryptoVerifies` | `second tick signs the last sealed CardanoDatabase chunk … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerLiveWiringTest.mithrilStakeDistributionRegisterThenSignsAndTheCryptoVerifies` | `MithrilStakeDistribution signs … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerLiveWiringTest.snapshotBootstrappedNodeSignsMithrilStakeDistributionWhileCardanoDatabaseFailsSafe` | `the snapshot node signs MithrilStakeDistribution … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |
| `MithrilSignerLiveWiringTest.computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch` | `no certificate exists yet … ==> expected: <SIGNED> but was: <NOT_ELIGIBLE>` |

Rows 3–9 are the seven that go red at §4 step 4 (fixed loop, uncorrected fixtures); rows 1–2 are
the two that are red at steps 1–2 (unfixed loop). Any deviation from this inventory during
implementation is a finding — stop and report it before continuing.

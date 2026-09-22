---
type: Review
title: "Adversarial review: Mithril retrieval-offset fix plan"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Review of `lode/plan/2026-09-22-mithril-retrieval-offset-fix.md`

**Verdict: APPROVE WITH CHANGES.** BLOCKERs: **0**. SHOULD-FIX: **5**. NOTEs: **9**.

The fix is correct, the decomposition is complete, all eight fixture flips are genuinely
bug-encoding, and the seven untouched sites are genuinely right. The changes required are to the
plan's own test specification (one assertion is false under correct behaviour) and to its rollout
text (an abort signal that is ambiguous with an expected boundary transient). Neither touches the
shape of the fix.

- **Reviewed against:** `fix/leios-vote-seed-on-subscribe` @ `22ca59b37`, read-only. No source
  file, plan, or live node was touched.
- **Baseline established:** `nix develop -c gradle --no-daemon --offline :node-app:test
  :node-diagnostics:test --tests '*Mithril*' --tests '*mithril*'` → tallied from the JUnit XML:
  **39 classes, 205 tests, 2 skipped, 0 failures, 0 errors** — identical to the plan's V2 baseline.
- **Method:** every `file:line` the plan cites was opened and read; every test method it proposes to
  change was traced through the loop by hand against both the current and the proposed lookup;
  the rollout state machine was traced tick by tick through `rank()`; the F7 boundary lag window
  was traced post-fix.

---

## 1. Findings, by severity

### BLOCKER — none

### SHOULD-FIX

**S1 — §3.3 final keystore assertion is false after the fix. CONFIRMED.**
The plan asserts the keystore ends with "exactly `bls-epoch-1000.key` … `bls-epoch-1004.key`". It
will not. `MithrilSignerKeyCustody.blsSecretKey` (`:147-170`) calls `keyStore.pruneBelow(e - 3)`
at `:166` whenever it *mints* label `e`; `MithrilSignerKeyStore.pruneBelow` (`:160-179`) deletes
every label strictly below its argument. Trace of the §3.3 phases:

| Phase | Mints label | `pruneBelow(…)` | Deletes | On disk after |
|---|---|---|---|---|
| E = 999 | 1000 | 997 | — | {1000} |
| E = 1000 | 1001 | 998 | — | {1000, 1001} |
| E = 1001 | 1002 | 999 | — | {1000, 1001, 1002} |
| E = 1002 | 1003 | 1000 | — (999 never existed) | {1000 … 1003} |
| E = 1003 | 1004 | **1001** | **1000** | **{1001, 1002, 1003, 1004}** |

Signing at E = 1003 loads label 1002, which survives, so the *sequence* assertions are unaffected —
only the final listing is wrong. As written, step 3 (GREEN) fails and the plan's own rule ("any
deviation … stop and report") halts the implementer.
**Correction:** assert the directory is exactly `{1001, 1002, 1003, 1004}`, and separately assert
`bls-epoch-999.key` is absent (the load-only pin from `be437afc4`) and `bls-epoch-1000.key` is
absent (which doubles as a retention pin for `pruneBelow(e − 3)`). Update Appendix B row 1 and
§4 step 3 accordingly.

**S2 — §8.5 abort signal is ambiguous with an expected boundary transient. CONFIRMED.**
§8.5 says to abort on an `ERROR` steady state with `IllegalStateException … refusing to build a
divergent AVK`. Two distinct exceptions in `LiveSignerContext.registeredSignerSet` end in that
phrase:

1. `:167-174` — `"recorded round R signs at epoch X, not the requested signing epoch C — refusing
   to build a divergent AVK"`. This is the round-offset guard. It fires only if `registeredDuring`
   is wrong. **This** is the abort signal.
2. `:185-190` — `"current signer P is missing from the recorded round R — refusing to build a
   divergent AVK"`. This is the F7 lag-window join gap (`current_signers` of aggregator epoch
   `C − 1` joined with round `C − 2`'s stakes). It is **expected** for ~2 minutes at every epoch
   boundary whenever adjacent rounds differ in membership (655→656 did, by +3/−2), before and
   after the fix. The analysis report already attributes the ~2-minute boundary `ERROR`s on
   2026-09-05/06/16 to this.

An operator who reads §8.5 literally at 21:46 UTC on 2026-09-26 would roll back a live block
producer for nothing. **Correction:** quote message (1) verbatim as the abort signal; name message
(2) as the expected boundary transient; define "steady state" as persisting more than ~5 minutes
*after* the `registered signer for epoch 659` line (i.e. after the aggregator has flipped).

**S3 — §8.4 step 1 under-describes the post-fix lag window. CONFIRMED.**
The plan says "for ≤ 2 min `state … -> NOT_ELIGIBLE (epoch 658)` is normal". Traced post-fix with
bean at 658 and the aggregator still at 657 (no re-registration yet, `registrationEpoch == 658 ==
registeredEpoch`):

- `computeSeedParts(658)` fetches round `registeredDuring(659) = 657` (`signing_at 659 == 658 + 1`,
  passes `:271`) and joins `next_signers` of epoch-settings(657) = round 656's parties with round
  657's stakes. A join gap → `Optional.empty()` → **`NO_OPEN_MESSAGE`**. No gap → chimeric seed
  parts → continue.
- `registeredSignerSet(658)` fetches round 656 (`signing_at 658`, passes `:166`) and joins
  `current_signers` of epoch-settings(657) = round 655's parties with round 656's stakes. A join
  gap → **`ERROR`** (message (2) above). No gap → the set holds round 655's vks; bean's label-657
  key was POSTed during 656 and is a different key → **`NOT_ELIGIBLE`**.

So the window shows one of `NO_OPEN_MESSAGE` / `ERROR` / `NOT_ELIGIBLE`. Crucially, membership
**always fails** in the window post-fix (per-epoch key rotation guarantees label-657 ∉ round-655
vks), so no signature is POSTed and `lastSignedMsdEpoch` is never set — the window cannot consume
epoch 658's only MSD. The plan's "harmless" claim holds; its list of normal states is incomplete.
**Correction:** list all three as normal until the `REGISTERED` line for epoch 659 appears.

**S4 — §8.2 tick-1 expectation names a log line that may not appear. PLAUSIBLE.**
The plan expects `registration for epoch 658 already recorded (HTTP 409)` on the first tick after a
mid-epoch restart. bean handles a 409 (`:479-495`) *and* a plain 2xx identically (both reach
`:496-500`, `REGISTERED`). Whether the release-mainnet aggregator answers a duplicate registration
with 409 or an idempotent 201 was not verified live (the analysis report's Q5 marks the 409
"PLAUSIBLE"; confirming it would require the producer's journal, which this review did not touch).
**Correction:** make the tick-1 pass criterion `mithril: state null -> REGISTERED (epoch 657)` plus
`registered signer for epoch 658`; mark the 409 line optional. The fail signal for tick 1 is
`ERROR` with a non-409 4xx on `/register-signer`.

**S5 — Explicit approval for the eight fixture flips is a gate, not an assumption. CONFIRMED (process).**
The project rule forbids changing tests to match the program unless the user explicitly approves.
The plan classifies and justifies each flip (§5), and this review independently confirms all eight
encode the defect (§3 below). The plan is the ask; the user's acceptance of it is the approval.
**Correction:** add to §4 step 2 "do not proceed without the user's explicit sign-off on §5 A–D",
and record that sign-off in commit 1's body.

### NOTE

**N1 — V4 / §4 step 8 ("exactly 1 hit") contradicts Appendix A.** The Appendix A javadoc mentions
`SIGNER_RETRIEVAL_OFFSET` at least three times (the constants list, "misnamed the value `2`", and
"mithril-common's `SIGNER_RETRIEVAL_OFFSET = −1`"). Make the gate "no hit outside a comment line":
`grep -rn "SIGNER_RETRIEVAL_OFFSET" --include='*.java' . | grep -vE ':[0-9]+:\s*(\*|//)'` must be
empty. The §2.2 wording ("every remaining hit … must be a comment line") is the right one.

**N2 — No doclint / `-Werror` in the build.** `grep -rn "doclint\|Werror\|Xlint" --include='*.gradle'
--include='*.kts'` returns nothing, so the stale `{@link MithrilSignerLoop#SIGNER_RETRIEVAL_OFFSET}`
at `LiveSignerContext.java:152` and `Regression_mithril_signing_uses_retrieval_epoch_key.java:43`
will not break compilation between §4 steps 3 and 5. Still sweep them (items 9 and A1 do).

**N3 — An `ERROR` from a 5xx / network failure on the late MSD-657 POST is a pass, not a fail.**
`submitSignature` (`:662-681`) rethrows non-4xx; `tickInner` turns it into `ERROR` and — because
`markSubmitted` did not run — the same body is re-POSTed every tick. The POST is reached only after
membership passes (`:528-536` precede `:557`), so an `ERROR` whose stack shows `register-signatures`
still proves the fix took. Add one sentence to §8.2. (A 410 is the expected answer to a signature
on the already-sealed 657 MSD and maps to `ALREADY_SIGNED`, exactly as the plan says.)

**N4 — The §3.3 sequence never exercises `computeSeedParts`.** The mock serves a certificate
message, so `openSeedParts` returns at `:247`. The `registeredDuring(epoch + 1)` rename is
therefore pinned only by D3 (`computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch`) and
`MithrilSeedPartsTest:74`. The plan says so (§3.2 row `latestCertificateMessage`); acceptable.

**N5 — V6 (`make policy-check` "RED, pre-existing") CONFIRMED.** `nix develop -c make policy-check`
exits 2 at `Makefile:122` on `secret-scan`: gitleaks reports a **NEW/UNREVIEWED** finding
`node-app/src/test/java/com/zw3rk/bean/node/NodeConfigTest.java:uuid-api-key-in-context:581`
and a **stale** allow-list entry for the same rule at `:569` (the finding moved 569 → 581; the
allow-list digest was not re-recorded). Every phase before `secret-scan` — license headers,
native-access, boundary, dependency-direction, conformance-drift fixtures — passes. This is
unrelated to the Mithril change and must not be fixed in the same commit; record exactly this
text in commit 1's body as V6 instructs. (The full run takes ~4 minutes; `secret-scan` alone is
~2 m 46 s over 53 MB.)

**N6 — The commit-msg hook is quoted accurately.** `.git/hooks/commit-msg:6` pattern is
`^(Co-authored-by|Signed-off-by|Co-Authored-By)\s*:|Generated\s+(with|by)|Co-authored|🤖`. The
proposed commit-1 message contains none of these; the `Claude-Session:` trailer is not matched.

**N7 — One code commit vs. red-then-green.** The plan's reasoning (no red commit on the branch) is
sound. If the reviewer of record prefers the TDD trace, the split the plan offers
(`test(mithril): …` then `fix(mithril): …`) is fine; either is acceptable.

**N8 — Option B (rename + composition) is the right choice over A.** `signingKeyLabel(C) =
recordingEpoch(registeredDuring(C))` ties the load label to the store side, so a future change to
`SIGNER_RECORDING_OFFSET` moves both together, while the aggregator-side `signingAt() == epoch`
guard (`:166`) independently pins `SIGNER_SIGNING_OFFSET`. mithril-common's own
`offset_to_signer_retrieval_epoch` (`C − 1`) is the same number reached by a different route; the
composition is preferable here precisely because bean's defect was a third, free-standing number.

**N9 — `SIGNER_SIGNING_OFFSET` need not be package-private for `LiveSignerContext`.** Once
`registeredDuring()` exists, the context uses only the helper. The constant needs package
visibility only for the §3.4 composition pin. Either visibility is fine; the javadoc in §2.2 item 2
should say the pin, not the context, is the reason.

---

## 2. The decomposition — every read of both constants, walked

| Site | Today | Meaning | Proposed | Value | Verdict |
|---|---|---|---|---|---|
| `MithrilSignerLoop.java:415` | `epochSettings.epoch() + SIGNER_RECORDING_OFFSET` | store label / POST body epoch | `recordingEpoch(E)` | `E + 1` | neutral ✓ |
| `:527` → `:528`, `:550` | `epoch − SIGNER_RETRIEVAL_OFFSET` | key label (MSD) | `signingKeyLabel(C)` | `C − 1` | **the fix** ✓ |
| `:592` → `:593`, `:635` | same | key label (CDB) | same | `C − 1` | **the fix** ✓ |
| `LiveSignerContext.java:164` → `:165`, `:169`, `:189` | `epoch − SIGNER_RETRIEVAL_OFFSET` | round index, guarded `:166` | `registeredDuring(C)` | `C − 2` | neutral ✓ |
| `LiveSignerContext.java:264` | `epoch − SIGNER_RETRIEVAL_OFFSET + 1` | next round, guarded `:271` | `registeredDuring(C + 1)` | `C − 1` | neutral ✓ |
| `MithrilSignerKeyCustody.java:166` | `pruneBelow(e − 3)` | retention | untouched | keeps `{E−2 … E+1}` | sufficient ✓ (see below) |
| Javadoc: `MithrilSignerLoop:75, :268, :442` | `SIGNER_RECORDING_OFFSET` | — | untouched | — | still true ✓ |
| Javadoc: `MithrilSignerLoop:85-87, :114-136, :523-524, :588-589` | `SIGNER_RETRIEVAL_OFFSET` | — | items 2, 4, 5, 6 | — | must be rewritten ✓ (plan does) |
| Javadoc: `LiveSignerContext:151-153, :255-256` | — | — | items 9, 10 | — | `:152` becomes false; plan rewrites ✓ |
| `MithrilSignerKeyStore.java:37`, `MithrilSignerKeyCustody.java:165` | `SIGNER_SIGNING_OFFSET = 2` (prose) | — | untouched | — | already correct ✓ |

No other production reader exists (grep confirmed; the remaining `.md` mentions in
`lode/research/mithril/bean-native-signer.md:123-125` and `bean-native-mithril.md:140, 263, 367,
465, 558` state mithril's `−1` correctly and need no change).

**Is `C − 1` right in every case?** Yes:

- *First registration ever:* POST during `E` → label `E + 1`. At `E + 1`: label `E` absent →
  `NOT_ELIGIBLE` (first branch, correct warm-up). At `E + 2`: label `E + 1` present and in
  `current_signers(E + 2)` = round `E`. ✓
- *Mid-epoch restart:* `registeredEpoch = −1` → re-POST label `C + 1` from the keystore (same bytes)
  → 409 or 2xx → `REGISTERED`; markers reset (`:497-498`); next tick loads `C − 1`. ✓
- *Boundary skew (bean ahead):* traced in S3 — membership fails, nothing POSTed, self-corrects
  after re-registration. ✓ *Aggregator ahead of bean:* register `C + 2`, then `current_signers`
  of `C + 1` = round `C − 1`'s vks vs. bean's label-`(C − 1)` key posted during `C − 2` → not in
  set → `NOT_ELIGIBLE`, transient. ✓
- *Retention:* minting `E + 1` prunes `< E − 2`. Needed at that instant: `E − 1` (signs `E`),
  `E` (signs `E + 1`), `E + 1`. One epoch of margin. In the bean-ahead window (no mint) the need
  is label `E` — kept. ✓
- *Live evidence:* keystore labels 655–658 written at aggregator epochs 654–657 (`E + 1`);
  `/signers/registered/655` == `current_signers(657)`; bean's label-656 key is the one POSTed
  during 655. `signingKeyLabel(657) = 656`. ✓

**Nothing else needs a matching change.** `SeedParts`, `MithrilAvk`, `computeSeedParts`'s
`nextRoundEpoch` and the `signingAt` guards are all round-indexed and already correct (the
analysis report shows the recipe reproduces the live 657 certificate's `next_aggregate_verification_key`
byte-for-byte). The loop is single-threaded (`start()` `:301-320`, fields confined `:266-282`), and
the change is one pure `long` per signing attempt; no concurrency surface.

---

## 3. The eight flipped test methods — independent verdict

Legend: **encodes the bug** = the current expectation can only pass because the loop loads `C − 2`;
after a correct loop it fails for the wrong reason (fixture, not subject).

| # | Method | Current fixture | Why it passes today | Under a correct loop | Verdict |
|---|---|---|---|---|---|
| 1 | `Regression_mithril_signing_uses_retrieval_epoch_key.signsUsingTheRetrievalEpochsKeyNotTheSigningEpochsOwnLabel` (`:81, :97, :101, :119`) | mints 898 (= C − 2) into the set, 900 as decoy; expects `SIGNED` at C = 900 | loop loads 898 → cached → in set | loads 899 → never minted (in-memory custody) → `NOT_ELIGIBLE` (first branch) | **encodes the bug.** Intent ("find own key in the set") is right; label is wrong. The correct set for a signer at 900 holds the key registered *as* 899 (POSTed during 898). Agree with A1–A4, including keeping the literal and adding decoys at 898 and 900 so both historical wrong lookups hit an *existing* key (second branch, the live fingerprint). |
| 2 | `Regression_mithril_closed_message_submission_is_terminal.aFourHundredOnSubmissionSetsTheDedupeMarkerAndIsNeverRetried` (`:59, :76, :89`) | `ownVk = verificationKey(948)`; set = {vk948} | loads 948 → in set → POST → 400 → `ALREADY_SIGNED` | loads 949 → absent → `NOT_ELIGIBLE` before the POST | **encodes the bug** (incidentally). Subject is 4xx handling; label is plumbing. Derive is right. |
| 3 | `MithrilSignerOfflineLoopTest.offlineClosedLoopRegistersAndSignsWithSelfConsistentCrypto` (`:197`) | `beanVk = verificationKey(498)` | loads 498 → in set → `SIGNED` | loads 499 → absent → `NOT_ELIGIBLE` | **encodes the bug** (incidentally). The `:293-296` store-side check (label 501) is untouched and right. |
| 4 | `MithrilSignerOfflineLoopTest.offlineLoopReportsLotteryLostForANegligibleStakeSigner` (`:414`) | `beanVk = verificationKey(698)` | loads 698 → in set → lottery → `LOTTERY_LOST` | loads 699 → absent → `NOT_ELIGIBLE` | **encodes the bug** (incidentally). |
| 5 | `MithrilSignerLiveWiringTest.fullyWiredLoopRegistersThenSignsAndTheCryptoVerifies` (via `aggregatorFor :243-245`, verify side `:369`) | `current_signers` = vk(498); round `(498 → 500)`; verify with vk(498) | loads 498 (durable keystore, minted by the helper) → in set | loads 499 → not on disk → `NOT_ELIGIBLE` | **encodes the bug for the vk; the round is right.** `registeredSignerSet(500)` fetches round 498 and asserts `signingAt == 500` — that must stay `epoch − 2`. The plan's split (vk → `signingKeyLabel`, round → `registeredDuring`) is exactly the un-fusing the production change performs. D2 at `:369` is consequential: the verify side must use the key the loop signed with. |
| 6 | `MithrilSignerLiveWiringTest.mithrilStakeDistributionRegisterThenSignsAndTheCryptoVerifies` (`aggregatorFor`, `:617`) | as above at 550 | as above | `NOT_ELIGIBLE` | **encodes the bug** (D1 + D2). |
| 7 | `MithrilSignerLiveWiringTest.snapshotBootstrappedNodeSignsMithrilStakeDistributionWhileCardanoDatabaseFailsSafe` (`aggregatorFor`, `:693`) | as above at 640 | as above | `NOT_ELIGIBLE` | **encodes the bug** (D1 + D2). The tick-3 `CARDANO_DATABASE_UNAVAILABLE` expectation is unaffected once membership passes. |
| 8 | `MithrilSignerLiveWiringTest.computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch` (`:760-765, :785-793`) | `current_signers` = vk(998), `next_signers` = vk(999); rounds `(998 → 1000)`, `(999 → 1001)` | loads 998 → in `current_signers` | loads **999 → present** (it is `nextVk`) → not in `current_signers` = {vk998} → `NOT_ELIGIBLE` (**second branch**) | **encodes the bug for both vk labels; both rounds are right.** After D3: label 999 signs 1000, label 1000 signs 1001 (`next_signers`), label 1001 is what tick 1 registers — coherent. `computeSeedParts(1000)` still fetches round 999 with `signingAt 1001` and the expected AVK is rebuilt from `nextParties = [vk(1000)]`. |

**All eight: I independently agree they encode the defect.** None is a test that was right being
bent to fit the program. The plan's count (4 files, 11 edit sites, 8 methods; 7 red at §4 step 4
plus the oracle red at step 2) checks out: methods 2–8 go red only once the loop is fixed; method 1
goes red as soon as its fixture is corrected against the unfixed loop.

**The seven not-to-touch sites — all genuinely fine:**

- `Regression_mithril_closed_message_submission_is_terminal:279-311` — registration-only (409 /
  422 classification); never reaches the label. ✓
- `MithrilSignerOfflineLoopTest:272-296` code — `registrationEpoch = epoch + 1`,
  `verificationKey(501) == wire vk`: the store-side truth. Only the `:290-292` comment is wrong. ✓
- `MithrilSignerOfflineLoopTest:470-546` — others-only set, no bean key minted below the
  registration label; `NOT_ELIGIBLE` via the *first* branch both before and after. Never
  discriminated the label. ✓
- `MithrilSignerLiveWiringTest:387-442` — 644 → 645, the recording-offset anchor. ✓
- `MithrilSignerLiveWiringTest:444-499` — one tick per process, label `epoch + 1`. The helper's
  post-fix mint at `epoch − 1` is harmless (second custody loads it from the same keystore). ✓
- `MithrilSignerLiveWiringTest:501-529, :531-566, :709-741` — `ERROR` / `REGISTRATION_BLOCKED`
  before signing; inherit `aggregatorFor` harmlessly. ✓
- `MithrilSeedPartsTest:74` — `reg651.json` really says `registered_at 651, signing_at 653`;
  round evidence for `SIGNER_SIGNING_OFFSET = 2`. Comment only. ✓

Grep for every `custody.verificationKey(` / `blsSecretKey(` and every `epoch − 1/2` in
`node-app/src/test/java/com/zw3rk/bean/node/mithril/` found no label site outside the plan's
list. `MithrilSignerKeyCustodyTest` uses a single arbitrary label; label-agnostic.

---

## 4. The invariant test (§3) — does it pin the invariant?

**Fails for the current bug:** yes. At E = 1001 the keystore holds {1000, 1001, 1002}; HEAD computes
`1001 − 2 = 999` → `loadedVerificationKey(999)` empty (load-only, never mints) → `NOT_ELIGIBLE`
(first branch) → `expected: <SIGNED> but was: <NOT_ELIGIBLE>`. Matches §3.5. CONFIRMED by trace.

**Fails for plausible future drifts:**

| Drift | What happens in the §3.3 sequence | Caught |
|---|---|---|
| Store side `+1 → +2` (with composition, the load label moves with it) | POST body epoch `E + 2 ≠ advertised + 1` → mock throws `AggregatorHttpException(…, 500)` → `register()` rethrows (non-409, `:486-487`) → `ERROR` at E = 999 tick 1 | ✓ (by the aggregator's rule, not bean's) |
| Load label replaced by literal `C − 2` | label 999 absent at E = 1001 → first branch | ✓ |
| Load label replaced by literal `C` (pre-`da1caba8a`) | label 1001 present (minted at E = 1000), not in `current_signers(1001)` = {vk₉₉₉} → second branch | ✓ |
| `SIGNER_SIGNING_OFFSET 2 → 1` (round `C − 1`, label `C`) | label 1001 present; `registeredSignerSet(1001)` fetches round 1000 → mock `RegistrationRound(1000, 1002, …)` → `signingAt 1002 ≠ 1001` → `IllegalStateException` → `ERROR` | ✓ (by the production guard) |
| Round and label swapped / fused (the actual root cause) | any fusion gives one of the rows above | ✓ |

**Free of bean's constants?** §3.3 yes: the `+1` (POST rule) and `−2` / `R + 2` (which round is
`current_signers`, `signing_at`) model the *aggregator* and are grounded by the 2026-07-20 live 500
and `reg650.json` (`registered_at 650, signing_at 652`, verified in the fixture). §3.4 deliberately
references the production helpers and says so; it is documentation, not the guard.

**Five epochs enough?** Yes. 1001 is decisive; 1002–1003 rule out a constant-label coincidence.
The harness claims hold: `LedgerStateTracker.currentEpoch()` (`:845-846`) and
`poolDistributionForEpoch` (`:840-841`) delegate to `LedgerState`, whose `currentEpoch()` (`:2569`)
reads the `snapshots` object that `seedSnapshots` (`:1419-1422`) replaces, so per-phase reseeding
advances bean's epoch and the σ gate (`set` snapshot for `epoch == currentEpoch`) together.
`observer.beacon()` is never called because the mock advertises MSD only.

One specification defect: S1 (the final keystore listing).

---

## 5. Rollout — the rank argument, checked

`rank()` (`MithrilSignerLoop.java:701-711`): `SIGNED 6 > LOTTERY_LOST 5 > NOT_ELIGIBLE 4 >
CARDANO_DATABASE_UNAVAILABLE 3 > ALREADY_SIGNED 2 > NO_OPEN_MESSAGE 1 > others 0`;
`moreSignificant` takes the higher (`:697-699`).

Mid-epoch-657 deploy, tick 2, fix present: MSD path loads 656 → present → `current_signers(657)`
contains it (live: `/signers/registered/655` == `current_signers`) → lottery → ~80 % POST → 410
(MSD-657 sealed 2026-09-21 21:49:43) → `ALREADY_SIGNED` (2); ~20 % `LOTTERY_LOST` (5). CDB path
passes the same membership check, then `cardanoDatabaseMerkleRoot` throws on the snapshot store →
`CARDANO_DATABASE_UNAVAILABLE` (3). Combined: **`CARDANO_DATABASE_UNAVAILABLE` or `LOTTERY_LOST`**,
stable on following ticks (`:520-522` returns `ALREADY_SIGNED` before the membership check once the
marker is set; CDB never sets its marker on the digest failure). The plan's claim is correct.

Fix absent (old jar): both paths load 655 → present → not in set → `NOT_ELIGIBLE` (4) on both →
combined `NOT_ELIGIBLE`. Unambiguous, and it *outranks* `CARDANO_DATABASE_UNAVAILABLE`, so a failed
deploy cannot be masked as success. **No false green mid-epoch; no false red.** The only path to a
false green is the F7 lag window (both off-by-ones cancel), which the ±15-minute deploy exclusion
already rules out.

Residual readability issues are S2, S3, S4 and N3 above — none changes the pass/fail signal, all
change what an operator might misread.

---

## 6. What the implementer must do differently

1. **Correct the §3.3 final keystore assertion** to `{1001, 1002, 1003, 1004}`, with separate
   absence assertions for `999` (load-only) and `1000` (pruned by `pruneBelow(e − 3)`). Update
   Appendix B row 1 and §4 step 3 to match. (S1)
2. **Do not touch `LiveSignerContext.java:164` or `:264` with anything but the neutral rename** to
   `registeredDuring(epoch)` / `registeredDuring(epoch + 1)`. Run
   `MithrilSignerLiveWiringTest.computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch` and
   `MithrilSeedPartsTest` immediately after §2.2 items 7–8 as a tripwire: a wrong round index
   surfaces there as `ERROR` / `NO_OPEN_MESSAGE`, never as `NOT_ELIGIBLE`.
3. **Rewrite §8.5** so the abort signal is the `recorded round R signs at epoch X, not the
   requested signing epoch` message specifically, and the `current signer P is missing from the
   recorded round` message is named as the expected ≤ 2-minute boundary transient. (S2)
4. **Extend §8.4 step 1** to list `NO_OPEN_MESSAGE`, the join-gap `ERROR`, and `NOT_ELIGIBLE` as
   normal until the `registered signer for epoch 659` line. (S3)
5. **Loosen §8.2 tick 1** to the `null -> REGISTERED` state line; the 409 line is optional. Add one
   sentence that an `ERROR` whose stack shows `register-signatures` on tick 2 is reached only after
   membership passed. (S4, N3)
6. **Obtain and record the user's explicit approval of §5 A–D** before §4 step 2; cite it in the
   commit body. (S5)
7. **Fix the rename gate** to "no non-comment hit" rather than "exactly 1 hit". (N1)
8. **Record the confirmed `make policy-check` failure** in the commit body verbatim — `secret-scan`,
   `NodeConfigTest.java:uuid-api-key-in-context:581` new + `:569` stale — and do not touch the
   allow-list in this change. (N5)

Everything else in the plan — the model in §1, the code change in §2.2, the mock in §3.2, the
RED/GREEN order in §4, the classification in §5, the no-migration argument in §6.3, and the
verification commands in §7 — is correct as written and should be implemented as specified.

---

## 7. Evidence — commands run and outcomes

| Command | Outcome |
|---|---|
| `nix develop -c gradle --no-daemon --offline :node-app:test :node-diagnostics:test --tests '*Mithril*' --tests '*mithril*'` | `BUILD SUCCESSFUL` (served from cache, 52/53 tasks up-to-date); JUnit XML tallied: 39 classes, 205 tests, 2 skipped (`CardanoDatabaseDigestsTest`, `MithrilAggregatorClientTest`), 0 failures, 0 errors |
| `grep -rn "SIGNER_RETRIEVAL_OFFSET\|SIGNER_RECORDING_OFFSET\|SIGNER_SIGNING_OFFSET" --include='*.java' --include='*.md' .` | Production readers: exactly the four in §2 of this review plus javadoc; test hits are comments only except the fixture arithmetic listed in §3 |
| `grep -rn "verificationKey(\|blsSecretKey(\|loadedVerificationKey(" node-app/src/test/java/com/zw3rk/bean/node/mithril/` | No label site outside the plan's A–D list |
| `grep -rn "doclint\|Werror\|Xlint" --include='*.gradle' --include='*.kts' .` | none |
| `cat .git/hooks/commit-msg` | pattern as quoted in N6 |
| `git show da1caba8a -- …/MithrilSignerLoop.java` | pre-fix lookup was `custody.verificationKey(epoch)`; `da1caba8a` introduced `SIGNER_RETRIEVAL_OFFSET = 2`; `be437afc4` later switched the eligibility lookup to load-only `loadedVerificationKey` |
| `head -c 400 node-app/src/test/resources/mithril/live-652/reg650.json` | `"registered_at":650,"signing_at":652` |
| `nix develop -c make policy-check` | `EXIT=2` at `Makefile:122`; `✗ secret-scan FAILED` — `✗ NEW/UNREVIEWED secret finding: node-app/src/test/java/com/zw3rk/bean/node/NodeConfigTest.java:uuid-api-key-in-context:581`; `:569` allow-listed but stale. All earlier phases PASS. Pre-existing and unrelated, as the plan states (N5) |

Files read in full or in the cited ranges: `MithrilSignerLoop.java`, `LiveSignerContext.java`,
`MithrilSignerKeyCustody.java:120-290`, `MithrilSignerKeyStore.java:25-220`,
`AggregatorHttpException.java`, `SignerAggregatorClient.java` (records),
`BeanMithrilChainObserver.java` (accessors), `LedgerStateTracker.java:840-846`,
`LedgerState.java:1405-1430, :2565-2575`, the five test files named in §5, `MithrilSeedPartsTest.java:50-90`,
`lode/plan/bean-native-mithril.md:595-660`, the analysis report, and the plan.

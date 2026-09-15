# Response to the external codebase review dated 2026-09-15

**Review under analysis:** `codebase_review_cardano_bean.md` (external, 553 lines, targets HEAD
`95dec81a4ca7`).
**Verified against:** this repository at HEAD `95dec81a4ca71a34961ff287352ae1c8f94f90fe`
(`docs/leios-darwin2-runbook`) — the exact commit the review names.
**Method:** every gate claim was run empirically (`nix develop -c make …`); every CRITICAL/HIGH
defect was checked at the cited file and line; medium/low items were read in context; severity was
re-derived from reachability on the production path (`FullNodeMain`), not accepted from the review.

---

## 1. Verdict

The review is largely accurate in its citations and mostly right in its facts, but it is not new,
and its headline severity is stale. Of 21 enumerated items, **13 are confirmed** (3 of them
empirically, by running the gates), **6 are partly true** (real code, overstated or mis-explained
consequence), and **2 are refuted** (DEF-12 outright; DEF-06's crash claim). Every line number I
checked was correct — this reviewer read the actual tree.

Two findings frame everything else:

1. **Provenance.** The review's defect ids — `(M-1)`, `(W-1)`…`(W-8)`, `(CB-1)`, `(CB-2)` — are
   the id scheme of this repository's **own committed internal review**,
   `lode/reports/2026-09-01-full-codebase-ultra-deep-adversarial-review-eighth-pass.md`, whose
   count table reads "Critical 1 | M-1 / High 12". The external "1 CRITICAL, 12 HIGH" echoes that
   table. DEF-01…DEF-10 and DEF-13 are, item for item, the internal M-1, W-1, W-2, W-3, CB-1,
   W-5, W-8, W-7, W-6, CB-2, and U-1 — all already tracked in the remediation register
   (`lode/reports/2026-09-09-eighth-pass-residual-closeout.md` §6, carry-overs R-W1..R-W7, R-CB1,
   R-U1, R-M1b/c). The review's genuinely new material is the gate section (BG-01..05, real and
   verified) and DEF-11/12/14/15/16 (of which one is refuted and two are deliberate).
2. **The CRITICAL is stale.** The internal closeout of 2026-09-09 **re-graded M-1 from CRITICAL
   to HIGH** after two halves were fixed (`7d5e94268` — stakeless-issuer leadership gate;
   `87b85c098` — branch adoption gated on ledger validation). The external review, dated six days
   later at the same HEAD, still presents the residue as CRITICAL and mentions neither fix nor
   the existing watchdog/alarm stack. The residue (no `CANNOT_FETCH` pricing, no next-candidate
   fall-through) is real and open — at HIGH.

So: as an alarm bell the review is sound; as new information it contributes the broken gates,
one refutation-worthy CDDL misreading, and precise line refreshes of known defects.

---

## 2. Claim-by-claim table

Verdicts: **CONFIRMED** (true as stated) / **PARTLY** (kernel true, consequence or framing wrong)
/ **REFUTED**. "Mine" is my independent severity at HEAD, considering reachability.

| Id | Claim (one line) | Verdict | Review | Mine | Evidence (one line) |
|----|------------------|---------|--------|------|---------------------|
| BG-01 | `make policy-check` fails: unreviewed secret-scan findings | **CONFIRMED** (ran it) | HIGH | HIGH (process; no real secret) | `✗ secret-scan FAILED`, exit 2; ~40 vector/catalogue findings + the shifted `NodeConfigTest.java:524→569` line, exactly as described |
| BG-02 | `flake.nix` lacks `python3`; `make conformance-check` fails in nix | **PARTLY** (ran both) | MEDIUM | MEDIUM | `nix develop -c make conformance-check` → `error: tool 'python3' not found`; plain `make conformance-check` **passes** (system python 3.9.6): "index fresh, vectors parse" |
| BG-03 | `.tech-debt-baseline` "never checked in"; check fails | **PARTLY** (ran it) | LOW | LOW | Fails ("6104 commits due"); but the baseline WAS maintained through sweep #75 and was removed by the retained-source split `ee45c36b1`; deliberately not a policy-check prerequisite (`Makefile:213-218`) |
| BG-04 | secret-scan forks 2 processes per tracked file | **CONFIRMED** | LOW | LOW | `scripts/secret-scan.sh:72-78` cp/mkdir loop; 6,180 tracked files (matches). Caveat: the proposed `git archive HEAD` changes semantics (scans HEAD blobs, not working-tree contents) |
| BG-05 | 16 orphaned module directories at root | **CONFIRMED** | LOW | LOW | 17 observed untracked (`kalxas-*`×2, `sentry-*`×10, `node-ops-*`×3, `dex-pending`, `wallet`), each holding `build/` residue |
| DEF-01 | CANNOT_FETCH winner starves adoption forever; consensus halt | **PARTLY** | CRITICAL | **HIGH** (= internal regrade) | Mechanism confirmed (`MultiPeerFollower.java:4449,4500-4541`; `MultiPeerSelection.java:110-124`); omits the 4-item mitigation stack and the 2026-09-09 CRITICAL→HIGH regrade; not "unrecoverable" — alarmed, operator-visible |
| DEF-02 | `(int) r.readUInt()` aliases redeemer / invalid-tx indices | **CONFIRMED** | HIGH | HIGH | `ConwayTx.java:1444,1697,1713` exact; the comment ABOVE the cast documents the hazard class (C-CRIT-01) for the tag but the index stayed bare; upstream indices are Word32 (own catalogue `05-plutus-ledger-integration.md:1277`) |
| DEF-03 | Output addresses never structurally validated; spend with no witnesses | **CONFIRMED at default posture** | HIGH | HIGH (producer/mempool divergence — NOT live-network theft) | Decode: `ConwayOutputCodec.decodeOutput` case 0 raw; the Malformed-spend reject EXISTS (`LedgerValidator.java:1698-1703`) but sits behind `bootstrapWitnessEnforce`, default OFF (`EnforcementPosture.java:89-91`) |
| DEF-04 | `script_data_hash` (key 11) never verified | **CONFIRMED — documented deferral** | HIGH | HIGH to close, but KNOWN | `ConwayTx.java:457` skips; `ScriptIntegrity` recompute landed + byte-exact-tested; deferral printed at every boot (`DeferredRules.java:49-56`, HE-C3) |
| DEF-05 | BLS flat constants accepted unvalidated | **PARTLY — divergence real, mechanism & fix wrong** | HIGH | MEDIUM-HIGH | `UplcFlatDecoder.java:541-543` confirmed; but upstream **refuses to flat-decode the constants at all** (G1.hs:75-79, documented in bean's own `Regression_ar2_07…`), so the fix is decode-time REJECTION, not point validation |
| DEF-06 | Voter hash length bypass → boundary crash/wedge | **PARTLY — checks missing, crash REFUTED** | HIGH | MEDIUM | `Governance.java:565-569` (no arity/28-byte check) and `:617-625` (no 32-byte txId; the INDEX is bounded to uint16, unmentioned) confirmed; but both boundary paths catch `RuntimeException` (`GovernanceEnactor.java:173-180`, `RatifyMonitor.java:223-228`) — degraded enactment, not a wedge |
| DEF-07 | Treasury over-withdrawal → negative treasury | **CONFIRMED — documented as taken-satisfied** | HIGH | HIGH | `LedgerState.java:2126-2128` unconditional subtract; `RatifyLoop.java:49-51` scope note admits `withdrawalCanWithdraw` is "taken as satisfied"; = internal W-8 / 2026-09-08 L4 |
| DEF-08 | Duplicate withdrawal map keys double-credit | **CONFIRMED (divergence)** | HIGH | MEDIUM | `Governance.java:553-560` appends without dedup; upstream rejects duplicate map keys from decoder v9 (own catalogue `01-cbor-serialisation.md:3671`) so reachability needs an adversarial producer |
| DEF-09 | Votes on nonexistent actions leak memory unboundedly | **PARTLY** | HIGH | MEDIUM | `GovState.applyAll` records any id, `removeProposals` prunes only tabled ids — confirmed; missing `GovActionsDoNotExist` is a **documented deferral** (`DeferredRules.java:58-62`); growth requires the votes ON THE ADOPTED CHAIN, which honest networks never carry |
| DEF-10 | Signed opcert window comparison | **PARTLY — fail-closed in practice** | MEDIUM | LOW | `OperationalCert.java:74-88` as quoted; a `kesPeriod ≥ 2^63` REJECTS (both compares false); the `addExact` fail-open needs `blockKesPeriod ≥ kesPeriod ≈ Long.MAX` — no real slot reaches it. Unsigned compare = cheap hygiene |
| DEF-11 | `ipow(Long.MIN_VALUE)` infinite recursion; stack depth | **PARTLY — unreachable** | MEDIUM | LOW/INFO | `FixedPoint.java:101-117` as quoted; callers (`NonIntegral.java:55,67,179`) feed small leader-math exponents via `longValueExact`; legit depth ≤ ~2·log₂ n ≈ 126 frames |
| DEF-12 | Indefinite cert array = accept-invalid divergence | **REFUTED** | MEDIUM | not a defect | Upstream ACCEPTS indefinite set framing: own catalogue `01-cbor-serialisation.md:139-140` ("`9f 01 02 ff` decodes", incl. tag-258+indef); the tolerance is deliberate (`DijkstraTx.java:435-437` comment). The proposed "fix" would CREATE a false-reject divergence |
| DEF-13 | `equalsData` quadratic vs linear charge | **PARTLY — real, math wrong** | MEDIUM | MEDIUM | `BuiltinData.dataStructEquals` re-decodes/copies per level, `MAX_DATA_DEPTH = 100_000` (`BuiltinCbor.java:63`); actual cost is O(bytes × depth), not the claimed O(B^D). = internal U-1 (graded HIGH there) |
| DEF-14 | Per-SDU timeout split header/payload → ~118 s | **CONFIRMED** | MEDIUM | LOW-MEDIUM | `StreamBearer.java:43` (60 s per `readFully`) + `Mux.java:450,483-485` (two calls) — a 2× weakening of the documented AR4-04 bound, not unbounded; already noted in the 2026-09-08 internal review (SDU-deadline remedy) |
| DEF-15 | Mempool validates under one monitor | **CONFIRMED — known (GOD-2)** | MEDIUM | MEDIUM | `Mempool.java:1772` `synchronized admit`; phase-2 runs "under the monitor exactly as before" (`Mempool.java:4185-4187` comment); tracked as GOD-2 in the 2026-08-23 code-quality register |
| DEF-16 | `Main.java` skips exact chain-extension enforcement | **CONFIRMED — deliberate** | LOW | LOW/INFO | `Main.java:101-105` uses the 2-arg ctor; `ChainDb.java:263-265` javadoc: "Existing constructors remain default-OFF" (owner-gated posture). `Main` is the diagnostic `make run` follower, not `FullNodeMain` |
| ARCH-1 | Four god classes, ~18k lines | **CONFIRMED — known (GOD-1..5)** | — | tracked | `wc -l` matches every figure exactly (5961/5295/4819/2763/2020); the register and decomposition plan exist (`lode/reports/2026-08-23-code-quality-architecture-review.md:210-237`, checklist) |
| ARCH-2 | `forEachMapEntry` ×5, envelope duplication, magic-header ×6 | **CONFIRMED** (spot-checked) | — | LOW | All five `forEachMapEntry` copies at the EXACT cited lines; the Conway/Dijkstra envelope decoders are similar but carry era-specific semantics (Dijkstra prototype/arity rules), so extraction is less mechanical than implied |
| ARCH-3 | `node-diagnostics` depends on 9 modules | **CONFIRMED** | — | INFO | `node-diagnostics/build.gradle.kts:6-16` — exactly 9 `project(…)` deps; the visibility gate the review itself acknowledges is the designed containment |

Bookkeeping note: the review's inventory table claims 33 defects (1/12/12/8) but enumerates only
21 numbered items; the counts appear inherited from the internal eighth-pass table rather than
derived from its own list.

---

## 3. Confirmed CRITICAL/HIGH items — evidence and correct fixes

### DEF-01 / internal M-1(b)(c) — unpriced `CANNOT_FETCH`, no next-candidate fall-through

**My grade: HIGH (open), not CRITICAL.** The repository's own closeout already made this exact
regrade on 2026-09-09 after fixing the two worse halves.

Evidence at HEAD:

- Single deterministic winner per ~200 ms tick: `MultiPeerSelection.bestPeer`
  (`consensus/.../MultiPeerSelection.java:110-124`) folds a `TreeMap` — with equal candidate tips
  the FIRST peer in sort order wins every tick, so an unfetchable peer that sorts first is
  re-picked indefinitely even when honest peers advertise the identical chain.
- No penalty on fetch failure: `budgetedSessionFetch` (`MultiPeerFollower.java:5033-5060`)
  returns `Optional.empty()` on timeout/throw — no metric hit, no ban, no backoff; the outcome
  handler (`:4527-4541`) records a diagnostic stamp only.
- No second-best fall-through: `selectAndMaybeSwitch` (`:4421-4560`) runs exactly one
  `executeReport` per tick and returns.

What the review omitted (and why CRITICAL is wrong): the 4 s fetch budget with single-flight
(#125, `:4432-4436`) so the tip is never held; the 45 s peer-ahead reconnect watchdog; the 120 s
`AdoptStuckWatchdog` loud alarm + published gauge (`:2450-2489`, opt-in one-shot reconnect at
`:2461-2469`); and the two landed fixes `7d5e94268` and `87b85c098` that closed the
stakeless-issuer and adopt-invalid halves. The node alarms loudly and keeps its chain; it does
not silently freeze. What remains true: **no automated escape against a persistent adversary**
that keeps advertising a preferred, validated header chain and never serves bodies.

Correct fix (matches carry-over R-M1b/R-M1c): (1) count consecutive `CANNOT_FETCH` per peer and
feed the existing peer-quality metric (`MutablePeerMetrics`) so the governor/health tick can
demote; (2) on a failed winner, fall through IN THE SAME TICK to the next candidate whose tip
still beats ours; (3) keep the alarm. Regression: two peers, same advertised chain, winner
refuses bodies → assert adoption completes via the second peer within one tick.

### DEF-02 / W-1 — `(int) r.readUInt()` on redeemer and invalid-tx indices

**Confirmed HIGH.** `ledger-conway/.../ConwayTx.java:1697` and `:1713`:

```java
int tag = new StrictCborReader(r).readSmallTag(6);
int index = (int) r.readUInt();
```

The comment directly above documents the C-CRIT-01 aliasing hazard and hardens the TAG — the
index on the next line was left bare. `0x1_0000_0000` → `(int)` → `0`, aliasing onto pointer
`(tag, 0)`; because the map fold is deliberately last-wins (`:1664-1680`, mirroring
`Map.fromList`), the crafted entry SILENTLY REPLACES the genuine index-0 redeemer. Upstream
decodes these indices as Word32 (bean's own catalogue: "Indices are `Word32`",
`conformance/catalogue/05-plutus-ledger-integration.md:1277`) and rejects the tx at
deserialization. Same cast at `:1444` (`decodeInvalidTransactions`) and — uncited by the review —
duplicated in `ConwayBlockBody.java:388,392`.

Exposure: mempool admission → bean diffuses/forges a tx the network refuses (producer
orphaning); block path → accept-invalid divergence under an adversarial producer.

Correct fix: a bounds-checked Word32 read (mirror `readSmallTag`'s full-64-bit validation) at all
four sites, plus red/green regressions with `0x1_0000_0000` per the project's TDD rule; then
sweep the other 28 `(int) r.readUInt()` sites and classify each by input surface (§5).

### DEF-03 / W-2 — no structural address validation at output creation (default posture)

**Confirmed HIGH for the producer path, with a correction to the impact story.** Creation-side:
`ConwayOutputCodec.decodeOutput` accepts any byte string as an address (`case 0 ->` raw), and the
only output check at admission is the network-nibble match (`LedgerValidator.requireNetwork`,
`:1188-1198`) — a short garbage address with a plausible header nibble passes. Spend-side at the
DEFAULT posture: `requireWitnesses` requires a key witness only when
`entry.paymentCredential() != null` (`:1565-1577`); `paymentCredentialOf` returns `null` for any
non-Byron address under 29 bytes (`Addresses.java:223-231`) → no witness required. The
Malformed-spend rejection DOES exist (`LedgerValidator.java:1698-1703`) but lives inside
`requireBootstrapWitnesses`, which returns immediately unless `bootstrapWitnessEnforce` — and
that flag requires BOTH the enforce posture AND an explicit
`-Dcardano.bean.bootstrap-witness.enforce=true` (`EnforcementPosture.java:89-91`). Default OFF.

Impact correction: on the real network no funds can be stolen — honest nodes reject the creating
tx, so the malformed UTxO never exists on the canonical chain. The real damage modes are (a) a
bean producer admits and forges the tx → its block is refused by the network (orphaning /
poison-block vector), and (b) a bean-only fork accepts what the network rejects.

Correct fix: run `Addresses.decodePaymentAddress` on every CREATED output at admission and block
validation, rejecting `Malformed` — independent of the bootstrap-witness flag. Keep leniency only
where the chain itself is lenient (historical UTxO entering via snapshot; mainnet carries real
pre-strictness garbage addresses, which is why the reject must sit on the create path, not the
decode path — consistent with the project's documented decode-leniency doctrine).

### DEF-04 / W-3 — `script_data_hash` unverified

**Confirmed as behavior; already the top entry of the node's own honest gap list.**
`ConwayTx.java:457` skips key 11; no production caller of `ScriptIntegrity.scriptDataHash`
exists. But `DeferredRules.CURRENT` (`node-app/.../DeferredRules.java:49-56`) declares exactly
this, at every boot, with the closing plan (HE-C3: retain wire redeemer/datum bytes through
decode + live cost-model vectors, run monitor-only, then flip). The review presents a tracked
deferral as an unknown latent defect. The gap is real and worth closing on the mempool path
first (where bean, as producer, is the network's counterparty).

### DEF-07 / W-8 — `withdrawalCanWithdraw` not enforced; treasury can go negative

**Confirmed HIGH.** `LedgerState.applyEnactedTreasuryWithdrawals`
(`LedgerState.java:2110-2137`) guards overflow (AR4-11a, BigInteger sum) but not sufficiency:
`setPots(new Pots(pots.treasury() - totalLong, …))` unconditionally. The ratify fold's scope
note (`RatifyLoop.java:49-51`) says `withdrawalCanWithdraw` is "taken as satisfied" — a
documented scope cut, independently re-found as L4 in the 2026-09-08 internal review. Unlike
most items here, reachability needs no adversarial producer: an over-treasury withdrawal
proposal, once ratified by ordinary on-chain votes, is REFUSED by upstream RATIFY and ENACTED by
bean — a monetary-state divergence on the honest chain. Correct fix: implement the
treasury-cover premise in the ratify fold (upstream `Ratify.hs`), plus a defensive
`treasury >= total` guard at apply time; red test = ratified withdrawal exceeding treasury.

### BG-01 — `make policy-check` red at HEAD

**Confirmed empirically.** Exit 2; the findings are (a) the allow-listed
`NodeConfigTest.java:uuid-api-key-in-context:524` now stale (the finding sits at 569 — the file
was edited in `34817699d`, 2026-08-30) and (b) ~40 `generic-api-key` hits across
`conformance/vectors/{address,praos}/*.json`, `conformance/catalogue/09-…md:730`, and
`conformance/MANIFEST.json:16993` — all introduced by `f9298c5ba` (2026-09-03, "conformance:
every finding is now reviewed") after the last `.gitleaksignore` refresh. Every finding is test
vector/catalogue hex; none is a credential. The severity is process (the boundary gate CLAUDE.md
names has been red for ~12 days), not exposure. Fix: review each finding, refresh
`.gitleaksignore` + digest via the script's write-digests path, and prune the stale 524 entry
(the scan itself flags it "safe to prune").

---

## 4. Refuted and overstated claims

### DEF-12 — REFUTED: indefinite-length certificate arrays are upstream-faithful

The review argues from the CDDL ("certificates are represented as definite sets") to an
accept-invalid divergence. The Haskell decoder — the actual conformance target — accepts
indefinite framing for set-like containers: this repository's conformance catalogue records the
verified upstream behavior, `conformance/catalogue/01-cbor-serialisation.md:139-140`:

> - (c) indefinite array — `9f 01 02 ff` decodes; `9f 01 01 ff` **must fail**
> - (d) `tag 258` + indefinite array — `d9 0102 9f 01 02 ff` decodes; …

and the tolerated path carries its own rationale (`DijkstraTx.java:435-437`: "An indefinite cert
array is not a real wire shape (sets are definite), but tolerate it by reading to its break").
Applying the review's remediation (`throw` on `count < 0`) would make bean STRICTER than the
node — the false-reject divergence class that has wedged the follower before (see the project's
decode-leniency doctrine and the on-chain `[coin,{}]` precedent). No change should be made
without a differential test against the pinned ledger decoder.

### DEF-06 — crash claim refuted; decode gap confirmed

The missing length/arity checks are real, but the claimed consequence — "unhandled
IllegalArgumentException … halting epoch-transition ratification" — is false at HEAD. Both
boundary consumers wrap the enactment in `catch (RuntimeException)`:
`GovernanceEnactor.java:173-180` ("Never stall the follow loop on an enactment failure") and
`RatifyMonitor.java:223-228` / `enactedIdsForEpoch`. The bad-voter vote degrades that boundary's
enactment (itself a divergence hazard worth fixing) — it does not wedge or crash the node. Add
the 28-byte/32-byte/arity checks at decode (cheap, matches upstream deserialization) and a
boundary regression; grade MEDIUM.

### DEF-01 — "unrecoverable halt" overstated (see §3)

Real residue, wrong grade, and the review is silent on the alarm stack, the two landed fixes,
and the repo's own CRITICAL→HIGH regrade published before the review's date.

### DEF-05 — right conclusion, wrong mechanism, wrong fix

Upstream does not "deserialize the curve points immediately" with 48/96-byte and subgroup
checks — it refuses to flat-decode BLS constants at all
(`PlutusCore/Crypto/BLS12_381/G1.hs:75-79`, quoted in bean's own
`Regression_ar2_07_bls_tagged_constants_and_scalar_bound` javadoc: "Upstream additionally
refuses to flat-decode a group element at all … the only source of one is
`bls12_381_G*_uncompress`"). The review's remediation (`validateG1/validateG2` then accept)
would still diverge on a never-used constant: upstream fails the whole script at decode; bean
would evaluate it successfully. Correct fix: reject `G1`/`G2`/`MLRESULT` constants in
`UplcFlatDecoder.decodeConstValue`, mirroring upstream's decode-time refusal.

### DEF-09 — leak real in code, "remote heap exhaustion" overstated

`GovState` grows only from ADOPTED blocks. Honest producers reject votes on nonexistent actions
(`GovActionsDoNotExist`), so the garbage votes never reach the canonical chain; the attacker
needs block production or a bean producer poisoning itself into orphaned blocks. The
rule-enforcement gap is a documented deferral (`DeferredRules.java:58-62`). Fix with HE-B2/B3;
meanwhile pruning never-tabled vote ids at each boundary is a two-line hygiene bound.

### DEF-10 / DEF-11 — theoretical corners graded above their reachability

DEF-10: a `kesPeriod ≥ 2^63` is REJECTED by the current code (both signed comparisons come out
false → `withinWindow` returns false); the `addExact` fail-open needs a real block KES period
near `Long.MAX_VALUE`, which no wall-clock slot produces. DEF-11: `ipow`'s callers pass small
leader-election exponents through `longValueExact`; `Long.MIN_VALUE` is unreachable and
legitimate recursion depth is ≤ ~126 frames. Both are one-line hardenings (unsigned compare;
`n == Long.MIN_VALUE` guard / iterative loop) — LOW, not MEDIUM.

### BG-02 / BG-03 — true failures, imprecise framing

`conformance-check` fails only INSIDE the nix shell; outside it passes fully ("MANIFEST.json up
to date (1249 findings) / checked 334 vectors / all vectors well-formed"). The content is
healthy; the devShell is missing one package. And `.tech-debt-baseline` was not "never checked
in" — it was maintained through sweep #75 and dropped by the retained-source split
(`ee45c36b1`); the gate is also deliberately advisory (Makefile comment: "a process cadence
reminder, not a publication-boundary check").

---

## 5. What the review missed

1. **Its own findings' prior art.** Nothing in DEF-01..DEF-10/DEF-13 is new to this repository:
   the eighth-pass review (committed 2026-09-01), the 2026-09-08 independent pass, and the
   2026-09-09 closeout contain the same defects with a remediation register, two landed fixes,
   and a severity regrade. A review targeting HEAD should have read `lode/reports/`.
2. **More sites of the DEF-02 class.** The same unchecked narrowing sits on other
   adversarial-input discriminants the review did not cite: `DelegationCerts.java:125,177` and
   `StakeDelegationCerts.java:448` (certificate tag switch — a tag of `2^32+k` aliases to `k`
   and decodes as a DIFFERENT certificate than upstream rejects), `ConwayBlockBody.java:388,392`
   (a second, duplicated copy of the invalid-set decode — also a DRY miss), and
   `SnapshotGovStateLoader.java:310`. The internal S-7 covers the snapshot-side ones; the cert
   tag switch on the live tx path deserves the same Word-bound treatment as W-1.
3. **The silent-skip flip side of the DEF-06 guards.** The broad `catch (RuntimeException)` in
   `GovernanceEnactor`/`RatifyMonitor` that prevents the crash also converts ANY enactment bug
   into a silently skipped boundary with only a WARNING log — an unmonitored divergence class.
   A counter/gauge (mirroring the adopt-stuck gauge) would make a skipped enactment observable.
4. **DEF-03's fix is half-built.** The exhaustive `PaymentAddress` decode
   (`Addresses.decodePaymentAddress`, with `Malformed` + reasons) and the spend-side rejection
   already exist; the missing piece is creation-side wiring outside the bootstrap-witness gate.
   The review prescribes building what largely exists.
5. **BG-04's remediation is subtly wrong.** `git archive HEAD` scans committed blobs; the
   current loop scans the working-tree contents of tracked files. A
   `tar -cf - --files-from … | tar -x` pipeline keeps the semantics and kills the fork storm.

---

## 6. What is actually worth fixing first

1. **BG-01 — refresh `.gitleaksignore`** after reviewing each finding (all are test-vector hex),
   prune the stale 524 entry, re-run `make policy-check` green. Minutes of work; the repo's
   primary boundary gate has been red since ~2026-09-03. Add `pkgs.python3` to `flake.nix` in
   the same pass (BG-02) so `nix develop -c make conformance-check` matches the non-nix result.
2. **DEF-02 (W-1) — Word32-bound the redeemer/invalid indices** (4 sites + the §5 cert-tag
   sites), with `0x1_0000_0000` red/green regressions. Small, mechanical, closes a genuine
   accept-invalid + redeemer-substitution surface on the mempool path.
3. **DEF-01 (R-M1b/c) — price `CANNOT_FETCH` and fall through to the next candidate.** The
   highest-value consensus fix; the design intent is already written in the closeout register.
4. **DEF-03 (W-2) — reject `Malformed` addresses at output creation** (admission + block
   validation), independent of the bootstrap-witness flag; snapshot-seeded historical UTxO stays
   lenient.
5. **DEF-05 (CB-1) — refuse flat-decoded BLS constants** (upstream-faithful), not point
   validation.
6. **DEF-06/DEF-08 governance decode hardening in one pass** — voter arity + 28-byte hash,
   32-byte action txId, duplicate-key rejection in `decodeTreasuryWithdrawals` (upstream rejects
   duplicates from decoder v9 per the catalogue), plus an enactment-skip gauge (§5.3).
7. **DEF-07 (W-8) — implement the treasury-cover RATIFY premise** + defensive apply-time guard.
8. **DEF-04 (HE-C3) — close the script_data_hash deferral** per its existing plan, mempool-first.
9. **DEF-13/DEF-14/DEF-15 —** performance/robustness items: per the project's own rules,
   instrument first (equalsData depth/size histograms; SDU read timings; mempool monitor hold
   times) before restructuring. DEF-14's fix (thread one deadline through header+payload) is
   small enough to take with the measurement.
10. **BG-03/BG-05 —** decide the baseline (re-commit a post-split `.tech-debt-baseline` after the
    next sweep) and add a clean-husks helper for the 17 orphaned directories.

Not worth doing: DEF-12's strictness change (would create a divergence); DEF-16 (deliberate,
diagnostic-only entry point); DEF-10/DEF-11 beyond their one-line guards.

---

*Verification commands run at HEAD `95dec81a4`: `nix develop -c make policy-check` (exit 2, full
finding list captured), `nix develop -c make tech-debt-check` (exit 2, "6104 commits due"),
`nix develop -c make conformance-check` (exit 1, "tool 'python3' not found"),
`make conformance-check` (exit 0, index fresh). No code was modified. All cited internal reports
are committed at this HEAD under `lode/reports/`.*

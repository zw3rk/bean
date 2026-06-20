# Bugs, Bloopers, and Reality Checks

*Evidence pack for "Zero to One in Two Weeks: Adventures in /goal-Oriented Development"*

> Every story below is backed by a real commit, a regression test, a postmortem,
> or a memory note. No bug is dramatized beyond what the evidence says.

---

## The thesis: the best bugs were invisible to the tests that passed

The recurring theme of this project — and the most useful thing to say on stage —
is this:

**The bugs that mattered were the ones the green test suite could not see. They
only showed up against brutal external reality: the live network, a real on-chain
script, or a stock-node oracle.**

The pattern repeats with almost comic regularity:

- **999/999 UPLC conformance — and still decoded the wrong builtin.** The
  conformance corpus addresses builtins *by name*; real on-chain scripts carry
  *numeric flat tags*. A whole class of bugs lived in the gap between the two.
  (Stories 4 and 3.)
- **"Validating relay — done." It validated the mempool, not the chain.** The
  validators existed, were unit-tested, and were simply never wired into the
  follow loop. A grep, not a test, found it. (Story 9.)
- **Catch-up replay was clean; a live producer diverged 82% of the time.** The
  diagnostic that "confirmed G1 clean" fed η from a correct seed in-order with no
  duplicates — exactly the case that *couldn't* reproduce the bug. (Story 2.)
- **A no-aux wallet send reconciled perfectly — because two different 1-byte
  encodings happened to coincide.** The bug only bit transactions *with*
  auxiliary data. (Story 7.)
- **An empty-asset map is "malformed" per the CDDL — and sitting on-chain.**
  Matching the spec instead of the real ledger's leniency wedged the follower.
  (Story 5.)

If there is one slide to keep, it is: *green tests prove you match your own
assumptions. Only reality proves you match the world.*

---

## The Stories

### 1. The orphaned first block — "a node that could forge a block the network would accept, and then didn't tell anyone"

- **Symptom:** On 2026-06-16, BEAN1 forged a *valid* Conway block at slot
  114954827 — the M3.5 gate had already proven a stock cardano-node adopts bean's
  blocks byte-for-byte. The block was added to bean's own ChainDb. Then nothing.
  The canonical chain's block 4387560 belonged to a different pool, and Koios
  never saw bean's hash. First diagnosed as a "lost height battle."
- **Where:** `lode/plan/n2n-multipeer-diffusion.md` §1; `lode/decisions/0017-unified-n2n-diffusion-layer.md`.
- **Root cause:** It was worse than a lost height battle — *the block never
  reached the network at all.* N2N block propagation is **pull-based**: a peer
  only learns your block by running *its* ChainSync against *your*
  ChainSyncServer. `FullNodeMain` → `NodeFollower` ran **only initiator roles**
  (follow + push mempool) and **no responders** on its connection. bean had a
  ChainSyncServer/BlockFetchServer (in `RelayServer`) and a follow client (in
  `NodeFollower`), but each was only *half* of a duplex connection — and never the
  same connection. There was simply no socket on which any peer could ask bean for
  its chain.
- **Fix:** ADR-0017 — converge the three half-implementations (`NodeFollower`,
  `MultiPeerFollower`, `RelayServer`) onto one per-connection duplex bundle,
  `N2nDuplex`, that serves the chain back over the *same* outbound connection bean
  already dials (diffusion behind NAT, no inbound listener needed). Mempool
  diffusion got the same treatment earlier (`b52bd8f0`, "follow as a full-duplex
  peer so the network pulls our mempool"); a regression pins it
  (`d5a07418` / `Regression_outbound_diffusion_advertises_responder`).
- **Why it's funny / the lesson:** We spent enormous effort proving a stock node
  *would* adopt our blocks, and then shipped a node with no mouth. The hardest
  part of block production turned out not to be the cryptography — it was
  remembering to answer the phone.
- **Slide version:** "We built a node that could forge a block the whole network
  would accept — and then didn't tell anyone."
- **Evidence:** slot 114954827, block 4387560; `lode/decisions/0017-unified-n2n-diffusion-layer.md`;
  `lode/plan/n2n-multipeer-diffusion.md` §1; commits `b52bd8f0`, `d5a07418`, `9fd3df77`.

---

### 2. The nonce double-fold — invisible to every replay test, fatal to a live producer

- **Symptom:** A producer bootstrapped from a Preview snapshot at epoch 1329,
  caught up to epoch 1330 perfectly clean (0 header divergences), crossed the
  1330→1331 epoch boundary **live**, and then **~82% of epoch-1331 headers**
  (217 of ~265) failed Praos VRF verification — headers the rest of the network
  accepted. Result: **0 forges across ~13 hours and 8 staked pools**, because a
  node with a wrong epoch nonce can't even confirm its own leadership.
- **Where:** `node-app/.../node/HeaderMonitor.java`; memory
  `g1-eta-wrong-live-boundary.md`; regression
  `Regression_nonce_duplicate_block_double_fold`.
- **Root cause:** *Not* the Praos nonce math — every component matched
  ouroboros-consensus. The bug was a missing **idempotency guard** in
  `HeaderMonitor.check()`. The follow loop re-delivers some blocks (catch-up→live
  overlap, batch re-fetch, a roll-forward over already-seen blocks), and re-folding
  a duplicate **double-counts its VRF contribution** into the evolving candidate
  nonce. Exactly three duplicates (slots 114957347 / 114960545 / 114962626) fell
  inside epoch 1330's candidate-tracking window, so η(1331) = candidate ⭒
  lastEpochBlock came out wrong — and a wrong η fails *every* header's VRF. Epoch
  1330 stayed clean only because its η came straight from the snapshot's *frozen*
  candidate, not from bean's own accumulation. The `LedgerStateTracker` already had
  this exact guard; the nonce monitor didn't.
- **Fix:** a `lastFoldedSlot` guard mirroring `LedgerStateTracker` (master
  `d2ddc509`, "idempotency guard in HeaderMonitor nonce evolution (G1)"), plus
  `Regression_nonce_duplicate_block_double_fold` (folds across a 0→1 boundary with
  a deliberately duplicated block; red→green) and a HeaderMonitor idempotency test.
  After redeploy: epoch 1331 went from 82% divergence to **0**.
- **Why it's funny / the lesson:** We had *proven G1 clean* — across 5 Preview
  boundaries — in a report. But that validation used catch-up replay plus a seeded
  nonce diagnostic, which feeds η from a correct seed, in order, with no
  duplicates: the one shape of input that structurally *cannot* trigger the bug.
  You can't test your way to confidence in a path your test harness can't even
  produce.
- **Slide version:** "Our nonce passed every replay test. Then a real producer
  crossed an epoch boundary and got it wrong 82% of the time — because the live
  network delivers the same block twice and we counted it twice."
- **Evidence:** master `d2ddc509`; `Regression_nonce_duplicate_block_double_fold`;
  memory `g1-eta-wrong-live-boundary.md`; contradicts (and corrects)
  `lode/reports/2026-06-16-oracle-match-validation.md`.

---

### 3. The de Bruijn off-by-one — and the commit that deliberately introduced it

- **Symptom:** Real flat-decoded on-chain scripts mis-evaluated *every* bound
  variable. Invisible to the entire textual UPLC conformance corpus.
- **Where:** `plutus-uplc/.../CekMachine` + `UplcFlatDecoder` + `UplcParser.toDeBruijn`;
  regression `Regression_flat_debruijn_one_based_eval`.
- **Root cause:** UPLC de Bruijn indices are **1-based** on the Cardano flat wire
  (innermost binder = 1, index 0 = a free variable — the PluC reference even
  rejects index 0). The flat decoder kept the 1-based wire index, but the CEK
  environment was switched to look variables up **0-based** — an off-by-one on
  every variable resolution. The textual conformance corpus uses *named* variables,
  so it never exercised the index path at all.
- **Fix:** make 1-based the convention end-to-end (`72423490`, "complete builtins
  + 1-based de Bruijn -> 100% UPLC conformance"); regression
  `Regression_flat_debruijn_one_based_eval` flat-encodes `[(lam x x) 42]` and an
  outer-binder case, decodes, and asserts the bound value resolves.
- **Why it's funny / the lesson:** The git history is the punchline. Commit
  `56fd2b6b` is literally titled *"cek: switch to 0-based de Bruijn indexing (PluC
  convention)"* — a confident, deliberate change to the wrong convention. The
  named-variable corpus stayed green the entire time. It took feeding bean a real
  binary script to discover we'd been resolving the wrong variable on every lookup.
- **Slide version:** "We confidently committed 'switch to 0-based de Bruijn
  indexing' — and conformance stayed 100%, because the test corpus uses names, not
  indices."
- **Evidence:** commits `56fd2b6b` (introduced) → `72423490` (fixed);
  `Regression_flat_debruijn_one_based_eval`; CLAUDE.md "de Bruijn convention".

---

### 4. Invented builtin flat tags — 999/999 conformance, wrong builtin on real scripts

- **Symptom:** Real on-chain validators decoded the **wrong builtin** and
  mis-evaluated — surfacing downstream as cryptic `Cannot apply value of type: Con`
  errors. UPLC conformance was a perfect 999/999 the whole time.
- **Where:** `plutus-uplc/.../UplcAst.BuiltinFunction`; memory
  `bean-data-cbor-gaps.md`; `lode/research/plutus/builtin-flat-tags.md`; regression
  `Regression_builtin_flat_tags`.
- **Root cause:** bean's builtin tag enum had drifted into an **invented numbering
  scheme** that diverged from the canonical Plutus `DefaultFun` `Flat` instance
  from **tag 16 onward**: tag 16 decoded as `sha2_256` instead of
  `lessThanByteString`; tag 48 as `serialiseData` instead of `mkPairData`; the
  secp/BLS region was shifted; phantom `*_AGGREGATE` entries squatted on tags
  73–77; a duplicate `lessThanByteString` at 91–92 pushed multi-scalar-mul to
  97/98. The conformance corpus addresses builtins **by name**, so `byIndex(tag)`
  — the flat decoder's only consumer — was *never exercised against a real tag*.
- **Fix:** renumber to the canonical `DefaultFun` map (`0ef39e90`, "fix builtin
  flat tags to canonical DefaultFun encoding"); park the non-canonical helpers on
  sentinel tags ≥ 200. `Regression_builtin_flat_tags` hard-codes the canonical
  0..100 tag table transcribed from upstream `IntersectMBO/plutus` and asserts
  every tag resolves correctly, round-trips, is unique, and that the exact
  historical mis-tags can never reappear.
- **Why it's funny / the lesson:** A 999-case, 100%-green conformance suite gave
  total false confidence in the one subsystem it structurally could not reach. The
  fix's regression test is essentially "please, for the love of all that is holy,
  use the real numbers." Differential-*decoding* real scripts (compare the decoded
  term, not just the eval result) is what finally caught it.
- **Slide version:** "100% UPLC conformance, and we still ran the wrong builtin on
  real scripts — the corpus uses names, the chain uses numbers, and our numbers
  were made up."
- **Evidence:** commit `0ef39e90`; `Regression_builtin_flat_tags`; memory
  `bean-data-cbor-gaps.md`; `lode/research/plutus/builtin-flat-tags.md`.

---

### 5. The empty multiasset — when the spec says "malformed" but the chain says "fine"

- **Symptom:** The block follower **wedged**: it crash-looped on one specific
  Preview block (slot 114551628, block 4371921), frozen behind the tip. It also
  manifested confusingly as apparent coin-control / tx rejections downstream of the
  frozen ledger.
- **Where:** `ledger-conway/.../ConwayTx.decodeValue`; memory
  `conway-decode-leniency.md`; regressions
  `Regression_preview_114551628_empty_multiasset_value` /
  `Regression_empty_multiasset_output_value`.
- **Root cause:** A Conway output value can be encoded in the `[coin, multiasset]`
  form with an **empty** asset map — `[coin, {}]` — which is just ada, and it *is*
  on-chain on Preview. bean's decoder threw "output value with an empty multiasset
  is malformed" (faithfully following the strict CDDL). The Haskell ledger is
  **lenient** on decode: a value that's "non-canonical" was still accepted at
  submission and is therefore on-chain, and rejecting it on decode wedges every
  follower.
- **Fix:** decode an empty multiasset as `Transaction.Value.ada(coin)`
  (`bb462b99`, "decode an empty-multiasset output value as ada (unwedge
  follower)"), preceded by the failing test (`1c56ff72`). An empty *inner* asset
  map (a policy with zero assets) is still correctly rejected — Conway requires ≥1
  asset per policy.
- **Why it's funny / the lesson:** The instinct on a "malformed/corrupt block"
  crash is *"the chain is wrong."* It never is — the chain accepted it at
  submission, so it's canon by definition. The rule of thumb that came out of this:
  when the follower crashes on a block, decode the dumped bytes and *loosen* your
  decoder to match the Haskell ledger's leniency, don't assume the network is
  broken. (Bonus: the exact same fix had to be re-applied on a diverged branch,
  `436355c`, which had branched before the fix landed.)
- **Slide version:** "The CDDL said that block was malformed. The block was on the
  chain. The CDDL does not get a vote."
- **Evidence:** Preview slot 114551628 / block 4371921; commits `1c56ff72` (red) →
  `bb462b99` (green); regression
  `Regression_preview_114551628_empty_multiasset_value`; memory
  `conway-decode-leniency.md`.

---

### 6. The σ ≤ 0 vs f ≥ 1 ordering — "the VRF puzzle was actually leadership"

- **Symptom:** A header validation failure that *looked exactly like* a VRF
  decode/proof-size bug. A long debugging stretch was spent chasing the
  cryptography.
- **Where:** `ledger-conway/.../LeaderElection.isLeader`; memory
  `leader-election-sigma-zero-ordering.md`.
- **Root cause:** Not the VRF. With the full proof and input hex compared
  byte-for-byte between the direct check and the decoded path, the VRF verified
  perfectly identically. The real bug: `isLeader` checked the `f >= 1 → true`
  shortcut **before** the `sigma <= 0 → false` guard. Leader probability is
  `p = 1 − (1−f)^σ`, which at σ = 0 is 0 for *any* f (including f = 1) — a
  zero-stake pool must never lead. The guards were in the wrong order.
- **Fix:** reorder so `σ ≤ 0` is checked first (`153a650c`, "ledger: zero-stake
  pool never leads, even at f=1"); regression assertion (σ=0, f=1) added to
  `LeaderElectionTest`.
- **Why it's funny / the lesson:** Hours lost staring at native crypto because a
  stale DEBUG line ("vrf present=false") from *before* an earlier proof-size fix
  was still on screen, pointing the finger at the VRF. The actual bug was three
  lines of boolean ordering. The takeaway baked into the memory note: when a
  decoded-vs-direct crypto check diverges, compare the *full bytes of every
  argument* before blaming the native call — if the args are identical, your bug is
  downstream.
- **Slide version:** "The VRF puzzle wasn't the VRF. It was an `if` in the wrong
  order — and a stale debug line that kept us looking at the wrong file."
- **Evidence:** commit `153a650c`; `LeaderElectionTest`; memory
  `leader-election-sigma-zero-ordering.md`.

---

### 7. The min-fee off-by-one — a bug that hid behind a coincidence

- **Symptom:** bean computed a min-fee of 175533 lovelace for a transaction the
  network accepted at 175489 — exactly **1 byte too large** (Preview minFeeA = 44,
  so +1 byte = +44 lovelace). In enforce mode that is a **false-reject**: a
  self-inflicted chain split. Crucially, the no-aux wallet send had reconciled
  *perfectly*, so the bug hid for a while.
- **Where:** `ledger-conway/.../ConwayBlockBody.BlockTransaction.size()`; memory
  `wallet-send-pipeline-and-fee-size.md`; regression
  `Regression_min_fee_size_excludes_is_valid`.
- **Root cause:** bean sized the transaction for the fee as
  `[body, wits, is_valid (, aux)]`. The Cardano ledger sizes it via
  `toCBORForSizeComputation` (Alonzo `Tx.hs`): a **fixed 3-element**
  `[body, wits, aux/null]` that **excludes `is_valid`** and **always** carries the
  auxiliary slot (CBOR `null` when absent). For a tx *without* aux the two forms
  coincide — the `is_valid` byte and the `null` byte are each exactly 1 byte — so
  the no-aux send reconciled and the bug was invisible. For an **aux-bearing** tx,
  bean's stray `is_valid` byte made it 1 byte too large.
- **Fix:** size as the 3-element `toCBORForSizeComputation` form (`5ea9c935` /
  `77e4fc7b`, "size tx for min-fee as [body,wits,aux/null], drop is_valid");
  regression `Regression_min_fee_size_excludes_is_valid` builds an aux-bearing tx
  and asserts the size excludes the `is_valid` byte. Surfaced by the real-Preview
  replay baseline (`ca3fd0bf`).
- **Why it's funny / the lesson:** Two completely different encodings produced the
  identical byte count for the common case, so the wrong implementation passed
  every test that happened to use a transaction without metadata. The bug was a
  single CBOR field in the wrong size formula — and it was masked by an arithmetic
  coincidence (1 == 1) rather than by being correct.
- **Slide version:** "Our fee math was wrong by one byte — and it passed every
  test, because the wrong byte and the right byte both happen to be one byte."
- **Evidence:** 175533 vs 175489; commits `5ea9c935` / `77e4fc7b`, baseline
  `ca3fd0bf`; regression `Regression_min_fee_size_excludes_is_valid`; memory
  `wallet-send-pipeline-and-fee-size.md`.

---

### 8. The rewards σ-drift — a bug that only fires several epochs after bootstrap

- **Symptom:** Sporadic (~0.9%) leader-election header divergences — a "σ too low"
  miss — appearing a *few epochs after* bootstrapping from an older snapshot. The
  reviewer flagged it as the last producer-spine gap; the user's verdict was simply
  "this shouldn't be drifting."
- **Where:** `node-app/.../FullNodeMain.buildLedgerStateTracker` +
  `ledger-conway/.../LedgerState`; memory `g1c-rewards-nesbcur-seed-fix.md`;
  regression `Regression_nesbcur_seed_block_count_drift` + `BlockCountSeedDriftIT`.
- **Root cause:** The snapshot bootstrap seeded `nesBprev` (the previous epoch's
  per-pool block counts) but there was **no `seedBlocksThisEpoch`** — `nesBcur`
  (the current epoch's blocks so far) was silently discarded. A Mithril snapshot
  sits near the *end* of its epoch, so `nesBcur` already holds almost the whole
  epoch's blocks. At the first boundary the rotation `nesBprev ← nesBcur` carried
  an **empty** count; the reward calculation two epochs later read ~0 blocks for
  every pool and under-credited rewards proportionally. Rewards are a per-pool,
  non-uniform addition to active stake, so they nudge the σ *ratio* low for exactly
  the pools that earned the most — producing the sporadic near-threshold leadership
  miss several epochs out. A *recent* snapshot hid it entirely.
- **Fix:** add `LedgerState.seedBlocksThisEpoch(Map)` and wire
  `FullNodeMain` to seed it (`9aecf893`). Proof in hard numbers
  (`BlockCountSeedDriftIT`, two consecutive snapshots): without the seed, bean's
  post-boundary `nesBprev` collapses to **0**; with it, 3336 → 3362, matching the
  oracle.
- **Why it's funny / the lesson:** A reward-accounting bug with a *multi-epoch
  fuse* — it lies dormant through bootstrap and the first epoch, then detonates as
  a tiny, intermittent, near-impossible-to-correlate leadership miss days later.
  And it was hidden by the most natural thing to test with: a fresh, recent
  snapshot. Distinct from the nonce double-fold (story 2): a wrong η fails *every*
  VRF check; a wrong σ flips only the small near-threshold fraction.
- **Slide version:** "We discarded the current epoch's block counts at bootstrap.
  Nothing broke for two epochs. Then leadership started quietly drifting — and only
  if you bootstrapped from an old snapshot."
- **Evidence:** commit `9aecf893`; `BlockCountSeedDriftIT`,
  `Regression_nesbcur_seed_block_count_drift`; memory
  `g1c-rewards-nesbcur-seed-fix.md`.

---

### 9. "Validating relay — done." It validated the mempool, not the chain.

- **Symptom:** CLAUDE.md confidently marked M2 ("validating relay") and M3.5 as
  **done**. A security audit found `make node` performed **no header or block
  validation** on the live follow path at all.
- **Where:** `node-app/.../FullNodeMain` → `NodeFollower.follow`; memory
  `security-audit-2026-06-12.md`; `lode/audit-2026-06-12-security.md`.
- **Root cause:** The validation code existed and was tested — it was just **never
  wired into the production follow loop.** `consensus/HeaderValidator` had *no
  production caller* (only IT/unit tests), so followed blocks got no Praos
  VRF/KES/opcert/leader checks (CONS-1). `LedgerValidator` was wired only into the
  `Mempool`; block adoption (`SnapshotUtxo.applyBlock`, `LedgerDbBlockSink`)
  applied UTxO diffs raw, gated only on the tx's own `is_valid` flag (CONS-2). And
  `fetchValidatedBlock` checked the header hash but not the body hash against
  `header.bodyHash()` (CONS-3). Net result: a malicious upstream relay could feed a
  fabricated chain. The gap was found by **grep + reading source**, not by a test.
- **Fix:** a 14-commit remediation branch wired body-hash checks, mempool
  hardening, and block validation in **monitor mode** (log, don't halt) — with a
  hard-won sequencing insight: naively flipping strict validation on with
  frozen/incomplete chain state turns accept-divergences into *reject*-divergences
  that **halt the node on a valid mainnet block** — worse than the original gap.
  Full Praos header *enforcement* was deliberately staged behind a live-oracle soak
  (the G1/G3 gates).
- **Why it's funny / the lesson:** The single most important property of a
  "validating relay" — that it validates — was an unwired dependency injection. A
  green test suite told us the validators worked; nobody had a test asserting they
  were *called*. "Done" is a claim about behavior, not about the existence of code.
- **Slide version:** "Our 'validating relay' validated the mempool and trusted the
  entire chain. The validators existed, passed their tests, and were never called."
- **Evidence:** memory `security-audit-2026-06-12.md`;
  `lode/audit-2026-06-12-security.md`; CONS-1/2/3; branch
  `security/audit-2026-06-12-fixes`.

---

## Honourable mentions (one-liners, all evidence-backed)

- **The duplex deadlock cousin.** A tx submitted over N2C sat in the mempool
  forever because bean handshook as `InitiatorOnly` — so the public relay treated
  it as a sync-only leaf and *never started its tx-submission consumer*, verified
  by a `[txsub]` trace showing **zero** `RequestTxIds`. Same root family as the
  orphaned block: bean was only ever half of a duplex connection. (memory
  `n2n-diffusion-needs-duplex.md`; commits `b52bd8f0`, `2d7dd1e`.)
- **Three bugs you only find from genesis.** Running a from-genesis sync on a
  fresh network (magic 164) surfaced three latent bugs at once — SlotTime, the
  protocol-version enactor, and a snapshot query state — none of which the
  snapshot-bootstrap path ever exercised. (commit `67f54c02`, "from-genesis
  hardening — three bugs found running magic-164 live".)
- **The `is_valid` trust fall.** bean trusted the transaction's own `is_valid`
  flag and only checked collateral when `is_valid=false`, never re-running phase-2
  itself on admit/forge — a malicious peer could lie. (TX-1/TX-2,
  `security-audit-2026-06-12.md`.)
- **The CBOR depth cap that rejected valid scripts.** bean capped CBOR nesting at
  1024 on the block-decode path, but Conway's native-script decoder has *no* depth
  limit — so a >1024-deep native script the node accepts would **wedge every bean
  follower.** Fixed by making the decoder iterative (work-stack), not Java
  recursion. (TX/CBOR-DEPTH, `second-audit-2026-06-13-findings.md`;
  `Regression_chainsync_*` family + iterative `CborReader.skipValue`.)
- **The duplicate-input set that wasn't a set.** Conway decodes input sets with
  `decodeSetEnforceNoDuplicates`; bean collected into an ArrayList with no dup
  check, so it would **admit** a duplicate-input tx the node rejects at
  deserialization. (TX-14, `second-audit-2026-06-13-findings.md`.)
- **Resume-from-the-wrong-point.** A non-wiped restart resumed the follow from the
  chain-store tip instead of the (authoritative, earlier) UTxO overlay point,
  silently *gapping* `query utxo` — funds appeared "missing" though none were lost.
  Fixed to resume from the *earlier* of the two. (memory
  `node-resume-overlay-invariant.md`; `Regression_node_resume_overlay_gap`.)

---

## How to use this section in the talk

Open with the **thesis** (green tests vs. brutal reality). Then pick the strongest
3–4 narrative arcs:

1. **The orphaned block** (story 1) — the best opener: visual, relatable, and a
   perfect "we did the hard thing and forgot the obvious thing."
2. **The nonce double-fold** (story 2) — the deepest "the test that confirmed it
   couldn't reproduce it" story; pairs with the report it contradicts.
3. **The de Bruijn off-by-one** (story 3) — the commit message *"switch to 0-based
   de Bruijn"* is a self-contained punchline, and "999/999 the whole time" lands
   the thesis hard.
4. **The min-fee coincidence** (story 7) — the tidiest "passed because 1 == 1"
   story, easy to explain to a mixed audience.

Close with **story 9** ("done" ≠ called) as the sobering note: in fast,
goal-oriented development, the dangerous bug isn't broken code — it's *correct code
that was never wired in*, hiding behind a milestone marked done.

---
type: Report
title: "Opus 5 audit of the consensus and release-readiness review"
date: 2026-08-03
reviewer: "Claude Opus 5 (claude-opus-5) via Claude CLI"
reviewed_artifact: "lode/reports/2026-08-03-consensus-readiness-review.md"
reviewed_report_commit: 3505e5c20
review_worktree_commit: fe73329e6e80c02c42e0e3147ea37bdaaf44b255
---

I verified the report's claims against the tree file-by-file. Here is the review.

---

# Independent audit — `lode/reports/2026-08-03-consensus-readiness-review.md`

## Model / request note

- **Model:** Claude Opus 5 (`claude-opus-5`), acting as an independent senior consensus/release engineer.
- **Request:** audit the *report*, not the underlying patch; do not edit any file. **No file was modified.**
- **What I did:** read `CLAUDE.md`, the report, and every source/test site it cites, plus the surrounding wiring (callers, javadoc, `config/architecture/*`, git history where a claim was historical).
- **What I did not do:** I executed no build, test, or gate command. One attempt (`make policy-check`) was **denied by this session's permission mode**. Every conclusion below is from source inspection, and I flag where that limits me.
- **Commit skew:** the report pins `source_commit: 872fb72fe4c6…`; the worktree is at `fe73329e6` (5 commits later, `872fb72fe` is an ancestor). Only `FullNodeMain.java`, `ProducerWiring.java`, `LedgerState.java`, `LeaderElection.java`, `LedgerStateTracker.java`, `PeerHeaderValidator.java`, `SigmaFoldCensus.java`, `MultiEraStakingReplay.java` + tests changed in between. `FullNodeMain` gained +23 lines above line 3340, which explains (and exonerates) the SF-01 line reference.

## Overall verdict

**Technically strong, editorially mis-framed. Revise and resubmit; do not file as the release record in its present form.**

Arithmetic is exact: sections A–H contain 6/12/11/6/4/4/5/3 = **51** findings, and 22 P1 + 27 P2 + 2 P3 reconciles per-area and in total with the distribution table (report:67–77). I checked **all 51** cited evidence sites. Roughly forty land precisely on the operative statement, and I could confirm the described mechanism in every case — including several I expected to break under scrutiny (LG-07, LG-12, DG-01, DG-02, SF-09, ND-02, ST-06). This is a much better-evidenced document than most reviews of this size.

The failure is in *calibration and framing*, and it is load-bearing for a release decision: at least five P1s are graded as node-consensus defects but sit on code the node never calls; one P1's stated mechanism is contradicted by the code it cites; one P2's proposed regression test cannot fail against the current implementation; and the headline decision ("reject the patch") names an artifact the report never identifies.

## Strongest aspects

1. **LG-07 (proposal order) is the best finding in the document and is fully provable locally.** `GovState` keeps proposals in `LinkedHashMap` throughout (`GovState.java:89-93, 105-113, 170-173`), so live order *is* chain order; the encoder sorts by ID (`GovStateCheckpointCodec.java:144-150`) and the decoder rebuilds into `HashMap` (`:399`) before `GovState.restore` copies it into a `LinkedHashMap`. Order in ≠ order out. No upstream oracle needed.
2. **DG-01/DG-02 are exactly right and trivially demonstrable.** `RealDbSoakRunner.java:397-401` synthesises `sigmaMatch=true, governanceMatch=true` on an empty write; `LedgerCheckpointSoakEngine.java:498` initialises `tipShadowMatch = true` and the loop at `:499-511` is a no-op with zero shadows, so `clean()` (`:225-227`) returns true for a run that proved nothing — and `Config` explicitly permits `shadowMax = 0` (`:132-134`).
3. **RG-02 is correct at a deeper level than the report argues.** `rootProject.name = "cardano-bean"` ⇒ `OwnerDependencies.kt:48-54` returns *project* dependencies, so `cut-cold-check`'s `clean check` never emits an `com.zw3rk.bean` module selector; `verifyCutRepository()` is lazily invoked *only* when such a selector is observed (`gradle/zw3rk-cut-repository.settings.gradle.kts:14, 235-257`). The verification machinery is real and simply never runs.
4. **ND-02 is understated in the report's favour:** the `shedding` parameter at `N2nDuplex.java:90` is not merely unapplied — it is **never referenced in the method body at all**. The report also correctly notes production wiring masks it via `MempoolTxProvider(mempool, shedding)`.
5. **Honest disclosure of method** (report:53-63): it says plainly that gate commands were not rerun and that upstream semantics were taken from the reviewed material. That disclosure is what makes the rest auditable.

## Blocking corrections to the report (ranked)

### B1 — The release decision names an artifact that does not exist. (report:13, 87-99)

"**Decision: reject the patch in its current form**" is unactionable. Front matter pins a commit on `master`; §Scope (report:52-54) says the analysis is "against the current worktree at branch `master`" — an already-merged tree. There is no base..head range, no diff, no file list, no statement of which findings are *introduced* versus *pre-existing*. Every site I checked is long-settled code on `master` (e.g. `VolatileFragmentStore`, `Mempool`, `MultiPeerFollower`), and the report itself is committed to the tree it reviews (`3505e5c20`). Rewrite the decision as what it actually supports: *do not cut, publish, or distribute from this tree; these named gates must change first.* Add a "new vs pre-existing" column — that is the first question any release decision asks, and the report cannot currently answer it.

### B2 — Five P1s are graded as node-consensus defects on code the node never calls. (LG-01, LG-02, LG-03, LG-04, LG-06)

`LedgerAccountingGovernanceState` and `LedgerAccountingProvider` have **zero references from `node-app/src/main`**; they are a published accounting API consumed by the external `bean-index`/kalxas project (`config/architecture/bean-supported-api.tsv:429-433`, consumer `bean-index/.../AccountingProviderBootstrap.java`, status `PROPOSED`). Likewise `LedgerSnapshotReader` (the only route to `LedgerSnapshotCodec.canonicalItem`) has **zero references in `node-app/src/main`**.

Consequences the report must correct:

- LG-01's impact — "Live execution and resumed execution can both diverge from peers" (report:233-235) — mis-locates the exposure. The node's ratification is `GovernanceEnactor.java:144-146` (`GovernanceEnactment.enactForEpoch(liveGovState.get(), …)`), and its own javadoc (`:47-58`) states it **fires exactly once at the first boundary after bootstrap and does not enact later epochs at all**. The finding's *substance* survives there; its evidence and its "Required correction" (report:228-231) name only the indexer path, so implementing the report as written fixes the API and leaves the node untouched.
- LG-04/LG-06 conflate two things: the node-wired **loader** (`SnapshotGovStateLoader`, used at `GovernanceEnactor.java:141`) and the non-wired **state class** (`fromSnapshot`, `LedgerAccountingGovernanceState.java:203-237`). Split them and re-grade.
- LG-02/LG-03 say "Restore can change valid datum semantics" (report:243-245) as if a node restore path existed. It does not, today.

Net effect on the headline: "22 P1" overstates release-blocking *node* defects. Add a **consumer/wiring column** (node runtime | published API | diagnostics | benchmark | test-only) to the distribution table and re-derive severities from it.

### B3 — LG-08's stated mechanism is contradicted by the code it cites, and the repo's own primary source is omitted. (report:341-356)

"…while also shifting the parse of every following pool field" is wrong. `PoolParameters.readOptionalLeiosKey` (`:200-213`) is **peek-based**: it consumes the slot only on major type 4 or 7, and returns `consumed=0` on the `pledge` uint. A valid pre-12 certificate therefore parses identically and nothing shifts. The defect is *leniency* (accepting an 11-element cert at pv-11), not misalignment.

Worse, the report neither cites nor rebuts the in-source rationale it is arguing against — `PoolParameters.java:181-182`: *"Upstream's `decodeStakePoolParamsFlat` disambiguates by peeking the token at this position; we do the same."* The repo's own research note settles it in LG-08's favour and should have been the evidence: `lode/research/leios/w30-delta.md:60-71` records, from `libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs`, that the field is *"Gated on protocol version ≥ 12"* **and** peek-disambiguated. Also unmentioned: an existing regression, `ledger-conway/src/test/.../regression/Regression_w30_pool_params_leios_key.java`, which the proposed proof should extend rather than duplicate.

### B4 — LG-10's proposed regression proof cannot fail against the current code. (report:389-391)

`new HashSet<>(Math.max(16, (int) (n * 2)))` (`GovStateCheckpointCodec.java:451-453`). For `n` near `Long.MAX_VALUE`, `n*2` overflows and the `(int)` cast is ≤ 0 ⇒ capacity 16, no allocation blow-up. Same for `n = 2^30` (cast ⇒ `-2^31`). The dangerous band is roughly 10⁷–10⁹ (`n = 2·10⁸` ⇒ ~1 GiB table). The enumerated values — "`Long.MAX_VALUE`, `Integer.MAX_VALUE`, the configured maximum, and one beyond it" — would **pass on the unfixed code** for the headline cases. This is precisely the false-confidence pattern the report indicts at report:1018-1019. Replace with the overflow-band values and assert bounded peak memory.

### B5 — SF-08 quotes one of four conjunctive conditions and omits the provenance signal that already exists. (report:553-558)

`MultiPeerSelection.staleForkReanchor` (`:261-295`) requires **(a)** our tip strictly higher, **(b)** wall-clock gap ≥ threshold, **(c)** sustained drought, **(d)** candidate fresher by slot. The report quotes only (c) and characterises it as "the condition". And the drought clock is by construction reset **only** by network deliveries (`MultiPeerFollower.java:4022-4023` normal adoption; `:4150-4151` the re-anchor itself), so it is indirect provenance evidence, not none. The residual defect is real but narrower: a suffix delivered *before* the drought window opened can still be rolled back. Restate the finding at that width; the current wording justifies a larger fix than the evidence supports.

### B6 — RG-03 presents as hypothetical a condition that is true in this worktree. (report:146-148)

"A new `bean-wallet/` or `sentry-agent/` tree **can therefore remain invisible**" — both directories exist on disk right now, along with 9 more of the 22 names in `config/architecture/zw3rk-node-runtime-forbidden-projects.txt` (`bean-commons`, `bean-index`, `dex-pending`, `kalxas-chain-adapter`, `kalxas-chain-model`, `node-ops-{forge,perf,tools}`, `relay-app`, `relay-runtime`). They are untracked (`git ls-files bean-wallet sentry-agent relay-app bean-index` ⇒ 0), so a clean checkout is unaffected — but `policy-check` reads the **working tree** and its recipe (`Makefile:21-38`) inspects five named files and never enumerates directories. State it as observed, and state explicitly whether the boundary is defined over the git tree or the working tree: the fix differs materially.

### B7 — §Scope overclaims what was substantiated. (report:55-57, 60-63)

"Independent subsystem inspection substantiated the implementation mechanism behind **all 51** findings" sits two sentences from the admission that upstream behaviour "is taken from the review". Both cannot be strong claims. What I could confirm is narrower and should be the wording: *the cited code does what the finding says it does*. Not confirmed anywhere: consumer wiring (B2), and the upstream half of LG-01 (E+1 vs E+2 ratification), LG-03 (Plutus definite/indefinite acceptance), LG-05 (the refresh set and dormant-epoch compensation), SF-07 (the rollback re-admission rule). The report does hedge well in one place (LG-01's "Correct the existing E+1 expectation only after pinning the rule to the authoritative deployed ledger semantics", report:235-236) — but the executive summary states the same claim flatly ("ratify Conway governance actions one epoch early", report:21). Make the hedge global and visible where the severity is assigned, not only in a remediation note.

## Non-blocking improvements

- **Five citations point at an enclosing declaration or javadoc rather than the operative statement:** `PoolParameters.java:174` (javadoc; code at 200-213), `SnapshotGovStateLoader.java:137` (comment; skip at 142) and `:340` (method decl; skip at 344), `GovStateCheckpointCodec.java:397` (decl; `HashMap` at 399), `LeiosVoteLedger.java:712-713` (delegating `writeRow`; the `Files.exists`/`size`/`writeString` are in `appendToFile` at 716-725), `PeerSelectionRuntime.java:400` (the park; the un-signalled completion is `complete()` at 754-762).
- **Anchor citations to method names, not just line numbers.** `FullNodeMain` references already drift +23 lines at HEAD.
- **Corroboration left on the table**, each of which would have strengthened a finding for free: RG-06 — `node-app/build.gradle.kts:60-74` documents the *actual* 2026-08-03 preprod `ClassNotFoundException` outage and prescribes reading the manifest attribute; ND-01 — `LockSupport.unpark(runner)` already exists at `PeerSelectionRuntime.java:206/242/312`, proving the wakeup protocol exists and only completion skips it; ND-03 — the sibling KeepAlive task passes `mux::close` as its failure action at `N2nFollowSessions.java:153`; ND-04 — the legacy format is historically real (`TSV_FIELDS = 10` in `RelayFleetHealthMain` at `05be166e5`); SC-02 — `SodiumVrf.java:143-144,174` is the exact VRF precedent; ST-05 — `Segment.java:211` is the paired scanner that rejects negative slots; DG-03/DG-04 — `ImmutableDb.openReadOnly` is demonstrated at `EtaDiagnostics.java:393,495`.
- **Name the shared root cause of ST-03, SC-04, DG-04, SF-11:** in each, a javadoc/comment asserts a guarantee the code does not implement — `VolatileFragmentStore.java:82-84` ("fsyncs it"), `MithrilSignerKeyStore.java:114-117` ("write-tmp + fsync"), `UtxoDiagnostics.java:117-120` ("opened read-only"), `ChainNodeQueryState.java:62-64` ("reads a consistent snapshot"). One verification convention — *test the promise, not the call* — closes all four.
- **SF-11's fix scope is half the problem:** the identical defect exists in `SnapshotNodeQueryState` (`ledger()` at 251-253 plus its projections), which the report never mentions. Fixing `ChainNodeQueryState` alone leaves the snapshot-backed path — the mainnet-relevant one — broken.
- **LG-07's correction under-specifies the invariant:** restoring bean's insertion order buys *restart parity*, not *upstream parity*; cardano-ledger's `Proposals` ratification order is a priority/prev-pointer ordering. Say which order is authoritative.
- **LG-11's migration ask is cheaper than implied:** the format already carries `MAGIC` and `FORMAT_VERSION = 1` (`GovStateCheckpointCodec.java:83-87`), so the "explicit, versioned migration path" is a version bump.
- **BM-01 already has a guard in the wrong place:** `require(cursor[0] < txs.length, …)` at `MempoolContentionMain.java:114` fires *after* the ratio is printed at 95-113. Say that the minimal fix is "check before you print", and that per-phase fixtures are required *because* the shared cursor exists deliberately to avoid idempotent re-admits (comment at 80-83).
- **State reachability for SF-06:** the finding requires the same EB hash announced at two different slots. If EB identity includes the announce slot, the P1 is unreachable. The report asserts the collision without establishing it.
- **ND-04 crosses the repository boundary:** the legacy 10-field producer now lives in `relay-app`/`relay-runtime`, which `CLAUDE.md` forbids in this repo. The compatibility window is with an out-of-boundary component — that belongs in the finding, and it constrains what the golden test can assert.
- **Impact asymmetry in LG-02:** duplicate-key rejection throws (`DecodeException`, `:806-809`) — loud availability failure; order normalisation is silent semantic change. Different severities, different urgency; the report bundles them.

## Missing verification evidence

1. **No command was run**, by the report's own admission (report:55-57), and none by me (permission-denied). There is no evidence the tree builds at `872fb72fe`, nor that `policy-check`/`check` pass today. My RG-03 conclusion is recipe inspection only.
2. **No upstream citation anywhere.** Not one cardano-ledger/plutus file+line or fixture backs LG-01, LG-03, LG-05, LG-08, SF-07. The repo's own convention sets the bar — `w30-delta.md:60-71` quotes `StakePool.hs` directly. Five findings should meet it before they justify P1.
3. **No wiring/reachability analysis** (the root of B2). `LedgerSnapshotReader`, `LedgerAccountingGovernanceState`, `SettledBlockWriter`, the `N2nDuplex` 5-arg overload, `MempoolContentionMain` and `RealDbSoakRunner` have completely different consumers and blast radii.
4. **No new-vs-pre-existing analysis** (the root of B1).
5. **No demonstration for the two cheapest P1s.** DG-01 and DG-02 are provable in a ~10-line unit test today (`SoakReport` with zero shadows ⇒ `clean() == true`, given `tipShadowMatch = true` at `LedgerCheckpointSoakEngine.java:498`). Shipping the failing assertion would have converted the report's two best arguments into evidence — and would have modelled the discipline the report demands of everyone else.

## Recommended disposition

**Revise and resubmit (rev 2).** The finding corpus is sound enough to act on; the framing is not safe to file as a release record.

Accept **now**, unchanged — correct, locally provable, no upstream dependency: RG-02, RG-03 (with B6 wording), RG-04, RG-05, RG-06, LG-07, LG-09, LG-11, LG-12, SF-01, SF-02, SF-03, SF-04, SF-05, SF-09, SF-10, SF-11, ST-01, ST-02, ST-03, ST-04, ST-05, ST-06, SC-01, SC-02, SC-03, SC-04, ND-01, ND-02, ND-03, DG-01, DG-02, DG-03, DG-04, DG-05, BM-02, BM-03.

Required before rev 2 is filed:

1. Replace "reject the patch" with a tree-scoped decision; add base..head or state that none exists **(B1)**.
2. Add a consumer/wiring column; re-grade LG-01/02/03/04/06 and re-state the P1 headline **(B2)**.
3. Fix LG-08's mechanism sentence; cite `w30-delta.md:60-71` and the existing regression **(B3)**.
4. Replace LG-10's test values with the overflow band **(B4)**.
5. Re-scope SF-08 to the delivered-then-drought case **(B5)**.
6. Downgrade §Scope's "substantiated all 51" to "cited code confirmed"; mark the five upstream-dependent findings `UPSTREAM-UNVALIDATED` in the finding table itself **(B7)**.
7. Attach the two failing DG-01/DG-02 assertions as evidence.

Independent of the report's revision, the release posture it recommends is right and should hold: publication and deployment stay blocked, and `READY_ZW3RK_NODE_ONLY` from `Makefile:21-38` should not be treated as boundary evidence until it enumerates project trees against `config/architecture/zw3rk-node-runtime-forbidden-projects.txt`.

# Verification of `reports/ultra-deep-code-review-2026-08-25.md`

**Verified at:** HEAD `78be83135` (master, post code-quality merge) · **Date:** 2026-08-25
**Method:** every CRITICAL read first-hand by the lead; 15 HIGH/MEDIUM claims verified by three independent
adversarial subagents instructed to look for (a) a guard the reviewer missed, (b) an in-code comment showing a
DELIBERATE decision, (c) whether the proposed fix would cause harm, (d) whether severity is justified.

## Headline

**None of the 4 CRITICALs hold as rated. Of ~19 findings verified in depth, exactly one is genuinely
actionable (M15, a LOW fd leak in a legacy class).** More seriously, **at least eight proposed "fixes" would
actively regress correctness, security, or performance** if applied. This report must NOT be handed to an
implementer as a work list.

## CRITICALs — all four fail

| # | Claim | Verdict | Evidence |
|---|---|---|---|
| C1 | Ed25519 silently falls back to BouncyCastle; "no boot-time require" | **FALSE** | `NativeCrypto.requireLibsodiumEd25519()` is called at ALL four entry points — `FullNodeMain.java:3805`, `Main.java:54`, `LocalNodeMain.java:52`, `ForgeServeMain.java:101` — and throws (fail-closed). The report's proposed fix is already implemented. (This is the exact mechanism that made the new boot-harness tests fail in a shared JVM.) |
| C2 | `blockNo` succession bypass on empty store | **FALSE for production** | `FullNodeMain.openChainDb` never passes a null `bootstrapParent` — no-snapshot boots get the sentinel `Parent(-1,-1,[])`, so `ChainExtension.isExtension` IS consulted for block 1, and the `empty && hash mismatch` guard refuses. Reachable only via the 2-arg convenience ctor used by dev/bench mains (`Main`, `LeiosFollowMain`, `ForgeServeMain`, `ReplayBenchmarkMain`). Cheap hardening worthwhile; not a cut blocker. |
| C3 | `rollbackDepthExceedsK` tautologically false on empty stores | **MIS-RATED** | Mechanically true, but the report itself states "the *behavior* is safe today". Latent API hygiene, not a consensus split. |
| C4 | KES `rightSeed` aliasing breaks forward security | **FALSE — fix is harmful** | The by-reference carry is deliberate per **LOWLVL-10**, with the rationale in-code: cloning "only multiplied un-wipeable heap copies of live secret seed material". Both `update()` callers honour the consuming contract (`ForgeLoop:1471`, `MithrilSignerKeyCustody:202`); `Node`/`Leaf` are private records so the seed is inaccessible. The proposed `clone()` would leave one stale un-wiped seed copy per level per evolution — strictly worse. |

## HIGH / MEDIUM verified

| # | Verdict | Note |
|---|---|---|
| H1 `ensure32` truncation | **FALSE — fix is harmful** | Correct BigInteger→32B normalizer; the 33-byte sign-byte path is the DOMINANT case. The proposed guard would reject ~50% of valid BIP-340 public keys. One call site, pre-length-checked, wrapped in catch→`false`. |
| H2 `Secp256k1` IAE leak | **MIS-RATED → cosmetic** | No ledger/UTXOW caller exists (grep: one caller, `BuiltinCrypto:164`). IAE→script-error is the *documented* Plutus contract. Only residue: vestigial `throws IOException`. |
| H3 `SodiumVrf.copyIn` | **FALSE** | Documented FFM workaround; segment is a valid owned allocation; zero-length unreachable in production and explicitly tested. |
| H4 deferred fsync | **MIS-RATED → LOW** | ADR-0034 deliberate. A crash loses in-memory `recent` and re-follows from `durableTip`, which is advanced only after a completed force and bounds every checkpointer. Not data loss. Worth ONE end-to-end unclean-restart test; do NOT change the fsync policy. |
| H5 egress park forever | **FALSE — fix is unsafe** | `end()` is `finally`-guaranteed at both call sites; watchdog closes the bearer; `shutdown()` signals all; both tested. "Pins a carrier" is wrong (AQS park unmounts vthreads); "swallows interrupt" is wrong (`awaitUninterruptibly` re-asserts). Timing out a LOW writer would break the documented "consensus wins" contract. |
| H6 watchdog race | **FALSE as a bug** | `compareAndSet` is used on BOTH sides; `closedLocally` is diagnostic-only, feeds no control flow. Real residual: the deadline is per-SDU-chunk, not per-message (asymmetric with the read side). |
| H7 CandidateFragment 64×k | **PARTIALLY TRUE, mis-framed** | Entry count right; the byte estimate is ~13× too LOW (≈165 MB/peer, not 13 MB). But every entry passes full Praos KES/VRF/succession validation and fragments exist only for OUTBOUND followed peers — not an unauthenticated DoS. Re-scope to "size the ceiling in bytes". |
| H9 static executors | **TRUE but inert** | Daemon thread + vthread-per-task, no per-connection growth. Proposed shutdown hooks would reintroduce the churn the design avoids. |
| H10 latch race | **FALSE — fix is harmful** | Already `synchronized` + CAS; `resetBackendForTesting` is package-private test-only. Reference-identity would abort node startup (8 entry points each construct a fresh `SodiumEd25519`). |
| H11 mutable record aliasing | **FALSE — fix is harmful** | Documented "Owned-array borrow (PERF-4/5)" with clones retained at true trust boundaries, pinned by `Regression_perf45_block_array_borrow_byte_exact` whose javadoc says it fails if the borrow is "fixed". Zero mutation sites tree-wide. |
| H12 `MAX_BLOCK_LEN` OOM | **FALSE** | Store-integrity sanity bound on lengths we wrote; not on any network path. Network is bounded per-protocol (`ingressCapFor`: 5760 … 23 MB) with clamped growth. |
| H13 swallowed exceptions | **PARTIALLY TRUE, mostly stale** | `OwnerCallbackFailure` now logs a WARNING in both responders; peer violations are counted; the mux teardown log already distinguishes LOCAL vs PEER. No typed protocol error EXISTS in ChainSync/BlockFetch. `Mux.java:371-374` is a mis-citation (it is `trySetOption`). Residual: no *counter* for owner-side failures. |
| M15 VolatileDb fd leak | **TRUE (LOW)** | Genuine: `channel` not closed if `rebuildIndex()` throws. Legacy M1 class, disk-failure-only, node-aborting. **The one actionable item.** |
| M16 BaseFloor torn read | **FALSE** | Single `volatile` reference to a functional interface, sampled once into a final param, set in the composer's constructor. Proposed sync would add a lock to a constructor path. |
| M25 `readLength` dead branch | **TRUE but trivial** | The `ai==31` throw is unreachable (both callers route indefinite first). Harmless defensive depth on a private method. |

## Proposed fixes that would cause harm if applied

1. **H1** — reject >32-byte input → breaks ~50% of valid BIP-340 public keys (consensus-relevant).
2. **H10** — reference-identity backend check → aborts node startup.
3. **C4** — defensive `clone()` of KES seed → multiplies un-wipeable secret copies (worse forward security).
4. **H11** — re-add defensive clones → reintroduces PERF-4/5 GC churn, fails an existing regression.
5. **H5** — timeout the LOW egress await → breaks the documented anti-starvation contract.
6. **H2** — convert IAE to `false` → breaks Plutus conformance (required script error becomes False).
7. **M16** — synchronize `setBaseFloor` → lock in a constructor path, risks construction stall behind compaction.
8. **H9** — instance-scoped executors / shutdown hooks → reintroduces per-connection thread churn.

## Genuinely worth doing (small)

- **M15** fix the `VolatileDb` fd leak (try/catch + close before rethrow) — LOW.
- **C2** harden the 2-arg `ChainDb` ctor path: refuse `switchToFork` when `expectedParent == null` on an empty store.
- **H4** add one end-to-end unclean-restart test (abandon without `close()`, reopen, assert tip regresses only to `durableTip` and `atNumber` is gapless).
- **H13** add a counter for `OwnerCallbackFailure` (owner-side fault has no numeric surface).
- **H7** re-scope the fragment ceiling to bytes rather than entries.
- **H2/M25** cosmetic: drop the vestigial `throws IOException`; leave the defensive `readLength` branch.

## Pattern

The dominant failure mode is the same across H1/H5/H10/H11/C4/M16: a **normalization, idempotence, ownership, or
anti-starvation mechanism was read as a bug**, and "tightening" it was proposed without checking the call sites or
the in-code rationale (tags: LOWLVL-10, L-02, CRY-1/CRY-7, PERF-4/5, ADR-0034, N-LOW-01, #184). Several findings are
also **stale** — they describe code that was changed earlier the same week.

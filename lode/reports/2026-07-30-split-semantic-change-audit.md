---
type: Report
title: Semantic changes riding along with the three-owner split (2026-07-30 audit)
date: 2026-07-30
---

# Semantic changes riding along with the three-owner split

**Audited range:** `4e09bee6d..8dc2f51ad` — 285 commits landed on `master` between
2026-07-27 15:30 and 2026-07-30 12:08, plus the three then-active split branches
(`split/cut03k-package-ca`, `split/cut03k-index-cert-events-662d`,
`split/r12-nested-generator-74aba`). `master` advanced to `fb75fcf0a` during the audit
(9 further `bean-index` certificate-projection commits, **not** covered here).

**Why this audit exists.** The three-owner repository split is a *boundary* refactor: it
should move code between modules and owners without changing what the node computes. A
`fix(storage): permit contiguous blocks sharing a slot` commit on a split branch is not a
boundary move — it relaxes an invariant in the settled block store. This audit asks which
changes in the split range are semantic rather than structural, and whether each is
justified.

**Method.** Diff-range scans for: deleted/renamed test files, `@Disabled`/`@Ignore`/
`assumeTrue` additions, `throw new` removals in `src/main`, comparison/condition
relaxations in `src/main`, golden and fixture expectation edits, `crypto` module touches,
and oversized commits (format-sweep pollution). Findings verified against the pinned
reference repos, not against commit messages.

---

## F1 — `ImmutableDb` slot-uniqueness relaxation: **correct, spec-verified. Keep.**

`split/cut03k-package-ca` (`7ca513317`) changes one comparison in
`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:604`:

```java
-        if (strict && previousSlot != null && loc.slotNo() <= previousSlot) {
+        if (strict && previousSlot != null && loc.slotNo() < previousSlot) {
               throw new StorageException(
-              "non-increasing immutable slots: " + previousSlot + " then " + loc.slotNo());
+              "decreasing immutable slots: " + previousSlot + " then " + loc.slotNo());
```

**This is a real latent bug, found by the split work rather than caused by it.** Byron
epoch boundary blocks (EBBs) legitimately share a slot with the block that follows them.
From the pinned reference,
`ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs`:

- line 43 — *"EBB shares its block number with its predecessor"*
- line 49 — *"EBB shares its slot number with its successor"*

Corroborated in `Ouroboros/Consensus/Protocol/PBFT.hs:350` (*"EBBs have the same slot as
the first block of their epoch"*) and `NodeKernel.hs:814`.

bean's strict scan already tolerated the **blockNo** half of that pair —
`ImmutableDb.java:599` reads `loc.blockNo() != previousBlock && …`, so an EBB repeating
its predecessor's block number passes. Only the **slot** rule was wrong: it demanded
strictly increasing slots, which a genuine Byron EBB/successor pair violates.

**Blast radius is narrow, which explains why this surfaced only now.** `strict=true` is
passed from exactly one call site — the **read-only** open path at
`ImmutableDb.java:192`, taken when the sidecar offset index is not trusted. The
read-write path (`:198`) uses `strict=false`. So from-genesis sync, which writes, never
evaluated this check; the from-genesis Byron history it produced was fine. The bug was
reachable only by a *read-only* open of a Byron-containing settled store — which is
precisely what the preceding commit on the same branch introduced
(`test(bean-index): require owner-safe settled reads`, exercising `SettledBlockReader`).

**Test discipline satisfied** (rules 0/4/8) — `SettledBlockReaderTest` gains a matched
pair:

- positive: `acceptsContiguousBlocksAtTheSameSlot` — blockNo 40 and 41 both at slot
  43 200, i.e. the Byron mainnet epoch-2 boundary (`21 600 × 2`), named `ebbHash` /
  `blockHash`;
- negative: `rejectsDecreasingSlots` — blockNo 40 @ slot 101 then 41 @ slot 100 still
  raises `CorruptStoreException`.

### Residual, worth tightening — not a defect in this change

The blockNo invariant permits an **unbounded** run of equal block numbers, and carries an
unexplained `previousBlock == Long.MAX_VALUE` escape hatch:

```java
if (strict && previousBlock != null
    && loc.blockNo() != previousBlock
    && (previousBlock == Long.MAX_VALUE || loc.blockNo() != previousBlock + 1)) {
```

A single EBB shares one block number with one predecessor. *N* consecutive identical
block numbers is corruption that the strict scan now accepts, and after F1 the slot rule
no longer catches it either (equal slots are legal too), so the two relaxations compose:
a run of records with identical `(slotNo, blockNo)` passes strict validation. Tightening
to "at most one repeat" would restore the guard without breaking EBBs. Pre-existing, not
introduced by `7ca513317`.

---

## F2 — Two regression tests deleted; one has **no replacement guard** (rule 9)

`ef9fb5a77 refactor(split): retire legacy sentry outbound` deleted 10 sentry test files.
Two were renames (`SentryPeerDiscoveryTest` → `PeerSelectionOutboundPeerDiscoveryTest`
R043; `CapturePeerConnectionLoopbackTest` → `PeerSelectionOutboundLoopbackTest` R050).
The rest were outright deletions, including **two regression tests** — which rule 9 treats
as permanent records of field-observed bugs, not ordinary tests.

### `Regression_sentry7_seed_dns_reresolution` — covered by a stronger replacement. No action.

Asserted that re-resolution surfaces a rotated backbone IP, and that unchanged DNS
re-resolution adds nothing new (dedupe). Superseded by
`PeerSelectionOutboundDnsRefreshTest`:

- `refreshReplacesRotatedRootsAndRetainsLastGoodAddressesAcrossResolutionFailure`
- `initiallyUnresolvedConfiguredNameIsRetriedWithoutRestart`

Strictly stronger than what was deleted — it adds last-good retention across a resolution
failure and unresolved-at-startup retry.

### `Regression_sentry4_peerpool_known_bounded` — **no replacement. Port it.**

`knownStaysBoundedUnderChurn` asserted the known-peer set stays bounded under churn.
`PeerPool` was replaced by `PeerSelectionOutbound`; `knownCount()` became
`knownPeers()`. The cap now exists in the *design* —

```java
this.knownTarget = Math.min(10_000, Math.max(64, maxActive * 8));   // PeerSelectionOutbound:216
```

— handed to `PeerSelectionRuntime.Targets` (`:264`, `:316`). But **no test asserts an
upper bound.** The only master test touching `knownPeers()` asserts a *lower* bound
(`PeerSelectionOutboundPeerDiscoveryTest:110`, `knownPeers() >= 3`). Searching sentry
tests for boundedness assertions returns only unrelated guards
(`Regression_sentry3_inbound_connection_cap`,
`Regression_sentry10_coordinator_response_bounds`,
`Regression_forktracker_unbounded_output_52`).

**Why this one matters operationally.** The sentry fleet runs on 256 MB fly microVMs at
`-Xmx64m` (see the sentry OOM history). An unbounded known-peer set is a live OOM vector,
and that is exactly what sentry4 guarded. The invariant may well still hold — `knownTarget`
looks enforced — but the *guard* is gone, so a future refactor can silently remove the cap.

**Action:** port `knownStaysBoundedUnderChurn` onto `PeerSelectionOutbound`, asserting
`knownPeers() <= knownTarget` under sustained peer churn.

### Deleted without rename — confirm each covered a genuinely retired path

`CaptureFollowCharacterizationTest`, `PeerAddressesTest`, `PeerPoolTest`,
`SentryBlockCaptureTest`, `SentryFollowerCaptureTest`, `SentryFollowerLoopbackTest`,
`SentryFollowerReconnectTest`, `SentryKeepAliveLoopTest`, `SentryAgentSeedExpansionTest`.

Dropping tests whose subject was deleted is correct; dropping tests whose subject was
*replaced* is coverage loss. `PeerPool` and `expandSeeds` are gone from all `src/main`
(`expandSeeds` now survives only in two `lode/` docs), so those look genuinely retired —
but each deletion should be confirmed against the replacement's coverage the way sentry7
and sentry4 were above.

### Counts

| scope | before | after | Δ |
|---|---|---|---|
| `sentry-protocol` test files | 37 | 30 | **−7** |
| `sentry-agent` test files | 11 | 10 | **−1** |
| `bean-index` test files | 312 | 323 | +11 |
| `ledger-conway` test files | 161 | 165 | +4 |
| `storage` / `consensus` / `crypto` | 45 / 76 / 16 | 45 / 76 / 16 | 0 |
| repo-wide test files | 1 625 | 1 641 | +16 |
| repo-wide `@Test` methods | 8 127 | 8 192 | +65 |

Aggregate coverage grew. The loss is concentrated in sentry and includes the two
regressions above.

---

## F3 — Clean on every other class checked

- **`crypto` untouched.** No commit in the 285 touches `crypto/src/main` or
  `crypto-ffi-sodium/src/main`. Rule 10 intact.
- **No test suppression.** Zero `@Disabled`, `@Ignore`, `assumeTrue`, or `assumeFalse`
  added anywhere in the range.
- **No `throw new` removed** from any `src/main` path — no fail-closed → fail-open flips
  beyond F1, which is justified above.
- **No golden expectations weakened.** The two golden-test edits are cosmetic: a dynamic
  test display name (`"sundae-v3-" + c.pool().poolId()`) and a method-signature reflow in
  `DexGoldenVectorsTest`.
- **No format-sweep pollution.** The two commits over 60 files are module-scoped, not the
  repo-wide ~730-file signature: `47e2e05a3 style(kalxas)` = 103 `bean-index` + 3
  `sentry-ingest` + 3 `ledger-conway` + 2 `kalxas-chain-adapter`; `7c678d47c test(index)`
  = 84 `bean-index`.
- **Other `src/main` condition edits are renames**, not relaxations: `value.coin()` →
  `value.lovelace()`, `anchor` → `session`, and one pattern-match reflow.
- **Active branches carry zero test deletions** (`cut03k-package-ca`,
  `cut03k-index-cert-events-662d`, `r12-nested-generator-74aba`).

---

## Actions

| # | Action | Owner surface |
|---|---|---|
| 1 | Port `knownStaysBoundedUnderChurn` onto `PeerSelectionOutbound` (`knownPeers() <= knownTarget` under churn). Restores the rule-9 guard for the sentry microVM OOM vector. | kalxas (sentry) |
| 2 | Tighten the `ImmutableDb` strict blockNo invariant to at most one repeat, and document or remove the `previousBlock == Long.MAX_VALUE` escape. After F1 the slot rule no longer backstops it. | zw3rk (storage) |
| 3 | Confirm the 9 unrenamed sentry test deletions each covered a genuinely retired path, not a replaced one. | kalxas (sentry) |

F1 itself needs no action beyond merging — it is a correct fix with matched positive and
negative tests, verified against `ouroboros-consensus`.

## Provenance

- `storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:192`, `:198`, `:596-606`
- `storage/src/test/java/com/zw3rk/bean/storage/api/SettledBlockReaderTest.java`
- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/PeerSelectionOutbound.java:90`, `:216`, `:264`, `:316`
- `sentry-protocol/src/test/java/com/zw3rk/bean/sentry/protocol/PeerSelectionOutboundDnsRefreshTest.java`
- `sentry-protocol/src/test/java/com/zw3rk/bean/sentry/protocol/PeerSelectionOutboundPeerDiscoveryTest.java:110`
- `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:43`, `:49`
- `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Protocol/PBFT.hs:350`
- commits `7ca513317`, `e882af7ed`, `ef9fb5a77`, `d1ad4a11b`, `7ffb3a9bd`, `47e2e05a3`, `7c678d47c`

---
type: Review
title: "Full codebase review — cardano-bean (M4.x state, follow-up)"
---

# Full codebase review — cardano-bean (M4.x state, follow-up)

- **Date:** 2026-06-09
- **Scope:** follow-up review covering gaps not caught in the 2026-06-08 review;
  verifies each finding against reference implementations
  (`cardano-ledger/BaseTypes.hs`, `ouroboros-consensus/Praos.hs`,
  `ouroboros-consensus/Snapshots.hs`) and the project's own `lode/` digests.
- **Predecessor:** `lode/review/2026-06-08_1_full-codebase-review.md` — most
  CRITICAL/HIGH issues from that review have been addressed or resolved. This
  review focuses on *uncovered* issues across the full codebase.
- **Status legend:** **[FIX]** = needs a code change; **[DOC]** = documentation
  is wrong but code is correct; **[GAP]** = missing guard / incomplete handling;
  **[STYLE]** = convention inconsistency without runtime impact; **[DRY]** =
  maintenance hazard.

---

## Executive summary

This follow-up review surfaces **1 documentation-critical, 2 correctness gaps,
and ~15 lower-severity items** not covered in the June 8 review. The most
actionable findings are:

1. **The Nonce CBOR documentation is systematically wrong** across four files
   (the code itself is correct). This is a high-risk documentation defect — it
   would cause a future engineer to write buggy Nonce handling code.
2. **`SnapshotUtxo.rollbackTo` compares only the slot, not the hash** —
   inconsistent with `LedgerDb.rollbackTo` which uses full point equality.
3. **`SnapshotUtxo.loadOverlay` validates the base point by slot only** — same
   root cause.

No CRITICAL runtime bugs were found; the nonce code path and snapshot loading
work correctly today. The issues are about correctness guarantees under edge
cases, consistency with sibling implementations, and documentation accuracy.

---

## How to read this

Each finding is grounded against the specific source lines with cross-reference
to the reference implementations. Severity is assessed by **concrete exploit
scenario** — no hypotheticals. Where the reference implementation directly
contradicts the documentation or code, the reference is cited with file+line.

---

## Issue catalogue

---

### 1. [DOC] Nonce CBOR encoding documentation is wrong across four files

**Severity: HIGH** (for documentation correctness — the code itself works)

**Files and lines:**
- `Nonce.java:38` — Javadoc: `[1, 0] = NEUTRAL, [2, 1, bstr32] = a value`
- `Nonce.java:74` — method-level Javadoc: `[1,0] neutral / [2,1,bstr]`
- `SnapshotLoader.java:242` — comment: `[1,0] (neutral) or [2,1,bstr32] (a value)`
- `lode/research/crypto/praos-nonce.md:13` — `NeutralNonce → [1, 0]; Nonce h → [2, 1, bstr(h)]`

**Ground truth** (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-480`):
```haskell
instance ToCBOR Nonce where
  toCBOR NeutralNonce = encodeListLen 1 <> toCBOR (0 :: Word8)       -- [0]
  toCBOR (Nonce n)    = encodeListLen 2 <> toCBOR (1 :: Word8) <> toCBOR n  -- [1, bstr32]
```

The actual wire format is **`[0]`** for neutral and **`[1, bstr32]`** for a value.
The documentation says `[1, 0]` / `[2, 1, bstr32]` — a **systematic off-by-one**
in the array length. If the documented format were actually used in code, `Nonce.decode`
would fail: `[1, 0]` would be interpreted as tag=1 (value nonce), then try to
read a byte string from uint 0 — a CBOR protocol error.

**Why the code works anyway:** `Nonce.decode()` (line 75-82) correctly handles
`[0]` / `[1, bstr32]`. The array header return value is discarded; only the
first element (tag 0 or 1) determines the variant. The tests (`NonceTest.java:72,76`)
also encode using the correct format. The code has never used the documented format.

**Verification chain:**
1. `BaseTypes.hs` `ToCBOR Nonce` → `[0]` / `[1, bstr32]` (lines 469-471)
2. `Praos.hs` `Serialise PraosState.encode` — each nonce field uses `toCBOR` directly (line 319-327); no extra outer sum-type layer
3. `Snapshots.hs` `encodeL` — wraps in `[1, ...]` (snapshot version) but nonces inside are raw `ToCBOR`
4. `NonceTest.java:72` — test encodes neutral as `writeArrayHeader(1).writeUInt(0)` = `[0]` ✓
5. `NonceTest.java:76` — test encodes value as `writeArrayHeader(2).writeUInt(1).writeBytes(hash)` = `[1, bstr32]` ✓
6. `SnapshotLoader.java:266-268` — `loadNonces` calls `Nonce.decode(r)` which correctly reads the Python/Haskell format

**What to fix:** Update the four comments/docs to say `[0]` / `[1, bstr32]`.

**Additional notes from the user:** The reference repos at `~/Projects/iohk/{cardano-ledger,ouroboros-consensus}` may be stale. However, the Nonce CBOR encoding is a very old and stable part of the codebase — this format has not changed since the Praos era was introduced.

---

### 2. [FIX] `SnapshotUtxo.rollbackTo` compares only the slot, not the hash

**Severity: LOW** (practically safe; correctness gap)

**File:** `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotUtxo.java:236`

```java
while (!history.isEmpty() && history.peekLast().point().slot() > point.slot()) {
```

The condition stops rolling back when the history's last block slot is ≤ the
target slot. It does not compare the hash. `LedgerPoint.equals()` compares both
slot and hash (line 32), and `LedgerDb.rollbackTo` (line 122) uses full point
equality:

```java
// LedgerDb.java:122 — correct full-point comparison
while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
```

**Why this works in practice:** In Ouroboros Praos, each slot has at most one
block — the slot leader is uniquely determined by the VRF, so two valid blocks
cannot share the same slot in any valid chain. The slot-only comparison
therefore identifies the correct fork point.

**What could go wrong in theory:** If a reorg target point has the same slot
but a different hash (impossible in honest Praos, but theoretically possible
with adversarial scheduling or incorrect chain state), the rollback would stop
too early — leaving blocks from the wrong fork in the overlay.

**Risk:** The overlay is a secondary mirror of the chain for N2C queries.
Even if the overlay is wrong, the primary `LedgerDb` (which uses full-point
rollback) remains correct. So the worst case is `query utxo` returning stale
data until the overlay is rebuilt.

**Recommendation:** Change the condition to match `LedgerDb`:

```java
while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
```

But a prerequisite is ensuring the target point exists in the history (see
issue #3). `LedgerDb` guards this with a `known` check (line 117-118);
`SnapshotUtxo` has no such check.

---

### 3. [FIX] `SnapshotUtxo.loadOverlay` validates the base point by slot only

**Severity: LOW** (same root cause as #2)

**File:** `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotUtxo.java:299`

```java
if (base.slot() != basePoint.slot()) {
    return; // built on a different snapshot — ignore, rebuild from basePoint
}
```

If two different snapshots happen to end at the same slot number (possible with
parallel snapshots from different forks), the overlay from a different chain
would be loaded on top of this one, corrupting the UTxO.

**Practicality:** Snapshots are taken from the same chain (typically Mithril
snapshot archives), so in normal operation this isn't triggered. But the guard
is trivially made correct by comparing `base.equals(basePoint)` instead.

**Recommendation:**
```java
if (!base.equals(basePoint)) {
    return;
}
```

---

### 4. [GAP] `NodeFollower.follow()` does not handle the ChainSync `Done` message

**Severity: LOW** (the server does not send `Done` during normal follow)

**File:** `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java:172-187`

```java
while (running.getAsBoolean()) {
    ChainSyncMessage update = chainSync.requestNext();
    if (update instanceof ChainSyncMessage.RollForward rollForward) {
        persistRolledForwardBlock(...);
    } else if (update instanceof ChainSyncMessage.RollBackward rollBackward) {
        // ...
    }
    // Done (tag 7) falls through — silently ignored
}
```

`ChainSyncClient.requestNext()` (line 57-64) handles `AwaitReply`
transparently but returns `Done` to the caller. `Done` is then pattern-matched
but falls through both `if` and `else if` branches.

**What happens:** After receiving `Done`, the protocol is terminated. The loop
calls `requestNext()` again, which tries to `send(ChainSync.requestNext())` on
a now-consumed channel. This will eventually time out or fail with an
exception, triggering the outer catch-and-reconnect logic.

**In practice:** A cardano-node server never sends `Done` during normal
following — it sends `AwaitReply` at the tip. `Done` would only arrive if the
server terminates the ChainSync mini-protocol specifically (e.g., version
mismatch, intentional teardown). The recovery (reconnect) is acceptable but
unnecessary — we should break and reconnect cleanly instead of waiting for a
protocol error.

**Recommendation:** Add a `Done` handler that breaks the inner loop:
```java
} else if (update instanceof ChainSyncMessage.Done) {
    break; // protocol terminated cleanly — reconnect
}
```

---

### 5. [GAP] Mux `ingressLoop` silently swallows `RuntimeException`

**Severity: LOW** (operational visibility gap)

**File:** `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:145-147`

```java
} catch (RuntimeException terminated) {
    // Bearer closed or errored: fall through to tear everything down.
}
```

When the ingress loop dies (e.g., malformed SDU header, unexpected bearer
close), the exception is caught with no logging. The `finally` block tears down
all channels, but there's no trace of *what* caused the teardown.

**Impact:** If a peer sends a malformed message (wrong protocol id, truncated
SDU) and we silently disconnect, there's no diagnostic output. This makes
debugging interop issues harder — we'd need to add logging and reproduce.

**Recommendation:** Add a one-line diagnostic at `WARNING` or `FINE` level:

```java
} catch (RuntimeException terminated) {
    System.err.println("mux ingress loop terminated: " + terminated.getMessage());
    // Bearer closed or errored: fall through to tear everything down.
}
```

---

### 6. [GAP] `RelayServer.serve` silently swallows `IOException`

**Severity: LOW** (minor operational gap)

**File:** `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayServer.java:139-141`

```java
} catch (IOException e) {
    // A peer connection error (typically the peer disconnecting) — drop just this connection;
    // the finally closes the mux + socket. Do not interrupt this serving thread.
}
```

Similar to #5 — a peer disconnect is normal, but a genuine I/O error (e.g.,
mux read failure from a malformed message) is indistinguishable from a clean
teardown. Consider logging at `FINE` level.

---

### 7. [GAP] Mempool relaxed-mode validation checks signature validity but not completeness

**Severity: LOW** (intentional design, documented)

**File:** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:294-296`

```java
if (!fullValidation) {
    return Witnessing.vkeyWitnessesValid(tx.transaction(), tx.witnessSet())
        ? Optional.empty()
        : Optional.of("invalid vkey witness");
}
```

In relaxed (no-ledger) mode, `validate()` calls only `vkeyWitnessesValid()`,
which checks that each vkey witness is a valid Ed25519 signature over the tx
id. It does **not** check that the required signers (the key-hashes of spent
inputs) match the witnesses.

Compare with `LedgerValidator.requireWitnesses()` (line 319-339), which checks
both validity *and* completeness — every key-locked spent input must have a
matching witness.

**Impact:** A transaction with a valid but *wrong* vkey witness (e.g., signed
by Alice's key but spending Bob's UTxO) would be admitted to the mempool in
relaxed mode. If then diffused to peers, it pollutes their mempool. However:
- The forge step (which has the ledger) validates fully before inclusion
- The rejected transaction just wastes mempool space
- Relaxed mode is documented as "the floor with no ledger loaded"

**Recommendation:** Accept as documented behavior. When sufficient state is
available, `fullValidation` should be enabled.

---

### 8. [STYLE] `HeaderValidator.verify` uses regular division for KES period vs `ForgeLoop` uses `Math.floorDiv`

**Severity: LOW** (no runtime impact; stylistic inconsistency)

**Files:**
- `ledger-conway/.../HeaderValidator.java:97` — `slot / slotsPerKesPeriod`
- `node-app/.../forge/ForgeLoop.java:125` — `Math.floorDiv(slot, slotsPerKesPeriod)`

For `slot >= 0` (always true in practice), both give the same result. For
negative slot (never happens), regular division truncates toward zero while
`Math.floorDiv` rounds toward negative infinity, yielding different KES
periods. Not exploitable, but the inconsistency between forge and verify paths
is a maintainability hazard — if someone refactors one but not the other, a
bug could appear in tests with edge-case slot values.

**Recommendation:** Pick one and use it consistently. `Math.floorDiv` is the
mathematically correct choice (matching the reference's floor semantics).

---

### 9. [STYLE] `HexFormat.of()` called repeatedly on hot paths

**Severity: LOW** (micro-optimization)

**Files:** 19 call sites across `ledger-conway/src/main/java`:
- `Mempool.java:181,201,213,237,309` — hot path (admit/add/has/hexify)
- `LedgerValidator.java:324,465` — validation path
- `SnapshotLoader.java:218,503` — snapshot load (not hot)
- `Witnessing.java:61,75` — validation path
- `NativeScript.java:70` — script evaluation
- `Nonce.java:96`, `LedgerPoint.java:42`, `Transaction.java:168`,
  `Credential.java:56`, `AssetId.java:43`, `StakeSnapshot.java:42` — toString/diagnostics
- `RewardsCalculator.java:59` — reward calculation

`HexFormat.of()` creates a new instance each call. On the mempool admit/add
hot path, this adds allocation pressure. A `private static final HexFormat HEX =
HexFormat.of()` would eliminate it.

**Recommendation:** Add `static final` fields where appropriate, especially in
`Mempool`, `LedgerValidator`, and `Witnessing`.

---

### 10. [DRY] `SnapshotLoader` walks the NES→EpochState→LedgerState→Snapshots chain in three separate methods

**Severity: LOW** (maintenance hazard; not a bug)

**File:** `ledger-conway/.../SnapshotLoader.java`

Three methods duplicate the walk from `NewEpochState` through to the
`Snapshots` array:
1. `loadPots()` (line 180-198) — walks to AccountState + Snapshots
2. `loadStakeSnapshot()` (line 446-477) — walks to Snapshots[i]
3. `loadPoolParameters()` (line 485-512) — walks to Snapshots[i] then pool params

Each method manually skips fields by index (`r.skipValue() // nesEL`, etc.).
If the snapshot format changes (e.g., a new field added to `EpochState`), all
three must be updated.

**Recommendation:** Extract a `walkToSnapshots(CborReader r, int snapshotIndex)`
helper and call it from all three methods.

---

### 11. [OBS] `SnapshotLoader` is 665 lines — approaching the 1000-line guideline

**Severity: OBSERVATION**

The CLAUDE.md guideline says "keep files < ~1000 lines". `SnapshotLoader.java`
is 665 lines and handles: protocol params, reward params, pots, blocks made,
nonces, chain point, pool distribution, accounts, reward update, stake
snapshots, pool parameters, UTxO loading, TxOut decoding, credential decoding,
pool stake decoding. With any additions it will exceed the guideline.

**Recommendation:** Consider splitting by domain: `SnapshotUtxoLoader`,
`SnapshotParamsLoader`, `SnapshotRewardLoader`, `SnapshotStakeLoader`.

---

### 12. [GAP] `SnapshotLoader.loadChainPoint` is vulnerable to indefinite-length arrays

**Severity: LOW** (only triggered by malformed snapshot)

**File:** `ledger-conway/.../SnapshotLoader.java:296`

```java
long withOrigin = r.readArrayHeader(); // WithOrigin AnnTip: 0 = Origin, 1 = At
if (withOrigin == 0) {
    return null;
}
```

If the `WithOrigin` encoding uses an indefinite-length array, `readArrayHeader()`
returns -1. The check `withOrigin == 0` would fail, and execution would fall
through to try to read an era-tagged AnnTip from an indefinite array — which
would fail with a CBOR protocol error (not a silent corruption). But it's
fragile.

**Recommendation:** Guard `withOrigin < 0` and handle appropriately, or use
`tryReadBreak` for indefinite arrays.

---

### 13. [GAP] `CborReader.readInt()` can silently wrap negative values for nint > 2^63

**Severity: LOW** (already noted in the June 8 review as P1/M-4; includes here for completeness)

**File:** `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java`

This was already identified in the June 8 review. Status from that review:
marked as "adversarial-only" with the note that honest Conway encodes large
negatives as tag-3 bignums. Still present in the code.

---

### 14. [GAP] Asset quantities decode as signed `long` — values > 2^63-1 silently overflow

**Severity: MEDIUM** (already noted in the June 8 review as P1; includes here for completeness)

**File:** `ledger-conway/.../ConwayTx.java`

Already covered in June 8 review under "P1 — Unsigned 64-bit values modeled as
signed `long`". Honest Conway values are int64-bounded, but adversarial values
could exploit signed arithmetic. Still present.

---

## Items verified and determined to be non-issues

The original automated review raised several potential issues. After code
verification against reference implementations, the following were determined to
be non-issues:

1. **Nonce.decode tag-check logic** — the code correctly handles `[0]` for
   neutral and `[1, bstr32]` for value nonces. The documentation, not the code,
   is wrong. (See issue #1.)

2. **ForgeLoop KES period on negative slot** — `Math.floorDiv(slot,
   slotsPerKesPeriod)` is used, which correctly handles negative dividends. Slot
   is never negative in practice.

3. **Mempool re-add in relaxed mode** — `revalidate()` resets `bytes` to 0
   before re-adding, so the capacity check is correct. Previous transactions
   whose witnesses are no longer valid are silently dropped, which is correct
   behavior (witness validity can't change if the tx id hasn't changed).

4. **`requireAssetConservation` NPE on unresolved inputs** — `applyTransaction`
   calls `requireInputs` first, which guarantees all inputs exist. `applyInvalid`
   doesn't call `requireAssetConservation`. No NPE path exists.

5. **`VolatileDb.put` returns false for duplicates** — caller ignores the return
   value, which is correct (duplicate blocks should be silently skipped).

6. **`ImmutableDb.rebuildIndex` hashLen < 0 check** — the guard correctly
   handles negative hash lengths from the file. Not redundant.

---

## Summary table

| # | Severity | Type | Location | Description |
|---|----------|------|----------|-------------|
| 1 | HIGH | DOC | `Nonce.java:38,74`, `SnapshotLoader.java:242`, `praos-nonce.md:13` | Nonce CBOR encoding documented as `[1,0]`/`[2,1,bstr32]` but actual wire format is `[0]`/`[1,bstr32]` |
| 2 | LOW | FIX | `SnapshotUtxo.java:236` | `rollbackTo` compares slot only, should compare full point |
| 3 | LOW | FIX | `SnapshotUtxo.java:299` | `loadOverlay` validates base by slot only |
| 4 | LOW | GAP | `NodeFollower.java:172-187` | `Done` message not handled |
| 5 | LOW | GAP | `Mux.java:145` | Silent exception in ingress loop |
| 6 | LOW | GAP | `RelayServer.java:139` | Silent `IOException` |
| 7 | LOW | GAP | `Mempool.java:294` | Relaxed mode doesn't check witness completeness |
| 8 | LOW | STYLE | `HeaderValidator.java:97` vs `ForgeLoop.java:125` | Inconsistent division semantics |
| 9 | LOW | STYLE | 19 sites in `ledger-conway` | `HexFormat.of()` per call |
| 10 | LOW | DRY | `SnapshotLoader.java` | Three methods duplicate walk logic |
| 11 | OBS | — | `SnapshotLoader.java` (665 lines) | Approaching 1000-line limit |
| 12 | LOW | GAP | `SnapshotLoader.java:296` | No indefinite-array guard |
| 13 | LOW | — | `CborReader.java` (prior) | `readInt` nint overflow (June 8 review: P1) |
| 14 | MEDIUM | — | `ConwayTx.java` (prior) | asset quantity overflow (June 8 review: P1) |

---

## Cross-reference to prior review

The June 8 review identified 2 CRITICAL + 11 HIGH + 12 MEDIUM issues. At the
time of this follow-up, all 2 CRITICAL and 11 HIGH items are resolved. Several
MEDIUM items have deferred resolution (e.g., cross-implementation golden
vectors). The remaining open items from the June 8 review are tracked in that
document's "Remaining" section.

This follow-up review found no new CRITICAL or HIGH runtime bugs. The one HIGH
item (#1) is a documentation defect — the code is correct.

---

## Appendix — verification procedure

Each finding was verified by one or more of:

- **Reference source read** — Haskell source at
  `~/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs`
  and `~/Projects/iohk/ouroboros-consensus/` (may be stale per user note)
- **Cross-module comparison** — `LedgerDb.rollbackTo` vs `SnapshotUtxo.rollbackTo`
- **Test verification** — `NonceTest.java` confirms the code uses the correct format
- **Live behaviour** — the node syncs and validates against Preview, confirming correct behavior

The user notes that the reference repos may be stale. The Nonce CBOR encoding
(`BaseTypes.hs:469-480`) is a very old, stable part of the codebase — no changes
are expected.

---

## Resolution (2026-06-09)

All findings addressed:

- **#1 [DOC]** — corrected the Nonce CBOR docs to `[0]` / `[1, bstr32]` (cited
  `BaseTypes.hs`) in `Nonce.java` (×2), `SnapshotLoader.java`, and `praos-nonce.md`.
- **#2 [FIX]** — `SnapshotUtxo.rollbackTo` now uses full-point equality + a known guard
  (base or a block in the diff window), mirroring `LedgerDb`; an unknown target is declined.
- **#3 [FIX]** — `SnapshotUtxo.loadOverlay` validates the base by full point (`base.equals`).
- **#4 [GAP]** — `NodeFollower` handles ChainSync `Done` (break the loop and reconnect).
- **#5/#6 [GAP]** — `Mux` ingress and `RelayServer` log a one-line teardown trace.
- **#7 [GAP]** — relaxed-mode witness completeness: **accepted** as documented (the intentional
  no-ledger floor; full validation runs once a ledger snapshot is loaded).
- **#8 [STYLE]** — `HeaderValidator` uses `Math.floorDiv` for the KES period (matches `ForgeLoop`).
- **#9 [STYLE]** — `private static final HexFormat HEX` in `Mempool`, `LedgerValidator`,
  `Witnessing` (the hot/validation paths the review named); the remaining `toString`/diagnostic
  sites are not hot and are left as-is.
- **#10 [DRY]** — extracted `SnapshotLoader.walkToSnapshot`, shared by `loadStakeSnapshot` and
  `loadPoolParameters`. (`loadPots` reads the AccountState, so it keeps its own prefix.)
- **#11 [OBS]** — `SnapshotLoader` noted; a per-domain split is a future refactor (still <1000 lines).
- **#12 [GAP]** — `loadChainPoint` guards an indefinite-length `WithOrigin` array (`withOrigin <= 0`).
- **#13** — already fixed: `CborReader.readInt` throws on `arg < 0` (≥ 2^63) — prior H-1 work.
- **#14** — already fixed: asset quantities decode as `BigInteger` (`readBigInteger`) — prior H-1 work.

Also (separate from this review): N2C now serves Conway block-query **tag 10**
(`GetFilteredDelegationsAndRewardAccounts`, answered empty = unregistered), which unblocks
`cardano-cli transaction build` of stake/pool-registration transactions.

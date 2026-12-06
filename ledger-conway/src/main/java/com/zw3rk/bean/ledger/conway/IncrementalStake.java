/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The live <b>incremental stake</b> — each staking credential's lovelace controlled by the UTxO,
 * accumulated as outputs are produced and consumed (plan 1b, step 2, {@code
 * lode/plan/block-producer-readiness.md}). This is cardano-ledger's {@code IncrementalStake}: the
 * UTxO half of the stake that the per-epoch snapshot freezes and the per-pool {@link
 * PoolDistribution} is built from (the reward-balance half is added at snapshot time — plan 1c).
 *
 * <p>Stake is keyed by the <b>staking</b> credential, the bytes [29,57) of a CIP-19 base address
 * ({@link Addresses#stakeCredentialOf}). Enterprise/pointer/reward/Byron outputs carry no inline
 * staking credential and so contribute no stake — matching cardano-ledger, where pointer stake is
 * no longer aggregated in Conway. Multi-asset value is irrelevant: only the lovelace (ada) coin
 * counts toward stake.
 *
 * <p>To subtract on consumption we must know the spent output's staking credential and coin, which
 * the {@link UtxoEntry} in a {@link LedgerDiff} does not retain — so this keeps its own stake-only
 * index {@code outRef → (credential, coin)} of every stake-bearing unspent output. The index is
 * seeded once from the bootstrap snapshot's UTxO (every output replayed through {@link #produce})
 * and then maintained per block. Outputs with no staking credential are never indexed.
 *
 * <p><b>Footprint.</b> The index is O(stake-bearing UTxO) on the heap — fine for Preview/Preprod;
 * the mainnet path resolves it off-heap (the separate M6a storage track), out of scope here.
 *
 * <p><b>Not thread-safe.</b> Confinement + locking are the caller's responsibility (the {@code
 * LedgerStateTracker} holds it under its monitor), mirroring {@link LedgerDb}.
 */
public final class IncrementalStake {

  /** A spent-output's contribution: which staking credential it stakes for, and how much ada. */
  public record StakeRef(Credential credential, long coin) {}

  /**
   * LED13-2: a spent pointer-address output's contribution: which certificate pointer it stakes
   * for, and how much ada.
   */
  public record PointerStakeRef(Addresses.StakePointer pointer, long coin) {}

  /** An empty stake index. */
  public IncrementalStake() {
    this.byCredential = new HashMap<>();
    this.index = new CompactStakeIndex();
    this.indexRefusal = null;
    this.byPointer = new HashMap<>();
    this.pointerIndex = new HashMap<>();
  }

  /**
   * HC21: a read-only past-point view (see {@code LedgerState.viewOf}): the per-credential and
   * per-pointer stake at that point; the per-output index is not kept per point and refuses reads.
   */
  IncrementalStake(Map<Credential, Long> byCredential, Map<Addresses.StakePointer, Long> byPointer) {
    this.byCredential = byCredential;
    this.byPointer = byPointer;
    this.index = new CompactStakeIndex();
    this.indexRefusal = JournalOverlay.unavailable("the per-output stake index");
    this.pointerIndex = JournalOverlay.unavailable("the per-output pointer-stake index");
  }

  /**
   * staking credential → total controlled lovelace (the aggregate the distribution is built on).
   * Deliberately non-final since CKD-cred, so {@link #makeIndexConcurrent} can swap the impl.
   */
  private Map<Credential, Long> byCredential;

  /** stake-bearing unspent outputs: output ref → (staking credential, coin), for consumption. */
  private final CompactStakeIndex index;

  /**
   * Non-null only for a past-point view (HC21): any access to {@link #index} first touches this
   * refusing map, which throws {@link IllegalStateException}.
   */
  private final Map<Transaction.Input, StakeRef> indexRefusal;

  /** Refuse (throw) when this is a past-point view that keeps no per-output index. */
  private void requireIndex() {
    if (indexRefusal != null) {
      indexRefusal.size();
    }
  }

  /**
   * LED13-2: certificate pointer → total controlled lovelace of unspent pointer-address outputs.
   * Populated only for pointer outputs (which carry no inline staking credential); kept separate
   * from {@link #byCredential}/{@link #index} so those stay strictly inline-credential aggregates.
   */
  private final Map<Addresses.StakePointer, Long> byPointer;

  /** LED13-2: pointer-address unspent outputs: output ref → (certificate pointer, coin). */
  private final Map<Transaction.Input, PointerStakeRef> pointerIndex;

  /**
   * CKD: another tracker's incremental stake whose {@link StakeRef}s this one reuses when it
   * produces the same output (same credential and coin), so two trackers over one chain do not each
   * hold their own copy of every credential. {@code null} (the default) creates every entry afresh.
   * The other index must be safe to read from this thread ({@link #makeIndexConcurrent}). Only
   * instance identity changes: a reused entry is {@code equals} to the one it replaces.
   */
  private volatile IncrementalStake canonical;

  /**
   * Record an output entering the UTxO: if its address carries a staking credential, add its coin
   * to that credential's stake and remember the contribution so a later {@link #consume} can undo
   * it. A pointer address (no inline staking credential) is tracked in the pointer stake instead
   * (LED13-2, resolved against the certificate registration pointers at snapshot time). Other
   * outputs with no staking credential (enterprise/reward/Byron) are ignored. Also the seeding
   * primitive: replay every snapshot UTxO output through this.
   */
  public void produce(Transaction.Input outRef, byte[] address, long coin) {
    Credential stakeCred = Addresses.stakeCredentialOf(address);
    if (stakeCred == null) {
      producePointer(outRef, Addresses.stakePointerOf(address), coin);
      return;
    }
    produceCredential(outRef, stakeCred, coin);
  }

  /**
   * Record an inline-credential output: its coin joins the credential's stake and the contribution
   * is remembered for a later {@link #consume}. The recorded {@link LedgerState} path calls this
   * directly with the already-resolved credential instead of re-deriving it from the address.
   */
  void produceCredential(Transaction.Input outRef, Credential stakeCred, long coin) {
    if (stakeCred == null) {
      return; // no inline staking credential: contributes no stake
    }
    requireIndex();
    Credential key = index.dict().canonical(stakeCred);
    if (canonical == null) {
      // L1: the hot path (no canonical tracker) keeps the cached non-capturing Long::sum —
      // identical to canonicalSum with no other side, which just returns the total.
      byCredential.merge(key, coin, Long::sum);
    } else {
      byCredential.merge(key, coin, (prior, c) -> canonicalSum(key, prior + c));
    }
    index.put(outRef, key, coin);
  }

  /**
   * CKD-cred: the {@link #canonical} tracker's boxed aggregate for {@code key} when it totals
   * {@code total}, else a box of our own. Values never change, only instance identity: two
   * trackers over one chain then share one boxed total per untouched-since-seed credential
   * instead of two. Any lookup failure falls back to a box of our own, so this never changes a
   * value.
   */
  private Long canonicalSum(Credential key, long total) {
    IncrementalStake other = canonical;
    if (other != null) {
      try {
        Long shared = other.byCredential.get(key);
        if (shared != null && shared == total) {
          return shared;
        }
      } catch (RuntimeException ignored) {
        // A concurrent read that failed: fall through to a box of our own.
      }
    }
    return total;
  }

  /**
   * CKD: guard the per-output index with a read/write lock and replace the per-credential aggregate
   * with a concurrent map holding the same entries, so another tracker may read them ({@link
   * #shareFrom}, {@link #internAgainst}, {@link #canonicalSum}) while this one folds. Only the map implementations change; every key
   * and value is kept. Neither map ever stores a null value ({@link #setIndex} removes for null;
   * {@link #setByCredential} removes for zero).
   */
  public void makeIndexConcurrent() {
    index.makeConcurrent();
    if (!(byCredential instanceof java.util.concurrent.ConcurrentHashMap)) {
      byCredential = new java.util.concurrent.ConcurrentHashMap<>(byCredential);
    }
  }

  /**
   * CKD: become a copy of {@code other}'s incremental stake that shares its keys and values — the
   * same contents a re-derivation from the same UTxO gives, without a second copy of every output
   * reference, credential and contribution. Call only when both describe the same point (the
   * settled checkpointer's tracker at boot, seeded from the same UTxO as the live one).
   */
  public void shareFrom(IncrementalStake other) {
    requireIndex();
    other.requireIndex();
    index.shareFrom(other.index); // copies the arrays and adopts the one credential dictionary
    restoreAggregates(other.byCredential, other.byPointer, other.pointerIndex);
  }

  /** Whether this aggregate and its indexes hold nothing yet (an unseeded target). */
  public boolean isEmpty() {
    requireIndex();
    return byCredential.isEmpty()
        && index.isEmpty()
        && byPointer.isEmpty()
        && pointerIndex.isEmpty();
  }

  /**
   * Whether this aggregate and its three per-output indexes hold the same contents as {@code
   * other}'s. Content equality ({@code Map.equals}), so it holds across {@code HashMap} and {@code
   * ConcurrentHashMap}. O(n); {@link LedgerState#shareIncrementalStakeFrom} calls it once at boot.
   */
  public boolean contentEquals(IncrementalStake other) {
    requireIndex();
    other.requireIndex();
    return byCredential.equals(other.byCredential)
        && index.contentEquals(other.index)
        && byPointer.equals(other.byPointer)
        && pointerIndex.equals(other.pointerIndex);
  }

  /** CKD: reuse {@code other}'s entries when this produces the same output; see {@link #canonical}. */
  public void internAgainst(IncrementalStake other) {
    this.canonical = other;
  }

  /**
   * CKD instrumentation: how many of this index's entries are the same instance as {@code other}'s
   * entry for that output. O(index size); diagnostics only.
   */
  public long sharedEntriesWith(IncrementalStake other) {
    requireIndex();
    other.requireIndex();
    return index.sharedEntriesWith(other.index);
  }

  /**
   * Record a pointer-address output: its coin joins the certificate pointer's stake and the
   * contribution is remembered for a later {@link #consume}. The recorded {@link LedgerState} path
   * calls this directly with the already-resolved pointer.
   */
  void producePointer(Transaction.Input outRef, Addresses.StakePointer ptr, long coin) {
    if (ptr == null) {
      return; // no certificate pointer: contributes no stake
    }
    byPointer.merge(ptr, coin, Long::sum);
    pointerIndex.put(outRef, new PointerStakeRef(ptr, coin));
  }

  /**
   * Record an output leaving the UTxO: if it was a stake-bearing output we indexed, subtract its
   * coin from its staking credential (dropping the credential when it reaches zero). A tracked
   * pointer-address output subtracts from its certificate pointer instead (LED13-2). An input we
   * never indexed (an enterprise output, or one outside the seeded set) contributes nothing and is
   * silently ignored.
   */
  public void consume(Transaction.Input outRef) {
    requireIndex();
    StakeRef ref = index.remove(outRef);
    if (ref != null) {
      long remaining = byCredential.getOrDefault(ref.credential(), 0L) - ref.coin();
      if (remaining <= 0) {
        byCredential.remove(ref.credential());
      } else {
        byCredential.put(ref.credential(), remaining);
      }
      return;
    }
    PointerStakeRef ptrRef = pointerIndex.remove(outRef);
    if (ptrRef == null) {
      return;
    }
    long remaining = byPointer.getOrDefault(ptrRef.pointer(), 0L) - ptrRef.coin();
    if (remaining <= 0) {
      byPointer.remove(ptrRef.pointer());
    } else {
      byPointer.put(ptrRef.pointer(), remaining);
    }
  }

  /**
   * The one canonical instance equal to {@code c} (registering {@code c} when new), so the seed
   * paths of {@link LedgerState} share {@code Credential} objects with this index instead of each
   * map holding its own copy. Scoped to this tracker's dictionary: nothing is held statically.
   */
  Credential canonicalCredential(Credential c) {
    return index.dict().canonical(c);
  }

  /** The lovelace controlled by {@code stakeCredential} via the UTxO (0 if none). */
  public long stakeOf(Credential stakeCredential) {
    return byCredential.getOrDefault(stakeCredential, 0L);
  }

  /**
   * Seed the per-credential aggregate <b>directly</b> from a snapshot's {@code utxosStakeDistr}
   * (cardano-ledger {@code IncrementalStake.credMap}) — the byte-exact source for {@code
   * GetStakeDistribution2} on a snapshot-seeded {@link LedgerState} that does not replay the UTxO
   * through {@link #produce}. This installs the aggregate only; the per-output {@code index} is
   * left empty, so a later {@link #consume} is a no-op (the snapshot-seeded query path does not
   * spend). Zero balances are dropped (the ledger never stores a {@code Coin 0} in the incremental
   * stake). Replaces any prior aggregate.
   */
  public void seedByCredential(Map<Credential, Long> credStake) {
    byCredential.clear();
    for (Map.Entry<Credential, Long> e : credStake.entrySet()) {
      if (e.getValue() != 0L) {
        byCredential.put(index.dict().canonical(e.getKey()), e.getValue());
      }
    }
  }

  /** A read-only view of the per-credential UTxO stake. */
  public Map<Credential, Long> byCredential() {
    return Collections.unmodifiableMap(byCredential);
  }

  /**
   * A read-only view of the per-output stake index ({@code outRef → (credential, coin)}). #166
   * diagnostic: lets a consistency probe diff the incremental's tracked outRefs for a credential
   * against the off-heap UTxO's, naming the exact missing-produce / extra-consume.
   */
  public Map<Transaction.Input, StakeRef> indexView() {
    return indexRefusal != null ? indexRefusal : Collections.unmodifiableMap(index.view());
  }

  /** The number of distinct staking credentials currently controlling UTxO stake. */
  public int credentialCount() {
    return byCredential.size();
  }

  /** The number of stake-bearing unspent outputs currently indexed. */
  public int indexedOutputCount() {
    requireIndex();
    return index.size();
  }

  // ---- reversibility primitives (for the LedgerState undo log, plan item 4) -------------------

  /**
   * The indexed entry for {@code outRef}, or {@code null} if it is not a tracked stake-bearing
   * output.
   */
  public StakeRef peek(Transaction.Input outRef) {
    requireIndex();
    return index.get(outRef);
  }

  /**
   * Restore a credential's aggregate to {@code value} (raw setter for undo): {@code 0} removes it
   * (the absent state), matching the invariant that a zero balance is never stored.
   */
  public void setByCredential(Credential credential, long value) {
    if (value == 0) {
      byCredential.remove(credential);
    } else {
      byCredential.put(credential, value);
    }
  }

  /** Restore the index entry for {@code outRef} (raw setter for undo): {@code null} removes it. */
  public void setIndex(Transaction.Input outRef, StakeRef entry) {
    requireIndex();
    if (entry == null) {
      index.remove(outRef);
    } else {
      index.put(outRef, entry);
    }
  }

  /** LED13-2: the lovelace controlled by {@code ptr} via pointer-address UTxO (0 if none). */
  public long pointerStakeOf(Addresses.StakePointer ptr) {
    return byPointer.getOrDefault(ptr, 0L);
  }

  /**
   * LED13-2: the indexed pointer entry for {@code outRef}, or {@code null} if it is not a tracked
   * pointer-address output.
   */
  public PointerStakeRef peekPointer(Transaction.Input outRef) {
    return pointerIndex.get(outRef);
  }

  /**
   * LED13-2: restore a certificate pointer's aggregate to {@code coin} (raw setter for undo):
   * {@code 0} removes it (the absent state), matching the invariant that a zero balance is never
   * stored.
   */
  public void setByPointer(Addresses.StakePointer ptr, long coin) {
    if (coin == 0) {
      byPointer.remove(ptr);
    } else {
      byPointer.put(ptr, coin);
    }
  }

  /** LED13-2: restore the pointer-index entry for {@code outRef} (raw setter for undo). */
  public void setPointerIndex(Transaction.Input outRef, PointerStakeRef entry) {
    if (entry == null) {
      pointerIndex.remove(outRef);
    } else {
      pointerIndex.put(outRef, entry);
    }
  }

  /** LED13-2: a read-only view of the per-pointer UTxO stake. */
  public Map<Addresses.StakePointer, Long> byPointer() {
    return Collections.unmodifiableMap(byPointer);
  }

  /** A read-only view of the pointer-address per-output index. */
  public Map<Transaction.Input, PointerStakeRef> pointerIndexView() {
    return Collections.unmodifiableMap(pointerIndex);
  }

  /**
   * Bulk-restore the <b>complete</b> incremental stake — both the per-credential aggregate and the
   * per-output {@code index} — from a from-genesis accounting checkpoint (task&nbsp;#73). Unlike
   * {@link #seedByCredential} (which installs the aggregate only, leaving the per-output index
   * empty so a later {@link #consume} is a no-op — the snapshot-seeded query path), this installs
   * the full per-output index too, so a restored projection can <b>continue folding</b> a
   * settled-store delta (spending pre-checkpoint outputs decrements correctly) and freeze correct σ
   * marks at every boundary the delta crosses. Both maps are replaced verbatim, so a subsequent
   * {@link #indexView}/{@link #byCredential} round-trips exactly what was restored — this keeps the
   * snapshot-seeded case (aggregate populated, index empty) faithful too. Zero aggregate balances
   * are dropped (the ledger never stores a {@code Coin 0}).
   */
  public void restore(Map<Credential, Long> byCred, Map<Transaction.Input, StakeRef> idx) {
    restore(byCred, idx, Map.of(), Map.of());
  }

  public void restore(
      Map<Credential, Long> byCred,
      Map<Transaction.Input, StakeRef> idx,
      Map<Addresses.StakePointer, Long> byPtr,
      Map<Transaction.Input, PointerStakeRef> ptrIdx) {
    requireIndex();
    index.clear();
    for (Map.Entry<Transaction.Input, StakeRef> e : idx.entrySet()) {
      index.put(e.getKey(), e.getValue());
    }
    restoreAggregates(byCred, byPtr, ptrIdx);
  }

  /** Replace the per-credential, per-pointer and pointer-index contents (not the stake index). */
  private void restoreAggregates(
      Map<Credential, Long> byCred,
      Map<Addresses.StakePointer, Long> byPtr,
      Map<Transaction.Input, PointerStakeRef> ptrIdx) {
    byCredential.clear();
    for (Map.Entry<Credential, Long> e : byCred.entrySet()) {
      if (e.getValue() != 0L) {
        byCredential.put(index.dict().canonical(e.getKey()), e.getValue());
      }
    }
    byPointer.clear();
    for (Map.Entry<Addresses.StakePointer, Long> e : byPtr.entrySet()) {
      if (e.getValue() != 0L) {
        byPointer.put(e.getKey(), e.getValue());
      }
    }
    pointerIndex.clear();
    pointerIndex.putAll(ptrIdx);
  }
}

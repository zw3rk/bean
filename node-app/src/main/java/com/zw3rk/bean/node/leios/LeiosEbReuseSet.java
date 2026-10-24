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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * The Leios <b>work-reuse set</b> {@code S} as a live, chain-bound object (CIP-0164 §9; the model
 * {@link com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet} and {@code
 * LeiosEbApplicator#applyEb} describe): the transaction references already <b>applied</b> by an
 * earlier certified Endorser Block on the chain currently applied to the sinks.
 *
 * <h2>Why it must exist</h2>
 *
 * Linear Leios has a ~30-slot announce→certify gap, so consecutive EBs are built from overlapping
 * mempools and re-referencing a transaction is a case the protocol must tolerate. Without a reuse
 * set:
 *
 * <ul>
 *   <li>phase-1 validation of EB k+1 re-applies a transaction EB k already folded; its input is a
 *       tombstone, so the validator raises {@code input not found in UTxO: <predecessor>#0} and —
 *       under ENFORCE — <b>parks a perfectly good CertRB</b>. That is the fork factory of {@code
 *       lode/research/leios/eb-park-cascade.md};
 *   <li>the fold re-applies it too, writing {@code Present} for its outputs into a newer layer over
 *       an older {@code Tombstone} and <b>resurrecting an already-spent output</b>.
 * </ul>
 *
 * <h2>Lifecycle</h2>
 *
 * Specified in {@code lode/plan/leios-fork-recovery.md} §P2a before it was built. It is
 * deliberately <b>not</b> a global set — a global set poisons the winning fork after a rollback:
 *
 * <ul>
 *   <li><b>fork-local.</b> The owning {@link com.zw3rk.bean.node.EbFoldingBlockSink} only ever
 *       tracks the <em>applied</em> chain ({@code ReorgCoordinator} rolls the sink back to the
 *       common ancestor and re-applies the new branch), so this set always describes that chain. A
 *       per-fork map would need its own lifecycle and would be the thing that goes stale.
 *   <li><b>rolled back with its fork.</b> {@link #rollbackTo} drops every bucket above the rollback
 *       slot; the re-apply re-marks exactly what the new branch folds.
 *   <li><b>marked only after the fold commits.</b> {@link #markFolded} is called <em>after</em> the
 *       delegate's 3-arg apply returns. A body-only fallback, a monitor divergence, a park→monitor
 *       degrade or a thrown apply leave the set untouched — those transactions were not applied.
 *   <li><b>reconstructible on restart.</b> The boot re-folds drive the same decorator, so replaying
 *       the retained window rebuilds it. Nothing is persisted.
 *   <li><b>bounded.</b> Buckets older than {@link #RETENTION_SLOTS} are pruned. Past the window a
 *       re-reference is simply applied again — today's behaviour, never a skip on stale state.
 * </ul>
 *
 * <p><b>Mutable, confined</b> (not thread-safe): the allowance applies because the accumulation is
 * inherently sequential and a single thread owns each instance — the follow loop is the single
 * writer through the composite sink, and each fold sink owns its own instance.
 *
 * <h2>Measured reach — read this before blaming a live refusal on work reuse</h2>
 *
 * This set only ever skips a reference an earlier <b>certified</b> EB on this chain already folded.
 * On magic-164 that is rare to the point of absence. Measured over a 2160-block window (slots
 * 938804–988502, 440 certifying RBs): every pair of consecutive <em>certified</em> closures shares
 * <b>zero</b> transactions, at announce-slot gaps of 16–43 — certification drains the transactions
 * from every mempool, so the next certified EB is built from what is left. Across the producer's
 * whole retained log history the set has fired for exactly <b>four</b> distinct certified EBs, all
 * on the pre-respin chain (announce slots 1742305, 1851472, 1860378, 1861413), each re-counted once
 * per boot replay; on the current chain it has fired <b>zero</b> times.
 *
 * <p>The overlaps that do exist are with an EB bean never folded — because it was never certified
 * ({@code 792ebd2c31b2}@979419 → {@code ce1573f12252}@979424, 343 of 1064 shared) or because it
 * lost a fork ({@code 70b142e5f10d}@944103 → {@code af54d76a7647}@944123, 626 of 2777). Those must
 * NOT be skipped: nothing applied them, so skipping them would silently drop transactions the
 * certificate carries.
 *
 * <p>So a standing zero here is the correct behaviour, not a broken mitigation — and a live {@code
 * input not found in UTxO: <txid>#0} is therefore <b>not</b> evidence of a double-apply. The vote
 * path has always printed the classification, and across every retained producer log all 170
 * sampled refusals read {@code spent=0}: not one of them was the case this set prevents. Read the
 * refusal's {@code spent=}/{@code never=} classification ({@link MissingInputStates}) before
 * reaching for this class. The reduction is counted on {@link LeiosClosureDivergence} so "has it
 * ever fired?" is a number on the status line rather than a grep for a missing log line.
 */
public final class LeiosEbReuseSet {

  /**
   * How long a folded reference is remembered (slots) — the announcer/memo window. The
   * announce→certify gap that produces re-references is ~30 slots, so this is ~2 orders of
   * magnitude of margin while keeping the set bounded.
   */
  public static final long RETENTION_SLOTS = 4_320;

  /**
   * CertRB slot → the reference hashes that CertRB's fold applied. Ordered for O(log n) rollback.
   */
  private final NavigableMap<Long, Set<Key>> byCertRbSlot = new TreeMap<>();

  /**
   * PERF-DS-4-1: how many live buckets hold each reference — {@link #seen} is one map probe. A hash
   * marked by two CertRBs counts twice; expiry/rollback decrements back to removal.
   */
  private final Map<Key, Integer> activeCounts = new HashMap<>();

  /** A reference hash by value (a {@code byte[]} has identity equality). */
  private record Key(byte[] bytes, int hash) {
    static Key of(byte[] hash) {
      byte[] copy = hash.clone();
      return new Key(copy, Arrays.hashCode(copy));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * The subset of {@code closure} that has <b>not</b> already been applied on this chain, in EB
   * reference order, together with the reference hashes of exactly those entries. Duplicate
   * references <em>within</em> {@code closure} are collapsed to their first occurrence.
   *
   * <p>The reference hash of a closure entry is {@code Blake2b256(bytes)} — the same value the EB
   * body references it by, and the same value the fetch path verifies on deposit — so no decode is
   * involved and a payload bean cannot parse is still tracked correctly.
   */
  public Unseen unseen(List<byte[]> closure) {
    List<byte[]> keep = new ArrayList<>(closure.size());
    List<byte[]> hashes = new ArrayList<>(closure.size());
    Set<Key> withinThisClosure = HashSet.newHashSet(closure.size());
    for (byte[] tx : closure) {
      byte[] hash = Blake2b.hash256(tx);
      Key key = Key.of(hash);
      if (seen(key) || !withinThisClosure.add(key)) {
        continue;
      }
      keep.add(tx);
      hashes.add(hash);
    }
    // Nothing was reused ⇒ hand back the caller's own list, so the common case folds the EXACT
    // object the store served (the pre-P2a byte-identical-fold guarantee, identity included).
    return new Unseen(keep.size() == closure.size() ? closure : keep, hashes);
  }

  /**
   * The reduced closure to validate and fold, and the reference hashes to {@link #markFolded} once
   * that fold commits. When nothing was reused, {@link #closure()} is the caller's own list object
   * — the fold then stays byte-identical to the pre-reuse path down to list identity.
   */
  public record Unseen(List<byte[]> closure, List<byte[]> referenceHashes) {}

  /**
   * Record that the CertRB at {@code certRbSlot} applied {@code referenceHashes}. Call only after
   * the fold has committed; pruning of the retention window happens here.
   */
  public void markFolded(long certRbSlot, List<byte[]> referenceHashes) {
    if (!referenceHashes.isEmpty()) {
      Set<Key> bucket = byCertRbSlot.computeIfAbsent(certRbSlot, s -> new HashSet<>());
      for (byte[] hash : referenceHashes) {
        Key key = Key.of(hash);
        if (bucket.add(key)) {
          activeCounts.merge(key, 1, Integer::sum);
        }
      }
    }
    dropBuckets(byCertRbSlot.headMap(certRbSlot - RETENTION_SLOTS, false).entrySet().iterator());
  }

  /**
   * Undo every mark made above {@code slot} — the fork those folds belonged to is being abandoned,
   * so its transactions are no longer applied and must be re-applied if a later branch references
   * them.
   */
  public void rollbackTo(long slot) {
    dropBuckets(byCertRbSlot.tailMap(slot, false).entrySet().iterator());
  }

  /** Remove every bucket from the iterator, decrementing {@link #activeCounts} past each key. */
  private void dropBuckets(Iterator<Map.Entry<Long, Set<Key>>> buckets) {
    while (buckets.hasNext()) {
      for (Key key : buckets.next().getValue()) {
        activeCounts.computeIfPresent(key, (k, count) -> count > 1 ? count - 1 : null);
      }
      buckets.remove();
    }
  }

  /**
   * A separate set holding the marks of the CertRBs at or below {@code slot}: what this chain had
   * applied when its tip stood there. The branch judge starts a candidate branch from it, so a
   * reference the chain up to the common ancestor already applied is left out on the branch, as the
   * fold leaves it out after the switch. The copy shares nothing with this set.
   */
  public LeiosEbReuseSet copyAtOrBelow(long slot) {
    LeiosEbReuseSet copy = new LeiosEbReuseSet();
    byCertRbSlot
        .headMap(slot, true)
        .forEach(
            (certRbSlot, bucket) -> {
              copy.byCertRbSlot.put(certRbSlot, new HashSet<>(bucket));
              for (Key key : bucket) {
                copy.activeCounts.merge(key, 1, Integer::sum);
              }
            });
    return copy;
  }

  /** Number of distinct references currently remembered (diagnostics / tests). */
  public int size() {
    int n = 0;
    for (Set<Key> bucket : byCertRbSlot.values()) {
      n += bucket.size();
    }
    return n;
  }

  private boolean seen(Key key) {
    return activeCounts.containsKey(key);
  }
}

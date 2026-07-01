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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A pool set's <b>precomputed per-epoch leadership schedule</b>: for one epoch, which of our pools
 * lead which slots. Built <em>off the forge path</em> once the epoch's η is frozen and its σ
 * settled, then consulted by the consolidated producer each slot with an O(1) lookup — replacing
 * the per-slot VRF batch that re-ran every pool's leader check on every slot (#75/#104).
 *
 * <p><b>Why this is safe.</b> {@link #compute} decides leadership with {@link
 * BlockForge#leadsSlot}, the exact {@code isLeader(evaluateVrf(...))} composition {@link
 * com.zw3rk.bean.consensus.ForgeLoop#forgeSlot} uses. The slot VRF is deterministic, and an
 * epoch's η and σ are frozen for the whole epoch, so the schedule's verdict is <b>bit-identical</b>
 * to what the live per-slot check would return for the same η/σ/slot. The producer still recomputes
 * the VRF cert for the elected pool when it forges (so the header's cert/output is exactly the live
 * path's) — the schedule only decides <em>which</em> pools are worth running {@code produce()} for.
 *
 * <p><b>Cost.</b> Building sweeps every slot of the epoch for every pool with non-zero σ (a VRF
 * prove per slot) — the same sweep {@link com.zw3rk.bean.node.LeadershipScheduleEmitter} does
 * for the {@code .ics} — but off the critical path, once per epoch. Pools with σ=0 lead nothing, so
 * their sweep is skipped entirely. Storage is one entry per <em>leader</em> slot (≈
 * f·σ·epochLength, a few thousand at most), not per slot.
 *
 * <p>Immutable and thread-safe: built once, then only read (via a {@code volatile} publish in
 * {@link LeadershipScheduleProvider}).
 */
public final class LeadershipSchedule {

  private static final int[] NONE = new int[0];

  private final long epoch;
  private final long fromSlot; // inclusive — the epoch's first slot
  private final long toSlot; // exclusive — the next epoch's first slot
  private final int poolCount;
  // slot → the pool indices (ascending) leading it. Only slots with ≥1 leader are present, so the
  // map holds one entry per leader slot rather than one per slot.
  private final Map<Long, int[]> leadersBySlot;

  private LeadershipSchedule(
      long epoch, long fromSlot, long toSlot, int poolCount, Map<Long, int[]> leadersBySlot) {
    this.epoch = epoch;
    this.fromSlot = fromSlot;
    this.toSlot = toSlot;
    this.poolCount = poolCount;
    this.leadersBySlot = leadersBySlot;
  }

  /**
   * One pool's leadership inputs for the epoch: its VRF secret key and its relative active stake σ
   * for the epoch (the frozen value). The {@code vrfSecretKey} is defensively copied.
   */
  public record PoolLeadershipInputs(byte[] vrfSecretKey, Ratio sigma) {
    public PoolLeadershipInputs {
      vrfSecretKey = vrfSecretKey.clone();
    }

    /** The internal key array (a reference, not a copy) — read-only; never mutate it. */
    @Override
    public byte[] vrfSecretKey() {
      return vrfSecretKey;
    }
  }

  /**
   * Compute the schedule for {@code epoch} over slots {@code [fromSlot, toSlot)} with epoch nonce η
   * = {@code epochNonce}, active-slot coefficient {@code f} = {@code activeSlotCoeff}, and the
   * given per-pool inputs (index-aligned with the producer's pool list). Pure and deterministic:
   * uses {@link BlockForge#leadsSlot} verbatim, so it agrees with the live leadership test. A pool
   * with σ=0 leads nothing and its slot sweep is skipped.
   */
  public static LeadershipSchedule compute(
      long epoch,
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools) {
    // Accumulate per slot in pool order (outer loop is pool-ascending) so each slot's index list is
    // already sorted ascending — no post-sort needed.
    Map<Long, List<Integer>> acc = new HashMap<>();
    for (int p = 0; p < pools.size(); p++) {
      PoolLeadershipInputs in = pools.get(p);
      if (in.sigma().numerator().signum() == 0) {
        continue; // σ=0 ⇒ leads nothing ⇒ skip the whole (expensive) VRF sweep for this pool
      }
      byte[] sk = in.vrfSecretKey();
      Ratio sigma = in.sigma();
      final int poolIndex = p;
      for (long slot = fromSlot; slot < toSlot; slot++) {
        if (BlockForge.leadsSlot(slot, epochNonce, sk, sigma, activeSlotCoeff)) {
          acc.computeIfAbsent(slot, s -> new ArrayList<>()).add(poolIndex);
        }
      }
    }
    Map<Long, int[]> leadersBySlot = new HashMap<>(Math.max(16, acc.size() * 2));
    for (Map.Entry<Long, List<Integer>> e : acc.entrySet()) {
      List<Integer> l = e.getValue();
      int[] a = new int[l.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = l.get(i);
      }
      leadersBySlot.put(e.getKey(), a);
    }
    return new LeadershipSchedule(epoch, fromSlot, toSlot, pools.size(), leadersBySlot);
  }

  /**
   * The pool indices (ascending) that lead {@code slot}, or an empty array if none do. O(1). The
   * returned array is the internal one (shared for speed) — <b>read-only</b>, never mutate it.
   */
  public int[] leadersAt(long slot) {
    int[] a = leadersBySlot.get(slot);
    return a == null ? NONE : a;
  }

  /** Whether any pool leads {@code slot} (a cheap "should we forge at all this slot?" probe). */
  public boolean anyLeadsAt(long slot) {
    return leadersBySlot.containsKey(slot);
  }

  /** The epoch this schedule covers. */
  public long epoch() {
    return epoch;
  }

  /** Whether {@code slot} falls within this schedule's epoch {@code [fromSlot, toSlot)}. */
  public boolean covers(long slot) {
    return slot >= fromSlot && slot < toSlot;
  }

  /** The number of pools the schedule was built for. */
  public int poolCount() {
    return poolCount;
  }

  /** The number of slots in the epoch that at least one pool leads (for logging/diagnostics). */
  public int leaderSlotCount() {
    return leadersBySlot.size();
  }
}

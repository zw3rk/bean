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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A pool set's <b>precomputed per-epoch leadership schedule</b>: for one epoch, which of our pools
 * lead which slots. Built <em>off the forge path</em> once the epoch's η is frozen and its σ
 * settled, then consulted by the consolidated producer each slot with an O(1) lookup — replacing
 * the per-slot VRF batch that re-ran every pool's leader check on every slot (#75/#104).
 *
 * <p><b>Why this is safe.</b> {@link #compute} decides leadership with {@link
 * BlockForge#evaluateLeadership}, the exact {@code isLeader(evaluateVrf(...))} composition {@link
 * com.zw3rk.bean.consensus.ForgeLoop#forgeSlot} uses. The slot VRF is deterministic, and an
 * epoch's η and σ are frozen for the whole epoch, so the schedule's verdict is <b>bit-identical</b>
 * to what the live per-slot check would return for the same η/σ/slot.
 *
 * <p><b>Cert reuse.</b> The sweep already <em>proves</em> each leader slot's VRF cert to decide
 * leadership; the schedule keeps that cert ({@link #certFor}) so the elected pool's forge reuses it
 * verbatim instead of re-proving the identical VRF on the announce-critical path. The reuse is
 * guarded to be byte-safe: {@code certFor} returns a cert only when the forge's slot is covered and
 * its η matches the η the schedule was built with (the {@link LeadershipScheduleProvider} adds the
 * VRF-key guard), so the cached cert equals a fresh {@code evaluateVrf} by construction; any
 * mismatch is a miss and the forge recomputes.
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
  // The epoch nonce η the schedule was built with — the guard that lets the forge reuse a cached
  // cert only when its η is byte-identical (η is frozen for the epoch, so this always holds in
  // steady state; a mismatch just means recompute). Held for certFor's equality check.
  private final byte[] epochNonce;
  // slot → the pool indices (ascending) leading it. Only slots with ≥1 leader are present, so the
  // map holds one entry per leader slot rather than one per slot.
  private final Map<Long, int[]> leadersBySlot;
  // slot → the leader VRF certs, index-aligned with leadersBySlot[slot] (certsBySlot[slot][k] is
  // the
  // cert of pool leadersBySlot[slot][k]). The certs the sweep already proved — reused by the forge.
  private final Map<Long, BlockForge.VrfCert[]> certsBySlot;

  private LeadershipSchedule(
      long epoch,
      long fromSlot,
      long toSlot,
      int poolCount,
      byte[] epochNonce,
      Map<Long, int[]> leadersBySlot,
      Map<Long, BlockForge.VrfCert[]> certsBySlot) {
    this.epoch = epoch;
    this.fromSlot = fromSlot;
    this.toSlot = toSlot;
    this.poolCount = poolCount;
    this.epochNonce = epochNonce.clone(); // defensive: the guard compares against this
    this.leadersBySlot = leadersBySlot;
    this.certsBySlot = certsBySlot;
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
   * uses {@link BlockForge#evaluateLeadership} verbatim, so it agrees with the live leadership
   * test. A pool with σ=0 leads nothing and its slot sweep is skipped. The VRF cert each leader
   * slot was proved from is retained ({@link #certFor}) so the forge can reuse it rather than
   * re-prove it.
   */
  public static LeadershipSchedule compute(
      long epoch,
      long fromSlot,
      long toSlot,
      byte[] epochNonce,
      Ratio activeSlotCoeff,
      List<PoolLeadershipInputs> pools) {
    // Accumulate per slot in pool order (outer loop is pool-ascending) so each slot's index list is
    // already sorted ascending — no post-sort needed. certAcc mirrors acc: same slot key, same push
    // order, so certAcc[slot][k] is the cert of the pool at acc[slot][k].
    Map<Long, List<Integer>> acc = new HashMap<>();
    Map<Long, List<BlockForge.VrfCert>> certAcc = new HashMap<>();
    for (int p = 0; p < pools.size(); p++) {
      PoolLeadershipInputs in = pools.get(p);
      if (in.sigma().numerator().signum() == 0) {
        continue; // σ=0 ⇒ leads nothing ⇒ skip the whole (expensive) VRF sweep for this pool
      }
      byte[] sk = in.vrfSecretKey();
      Ratio sigma = in.sigma();
      final int poolIndex = p;
      for (long slot = fromSlot; slot < toSlot; slot++) {
        // Prove once and keep the cert — deciding leadership already pays the VRF prove, so
        // discarding the cert (as the old leadsSlot did) is what forced the forge to re-prove.
        BlockForge.LeaderCheck lc =
            BlockForge.evaluateLeadership(slot, epochNonce, sk, sigma, activeSlotCoeff);
        if (lc.led()) {
          acc.computeIfAbsent(slot, s -> new ArrayList<>()).add(poolIndex);
          certAcc.computeIfAbsent(slot, s -> new ArrayList<>()).add(lc.cert());
        }
      }
    }
    Map<Long, int[]> leadersBySlot = new HashMap<>(Math.max(16, acc.size() * 2));
    Map<Long, BlockForge.VrfCert[]> certsBySlot = new HashMap<>(Math.max(16, acc.size() * 2));
    for (Map.Entry<Long, List<Integer>> e : acc.entrySet()) {
      List<Integer> l = e.getValue();
      int[] a = new int[l.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = l.get(i);
      }
      leadersBySlot.put(e.getKey(), a);
      certsBySlot.put(e.getKey(), certAcc.get(e.getKey()).toArray(new BlockForge.VrfCert[0]));
    }
    return new LeadershipSchedule(
        epoch, fromSlot, toSlot, pools.size(), epochNonce, leadersBySlot, certsBySlot);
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

  /**
   * The leader VRF cert proved for pool {@code poolIndex} at {@code slot}, for reuse by the forge —
   * but <b>only</b> when it is byte-identical to a fresh {@code evaluateVrf(slot, epochNonce,
   * key)}: the slot must be covered by this schedule's epoch <em>and</em> {@code epochNonce} must
   * equal the η the schedule was built with (the {@link LeadershipScheduleProvider} adds the
   * VRF-key guard). Otherwise {@link Optional#empty()} so the forge recomputes — never a
   * stale-epoch or wrong-slot cert. Returns empty too when the pool did not lead {@code slot} per
   * this schedule. O(leaders at the slot), which is tiny (typically 0–2).
   */
  public Optional<BlockForge.VrfCert> certFor(int poolIndex, long slot, byte[] epochNonce) {
    // Guard: same slot-range and same η the cert was proved under. η is frozen for the epoch, so in
    // steady state this always holds; a mismatch (η rolled, wrong epoch's schedule) ⇒ recompute.
    if (!covers(slot) || !Arrays.equals(epochNonce, this.epochNonce)) {
      return Optional.empty();
    }
    int[] leaders = leadersBySlot.get(slot);
    if (leaders == null) {
      return Optional.empty(); // no pool leads this slot ⇒ nothing cached
    }
    for (int k = 0; k < leaders.length; k++) {
      if (leaders[k] == poolIndex) {
        return Optional.of(certsBySlot.get(slot)[k]);
      }
    }
    return Optional.empty(); // this pool did not lead this slot per the schedule
  }

  /** The epoch this schedule covers. */
  public long epoch() {
    return epoch;
  }

  /** Whether {@code slot} falls within this schedule's epoch {@code [fromSlot, toSlot)}. */
  public boolean covers(long slot) {
    return slot >= fromSlot && slot < toSlot;
  }

  /**
   * Whether {@code nonce} is byte-identical to the epoch nonce η this schedule was built with — the
   * guard {@link #certFor} enforces, exposed so the cache-status classifier can tell an η mismatch
   * (the cert would be recomputed) from other miss reasons without re-deriving the cert.
   */
  public boolean etaMatches(byte[] nonce) {
    return java.util.Arrays.equals(nonce, this.epochNonce);
  }

  /**
   * Whether pool {@code poolIndex} leads {@code slot} per this schedule (the cheap membership
   * test).
   */
  public boolean leads(long slot, int poolIndex) {
    int[] leaders = leadersBySlot.get(slot);
    if (leaders == null) {
      return false;
    }
    for (int p : leaders) {
      if (p == poolIndex) {
        return true;
      }
    }
    return false;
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

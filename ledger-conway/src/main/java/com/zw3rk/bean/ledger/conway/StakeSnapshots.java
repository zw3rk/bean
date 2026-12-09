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

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The three rotating stake snapshots — cardano-ledger's {@code SnapShots} {@code mark / set / go}
 * (plan 1b, step 3, {@code lode/plan/block-producer-readiness.md}). At each epoch boundary the
 * ledger freezes a new {@code mark} from the live state and shifts the others down; a snapshot thus
 * takes ~2 epochs to flow from {@code mark} to {@code go}.
 *
 * <p><b>Which snapshot drives leader election.</b> The pool distribution {@code nesPd} that governs
 * the VRF leader check in the current epoch is the aggregate of the <b>{@code set}</b> snapshot —
 * verified empirically against the Preview snapshot (259/259 pools reproduce {@code nesPd} exactly,
 * {@code lode/research/ledger/snapshot-format.md} line 183). Equivalently, the distribution active
 * in epoch {@code e} was frozen as {@code mark} at the boundary into epoch {@code e-1}, i.e. from
 * the live state two epoch boundaries ago — the ~2-epoch stake-activation delay.
 *
 * <p>So with the boundary into epoch {@code e} doing {@code go ← set; set ← mark; mark ← fresh}:
 * {@code pd(e) = distributionOf(set)}, {@code pd(e+1) = distributionOf(old mark)}, and {@code
 * pd(e+2)} is the first that depends on a {@code mark} this node froze itself. Bootstrapping from a
 * snapshot at epoch {@code E0}, {@code pd(E0)} and {@code pd(E0+1)} therefore come straight from
 * the loaded {@code set}/{@code mark} (cross-checkable against the node with no live computation),
 * while {@code pd(E0+2)} onward exercises the live freeze.
 *
 * <p><b>Not thread-safe.</b> Held under the {@code LedgerStateTracker} monitor like the rest of the
 * live ledger state.
 */
public final class StakeSnapshots {

  private StakeSnapshot mark;
  private StakeSnapshot set;
  private StakeSnapshot go;
  private long currentEpoch;

  /**
   * Seed the three snapshots loaded from a bootstrap snapshot, for operating in {@code
   * currentEpoch} (the snapshot's epoch). {@code pd(currentEpoch) = distributionOf(set)}.
   */
  public StakeSnapshots(
      StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long currentEpoch) {
    this.mark = mark;
    this.set = set;
    this.go = go;
    this.currentEpoch = currentEpoch;
  }

  /**
   * Cross an epoch boundary: the freshly frozen {@code newMark} becomes {@code mark}, the old
   * {@code mark} becomes {@code set} (so it governs leader election in the new epoch's successor),
   * the old {@code set} becomes {@code go}, and the current epoch advances by one.
   */
  public void rotate(StakeSnapshot newMark) {
    this.go = this.set;
    this.set = this.mark;
    this.mark = newMark;
    this.currentEpoch++;
  }

  /**
   * Restore the four fields wholesale (undo for {@link #rotate}, plan item 4): the snapshots are
   * immutable value objects, so this re-points to the pre-rotation triple and epoch.
   */
  public void restore(StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long currentEpoch) {
    this.mark = mark;
    this.set = set;
    this.go = go;
    this.currentEpoch = currentEpoch;
  }

  /**
   * The epoch this state currently operates in (leader election uses {@code distributionOf(set)}).
   */
  public long currentEpoch() {
    return currentEpoch;
  }

  /** The most recently frozen snapshot (governs leader election two epochs hence). */
  public StakeSnapshot mark() {
    return mark;
  }

  /** The snapshot governing leader election in the current epoch. */
  public StakeSnapshot set() {
    return set;
  }

  /** The oldest snapshot (used for the reward calculation of the epoch that just ended). */
  public StakeSnapshot go() {
    return go;
  }

  /**
   * The snapshot's total active stake, defaulted to 1 when the sum is 0 (cardano-ledger {@code
   * sumAllActiveStake}, {@code State/Stake.hs:156-159}: a {@code NonZero Coin}, used as the
   * denominator of every pool's ratio, {@code State/SnapShots.hs:207, 298-301}).
   */
  private static long totalActiveStake(Map<String, Long> byPool) {
    return Math.max(1L, byPool.values().stream().mapToLong(Long::longValue).sum());
  }

  /**
   * Aggregate a stake snapshot into the per-pool {@link PoolDistribution} — cardano-ledger's
   * {@code calculatePoolDistr} over the snapshot, the {@code nesPd} the VRF leader check AND the
   * Leios committee consume: sum each pool's delegated stake, and attach the pool's VRF key hash.
   *
   * <p><b>WP12 — the pool set is the snapshot's own.</b> Upstream filters by the snapshot's frozen
   * {@code ssStakePoolsSnapShot} (the pools registered at the freeze instant), never by the
   * current registration state — so a pool that retired after the freeze keeps its entry for the
   * epochs the snapshot governs, and a zero-stake pool with a delegator in the snapshot keeps a
   * {@code 0} entry ({@code spssNumDelegators > 0}). When the snapshot carries its frozen pool set
   * ({@link StakeSnapshot#poolVrfs}), that set is authoritative; {@code vrfByPool} (the live
   * registration map) is only the legacy fallback for snapshots that predate the frozen set
   * (bootstrap-loaded, old checkpoints). Dropping a member from the distribution shifts every
   * positional Leios {@code voter_id} above it (the live 38-vs-41 committee divergence).
   *
   * <p>The relative stake is the exact rational {@code poolStake / totalActiveStake}, where the
   * denominator is the sum over <em>all</em> pools' delegated stake (so each pool's σ is correct
   * even if a pool absent from the pool set is dropped — its stake still counts toward the
   * denominator, matching the ledger's {@code nesPd} total).
   */
  public static PoolDistribution distributionOf(
      StakeSnapshot snapshot, Map<String, byte[]> vrfByPool) {
    Map<String, byte[]> poolSet = snapshot.poolVrfs() != null ? snapshot.poolVrfs() : vrfByPool;
    Map<String, Long> byPool = snapshot.stakeByPool();
    long totalActiveStake = totalActiveStake(byPool);
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (Map.Entry<String, Long> e : byPool.entrySet()) {
      byte[] vrf = poolSet.get(e.getKey());
      if (vrf == null) {
        continue; // not registered at the freeze (or, legacy fallback: VRF unknown) — no nesPd entry
      }
      pools.add(
          new PoolDistribution.PoolStake(
              hex.parseHex(e.getKey()), vrf, e.getValue(), totalActiveStake, e.getValue()));
    }
    return new PoolDistribution(pools, totalActiveStake);
  }

  /**
   * Aggregate a stake snapshot into the Leios committee's <b>candidate</b> distribution
   * (L-CERT-SEATS) — distinct from {@link #distributionOf}, which mirrors {@code nesPd} for VRF
   * leader election.
   *
   * <p>Upstream builds the two from the same frozen {@code ssStakePoolsSnapShot} but with
   * different filters (cardano-ledger {@code d93c6546}): {@code calculatePoolDistr'} keeps a pool
   * only if {@code spssNumDelegators > 0} ({@code State/SnapShots.hs:654}), while {@code
   * mkSetSnapShot} seats the Leios committee from {@code leiosCandidates (ssStakePoolsSnapShot
   * msSnapShot)} with no such filter — {@code leiosCandidates}/{@code resetStakePoolsSnapShot}
   * map over EVERY registered pool of {@code psStakePools}, zero delegators and zero stake
   * included (alias {@code snapShotFromInstantStake}, {@code
   * SnapShots.hs:506-516,600-605,619-631}). {@code seatedLeiosCandidates} then seats by {@code
   * (Down stake, poolId)}, so an unstaked pool is seated last, never dropped ({@code
   * LeiosCommittee.hs:89-101}).
   *
   * <p>bean's frozen pool set ({@link StakeSnapshot#poolVrfs()}, or the live registration map for
   * a legacy source with none) already carries EVERY registered pool — {@link #distributionOf}
   * just never visits the ones absent from {@link StakeSnapshot#stakeByPool()} (no delegated
   * credential at all). This method visits the pool set directly instead, defaulting a pool's
   * stake to zero when {@code stakeByPool} has no entry for it, so every registered pool becomes
   * exactly one {@link PoolDistribution.PoolStake} candidate for the Leios seat selector to seat
   * (ADR-0009: that selector is a consensus-module concern, out of this module's reach) —
   * matching {@code leiosCandidates} precisely. The quorum denominator is the SAME {@code
   * totalActiveStake} {@link #distributionOf} computes (the sum of delegated stake only): a
   * zero-stake candidate contributes nothing to it, so adding one never changes the figure every
   * peer agrees on.
   */
  public static PoolDistribution leiosCandidateDistributionOf(
      StakeSnapshot snapshot, Map<String, byte[]> vrfByPool) {
    Map<String, byte[]> poolSet = snapshot.poolVrfs() != null ? snapshot.poolVrfs() : vrfByPool;
    Map<String, Long> byPool = snapshot.stakeByPool();
    long totalActiveStake = totalActiveStake(byPool);
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (Map.Entry<String, byte[]> e : poolSet.entrySet()) {
      long stake = byPool.getOrDefault(e.getKey(), 0L);
      pools.add(
          new PoolDistribution.PoolStake(
              hex.parseHex(e.getKey()), e.getValue(), stake, totalActiveStake, stake));
    }
    return new PoolDistribution(pools, totalActiveStake);
  }
}

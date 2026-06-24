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

import java.util.Optional;

/**
 * The hand-off contract from the live ledger-state subsystem (plan 1b/1c, {@code
 * lode/plan/block-producer-readiness.md}) to the consumers that need a per-epoch stake-pool
 * distribution: the Praos header validator's leader-VRF threshold check (plan phase 2, CONS-1) and
 * — once unified — the block producer's leader schedule (phase 6).
 *
 * <p>Today the header monitor uses the distribution loaded once from the bootstrap snapshot and
 * <em>pauses</em> at the first epoch boundary it crosses, because no per-epoch distribution is
 * maintained past the snapshot's epoch. This interface is the seam that removes that pause: the
 * live ledger-state tracker becomes the source, returning the distribution that governs leader
 * election <em>in the given epoch</em> (the ~2-epoch-delayed "active"/{@code set} snapshot — exact
 * mark/set/go wiring per {@code lode/research/ledger/snapshot-format.md}).
 *
 * <p><b>Deliberately non-breaking.</b> The result is {@link Optional}: while the maintaining
 * increments (incremental stake from the UTxO, the snapshot rotation) are still landing, an
 * implementation returns {@link Optional#empty()} for epochs it cannot yet produce, and the
 * consumer falls back to its current behaviour (the snapshot distribution / pausing) with no
 * change. A consumer must treat {@code empty} as "I cannot validate leadership for this epoch yet",
 * never as "no pools".
 */
public interface PoolDistributionSource {

  /**
   * The stake-pool distribution ({@code nesPd}) that governs Praos leader election in {@code
   * epoch}, or {@link Optional#empty()} if this source cannot yet derive it for that epoch.
   */
  Optional<PoolDistribution> poolDistributionForEpoch(long epoch);

  /**
   * The source's current epoch (its ledger-fold position), or {@link Long#MIN_VALUE} if it does not
   * track one. Lets a consumer attribute which snapshot supplies σ — the {@code set} ({@code epoch
   * == current}) or the {@code mark} ({@code epoch == current + 1}). Diagnostic / non-behavioural.
   */
  default long currentEpoch() {
    return Long.MIN_VALUE;
  }

  /**
   * #149: the highest epoch whose leadership σ is <b>settled and immutable</b> — its snapshot's
   * freeze point is beyond the rollback horizon, so no reorg can change it. This is the data-flow
   * frontier a consumer gates a leadership <em>reject</em> on: assert the leader-stake threshold
   * only for {@code headerEpoch <= leadershipSettledEpoch()}, and skip it (verify the σ-independent
   * ocert/KES/VRF chain only) beyond — otherwise a header-first follow that outruns the ledger's σ
   * settling during catch-up reads a not-yet-settled {@code mark} and false-rejects a canonical
   * block (banning every peer → wedge; see lode/research/consensus). The read is race-free: the
   * threshold is only ever evaluated against a σ this frontier has proven immutable.
   *
   * <p>Default {@link Long#MAX_VALUE} ⇒ "always settled": a static/snapshot source with no fold
   * race keeps today's always-assert behaviour. The live tracker returns {@code current} (the
   * always-deep {@code set}) advancing to {@code current + 1} once the {@code mark}'s freeze point
   * is stability-window deep.
   */
  default long leadershipSettledEpoch() {
    return Long.MAX_VALUE;
  }
}

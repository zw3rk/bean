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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The per-epoch <b>decentralisation parameter {@code d}</b> in force for a from-genesis reward
 * calculation — the input {@link LedgerAccountingProjection} threads into {@code ledger-conway}'s
 * reward formula ({@code Rewards.efficiency}'s {@code (1 − d)} factor) at each epoch boundary via
 * {@link com.zw3rk.bean.ledger.conway.LedgerState#setDecentralisation}.
 *
 * <p><b>Why this exists.</b> Shelley launched fully federated ({@code d = 1.0}: every block is a
 * BFT-overlay block, so stake pools earn nothing) and ramped {@code d} down to {@code 0} over the
 * decentralisation transition (one small step per epoch via on-chain protocol-parameter update
 * proposals); from Babbage on {@code d} is fixed at {@code 0}. The reward <em>formula</em> already
 * applies {@code d}, but the accounting projection seeds a single genesis {@code d} (via {@code
 * GenesisAccounting}, typically {@code 1.0}) and never updates it — so pre-Conway reward
 * <em>amounts</em> are wrong while {@code d} is frozen. This schedule supplies the effective {@code
 * d} per epoch to correct them.
 *
 * <p><b>Sourcing (first cut — documented).</b> The authoritative per-epoch {@code d} is the value
 * <em>enacted</em> by the update proposals the chain carried (pre-Conway tx-body key 6, folded to
 * the epoch boundary). That update-folding is owned by the in-flight staking-ledger-from-genesis
 * plan (#42); to avoid duplicating/forking it, this schedule accepts a <b>known {@code d}
 * schedule</b> (a step map of {@code firstEpoch → d}, or a constant) as a first cut. When #42's
 * update-fold lands, the enacted {@code d} can back this same interface with no projection change.
 * See {@code lode/plan/from-genesis-accounting-and-checkpoint.md} §W1-scope-decision and {@code
 * lode/plan/staking-ledger-from-genesis.md} #42.
 */
@FunctionalInterface
public interface DecentralisationSchedule {

  /**
   * The decentralisation parameter {@code d} in force for {@code epoch} — the epoch whose block
   * production is being rewarded at the boundary the projection is crossing. A monotone ramp {@code
   * 1.0 → 0} pre-Babbage; {@code 0} thereafter.
   */
  Ratio decentralisationForEpoch(long epoch);

  /** A constant {@code d} for every epoch (e.g. {@link Ratio#ZERO} for a Babbage-on chain). */
  static DecentralisationSchedule constant(Ratio d) {
    Objects.requireNonNull(d, "d");
    return epoch -> d;
  }

  /**
   * A step schedule: {@code d} takes the value of the greatest {@code firstEpoch} entry not after
   * the queried epoch (a left-continuous step function), so {@code steps} lists only the epochs at
   * which {@code d} <em>changed</em>. An epoch before the first entry uses the first entry's value
   * (the schedule is assumed defined from genesis). The map must be non-empty.
   *
   * @param steps {@code firstEpoch → d} at each step; keys are the epochs {@code d} changed
   */
  static DecentralisationSchedule ofSteps(NavigableMap<Long, Ratio> steps) {
    if (steps.isEmpty()) {
      throw new IllegalArgumentException("decentralisation step schedule must be non-empty");
    }
    // Defensive immutable copy so a later caller mutation cannot change the schedule.
    NavigableMap<Long, Ratio> copy = new TreeMap<>(steps);
    return epoch -> {
      var e = copy.floorEntry(epoch);
      return e != null ? e.getValue() : copy.firstEntry().getValue();
    };
  }
}

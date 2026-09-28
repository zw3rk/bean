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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One epoch-boundary sigma sample, taken after the tick and before the triggering block's
 * transactions.
 *
 * <p>Koios {@code epoch_info.active_stake} for the entered epoch is {@link #activeStake}: the
 * delegated total of the <em>set</em> snapshot. After the rotation into epoch E, {@code set} is the
 * mark frozen at the boundary into E−1, which is the distribution db-sync writes as {@code
 * epoch_stake} for E ({@code StakeDist.hs} slices {@code ssStakeMark} and tags it as the next
 * epoch). {@code totalActiveStake} is that delegated sum, not the sum of every credential: an
 * undelegated credential is in {@code credentialStake} and in no pool.
 *
 * <p>Haskell {@code RewardUpdate} signs ({@code PulsingReward.hs} {@code completeRupd}): {@code
 * deltaT = deltaT1}, {@code deltaR = invert(deltaR1) <> deltaR2}, {@code deltaF = invert(feesSS)}.
 * Bean stores the reserve term as a positive outflow and the fee term as {@code feesConsumed}, so
 * {@code dR = -deltaReservesOutflow} and {@code dF = -feesConsumed}.
 */
public final class SigmaOracleCapture {

  private static final System.Logger LOG = System.getLogger(SigmaOracleCapture.class.getName());

  private SigmaOracleCapture() {}

  public static Map<String, Object> boundary(
      long enteredEpoch,
      long slot,
      StakeSnapshot mark,
      StakeSnapshot set,
      StakeSnapshot go,
      Pots pots,
      RewardsCalculator.Result update,
      long proposalDeposits) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("enteredEpoch", enteredEpoch);
    row.put("slot", slot);
    row.put("proposalDeposits", proposalDeposits);
    Map<String, Object> potView = new LinkedHashMap<>();
    potView.put("treasury", pots.treasury());
    potView.put("reserves", pots.reserves());
    potView.put("fees", pots.fees());
    row.put("pots", potView);
    row.put("rewardUpdate", rewardView(update));
    Map<String, Object> snaps = new LinkedHashMap<>();
    snaps.put("mark", snapshotView(mark));
    snaps.put("set", snapshotView(set));
    snaps.put("go", snapshotView(go));
    row.put("snapshots", snaps);
    row.put("activeStakeSnapshot", "set");
    return row;
  }

  /** Koios {@code epoch_info.active_stake} for the entered epoch. */
  @SuppressWarnings("unchecked")
  public static long activeStake(Map<String, Object> boundary) {
    Map<String, Object> snaps = (Map<String, Object>) boundary.get("snapshots");
    Map<String, Object> set = (Map<String, Object>) snaps.get("set");
    return (Long) set.get("totalActiveStake");
  }

  private static Object rewardView(RewardsCalculator.Result update) {
    if (update == null) {
      return null;
    }
    long total = update.effectiveRewards();
    Map<String, Object> reward = new LinkedHashMap<>();
    reward.put("totalRewards", total);
    reward.put("dT", update.deltaTreasury());
    reward.put("dR", -update.deltaReserves());
    reward.put("dF", -update.feesConsumed());
    reward.put("deltaTreasury", update.deltaTreasury());
    reward.put("deltaReservesOutflow", update.deltaReserves());
    reward.put("feesConsumed", update.feesConsumed());
    return reward;
  }

  private static Map<String, Object> snapshotView(StakeSnapshot snap) {
    Map<String, Long> pools = new TreeMap<>();
    long credentialStake = 0L;
    if (snap != null) {
      pools.putAll(snap.stakeByPool());
      for (long stake : snap.stake().values()) {
        credentialStake = Math.addExact(credentialStake, stake);
      }
    }
    long delegated = 0L;
    for (long stake : pools.values()) {
      delegated = Math.addExact(delegated, stake);
    }
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("poolCount", pools.size());
    view.put("totalActiveStake", delegated);
    view.put("credentialStake", credentialStake);
    view.put("pools", pools);
    return view;
  }

  /** Collects one row per boundary the tracker crosses. */
  public static final class Recorder implements LedgerStateTracker.EpochBoundaryObserver {
    private final LedgerStateTracker tracker;
    private final List<Map<String, Object>> rows = new ArrayList<>();

    public Recorder(LedgerStateTracker tracker) {
      this.tracker = tracker;
    }

    @Override
    public void onBoundary(long enteredEpoch, long slot, RewardsCalculator.Result update) {
      LedgerState state = tracker.ledgerState();
      Pots pots = state.pots().orElseThrow(() -> new IllegalStateException("pots not seeded"));
      long deposits = 0L;
      for (LedgerState.ProposalDeposit deposit : state.proposalDeposits().values()) {
        deposits = Math.addExact(deposits, deposit.deposit());
      }
      StakeSnapshots snaps =
          state.stakeSnapshots().orElseThrow(() -> new IllegalStateException("no snapshots"));
      Map<String, Object> row =
          boundary(
              enteredEpoch, slot, snaps.mark(), snaps.set(), snaps.go(), pots, update, deposits);
      rows.add(row);
      LOG.log(
          System.Logger.Level.INFO,
          "sigma boundary epoch "
              + enteredEpoch
              + " setStake "
              + activeStake(row)
              + " reserves "
              + pots.reserves()
              + " treasury "
              + pots.treasury()
              + " fees "
              + pots.fees()
              + " proposalDeposits "
              + deposits);
    }

    public List<Map<String, Object>> rows() {
      return rows;
    }

    public Map<String, Object> document() {
      Map<String, Object> root = new LinkedHashMap<>();
      root.put("sampled", "after-boundary-before-block-transactions");
      root.put(
          "activeStake",
          "set snapshot delegated total; Koios epoch_info.active_stake of enteredEpoch");
      root.put(
          "rewardSigns",
          "dT = Haskell deltaT; dR = Haskell deltaR = -deltaReservesOutflow; "
              + "dF = Haskell deltaF = -feesConsumed");
      root.put("boundaries", rows.size());
      root.put("rows", rows);
      return root;
    }
  }
}

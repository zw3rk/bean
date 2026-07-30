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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.EpochHistory;
import com.zw3rk.bean.index.EpochTime;
import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.PoolDistributionView;
import java.util.Optional;

/**
 * Reshapes an epoch into cardanoscan.io's {@code /epoch/:x} shape. For the <b>current</b> epoch
 * ({@code set}) and the <b>next</b> ({@code mark}) the active stake + pool count come live from the
 * ledger-accounting projection's σ distribution; for a <b>past (settled)</b> epoch they — plus the
 * block count, transaction count, fees and rewards — come from the retained {@link EpochHistory}
 * snapshot ({@link LedgerAccountingHistory}). Epoch {@code startTime}/{@code endTime} come from the
 * genesis-derived {@link EpochTime} when one is installed on the projection (tasks&nbsp;#21/#64 —
 * era-aware, so served on mainnet's Byron-prefix schedule too); otherwise they are null-stubbed
 * (see {@link ScanStubs}).
 */
public final class ScanEpochApi {

  private final LedgerAccountingProjection
      accounting; // nullable — active stake stubbed when absent
  private final LedgerAccountingHistory
      history; // nullable — past-epoch aggregates stubbed when absent

  public ScanEpochApi(LedgerAccountingProjection accounting) {
    this(accounting, null);
  }

  public ScanEpochApi(LedgerAccountingProjection accounting, LedgerAccountingHistory history) {
    this.accounting = accounting;
    this.history = history;
  }

  /**
   * {@code /epoch/:x} + {@code /api/v1/epoch}: the epoch's active stake + pool count and, for a
   * settled past epoch, its retained block count / fees / rewards (still-deferred aggregates
   * stubbed).
   */
  public String epoch(long epochNo) {
    Json.Obj o = Json.obj().num("epoch", epochNo);
    boolean isCurrent = accountingAvailable() && accounting.currentEpoch() == epochNo;
    o.bool("isCurrent", isCurrent);

    Optional<EpochHistory> retained = retainedPast(epochNo);
    if (retained.isPresent()) {
      EpochHistory e = retained.get();
      o.num("activeStake", e.totalActiveStake())
          .num("poolCount", e.poolCount())
          .num("blockCount", e.blockCount())
          .num("txCount", e.txCount()) // #21: the retained per-epoch transaction count
          .num("fees", e.fees())
          .num("rewards", e.rewardsPaid());
      emitTimes(o, epochNo); // #21: genesis-derived start/end (stubbed when no EpochTime)
      ScanJson.accountingStaleness(o, accounting);
      return o.build();
    }

    // Current / next / not-yet-retained epoch: live active stake, block/tx/fee/reward totals still
    // stubbed (they are known only once the epoch has completed at the boundary tick).
    stakeAndPools(o, epochNo);
    ScanStubs.EPOCH.stub(o, "blockCount");
    ScanStubs.EPOCH.stub(o, "txCount");
    ScanStubs.EPOCH.stub(o, "fees");
    ScanStubs.EPOCH.stub(o, "rewards");
    emitTimes(o, epochNo); // #21: start/end are a pure function of the epoch number (or stubbed)
    // The σ distribution above comes from the accounting projection; flag a frozen (stale) tip.
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * Emit the epoch's {@code startTime}/{@code endTime} from the genesis-derived {@link EpochTime}
   * installed on the projection (tasks&nbsp;#21/#64) — a pure function of the epoch number, so
   * valid for current, next and past epochs alike. The clock is era-aware (uniform on the testnets,
   * Byron-prefix on mainnet), so both are served whenever a genesis wall-clock is wired; they stay
   * null-stubbed only when none is (no genesis).
   */
  private void emitTimes(Json.Obj o, long epochNo) {
    Optional<EpochTime> et = accountingAvailable() ? accounting.epochTime() : Optional.empty();
    if (et.isPresent()) {
      o.str("startTime", et.get().startOf(epochNo).toString())
          .str("endTime", et.get().endOf(epochNo).toString());
    } else {
      ScanStubs.EPOCH.stub(o, "startTime"); // needs genesis system-start + slot-length
      ScanStubs.EPOCH.stub(o, "endTime");
    }
  }

  /**
   * The retained snapshot for a genuinely <b>past</b> (settled) epoch — strictly below the
   * projection's current epoch, so it is served from history rather than live. A boundary that a
   * rollback reverts drops the epoch back to current (served live), so a served retained epoch is
   * always consistent with the chain (see {@link EpochHistory}).
   */
  private Optional<EpochHistory> retainedPast(long epochNo) {
    if (!accountingAvailable() || history == null || epochNo >= accounting.currentEpoch()) {
      return Optional.empty();
    }
    return history.epoch(epochNo);
  }

  /** {@code /epoch/latest}: the current epoch the ledger-accounting state is in. */
  public String current() {
    if (!accountingAvailable() || accounting.currentEpoch() < 0) {
      Json.Obj o = Json.obj().nul("epoch");
      ScanJson.accountingStaleness(o, accounting);
      return o.build();
    }
    return epoch(accounting.currentEpoch());
  }

  private void stakeAndPools(Json.Obj o, long epochNo) {
    if (!accountingAvailable()) {
      ScanStubs.EPOCH.stub(o, "activeStake");
      ScanStubs.EPOCH.stub(o, "poolCount");
      return;
    }
    Optional<PoolDistributionView> dist = accounting.poolDistributionForEpoch(epochNo);
    if (dist.isPresent()) {
      o.num("activeStake", dist.get().totalActiveStake())
          .num("poolCount", dist.get().pools().size());
    } else {
      // σ is retained only for the current + next epoch; historical distributions need retention.
      ScanStubs.EPOCH.stub(o, "activeStake");
      ScanStubs.EPOCH.stub(o, "poolCount");
    }
  }

  private boolean accountingAvailable() {
    return accounting != null && accounting.isAvailable();
  }
}

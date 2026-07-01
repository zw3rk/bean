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

import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.util.Optional;

/**
 * Reshapes an epoch into cardanoscan.io's {@code /epoch/:x} shape. The per-epoch <b>active
 * stake</b> + pool count come from the ledger-accounting projection's σ distribution (available for
 * the current epoch = {@code set} and the next = {@code mark}); the per-epoch aggregates (block/tx
 * counts, fees, rewards, start/end time) need the per-epoch history retention pass and are
 * null-stubbed (see {@link ScanStubs}).
 */
public final class ScanEpochApi {

  private final LedgerAccountingProjection
      accounting; // nullable — active stake stubbed when absent

  public ScanEpochApi(LedgerAccountingProjection accounting) {
    this.accounting = accounting;
  }

  /**
   * {@code /epoch/:x} + {@code /api/v1/epoch}: the epoch's active stake + pool count (+ stubbed
   * aggregates).
   */
  public String epoch(long epochNo) {
    Json.Obj o = Json.obj().num("epoch", epochNo);
    boolean isCurrent = accounting != null && accounting.currentEpoch() == epochNo;
    o.bool("isCurrent", isCurrent);
    stakeAndPools(o, epochNo);
    // Per-epoch aggregates need the history retention pass.
    ScanStubs.nul(o, "blockCount");
    ScanStubs.nul(o, "txCount");
    ScanStubs.nul(o, "fees");
    ScanStubs.nul(o, "rewards");
    ScanStubs.nul(o, "startTime");
    ScanStubs.nul(o, "endTime");
    return o.build();
  }

  /** {@code /epoch/latest}: the current epoch the ledger-accounting state is in. */
  public String current() {
    if (accounting == null || accounting.currentEpoch() < 0) {
      return Json.obj().nul("epoch").build();
    }
    return epoch(accounting.currentEpoch());
  }

  private void stakeAndPools(Json.Obj o, long epochNo) {
    if (accounting == null) {
      ScanStubs.nul(o, "activeStake");
      ScanStubs.nul(o, "poolCount");
      return;
    }
    Optional<PoolDistribution> dist = accounting.poolDistributionForEpoch(epochNo);
    if (dist.isPresent()) {
      o.num("activeStake", dist.get().totalActiveStake())
          .num("poolCount", dist.get().pools().size());
    } else {
      // σ is retained only for the current + next epoch; historical distributions need retention.
      ScanStubs.nul(o, "activeStake");
      ScanStubs.nul(o, "poolCount");
    }
  }
}

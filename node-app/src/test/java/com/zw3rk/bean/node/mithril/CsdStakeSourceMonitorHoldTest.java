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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * S2c: {@link CsdStakeSource#ofLedger} captures (epoch, mark) under the fold monitor and aggregates
 * the per-credential stake OUTSIDE it, so a fold is never stalled by a ~1.3M-credential pass.
 */
final class CsdStakeSourceMonitorHoldTest {

  private static byte[] filled(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A delegation map that records whether it was read while the fold monitor was held. */
  private static final class ProbingDelegations extends HashMap<Credential, byte[]> {
    private final Object monitor;
    final AtomicBoolean readUnderMonitor = new AtomicBoolean();

    ProbingDelegations(Object monitor) {
      this.monitor = monitor;
    }

    @Override
    public byte[] get(Object key) {
      if (Thread.holdsLock(monitor)) {
        readUnderMonitor.set(true);
      }
      return super.get(key);
    }
  }

  @Test
  void theAggregationRunsOutsideTheFoldMonitorAndKeepsTheResult() {
    Object monitor = new Object();
    ProbingDelegations delegations = new ProbingDelegations(monitor);
    Credential c1 = Credential.keyHash(filled(28, 1));
    Credential c2 = Credential.keyHash(filled(28, 2));
    delegations.put(c1, filled(28, 0xA1));
    delegations.put(c2, filled(28, 0xA1));
    StakeSnapshot mark = new StakeSnapshot(Map.of(c1, 30L, c2, 12L), delegations);
    StakeSnapshot other = new StakeSnapshot(Map.of(c1, 999L), Map.of(c1, filled(28, 0xA1)));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(mark, other, other, 659);

    CsdStakeSource src = CsdStakeSource.ofLedger(LedgerReadGate.over(monitor, () -> ls));
    Optional<Map<String, Long>> got = src.markSnapshot(659);

    assertEquals(Map.of(HexFormat.of().formatHex(filled(28, 0xA1)), 42L), got.orElseThrow());
    assertFalse(delegations.readUnderMonitor.get(), "aggregation must not hold the fold monitor");
    assertEquals(Optional.empty(), src.markSnapshot(660), "the epoch check stays in the read");
  }

  @Test
  void theTimerCoversOnlyTheMonitorHold() {
    Object monitor = new Object();
    LedgerState ls = new LedgerState();
    Credential c1 = Credential.keyHash(filled(28, 1));
    StakeSnapshot mark = new StakeSnapshot(Map.of(c1, 5L), Map.of(c1, filled(28, 0xA1)));
    ls.seedSnapshots(mark, mark, mark, 659);
    MithrilMetrics metrics = new MithrilMetrics(true);

    CsdStakeSource.ofLedger(LedgerReadGate.over(monitor, () -> ls), metrics).markSnapshot(659);

    assertTrue(
        metrics
                .timerSnapshot(
                    SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, MithrilMetrics.TimerName.MARK_READ)
                .count()
            == 1);
  }
}

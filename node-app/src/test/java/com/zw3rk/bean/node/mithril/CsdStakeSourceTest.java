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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link CsdStakeSource#ofLedger}: bean's {@code mark} entering epoch E, read through the same
 * {@link LedgerReadGate} the N2C staking queries use, {@code mark > 0} only (upstream {@code
 * pallas_observer.rs:213-235}).
 */
final class CsdStakeSourceTest {

  private static byte[] filled(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final String POOL_A = HexFormat.of().formatHex(filled(28, 0xA1));
  private static final String POOL_B = HexFormat.of().formatHex(filled(28, 0xB2));
  private static final String POOL_ZERO = HexFormat.of().formatHex(filled(28, 0xC3));

  /** Ledger at {@code epoch}: mark = A:30+12, B:7, ZERO:0 (a delegator holding no stake). */
  private static LedgerState ledgerAt(long epoch) {
    Credential c1 = Credential.keyHash(filled(28, 1));
    Credential c2 = Credential.keyHash(filled(28, 2));
    Credential c3 = Credential.keyHash(filled(28, 3));
    Credential c4 = Credential.keyHash(filled(28, 4));
    StakeSnapshot mark =
        new StakeSnapshot(
            Map.of(c1, 30L, c2, 12L, c3, 7L, c4, 0L),
            Map.of(
                c1,
                filled(28, 0xA1),
                c2,
                filled(28, 0xA1),
                c3,
                filled(28, 0xB2),
                c4,
                filled(28, 0xC3)));
    StakeSnapshot other = new StakeSnapshot(Map.of(c1, 999L), Map.of(c1, filled(28, 0xA1)));
    LedgerState s = new LedgerState();
    s.seedSnapshots(mark, other, other, epoch);
    return s;
  }

  @Test
  void returnsThePositiveMarkWhenTheLedgerIsExactlyAtTheEpoch() {
    LedgerState ls = ledgerAt(659);
    CsdStakeSource src = CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> ls));
    assertEquals(Optional.of(Map.of(POOL_A, 42L, POOL_B, 7L)), src.markSnapshot(659));
  }

  @Test
  void emptyWhenTheLedgerHasNotReachedOrHasPassedTheEpoch() {
    LedgerState ls = ledgerAt(659);
    CsdStakeSource src = CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> ls));
    assertEquals(Optional.empty(), src.markSnapshot(660), "boundary not folded yet");
    assertEquals(Optional.empty(), src.markSnapshot(658), "mark has rotated into set");
  }

  @Test
  void emptyWhenUnsyncedOrUnseeded() {
    assertEquals(
        Optional.empty(),
        CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> null)).markSnapshot(659));
    LedgerState unseeded = new LedgerState();
    assertEquals(
        Optional.empty(),
        CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> unseeded)).markSnapshot(659));
  }

  @Test
  void theReturnedMapIsAnImmutableCopy() {
    LedgerState ls = ledgerAt(659);
    Map<String, Long> m =
        CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> ls)).markSnapshot(659).orElseThrow();
    assertThrows(UnsupportedOperationException.class, () -> m.put(POOL_ZERO, 1L));
  }

  @Test
  void markReadyFollowsTheSameGateWithoutAggregating() {
    LedgerState ls = ledgerAt(659);
    CsdStakeSource src = CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> ls));
    assertEquals(true, src.markReady(659));
    assertEquals(false, src.markReady(660));
    assertEquals(false, src.markReady(658));
    assertEquals(
        false, CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> null)).markReady(659));
    LedgerState unseeded = new LedgerState();
    assertEquals(
        false, CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> unseeded)).markReady(659));
  }
}

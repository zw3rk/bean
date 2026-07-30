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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The index wrapper retains the public provider's completed-epoch view and overwrites it when a
 * rollback re-crosses the same boundary. Provider accounting, active-stake, and reward math are
 * pinned by {@code LedgerAccountingProviderTest}; this suite covers only the owner-local history
 * adapter.
 */
final class LedgerAccountingProjectionHistoryTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 86_400L;
  private static final long CONWAY_EPOCH = 6L;
  private static final long CONWAY_SLOT = CONWAY_EPOCH * EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);
  private static final String POOL_B_HEX = HEX.formatHex(POOL_B);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static IngestBlock block(
      long slot, int hashByte, long blockNo, int protocolMajor) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), protocolMajor, 0);
  }

  private static IngestBlock blockWithIssuer(long slot, int hashByte, long blockNo, byte[] issuer) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 9, 0, issuer);
  }

  private static LedgerAccountingProjection conwayAccounting() {
    LedgerAccountingProjection projection = AccountingProviderTestFixture.accounting();
    int[] protocolMajors = {0, 2, 3, 4, 5, 7, 9};
    for (int epoch = 0; epoch < protocolMajors.length; epoch++) {
      projection.apply(
          block(
              epoch * EPOCH,
              0x40 + epoch,
              epoch,
              protocolMajors[epoch]));
    }
    return projection;
  }

  @Test
  void retainsTheProvidersCompletedEpochBlocksAndPots() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = conwayAccounting().retainHistoryIn(history);

    p.apply(blockWithIssuer(CONWAY_SLOT + 1, 0xA1, 7, POOL_A));
    p.apply(blockWithIssuer(CONWAY_SLOT + 2, 0xA2, 8, POOL_A));
    p.apply(blockWithIssuer(CONWAY_SLOT + 3, 0xA3, 9, POOL_B));
    assertTrue(history.isEmpty(), "nothing retained until a boundary is crossed");

    p.apply(block(CONWAY_SLOT + EPOCH, 0xB1, 10, 9));
    assertEquals(CONWAY_EPOCH + 1, p.currentEpoch());

    EpochHistory settled = history.epoch(CONWAY_EPOCH).orElseThrow();
    assertEquals(0L, settled.totalActiveStake());
    assertEquals(0, settled.poolCount());
    assertTrue(settled.activeStakePerPool().isEmpty());
    assertEquals(2L, settled.blocksPerPool().get(POOL_A_HEX));
    assertEquals(1L, settled.blocksPerPool().get(POOL_B_HEX));
    assertEquals(3L, settled.blockCount());
    assertEquals(
        AccountingProviderTestFixture.MAX_SUPPLY
            - AccountingProviderTestFixture.GENESIS_CIRCULATION,
        settled.pots().treasury() + settled.pots().reserves());
    assertEquals(0L, settled.fees());
    assertEquals(0L, settled.rewardsPaid());
    assertEquals(CONWAY_EPOCH, history.latestEpoch().orElseThrow());
    assertFalse(history.contains(CONWAY_EPOCH + 1), "the in-progress epoch is not retained");
  }

  @Test
  void aRollbackThenReCrossingOverwritesTheSettledEpoch() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = conwayAccounting().retainHistoryIn(history);

    IngestBlock b1 = blockWithIssuer(CONWAY_SLOT + 1, 0xA1, 7, POOL_A);
    p.apply(b1);
    p.apply(block(CONWAY_SLOT + EPOCH, 0xB1, 8, 9));
    assertEquals(
        1L, history.epoch(CONWAY_EPOCH).orElseThrow().blocksPerPool().get(POOL_A_HEX));

    p.rollbackTo(b1.point());
    assertEquals(
        CONWAY_EPOCH, p.currentEpoch(), "rollback dropped into the just-completed epoch");
    p.apply(blockWithIssuer(CONWAY_SLOT + 2, 0xA2, 8, POOL_A));
    p.apply(block(CONWAY_SLOT + EPOCH + 1, 0xB2, 9, 9));

    assertEquals(
        2L, history.epoch(CONWAY_EPOCH).orElseThrow().blocksPerPool().get(POOL_A_HEX));
    assertEquals(1, history.size());
  }

  @Test
  void withoutAHistoryStoreNothingIsRetainedAndTheFoldStillRuns() {
    LedgerAccountingProjection p = conwayAccounting();
    p.apply(blockWithIssuer(CONWAY_SLOT + 1, 0xA1, 7, POOL_A));
    p.apply(block(CONWAY_SLOT + EPOCH, 0xB1, 8, 9));
    assertEquals(CONWAY_EPOCH + 1, p.currentEpoch());
    assertTrue(p.history().isEmpty(), "no history store installed");
  }
}

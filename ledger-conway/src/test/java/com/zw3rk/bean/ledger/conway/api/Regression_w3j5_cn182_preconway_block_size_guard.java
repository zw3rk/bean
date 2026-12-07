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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.PreConwayStateFixture;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CN182: a pre-Conway quorum winner is adopted only when {@code maxTxSize + maxBHSize < maxBBSize}
 * holds on the proposed parameters (cardano-ledger {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:236-243}, {@code votedFuturePParams});
 * otherwise nothing is adopted and the proposals are still cleared.
 */
final class Regression_w3j5_cn182_preconway_block_size_guard {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {2: 1000}}: maxBBSize 1000, below the genesis maxTxSize + maxBHSize. */
  private static final String TOO_SMALL_BLOCK = "a10219" + "03e8";

  /** {@code {2: 1000000}}: maxBBSize 1,000,000, above any genesis tx + header size. */
  private static final String ROOMY_BLOCK = "a1021a000f4240";

  private static String genesisKey(int i) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) i);
    return HEX.formatHex(hash);
  }

  private static final String[] GENESIS_KEYS = {
    genesisKey(1),
    genesisKey(2),
    genesisKey(3),
    genesisKey(4),
    genesisKey(5),
    genesisKey(6),
    genesisKey(7)
  };

  private static LedgerAccountingPreConwayState fold() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    String shelley =
        base.shelleyJson()
            .replace("\"securityParam\": 432,", "\"securityParam\": 2160,")
            .replace(
                "\"updateQuorum\": 5,",
                "\"updateQuorum\": 2, \"genDelegs\": "
                    + GenesisKeysFixture.genDelegsJson(
                        PreConwayStateFixture.FIRST_DELEGATE, GENESIS_KEYS)
                    + ",");
    assertNotEquals(base.shelleyJson(), shelley, "the fixture's updateQuorum was replaced");
    return LedgerAccountingGenesisSeed.seed(
            "BYRON",
            base.byronJson(),
            shelley,
            base.alonzoJson(),
            base.conwayJson(),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L))
        .preConway();
  }

  /** maxBBSize (array index 2) of the fold's current parameters. */
  private static long maxBBSize(LedgerAccountingPreConwayState fold) {
    CborReader r = new CborReader(MemorySegment.ofArray(fold.currentArray()));
    r.readArrayHeader();
    r.skipValue();
    r.skipValue();
    return r.readUInt();
  }

  /** Both genesis keys vote the same update (a quorum of two) and the boundary tallies it. */
  private static boolean voteAndTally(LedgerAccountingPreConwayState fold, String updateHex) {
    fold.observeBlockEra(2);
    for (int i = 0; i < 2; i++) {
      PreConwayFoldFixture.collect(
          fold,
          new Update(
              Map.of(genesisKey(i + 1), UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex))), 1L),
          10L + i,
          0L);
    }
    fold.atEpochBoundary(0L);
    return fold.atEpochBoundary(1L).winnerApplied();
  }

  /** (+) A winner that keeps tx + header below the block body size is adopted. */
  @Test
  void aConsistentWinnerIsAdopted() {
    LedgerAccountingPreConwayState fold = fold();
    assertTrue(voteAndTally(fold, ROOMY_BLOCK));
    assertEquals(1_000_000L, maxBBSize(fold));
  }

  /** (-) A quorum winner with tx + header >= block body size adopts nothing. */
  @Test
  void anInconsistentWinnerIsNotAdopted() {
    LedgerAccountingPreConwayState fold = fold();
    long before = maxBBSize(fold);
    assertFalse(voteAndTally(fold, TOO_SMALL_BLOCK), "CN182: Ppup.hs:236 guard");
    assertEquals(before, maxBBSize(fold), "the parameters are unchanged");
  }

  /** The guard itself: strict inequality on the three sizes. */
  @Test
  void theGuardIsStrict() {
    byte[] ok = array(10, 20, 31); // 10 + 20 < 31
    byte[] equal = array(10, 20, 30);
    assertTrue(LedgerAccountingPreConwayState.blockSizesConsistent(ok));
    assertFalse(LedgerAccountingPreConwayState.blockSizesConsistent(equal));
  }

  private static byte[] array(long tx, long bh, long bb) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(5)
        .writeUInt(1)
        .writeUInt(1)
        .writeUInt(bb)
        .writeUInt(tx)
        .writeUInt(bh)
        .toByteArray();
  }
}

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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWNER 2026-11-02, "align to tip+1": the mempool judges validity at the successor of its tip, so
 * the boot hands it that tip before the first admission ({@link MempoolBoot#seedMempoolReadiness}).
 * Without the seed a from-genesis restart over a stored chain judged at Origin (slot 0) until its
 * first followed block.
 */
final class Regression_mempool_validity_clock_seeded_at_boot {

  @TempDir Path dir;

  @Test
  void aStoredChainSeedsTheTipAndTheLiveViewsPointWins() {
    try (ChainDb chain = Ws56GenesisChainFixtures.chain(dir.resolve("c"))) {
      long tip = chain.tip().orElseThrow().slotNo();
      Mempool fromChain = Mempool.witnessesValid(1 << 20);
      MempoolBoot.seedMempoolReadiness(fromChain, chain, null, false, null);
      assertEquals(tip + 1, fromChain.currentSlot(), "no live view: the chain tip");

      Mempool fromView = Mempool.witnessesValid(1 << 20);
      MempoolBoot.seedMempoolReadiness(
          fromView, chain, null, true, new LedgerPoint(tip - 5, new byte[32]));
      assertEquals(tip - 4, fromView.currentSlot(), "the state the mempool validates against");
      assertFalse(fromView.wallClockWired());
    }
  }

  @Test
  void anEmptyChainStaysAtOrigin() {
    try (ChainDb empty = Ws56GenesisChainFixtures.chain(dir.resolve("e"), 0)) {
      Mempool m = Mempool.witnessesValid(1 << 20);
      MempoolBoot.seedMempoolReadiness(m, empty, null, true, Mempool.ORIGIN);
      assertEquals(0L, m.currentSlot(), "Origin judges at minimumPossibleSlotNo");
      // A genesis-seeded view may report slot 0; an empty store is still Origin.
      Mempool g = Mempool.witnessesValid(1 << 20);
      MempoolBoot.seedMempoolReadiness(g, empty, null, true, new LedgerPoint(0L, new byte[32]));
      assertEquals(0L, g.currentSlot(), "not judged at 1 before the first block");
    }
  }
}

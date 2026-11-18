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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * issue#1: LocalTxMonitor serves a held transaction under the <b>mempool's</b> era, as upstream
 * does: its mempool holds every transaction in the ledger's era ({@code applyHelper} injects the
 * validated tx at the ledger's index, ouroboros-consensus {@code 0ce94ef21} {@code
 * HardFork/Combinator/Mempool.hs:523}; across a fork {@code rematchValidatedTxs} moves the held txs
 * into the new era, {@code InjectTxs.hs:69-208}). It used to label each tx by its stored shape
 * ({@code GenTx.eraIndexOf}), so a tx admitted on a Conway tip in its 4-element Conway shape kept
 * the Conway arm after the tip crossed into Dijkstra.
 */
final class Regression_issue1_txmonitor_labels_by_the_mempool_era {

  @AfterEach
  void restore() {
    Era.enableDijkstra(true);
  }

  private static Mempool holding(String label) {
    Era.enableDijkstra(true); // a --leios process
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    HistoricalEraFixtures.ChainTx t = HistoricalEraFixtures.chainTx(label);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(t.tx(), true));
    return mempool;
  }

  @Test
  @DisplayName("(+) a tx held on a Conway tip is served as Conway")
  void onAConwayTipItIsConway() {
    LocalTxMonitorHandler.Snapshot s = new MempoolTxMonitor(holding("conway-payment")).snapshot();
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x06, (byte) 0xd8, 0x18}, Arrays.copyOf(s.txs().get(0), 4));
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x06, 0x58, 0x20}, Arrays.copyOf(s.txIds().get(0), 4));
  }

  @Test
  @DisplayName(
      "(+) once the tip is Dijkstra, the held tx is served as Dijkstra, whatever its shape")
  void afterTheForkItIsDijkstra() {
    Mempool mempool = holding("conway-payment");
    mempool.setDijkstraTip(() -> true);
    LocalTxMonitorHandler.Snapshot s = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(1, s.txs().size());
    assertEquals(0x07, s.txs().get(0)[1], "GenTx arm");
    assertEquals(0x07, s.txIds().get(0)[1], "GenTxId arm");
  }
}

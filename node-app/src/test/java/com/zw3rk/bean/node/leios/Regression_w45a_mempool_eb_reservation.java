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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * w45a: the mempool's EB reservation is upstream's {@code ebCapacityTxMeasure} (Mempool.hs:
 * 1010-1012): {@code sizeEbTx} while the keyed seats reach tau = 3/4, zero (Praos sizing) when
 * they cannot. Unlike the forge gate it has no side effects.
 */
final class Regression_w45a_mempool_eb_reservation {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static LeiosProducerService service(long keyedStake, long keylessStake) {
    byte[] p0 = pool(1);
    byte[] p1 = pool(2);
    long total = keyedStake + keylessStake;
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.distribution(
                List.of(
                    LeiosTestStake.keyed(p0, keyedStake, total),
                    LeiosTestStake.keyless(p1, keylessStake, total)),
                total),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            Mempool.witnessesValid(1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void aReachableQuorumReservesTheEndorserBlock() {
    LeiosProducerService svc = service(75, 25); // 75/100 == 3/4: the >= boundary
    assertEquals(PARAMS.sizeEbTx(), svc.mempoolEbReservationAt(500));
    assertEquals(PARAMS.sizeRb(), svc.rankingBlockBytesAt(500));
  }

  @Test
  void anUnreachableQuorumReservesNothingAndMovesNoMetric() {
    LeiosProducerService svc = service(74, 26); // 74/100 < 3/4
    assertEquals(0L, svc.mempoolEbReservationAt(500), "Praos fallback");
    assertEquals(0, svc.ebsHeldNoReachableQuorum(), "pure read: no forge-gate counter moved");
    svc.setEbRequiresReachableQuorum(false);
    assertEquals(PARAMS.sizeEbTx(), svc.mempoolEbReservationAt(500), "gate off: as before w45");
  }
}

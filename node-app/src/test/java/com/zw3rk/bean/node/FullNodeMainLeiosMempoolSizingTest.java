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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import org.junit.jupiter.api.Test;

/**
 * The Leios mempool byte budget follows the <b>protocol parameters</b>, not a compiled constant —
 * {@code prototype-2026w38}'s "the mempool is now sized from the protocol parameters, including the
 * endorser block limits" ({@code consensus#2280}).
 *
 * <p><b>Why this matters.</b> CIP-0164 §9 requires a producer to hold a Ranking Block's
 * <em>and</em> its Endorser Block's transactions in flight, i.e. {@code 2·(S_RB + S_EB-tx)} —
 * {@link LeiosParams#minMempoolBytes()}. Since {@code prototype-2026w36} the endorser block limits
 * are <b>governed</b>: {@code maxEndorserBlockTxsSize} can be raised without a node release. A
 * compiled budget therefore silently becomes the binding constraint the moment governance raises
 * the limit past it, and the mempool starts bounding endorser block fill — the exact failure w38
 * removes upstream (and the reason operators had to set {@code MempoolCapacityBytesOverride} by
 * hand).
 *
 * <p><b>The floor stays.</b> bean runs many pools in one process and the pinned {@link
 * FullNodeMain#LEIOS_MEMPOOL_BYTES} is far above the spec minimum on today's magic-164 parameters.
 * Sizing to the minimum <em>exactly</em> would shrink the live budget by an order of magnitude, so
 * the pin is kept as a floor and the parameters raise it — never lower it.
 */
final class FullNodeMainLeiosMempoolSizingTest {

  /** The compiled floor, restated here so a silent change to the constant fails a test. */
  private static final long PINNED = 24_090_112L;

  /**
   * magic-164 as deployed (2026-09-21): {@code maxBlockBodySize=90112} from the shelley genesis and
   * {@code maxEndorserBlockTxsSize=1000000} from the dijkstra genesis.
   */
  private static LeiosParams liveMagic164() {
    return new LeiosParams(1, 4, 7, 90_112, 100_000, 1_000_000, 1, 1, 3, 4);
  }

  /** The same network after governance raises {@code maxEndorserBlockTxsSize} to 20 MB. */
  private static LeiosParams governanceRaisedEbTxLimit() {
    return new LeiosParams(1, 4, 7, 90_112, 100_000, 20_000_000, 1, 1, 3, 4);
  }

  @Test
  void liveParametersKeepThePinnedFloor() {
    LeiosParams live = liveMagic164();
    // Sanity: on the deployed parameters the spec minimum really is far below the pin, so this
    // arm is asserting "no change on the live network", not a coincidence.
    assertEquals(2L * (90_112 + 1_000_000), live.minMempoolBytes());
    assertTrue(live.minMempoolBytes() < PINNED, "live floor must sit below the pin");

    assertEquals(PINNED, FullNodeMain.leiosMempoolBytes(live));
  }

  @Test
  void aRaisedEndorserBlockTxLimitRaisesTheBudget() {
    LeiosParams raised = governanceRaisedEbTxLimit();
    long required = 2L * (90_112 + 20_000_000);
    assertEquals(required, raised.minMempoolBytes());
    assertTrue(required > PINNED, "this arm only means anything above the pin");

    // The regression: a compiled budget would answer PINNED here and bound endorser block fill.
    assertEquals(required, FullNodeMain.leiosMempoolBytes(raised));
  }

  @Test
  void theBudgetNeverFallsBelowTheSpecMinimum() {
    for (LeiosParams p : new LeiosParams[] {liveMagic164(), governanceRaisedEbTxLimit()}) {
      assertTrue(
          FullNodeMain.leiosMempoolBytes(p) >= p.minMempoolBytes(),
          "CIP-0164 §9 requires 2·(S_RB + S_EB-tx); got " + FullNodeMain.leiosMempoolBytes(p));
    }
  }
}

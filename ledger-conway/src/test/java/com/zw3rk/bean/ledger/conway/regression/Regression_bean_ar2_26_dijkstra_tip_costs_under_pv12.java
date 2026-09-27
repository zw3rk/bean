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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

/**
 * <b>BEAN-AR2-26, the unseeded half</b> — a mempool on a Dijkstra tip costs Plutus scripts under
 * protocol version 12.
 *
 * <p>Upstream pins each era's protocol-version range ({@code
 * Cardano/Ledger/Internal/Definition/Era.hs}: {@code ProtVerLow DijkstraEra = 12}, {@code
 * ProtVerHigh DijkstraEra = 12}), so a Dijkstra tip IS enacted major 12. bean's mempool took the
 * major only from the opt-in recurring-enact sink, which a from-genesis magic-164 producer never
 * runs: it stayed at the compiled-in PV11 while the chain ran PV12, so admission costed V1/V2
 * scripts under a different cost-model variant than the network applies.
 */
final class Regression_bean_ar2_26_dijkstra_tip_costs_under_pv12 {

  /** (−) A Dijkstra tip overrides a stale (genesis PV11) major. */
  @Test
  void aDijkstraTipMeansProtocolMajorTwelve() {
    Mempool m = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    m.setProtocolMajor(11); // the magic-164 shelley genesis version
    m.setDijkstraTip(() -> true);
    assertEquals(12, m.protocolMajor());
  }

  /** (+) Off a Dijkstra tip the seeded/enacted major stands (Conway spans 9..11). */
  @Test
  void aConwayTipKeepsTheEnactedMajor() {
    Mempool m = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    m.setProtocolMajor(10);
    m.setDijkstraTip(() -> false);
    assertEquals(10, m.protocolMajor());
  }
}

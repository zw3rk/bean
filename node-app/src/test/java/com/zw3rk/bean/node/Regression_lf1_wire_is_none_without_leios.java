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

import org.junit.jupiter.api.Test;

/**
 * LF1 step 3 (gate G3): the Leios wire is {@code NONE} without {@code --leios}. The default was
 * {@code CIP} on every network, so a node with no Leios flag — mainnet, PreProd and Preview
 * included — opened the {@code eb-txs} store and wrapped its folds in the endorser-block sinks,
 * everything {@code leiosWire != NONE} gates.
 *
 * <p><b>The upstream rule.</b> A stock node runs no Leios mini-protocol and no endorser-block
 * machinery outside an experimental-hard-fork configuration: cardano-node 11.0.1 enables the era
 * after Conway only under {@code ExperimentalHardForksEnabled} ({@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}), and its node-to-node protocol set
 * has no Leios protocol. The Dijkstra era window is the same in both ledger trees ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:140-141} at the pin
 * {@code a8202cd7f3}, {@code :139-140} at {@code cardano-ledger-conway-1.22.1.0}).
 */
final class Regression_lf1_wire_is_none_without_leios {

  /** (−) No flag: no Leios wire, on any network. */
  @Test
  void withoutTheFlagTheWireIsNone() {
    for (String network : new String[] {"mainnet", "preprod", "preview", "leios"}) {
      assertEquals(
          NodeConfig.LeiosWire.NONE,
          NodeConfig.parse(new String[] {"--network", network}).leiosWire(),
          network);
    }
  }

  /** (+) With the flag the default stays CIP and an explicit wire is honoured, as before. */
  @Test
  void withTheFlagTheWireIsAsBefore() {
    assertEquals(
        NodeConfig.LeiosWire.CIP,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios"}).leiosWire());
    assertEquals(
        NodeConfig.LeiosWire.DEMO,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios", "--leios-wire", "demo"})
            .leiosWire());
    assertEquals(
        NodeConfig.LeiosWire.NONE,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios", "--leios-wire", "none"})
            .leiosWire());
  }
}

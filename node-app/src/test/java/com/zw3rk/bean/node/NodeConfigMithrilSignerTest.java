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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The {@code --mithril-sign} / {@code --mithril-aggregator} / {@code --mithril-party-id} flags. */
final class NodeConfigMithrilSignerTest {

  @Test
  void mithrilSigningIsOffByDefault() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preprod"});
    assertFalse(c.mithrilSign(), "the signer is off unless explicitly enabled (owner-gated)");
    assertNull(c.mithrilAggregator(), "no default aggregator");
    assertNull(c.mithrilPartyId(), "no default party id");
  }

  @Test
  void flagsAreParsed() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {
              "--mithril-sign",
              "--mithril-aggregator",
              "https://aggregator.release-preprod.api.mithril.network/aggregator",
              "--mithril-party-id",
              "pool1uzsnj4eu37efwm0trm6nggwvq23nl7894wsnpq6pqp2eu0xdm9x"
            });
    assertTrue(c.mithrilSign());
    assertEquals(
        "https://aggregator.release-preprod.api.mithril.network/aggregator", c.mithrilAggregator());
    assertEquals(
        "pool1uzsnj4eu37efwm0trm6nggwvq23nl7894wsnpq6pqp2eu0xdm9x", c.mithrilPartyId());
  }
}

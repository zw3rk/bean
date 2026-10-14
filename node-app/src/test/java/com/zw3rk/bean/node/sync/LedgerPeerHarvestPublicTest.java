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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/**
 * A relay an on-chain pool registration names must not steer the node at a non-routable address.
 * This is bean peer-selection hygiene (no Haskell ledger rule: the ledger accepts any IPv4 in a
 * {@code single_host_addr} relay, cardano-ledger Cardano.Ledger.BaseTypes / PoolParams; the dial
 * policy is ours, as in {@code PublicAddressFilter}).
 */
final class LedgerPeerHarvestPublicTest {

  @Test
  void loopbackPrivateAndLinkLocalLiteralsAreNotDialable() {
    for (String bad :
        new String[] {
          "10.0.0.1:3001", "127.0.0.1:3001", "169.254.169.254:80", "192.168.1.5:3001",
          "172.16.0.9:3001", "0.0.0.0:3001", "100.64.0.1:3001", "localhost:3001"
        }) {
      assertNull(LedgerPeerHarvest.parse(bad), "should reject '" + bad + "'");
    }
  }

  @Test
  void publicLiteralsAndDnsNamesStayDialable() {
    assertEquals(
        new FromGenesisSync.Peer("8.8.8.8", 3001), LedgerPeerHarvest.parse("8.8.8.8:3001"));
    assertEquals(
        new FromGenesisSync.Peer("relay.example.com", 3001),
        LedgerPeerHarvest.parse("relay.example.com:3001"));
  }
}

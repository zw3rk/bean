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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Harvesting dialable peers from pool-registration relays (the from-genesis ledger-peer source).
 */
final class LedgerPeerHarvestTest {

  // ---- parse: which relay strings become dialable peers --------------------------------------

  @Test
  void parsesIpv4AndDnsRelaysWithPorts() {
    assertEquals(
        new FromGenesisSync.Peer("1.2.3.4", 3001), LedgerPeerHarvest.parse("1.2.3.4:3001"));
    assertEquals(
        new FromGenesisSync.Peer("relay.kr-pool.io", 6000),
        LedgerPeerHarvest.parse("relay.kr-pool.io:6000"));
  }

  @Test
  void rejectsNonDialableRelays() {
    for (String bad :
        new String[] {
          null,
          "",
          "srv-only-host", // multi_host_name: no :port
          "host:abc", // non-numeric port
          "host:0", // port out of range
          "host:70000", // port out of range
          ":3001", // blank host
          "00112233445566778899aabbccddeeff:3001" // bare IPv6 (32 hex) — not dialable as-is
        }) {
      assertNull(LedgerPeerHarvest.parse(bad), "should reject '" + bad + "'");
    }
  }

  @Test
  void dialableDeduplicatesAndDropsNonDialable() {
    List<FromGenesisSync.Peer> peers =
        LedgerPeerHarvest.dialable(
            List.of(
                "1.2.3.4:3001",
                "1.2.3.4:3001", // dup
                "relay.io:3001",
                "srv-host", // dropped (no port)
                "host:bad")); // dropped (bad port)
    assertEquals(
        List.of(
            new FromGenesisSync.Peer("1.2.3.4", 3001), new FromGenesisSync.Peer("relay.io", 3001)),
        peers);
  }

  // ---- poolRelays: extraction from the certs the fold decodes --------------------------------

  @Test
  void extractsRelaysFromPoolRegistrationCertsOnly() {
    Transaction withPool =
        tx(
            new Certificates(
                0, 0, true, 0, 0, List.of(poolRegister("1.2.3.4:3001", "relay.kr.io:6000"))));
    Transaction noCerts = tx(Certificates.NONE);
    Transaction stakeRegOnly =
        tx(
            new Certificates(
                1,
                0,
                false,
                0,
                0,
                List.<Cert>of(new Cert.RegStaking(null, java.util.OptionalLong.empty()))));

    List<String> relays = LedgerPeerHarvest.poolRelays(List.of(withPool, noCerts, stakeRegOnly));
    assertEquals(List.of("1.2.3.4:3001", "relay.kr.io:6000"), relays);

    // and end-to-end: the harvested strings become two dialable peers
    assertEquals(2, LedgerPeerHarvest.dialable(relays).size());
    assertTrue(LedgerPeerHarvest.poolRelays(List.of(noCerts)).isEmpty());
  }

  private static Transaction tx(Certificates certs) {
    return new Transaction(new byte[32], List.of(), List.of(), 0L, 0L, 0L, certs);
  }

  private static Cert.PoolRegister poolRegister(String... relays) {
    return new Cert.PoolRegister(
        new byte[28], new byte[32], null, 0L, 0L, 0.0, new byte[0], List.of(), List.of(relays));
  }
}

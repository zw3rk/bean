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
package com.zw3rk.bean.node.deploy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J2: the deploy gate refuses bad arguments and a truncated Koios reply cleanly. */
final class Regression_w3_j2_deploy_gate_check {

  private static final String TXID = "ab".repeat(32);

  // ---- AD128 ----

  @Test
  void ad128_txInMustBeA32ByteIdAndANonNegativeIndex() {
    assertEquals(32, DeployGateCheckMain.parseTxIn(TXID + "#0").length); // (+)
    assertEquals(32, DeployGateCheckMain.parseTxIn(TXID + "#65535").length);
    for (String bad : new String[] {"abcd#0", TXID + "#-1", TXID + "#65536", TXID, TXID + "#x"}) {
      assertThrows(IllegalArgumentException.class, () -> DeployGateCheckMain.parseTxIn(bad), bad);
    }
  }

  // ---- AD130 (and AD128 through run) ----

  @Test
  void ad130_trailingFlagBadNumberAndBadTxInAreUsageExits() throws Exception {
    assertEquals(2, DeployGateCheckMain.run(new String[] {"check", "--socket"}));
    assertEquals(2, DeployGateCheckMain.run(new String[] {"check", "--magic", "x"}));
    assertEquals(2, DeployGateCheckMain.run(new String[] {"check", "--era", "y"}));
    assertEquals(
        2,
        DeployGateCheckMain.run(
            new String[] {
              "check", "--socket", "/nonexistent/ad128.sock", "--stake-address", "s", "--tx-in", "abcd#0"
            }));
  }

  // ---- AD129 ----

  @Test
  void ad129_aReplyTruncatedInsideDatumHashIsACleanError() throws Exception {
    String truncated = "[{\"tx_index\":0,\"datum_hash\":\"ab";
    String whole = "[{\"tx_index\":0,\"datum_hash\":\"" + "cd".repeat(32) + "\"}]";
    String nullHash = "[{\"tx_index\":0,\"datum_hash\":null}]";
    String colonLast = "[{\"tx_index\":0,\"datum_hash\":";
    for (String body : new String[] {truncated, colonLast}) {
      try (Koios koios = new Koios(body)) {
        assertThrows(
            IllegalStateException.class,
            () -> DeployGateCheckMain.koiosDatumHash(koios.base(), TXID, 0),
            body);
      }
    }
    try (Koios koios = new Koios(whole)) { // (+)
      assertEquals("cd".repeat(32), DeployGateCheckMain.koiosDatumHash(koios.base(), TXID, 0));
    }
    try (Koios koios = new Koios(nullHash)) {
      assertNull(DeployGateCheckMain.koiosDatumHash(koios.base(), TXID, 0));
    }
  }

  /** A one-reply local HTTP server standing in for Koios. */
  private static final class Koios implements AutoCloseable {
    private final HttpServer server;

    Koios(String body) throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/tx_info",
          exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
          });
      server.start();
    }

    String base() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}

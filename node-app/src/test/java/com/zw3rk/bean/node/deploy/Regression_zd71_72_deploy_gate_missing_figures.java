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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD71: an agreed "no datum hash on either side" made the re-seed gate fail a healthy node. ZD72: a
 * Koios reply with no {@code rewards_available} figure read as 0, clearing or flagging a node
 * without comparing. (+) agreed absence is not affected; a present figure parses. (-) a hash on one
 * side only, or no hash anywhere, is affected; a missing or null figure is refused.
 */
final class Regression_zd71_72_deploy_gate_missing_figures {

  private static final String HASH = "11".repeat(32);

  @Test
  void anAgreedAbsenceOfAHashIsNotAffectedWhenAnotherSampleIsCompared() {
    assertEquals(
        DeployGateCheck.Status.NOT_AFFECTED,
        DeployGateCheck.datumHashes(
            List.of(
                new DeployGateCheck.DatumSample("aa#0", null, null),
                new DeployGateCheck.DatumSample("bb#0", HASH, HASH))));
  }

  @Test
  void aHashOnOneSideOnlyIsAffected() {
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.datumHashes(List.of(new DeployGateCheck.DatumSample("aa#0", HASH, null))));
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.datumHashes(List.of(new DeployGateCheck.DatumSample("aa#0", null, HASH))));
  }

  @Test
  void nothingComparedAtAllIsAffected() {
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.datumHashes(List.of(new DeployGateCheck.DatumSample("aa#0", null, null))));
  }

  private static long reward(String body) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/account_info",
        ex -> {
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, bytes.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
          }
        });
    server.start();
    try {
      return DeployGateCheckMain.koiosReward(
          "http://127.0.0.1:" + server.getAddress().getPort(), "stake_test1x", 1L);
    } finally {
      server.stop(0);
    }
  }

  @Test
  @Timeout(20)
  void aPresentFigureParsesInBothSpellings() throws Exception {
    assertEquals(5L, reward("[{\"rewards_available\":\"5\"}]"));
    assertEquals(7L, reward("[{\"rewards_available\": 7}]"));
  }

  @Test
  @Timeout(20)
  void aMissingOrNullFigureIsRefusedNotZero() {
    assertThrows(IllegalStateException.class, () -> reward("[]"));
    assertThrows(IllegalStateException.class, () -> reward("[{\"stake_address\":\"x\"}]"));
    assertThrows(IllegalStateException.class, () -> reward("[{\"rewards_available\":null}]"));
  }
}

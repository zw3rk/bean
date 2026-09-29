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

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS38 L1 — {@code DeployGateCheckMain.koiosReward} compared the node's WHOLE reward balance
 * ({@link DeployGateCheckMain#readReward}, the account's spendable balance from {@code query
 * stake-address-info}) against {@code account_reward_history}'s row for one epoch — that row is
 * only that epoch's INCREMENTAL credit, not the balance. An account that carries an earlier
 * unwithdrawn balance then makes a perfectly correct node read "high" against that one-epoch
 * figure, and the gate recommends a re-seed of a node that already matches the network. {@code
 * account_info}'s {@code rewards_available} is the account's whole spendable balance — the same
 * quantity the node answers — and must be the figure compared, not a fallback used only when the
 * history has nothing for the epoch.
 *
 * <p>Serves a local stub for both {@code account_reward_history} and {@code account_info}: the
 * history reply carries a small one-epoch credit while {@code account_info} carries the true
 * running balance, so a fix that still prefers history over {@code account_info} is caught here.
 */
final class Regression_feepot_koios_whole_balance_not_epoch_credit {

  private static final String STAKE =
      "stake_test1uz86kh6s2p4l8px379ysqa2z36uu7jz3erv3w5r2za63k6cx5zprd";
  private static final long EPOCH = 600L;

  private HttpServer server;
  private String base;

  /** Serves fixed bodies for both Koios endpoints the check calls. */
  private void serve(String historyBody, String infoBody) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/account_reward_history", exchangeRespondingWith(historyBody));
    server.createContext("/account_info", exchangeRespondingWith(infoBody));
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static com.sun.net.httpserver.HttpHandler exchangeRespondingWith(String body) {
    return ex -> {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, bytes.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(bytes);
      }
    };
  }

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  @Timeout(10)
  void anUnwithdrawnBalanceCarriedFromEarlierEpochsIsNotAffected() throws Exception {
    // account_reward_history: this epoch credited only 1_000_000 — the pre-fix code summed this
    // and returned it as "Koios expects".
    String history =
        "[{\"stake_address\":\""
            + STAKE
            + "\",\"spendable_epoch\":"
            + EPOCH
            + ",\"amount\":\"1000000\"}]";
    // account_info: the account's true running balance — never withdrawn, so it carries prior
    // epochs' credits too. This is what the node's readReward also answers.
    String info = "[{\"stake_address\":\"" + STAKE + "\",\"rewards_available\":\"5108859\"}]";
    serve(history, info);

    long koios = DeployGateCheckMain.koiosReward(base, STAKE, EPOCH);
    assertEquals(
        5_108_859L,
        koios,
        "the whole account_info balance must be compared, not one epoch's history credit");

    long node = 5_108_859L; // the node's whole spendable balance — correct, matches account_info
    assertEquals(
        DeployGateCheck.Status.NOT_AFFECTED,
        DeployGateCheck.rewards(List.of(new DeployGateCheck.RewardSample(STAKE, node, koios))));
  }

  @Test
  @Timeout(10)
  void aGenuineUndercreditIsAffected() throws Exception {
    String history =
        "[{\"stake_address\":\""
            + STAKE
            + "\",\"spendable_epoch\":"
            + EPOCH
            + ",\"amount\":\"1000000\"}]";
    String info = "[{\"stake_address\":\"" + STAKE + "\",\"rewards_available\":\"5108859\"}]";
    serve(history, info);

    long koios = DeployGateCheckMain.koiosReward(base, STAKE, EPOCH);
    long node = 5_106_000L; // short of account_info's whole balance — the real #204 wedge shape
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.rewards(List.of(new DeployGateCheck.RewardSample(STAKE, node, koios))));
  }
}

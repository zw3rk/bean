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
package com.zw3rk.bean.node.localclient.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import org.junit.jupiter.api.Test;

/**
 * N2C36-1: {@code GetStakeDistribution} (tag 5, the deprecated predecessor of {@code
 * GetStakeDistribution2} tag 37) must be answered, not tear down the connection.
 *
 * <p>Grounding: cardano-cli 10.11.1.0 {@code query stake-distribution} sends {@code QueryIfCurrent}
 * tag 5 ({@code [0, [0, [6, [5]]]]}); bean's file-backed dispatcher threw {@code
 * UnsupportedOperationException} ("Conway query tag 5 needs a loaded ledger (not yet served)")
 * and the server closed the mux, so the cli saw {@code BearerClosed}. Upstream decodes {@code (1,
 * 5)} as {@code GetStakeDistribution} (ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:164-165, :950}).
 *
 * <p>The tag-5 <em>shape</em> is covered by {@code Regression_n2c37_1_tag5_legacy_pool_distr_shape}:
 * the result type is the consensus-copy {@code PoolDistr} (a bare map, no trailing total), NOT the
 * tag-37 ledger 2-list — the fba3b0601 "identical shapes" assumption was disproven by a stock
 * cardano-node 11.0.1 oracle and corrected. This test keeps the wiring: tag 5 is served (empty
 * legacy form when unsynced), tag 37 keeps the new form, and a Dijkstra-era tag 5 stays an in-band
 * era mismatch.
 */
final class Regression_n2c36_1_tag5_stake_distribution_alias {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static LocalStateQueryDispatcher dispatcher() {
    return new LocalStateQueryDispatcher(
        2L, NodeQueryState.GENESIS, () -> Era.CONWAY, null, null, null, null, null);
  }

  /** The empty legacy {@code PoolDistr} (bare empty map) with the success envelope: {@code [1, {}]}. */
  private static final byte[] EMPTY_LEGACY_POOL_DISTR = hex("81 a0");

  /** The empty tag-37 {@code PoolDistr} 2-list with the success envelope: {@code [1, [{}, 1]]}. */
  private static final byte[] EMPTY_NEW_POOL_DISTR = hex("81 82 a0 01");

  @Test
  void tag5AnswersEmptyLegacyPoolDistr() {
    assertArrayEquals(
        EMPTY_LEGACY_POOL_DISTR,
        dispatcher().answer(hex("82 00 82 00 82 06 81 05")),
        "tag 5 (deprecated GetStakeDistribution) answers the empty legacy PoolDistr");
  }

  @Test
  void tag37KeepsNewForm() {
    assertArrayEquals(
        EMPTY_NEW_POOL_DISTR,
        dispatcher().answer(hex("82 00 82 00 82 06 81 18 25")),
        "tag 37 (GetStakeDistribution2) still answers the ledger 2-list form");
  }

  @Test
  void dijkstraTag5IsMismatchNotTeardown() {
    // Era 7 without --leios stays refused, in band: [[7, "Dijkstra"], [6, "Conway"]].
    byte[] out = dispatcher().answer(hex("82 00 82 00 82 07 81 05"));
    assertArrayEquals(
        hex("82 82 07 68 44696a6b73747261 82 06 66 436f6e776179"),
        out,
        "Dijkstra-era tag 5 is an in-band era mismatch, not a torn-down connection");
    assertEquals((byte) 0x82, out[0], "mismatch envelope, not the [1, ...] success envelope");
  }
}

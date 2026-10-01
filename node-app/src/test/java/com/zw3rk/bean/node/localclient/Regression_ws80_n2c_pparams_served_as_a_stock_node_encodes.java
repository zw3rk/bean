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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * WS80 (owner decision 2026-10-01, option C): {@code GetCurrentPParams} serves the protocol
 * parameters the way a stock node encodes them. Bean serves the snapshot's parameter array with
 * each enacted {@code ParameterChange} spliced in as the transaction's bytes ({@code
 * Enact.applyParameterChange}); a stock node answers {@code EncCBOR (PParams era)} of the decoded
 * parameters (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:203-209}; ouroboros-consensus {@code
 * 0ce94ef21} {@code Shelley/Ledger/Query.hs:1011}).
 */
class Regression_ws80_n2c_pparams_served_as_a_stock_node_encodes {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * A 31-field Conway array in the stock form, split at the cost models: the array of {@code
   * LocalStateQueryDispatcherTest} with {@code tau} reduced (2/10 there, 1/5 here).
   */
  private static final String BEFORE_COSTS =
      "981f182c1a00025ef51a0001600019400019044c1a001e84801a1dcd6500121901f4"
          + "d81e82030ad81e82031903e8d81e820105820a001a0a21fe801910d6";

  private static final String AFTER_COSTS =
      "82d81e82190241192710d81e821902d11a00989680"
          + "821a00d59f801b00000002540be400821a03b20b801b00000004a817c80019138818960385"
          + "d81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
          + "8ad81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
          + "d81e8218331864d81e8218331864d81e8218331864d81e8218331864d81e8218331864"
          + "001892061b000000174876e8001a1dcd650014";

  private static final String MIN_FEE_REF_SCRIPT = "d81e820f01";

  private static byte[] served(byte[] pparams) {
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public byte[] protocolParametersCbor() {
            return pparams;
          }
        };
    byte[] reply =
        new LocalStateQueryDispatcher(2, state, () -> Era.CONWAY)
            .answer(HEX.parseHex("820082008206" + "8103"));
    return reply;
  }

  /**
   * An enacted cost-model change: the update carries a definite list of 25 parameters, which {@code
   * applyParameterChange} splices in as held. A stock node encodes {@code CostModels} as {@code Map
   * Word8 [Int64]} and a list of more than 23 elements indefinite ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:446-451}, {@code :470-471};
   * {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:499-508}).
   */
  @Test
  void anEnactedCostModelIsServedAsAnIndefiniteList() {
    byte[] base = HEX.parseHex(BEFORE_COSTS + "a0" + AFTER_COSTS + MIN_FEE_REF_SCRIPT);
    String costs = "01".repeat(25);
    byte[] enacted = Enact.applyParameterChange(base, HEX.parseHex("a112a1029819" + costs));
    assertEquals(
        "81" + BEFORE_COSTS + "a1029f" + costs + "ff" + AFTER_COSTS + MIN_FEE_REF_SCRIPT,
        HEX.formatHex(served(enacted)));
  }

  /**
   * An enacted unit interval written unreduced ({@code 30/2}) is served reduced: the decoder builds
   * {@code n % d} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-167}).
   */
  @Test
  void anEnactedRationalIsServedReduced() {
    byte[] base = HEX.parseHex(BEFORE_COSTS + "a0" + AFTER_COSTS + MIN_FEE_REF_SCRIPT);
    byte[] enacted = Enact.applyParameterChange(base, HEX.parseHex("a11821d81e82181e02"));
    assertEquals(
        "81" + BEFORE_COSTS + "a0" + AFTER_COSTS + MIN_FEE_REF_SCRIPT,
        HEX.formatHex(served(enacted)));
  }

  /** Parameters already in the stock form are served unchanged (guard). */
  @Test
  void stockParametersAreServedUnchanged() {
    String stock = BEFORE_COSTS + "a0" + AFTER_COSTS + MIN_FEE_REF_SCRIPT;
    assertEquals("81" + stock, HEX.formatHex(served(HEX.parseHex(stock))));
  }

  /**
   * Bean's built-in default parameters (served before a snapshot is loaded) carry {@code tau} as
   * {@code 30([2, 10])}; a stock node holds the reduced {@code 1 % 5} and serves {@code 30([1,
   * 5])}.
   */
  @Test
  void theBuiltInDefaultIsServedWithReducedRationals() {
    byte[] reply =
        new LocalStateQueryDispatcher(2, NodeQueryState.GENESIS, () -> Era.CONWAY)
            .answer(HEX.parseHex("820082008206" + "8103"));
    assertEquals(
        "81" + BEFORE_COSTS + "a0" + AFTER_COSTS + MIN_FEE_REF_SCRIPT, HEX.formatHex(reply));
  }
}

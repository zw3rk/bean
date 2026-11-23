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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.PULSER_WAITS_THROUGH;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * GL11 (HARDEN review M1): a fold whose genesis starts at Babbage or later rewards without the
 * Shelley document's {@code d}. The pre-Conway array follows the blocks' era one translation per
 * boundary, so its shape lagged and its {@code d} (and the seeded reward parameters' {@code d})
 * reached the reward updates of the first epochs. Upstream {@code ppDG} is {@code minBound} from
 * Babbage (cardano-ledger {@code a8202cd7f3} {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/
 * PParams.hs:199}) and the reward update reads it from {@code prevPParams} ({@code
 * Shelley/LedgerState/PulsingReward.hs:120-133}).
 */
final class Regression_gl11_a_later_genesis_rewards_without_the_genesis_d {

  private static final Credential TARGET = key(0x31);
  private static final long ADA = 1_000_000L;

  private static byte[] mir(boolean fromReserves, Credential c, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(fromReserves ? 0 : 1)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(c.hash())
        .writeInt(coin)
        .toByteArray();
  }

  private static byte[] transfer(boolean fromReserves, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(fromReserves ? 0 : 1)
        .writeUInt(coin)
        .toByteArray();
  }

  /**
   * A genesis at protocol major 7 (Babbage from slot 0; leios-164 starts at 11) with genesis {@code
   * d = 4/5} pays exactly what the same genesis with {@code d = 0} pays: from Babbage {@code d}
   * does not exist ({@code ppDG = minBound}). Before the fix the fold rewarded epochs 0..3 with the
   * genesis {@code d}, which forces the efficiency to 1: treasury per boundary [0, 9.0e12, ...]
   * against [0, 0, 40000, ...].
   */
  @Test
  void aLaterGenesisRewardsWithoutTheGenesisD() {
    List<Long> high = treasuries(new GenesisFoldChain(7, "0.8"));
    List<Long> zero = treasuries(new GenesisFoldChain(7, "0"));
    assertEquals(zero, high, "treasury per boundary (genesis d 0 vs 4/5, major 7)");
  }

  private static List<Long> treasuries(GenesisFoldChain chain) {
    List<Long> out = new ArrayList<>();
    for (long epoch = 0; epoch < 5; epoch++) {
      chain.block(epoch, 10L, null, chain.tx(null, 0L));
      chain.block(epoch, PULSER_WAITS_THROUGH + 1L, null);
      out.add(chain.provider().state().pots().orElseThrow().treasury());
    }
    return out;
  }
}

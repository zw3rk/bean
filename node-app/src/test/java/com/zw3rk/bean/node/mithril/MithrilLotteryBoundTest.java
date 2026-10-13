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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An aggregator-supplied lottery index count {@code m} is bounded. There is no Haskell rule: the
 * Mithril STM lottery lives in mithril-stm, not cardano-ledger (a8202cd7f3 / conway-1.22.1.0 have
 * no counterpart). The defect class is resource exhaustion: with phi_f = 1 every index wins, so an
 * unbounded m grows the winner list until the heap is gone.
 */
final class MithrilLotteryBoundTest {

  private static byte[] bytes(int n, int v) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) v);
    return b;
  }

  @Test
  @Timeout(30)
  void hugeMIsRefusedBeforeTheLotteryLoopRuns() {
    byte[] sk = bytes(32, 7);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilBls.createSingleSignature(
                sk, bytes(8, 1), bytes(32, 2), Long.MAX_VALUE, 1.0, 100, 100));
  }

  @Test
  @Timeout(30)
  void epochSettingsWithHugeMAreRefusedAtParse() {
    Map<String, Object> json =
        Map.of(
            "epoch",
            5L,
            "signer_registration_protocol",
            Map.of("k", 10L, "m", Long.MAX_VALUE, "phi_f", 1.0));
    assertThrows(
        IllegalArgumentException.class, () -> SignerAggregatorClient.EpochSettings.parse(json));
  }

  @Test
  @Timeout(60)
  void mainnetLikeParametersStillSign() {
    assertTrue(
        MithrilBls.createSingleSignature(
                bytes(32, 7), bytes(8, 1), bytes(32, 2), 256, 0.8, 100, 100)
            .isPresent());
    assertTrue(new SignerAggregatorClient.ProtocolParams(2422, 20973, 0.2).m() == 20973);
  }
}

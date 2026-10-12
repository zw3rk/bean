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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.witsPair;

import org.junit.jupiter.api.Test;

/**
 * A vkey witness {@code [vkey, signature]} is a 32-byte Ed25519 key and a 64-byte signature ({@code
 * WitVKey.hs:106-109}; {@code DecCBOR.hs:527-541} {@code decodeFixedSized}, via {@code
 * Ed25519.hs:324-327, :351-354}). Bootstrap witnesses are not touched here (their gate is the
 * owner's). Hand-built; mirrors {@code
 * dijkstra:transaction_witness_set/invalid-zap-2/00024-1a3746fb7fb3e7ff}.
 */
final class VkeyWitnessSizeBoundTest {

  @Test
  void aVkeyOrSignatureOfTheWrongSizeIsRefused() {
    for (int n : new int[] {0, 1, 31, 33}) {
      assertBounded(
          witsPair(
              "vkey of " + n + " bytes",
              "dijkstra:transaction_witness_set/invalid-zap-2/00024-1a3746fb7fb3e7ff",
              cat(hex("a1008182"), h(32), h(64)),
              cat(hex("a1008182"), h(n), h(64))));
    }
    for (int n : new int[] {0, 63, 65}) {
      assertBounded(
          witsPair(
              "signature of " + n + " bytes",
              "-",
              cat(hex("a1008182"), h(32), h(64)),
              cat(hex("a1008182"), h(32), h(n))));
    }
  }
}

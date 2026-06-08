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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

/**
 * Golden result bytes for the LocalStateQuery queries {@code cardano-cli query tip}/{@code utxo}
 * fire, pinning the dispatcher's encodings to the ouroboros-consensus wire format (and to the live
 * cardano-cli cross-check). Query envelopes: top-level {@code [1]}/{@code [2]}/{@code [3]} and
 * {@code [0, blockQuery]}; HardFork {@code [2, hfq]} QueryHardFork / {@code [0, ns]} QueryIfCurrent.
 */
final class LocalStateQueryDispatcherTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private final LocalStateQueryDispatcher preview = new LocalStateQueryDispatcher(2);

  @Test
  void systemStartIsPreviewGenesisDate() {
    // GetSystemStart query [1]; result [year, dayOfYear, picos] = [2022, 298, 0] (2022-10-25 UTC).
    assertArrayEquals(hex("83 19 07 e6 19 01 2a 00"), preview.answer(hex("81 01")));
  }

  @Test
  void chainPointAndBlockNoAreOrigin() {
    assertArrayEquals(hex("80"), preview.answer(hex("81 03"))); // GetChainPoint = GenesisPoint []
    assertArrayEquals(hex("81 00"), preview.answer(hex("81 02"))); // GetChainBlockNo = Origin [0]
  }

  @Test
  void currentEraIsConwayBare() {
    // BlockQuery [0,…] → QueryHardFork [2,…] → GetCurrentEra [1] ⇒ bare era index 6.
    assertArrayEquals(hex("06"), preview.answer(hex("82 00 82 02 81 01")));
  }

  @Test
  void interpreterIsAOneEraSummary() {
    // BlockQuery → QueryHardFork → GetInterpreter [0]; a one-era open-ended Summary.
    byte[] summary = preview.answer(hex("82 00 82 02 81 00"));
    // Summary(1 era) → EraSummary[start, end, params]; spot-check the structure prefix.
    assertArrayEquals(hex("81 83 83 00 00 00 f6"), java.util.Arrays.copyOf(summary, 7));
  }

  @Test
  void utxoByAddressIsEmptyWrappedInCurrentEraEnvelope() {
    // BlockQuery [0] → QueryIfCurrent [0] → encodeNS era 6 → GetUTxOByAddress [2,6,addrs(empty)].
    // Result = current-era envelope [1, <empty UTxO map>] = 81 a0.
    assertArrayEquals(hex("81 a0"), preview.answer(hex("82 00 82 00 82 06 82 06 80")));
  }
}

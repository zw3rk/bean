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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Round-trip tests for the testnet LeiosFetch demo codec (EB-body fetch path). */
final class DemoLeiosFetchTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void blockRequestRoundTrips() {
    var req = new DemoLeiosFetch.BlockRequest(new DemoPoint(123, h(1)));
    var back =
        assertInstanceOf(DemoLeiosFetch.BlockRequest.class, DemoLeiosFetch.decode(req.encode()));
    assertEquals(123, back.point().slot());
    assertArrayEquals(h(1), back.point().ebHash());
  }

  @Test
  void blockEbBodyRoundTrips() {
    var block =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(2), 256), new DemoLeiosFetch.TxRef(h(3), 16_777_216L)));
    var back = assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(block.encode()));
    assertEquals(2, back.references().size());
    assertEquals(256 + 16_777_216L, back.totalTxBytes());
    assertArrayEquals(h(2), back.references().get(0).txHash());
  }

  @Test
  void doneRoundTrips() {
    assertInstanceOf(
        DemoLeiosFetch.Done.class, DemoLeiosFetch.decode(new DemoLeiosFetch.Done().encode()));
  }
}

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

  @Test
  void selectFirstCoversIndices() {
    // 70 txs → chunk 0 (all 64 bits) + chunk 1 (low 6 bits).
    List<DemoLeiosFetch.ChunkBitmap> sel = DemoLeiosFetch.selectFirst(70);
    assertEquals(2, sel.size());
    assertEquals(0, sel.get(0).chunk());
    assertEquals(-1L, sel.get(0).bitmap()); // all 64 bits set
    assertEquals(1, sel.get(1).chunk());
    assertEquals((1L << 6) - 1, sel.get(1).bitmap());
  }

  @Test
  void blockTxsRequestRoundTripsViaIndefiniteBitmapMap() {
    var req =
        new DemoLeiosFetch.BlockTxsRequest(new DemoPoint(9, h(4)), DemoLeiosFetch.selectFirst(70));
    var back =
        assertInstanceOf(DemoLeiosFetch.BlockTxsRequest.class, DemoLeiosFetch.decode(req.encode()));
    assertEquals(9, back.point().slot());
    assertEquals(2, back.bitmaps().size());
    assertEquals(-1L, back.bitmaps().get(0).bitmap());
  }

  @Test
  void blockTxsRoundTrips() {
    var msg =
        new DemoLeiosFetch.BlockTxs(
            new DemoPoint(5, h(1)),
            List.of(new DemoLeiosFetch.ChunkBitmap(0, 0b101L)),
            List.of(new byte[] {1, 2, 3}, new byte[] {4, 5}));
    var back = assertInstanceOf(DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(msg.encode()));
    assertEquals(2, back.txs().size());
    assertArrayEquals(new byte[] {1, 2, 3}, back.txs().get(0));
    assertEquals(0b101L, back.bitmaps().get(0).bitmap());
  }

  @Test
  void encodesEbBodyTheTestnetWayWithFixedWord32Sizes() {
    // One entry { (0x01 * 32) => 5 } → encodeMapLen(1)=0xa1, encodeBytes(32)=0x5820 + 32×0x01,
    // encodeWord32(5)=0x1a 00 00 00 05 (always 4-byte, NOT the canonical 0x05).
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0x01);
    var block = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(hash, 5)));
    byte[] body = block.ebBytes();
    byte[] expected = new byte[1 + 2 + 32 + 5];
    expected[0] = (byte) 0xa1; // map(1)
    expected[1] = 0x58; // bytes, 1-byte length follows
    expected[2] = 0x20; // length 32
    java.util.Arrays.fill(expected, 3, 35, (byte) 0x01);
    expected[35] = 0x1a; // uint32 marker
    expected[39] = 0x05; // fixed 4-byte big-endian size = 5
    assertArrayEquals(expected, body, "EB body must match the testnet encodeLeiosEb byte-for-byte");
    assertEquals(32, block.computeEbHash().length); // Blake2b-256 over exactly those bytes
  }
}

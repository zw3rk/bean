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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W42-1: {@link WireGeneration#W42} keeps the rc-2026w41 limits and tag tables. {@code
 * MsgLeiosBlockTxs} splits in W42-2. A W36 golden is re-checked here so a shared {@code case W41,
 * W42} cannot move the W36 bytes.
 */
final class WireGenerationW42SharesW41Test {

  private static final HexFormat HEX = HexFormat.of();

  private static final DemoPoint POINT = new DemoPoint(9, filled(32, (byte) 0xAB));

  /** W36 {@code MsgLeiosBlockRequest}, the same bytes {@code DemoLeiosFetchW41Test} pins. */
  private static final String W36_BLOCK_REQUEST = "8200" + "8209" + "5820" + "ab".repeat(32);

  @Test
  void w42KeepsTheW41CeilingsAndOrdersAfterIt() {
    assertTrue(WireGeneration.W42.atLeast(WireGeneration.W41));
    assertTrue(WireGeneration.W42.atLeast(WireGeneration.W42));
    assertTrue(WireGeneration.W41.atLeast(WireGeneration.W36));
    assertFalse(WireGeneration.W36.atLeast(WireGeneration.W41));
    assertFalse(WireGeneration.W41.atLeast(WireGeneration.W42));
    assertEquals(WireGeneration.W41.maxTxsPerEb(), WireGeneration.W42.maxTxsPerEb());
    assertEquals(WireGeneration.W41.minTxsPerEb(), WireGeneration.W42.minTxsPerEb());
    assertEquals(WireGeneration.W41.maxBitmapEntries(), WireGeneration.W42.maxBitmapEntries());
    assertEquals(
        WireGeneration.W41.maxBlockMessageBytes(), WireGeneration.W42.maxBlockMessageBytes());
    assertEquals(
        WireGeneration.W41.maxBlockTxsMessageBytes(), WireGeneration.W42.maxBlockTxsMessageBytes());
  }

  @Test
  void fetchMessagesEncodeTheSameOnW42AsOnW41() {
    List<DemoLeiosFetch> messages =
        List.of(
            new DemoLeiosFetch.Done(),
            new DemoLeiosFetch.BlockRequest(POINT),
            new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(filled(32, (byte) 0x01), 5))),
            new DemoLeiosFetch.BlockTxsRequest(
                POINT, List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xE000_0000_0000_0000L))),
            new DemoLeiosFetch.BlockTxs(
                POINT,
                List.of(new DemoLeiosFetch.ChunkBitmap(0, 0xC000_0000_0000_0000L)),
                List.of(new byte[] {1, 2}, new byte[] {3})));
    for (DemoLeiosFetch message : messages) {
      byte[] w41 = message.encode(WireGeneration.W41);
      byte[] w42 = message.encode(WireGeneration.W42);
      assertArrayEquals(w41, w42, message.getClass().getSimpleName());
      assertArrayEquals(message.encode(), message.encode(WireGeneration.W36));
      assertArrayEquals(
          w42, DemoLeiosFetch.decode(w42, WireGeneration.W42).encode(WireGeneration.W42));
      assertArrayEquals(
          w41, DemoLeiosFetch.decode(w42, WireGeneration.W41).encode(WireGeneration.W41));
    }
    DemoLeiosFetch.BlockRequest request = new DemoLeiosFetch.BlockRequest(POINT);
    assertEquals(W36_BLOCK_REQUEST, HEX.formatHex(request.encode()));
    assertEquals(W36_BLOCK_REQUEST, HEX.formatHex(request.encode(WireGeneration.W36)));
    assertNotEquals(W36_BLOCK_REQUEST, HEX.formatHex(request.encode(WireGeneration.W42)));
  }

  @Test
  void notifyQuitAndDoneEncodeTheSameOnW42AsOnW41() {
    for (DemoLeiosNotify message :
        List.of(
            new DemoLeiosNotify.Done(),
            new DemoLeiosNotify.Quit(),
            new DemoLeiosNotify.Canceled(),
            new DemoLeiosNotify.RequestNext())) {
      if (message instanceof DemoLeiosNotify.Quit || message instanceof DemoLeiosNotify.Canceled) {
        assertThrows(IllegalArgumentException.class, () -> message.encode(WireGeneration.W36));
      }
      assertArrayEquals(
          message.encode(WireGeneration.W41),
          message.encode(WireGeneration.W42),
          message.getClass().getSimpleName());
      byte[] w42 = message.encode(WireGeneration.W42);
      assertArrayEquals(
          w42, DemoLeiosNotify.decode(w42, WireGeneration.W42).encode(WireGeneration.W42));
    }
    assertEquals("8105", HEX.formatHex(new DemoLeiosNotify.Done().encode()));
  }

  private static byte[] filled(int n, byte b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, b);
    return out;
  }
}

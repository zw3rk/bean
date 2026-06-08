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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Golden wire bytes for the LocalTxMonitor codec, pinning the framing to local-tx-monitor.cddl
 * (done 0 / acquire 1 / acquired 2 / release 3 / nextTx 5 / replyNextTx 6 / hasTx 7 / replyHasTx 8
 * / getSizes 9 / replyGetSizes 10). The {@code transaction}/{@code txId} payloads are opaque here.
 */
final class LocalTxMonitorCodecTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void messageBytes() {
    assertArrayEquals(hex("81 00"), LocalTxMonitor.done());
    assertArrayEquals(hex("81 01"), LocalTxMonitor.acquire());
    assertArrayEquals(hex("82 02 00"), LocalTxMonitor.acquired(0));
    assertArrayEquals(hex("81 03"), LocalTxMonitor.release());
    assertArrayEquals(hex("81 05"), LocalTxMonitor.nextTx());
    assertArrayEquals(hex("81 06"), LocalTxMonitor.replyNextTxNone());
    assertArrayEquals(hex("82 06 f6"), LocalTxMonitor.replyNextTx(hex("f6")));
    assertArrayEquals(hex("82 07 f6"), LocalTxMonitor.hasTx(hex("f6")));
    assertArrayEquals(hex("82 08 f5"), LocalTxMonitor.replyHasTx(true));
    assertArrayEquals(hex("82 08 f4"), LocalTxMonitor.replyHasTx(false));
    assertArrayEquals(hex("81 09"), LocalTxMonitor.getSizes());
    assertArrayEquals(hex("82 0a 83 00 00 00"), LocalTxMonitor.replyGetSizes(0, 0, 0));
  }

  @Test
  void decodes() {
    // [6] (exhausted) vs [6, tx]: the empty-vs-present distinction is by array length.
    assertNull(((LocalTxMonitorMessage.ReplyNextTx) decode("81 06")).txCbor());
    assertArrayEquals(hex("f6"), ((LocalTxMonitorMessage.ReplyNextTx) decode("82 06 f6")).txCbor());

    assertEquals(42, ((LocalTxMonitorMessage.Acquired) decode("82 02 18 2a")).slotNo());
    assertTrue(((LocalTxMonitorMessage.ReplyHasTx) decode("82 08 f5")).present());
    assertInstanceOf(LocalTxMonitorMessage.GetSizes.class, decode("81 09"));

    LocalTxMonitorMessage.ReplyGetSizes sizes =
        (LocalTxMonitorMessage.ReplyGetSizes) decode("82 0a 83 1a 00 20 00 00 18 aa 02");
    assertEquals(0x200000, sizes.capacityBytes());
    assertEquals(0xaa, sizes.sizeBytes());
    assertEquals(2, sizes.numberOfTxs());
  }

  private static LocalTxMonitorMessage decode(String h) {
    return LocalTxMonitor.decode(new CborReader(MemorySegment.ofArray(hex(h))));
  }
}

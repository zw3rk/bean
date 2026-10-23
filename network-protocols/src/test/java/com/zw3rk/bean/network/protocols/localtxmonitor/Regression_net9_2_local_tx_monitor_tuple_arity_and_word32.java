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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code NET9-2}: {@link LocalTxMonitor#decode} ignored the inner tuple length
 * in {@code ReplyGetSizes} ({@code case 10}, must be 3) and in each {@code ReplyGetMeasures} map
 * entry ({@code case 12}, must be 2), and accepted {@code Word32} counters above {@code
 * 0xFFFF_FFFFL}.
 */
final class Regression_net9_2_local_tx_monitor_tuple_arity_and_word32 {

  private static LocalTxMonitorMessage decode(byte[] wire) {
    return LocalTxMonitor.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  @Test
  void replyGetSizesRejectsWrongTupleArity() {
    // (-) pre-fix the 4-element tuple decoded fine (the extra element was silently ignored);
    // (+) it is a protocol violation.
    byte[] wire =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(10)
            .writeArrayHeader(4)
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(wire));
  }

  @Test
  void replyGetSizesRejectsWord32Overflow() {
    // (-) pre-fix 2^32 decoded as a capacity; (+) Word32 bounds are enforced on all three.
    byte[] wire =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(10)
            .writeArrayHeader(3)
            .writeUInt(0x1_0000_0000L)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(wire));
  }

  @Test
  void replyGetMeasuresRejectsWord32TxCountAndWrongPairArity() {
    // (-) pre-fix both decoded fine; (+) both are protocol violations.
    byte[] badCount =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(12)
            .writeUInt(0x1_0000_0000L)
            .writeMapHeader(0)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(badCount));

    byte[] badPair =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(12)
            .writeUInt(1)
            .writeMapHeader(1)
            .writeText("a")
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(badPair));
  }

  @Test
  void validRepliesStillDecode() {
    // (+) valid behaviour on both sides of the fix, including the Word32 boundary 0xFFFFFFFF.
    LocalTxMonitorMessage sizes = decode(LocalTxMonitor.replyGetSizes(10, 20, 30));
    assertTrue(
        sizes instanceof LocalTxMonitorMessage.ReplyGetSizes r
            && r.capacityBytes() == 10
            && r.sizeBytes() == 20
            && r.numberOfTxs() == 30);

    byte[] maxWord32 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(10)
            .writeArrayHeader(3)
            .writeUInt(0xFFFF_FFFFL)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertTrue(decode(maxWord32) instanceof LocalTxMonitorMessage.ReplyGetSizes);

    LocalTxMonitorMessage measures =
        decode(
            LocalTxMonitor.replyGetMeasures(
                7, List.of(new LocalTxMonitorMessage.Measure("a", 1, 2))));
    assertTrue(
        measures instanceof LocalTxMonitorMessage.ReplyGetMeasures r
            && r.txCount() == 7
            && r.measures().size() == 1);
    assertEquals("a", ((LocalTxMonitorMessage.ReplyGetMeasures) measures).measures().get(0).name());
  }
}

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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * ZD148: a wire slot >= 2^63 reads back negative from {@code readUInt}; {@code readPoint} turned
 * that into an untyped IllegalArgumentException from {@code Point}'s constructor. It is now a
 * typed {@link ProtocolException}. ZD149: {@code millisToNanos} wrapped negative for a huge
 * idle-timeout override, which {@code MuxChannel.receive} reads as "no deadline"; it now saturates.
 */
final class Regression_zd148_149_point_slot_range_and_idle_overflow {

  private static Point read(byte[] cbor) {
    return ChainSync.readPoint(new CborReader(MemorySegment.ofArray(cbor)));
  }

  /** {@code [slot, h'01']} with the slot written as an 8-byte uint (0x1b). */
  private static byte[] pointWithSlot(long slot) {
    byte[] out = new byte[1 + 9 + 2];
    out[0] = (byte) 0x82;
    out[1] = 0x1b;
    for (int i = 0; i < 8; i++) {
      out[2 + i] = (byte) (slot >>> (56 - 8 * i));
    }
    out[10] = 0x41;
    out[11] = 0x01;
    return out;
  }

  @Test
  void aSlotAtTheSignedMaximumStillReads() {
    Point p = read(pointWithSlot(Long.MAX_VALUE));
    assertEquals(Long.MAX_VALUE, p.slotNo());
  }

  @Test
  void aSlotAbove2Pow63IsATypedProtocolException() {
    assertThrows(ProtocolException.class, () -> read(pointWithSlot(Long.MIN_VALUE)));
    assertThrows(ProtocolException.class, () -> read(pointWithSlot(-1L)));
  }

  @Test
  void hugeIdleOverridesSaturateInsteadOfWrapping() {
    long huge = 10_000_000_000_000L; // * 1_000_000 wraps negative
    assertTrue(ChainSyncResponder.millisToNanos(huge) > 0);
    assertTrue(ChainSyncResponder.millisToNanos(Long.MAX_VALUE) > 0);
  }

  @Test
  void ordinaryAndDisabledValuesAreUnchanged() {
    assertEquals(3_373_000_000_000L, ChainSyncResponder.millisToNanos(3_373_000L));
    assertEquals(0L, ChainSyncResponder.millisToNanos(0L));
    assertEquals(0L, ChainSyncResponder.millisToNanos(-5L));
  }
}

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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * AD102/AD183: a tip block number >= 2^63 is a typed fault, not a negative "behind" tip. AD103: a
 * Byron header whose epoch/slot overflows the absolute slot is a typed fault, not an untyped IAE.
 */
final class Regression_w3_ad102_103_183_tip_and_byron_ranges {

  private static void u64(ByteArrayOutputStream o, long v) {
    o.write(0x1b);
    for (int i = 0; i < 8; i++) {
      o.write((int) (v >>> (56 - 8 * i)));
    }
  }

  /** {@code [[], blockNo]}: origin point tip. */
  private static byte[] tipWithBlockNo(long blockNo) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.write(0x82);
    o.write(0x80);
    u64(o, blockNo);
    return o.toByteArray();
  }

  private static Tip readTip(byte[] cbor) {
    return ChainSync.readTip(new CborReader(MemorySegment.ofArray(cbor)));
  }

  // AD102 / AD183 (+)
  @Test
  void tipBlockNoAtSignedMaxAndZeroStillRead() {
    assertEquals(Long.MAX_VALUE, readTip(tipWithBlockNo(Long.MAX_VALUE)).blockNo());
    assertEquals(0L, readTip(tipWithBlockNo(0)).blockNo());
  }

  // AD102 / AD183 (-) and regression
  @Test
  void tipBlockNoAbove2Pow63IsTypedFault() {
    assertThrows(ProtocolException.class, () -> readTip(tipWithBlockNo(Long.MIN_VALUE)));
    assertThrows(ProtocolException.class, () -> readTip(tipWithBlockNo(-1L)));
  }

  /** Byron main header prefix with consensusData [[epoch, slot], pk, [diff], sig]. */
  private static byte[] byronHeader(long epoch, long slot) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.write(0x85); // 5-field header
    o.write(0x00); // protocolMagic
    o.write(0x58);
    o.write(32);
    o.write(new byte[32], 0, 32); // prevBlock
    o.write(0x00); // bodyProof
    o.write(0x84); // consensusData
    o.write(0x82);
    u64(o, epoch);
    u64(o, slot);
    o.write(0x40); // issuer pubkey (empty bytes)
    o.write(0x81);
    o.write(0x05); // difficulty [5]
    o.write(0x00); // blocksig
    o.write(0x00); // extraData
    return o.toByteArray();
  }

  // AD103 (+)
  @Test
  void ordinaryByronEpochSlotComputesAbsoluteSlot() {
    EraHeaderPoint p = EraHeaderPoint.fromByronHeader(1, byronHeader(3, 7), 21600);
    assertEquals(3L * 21600 + 7, p.slot());
  }

  // AD103 (-) and regression
  @Test
  void overflowingOrNegativeByronEpochIsTypedFault() {
    assertThrows(
        ProtocolException.class,
        () -> EraHeaderPoint.fromByronHeader(1, byronHeader(1L << 50, 0), 21600));
    assertThrows(
        ProtocolException.class,
        () -> EraHeaderPoint.fromByronHeader(1, byronHeader(Long.MIN_VALUE, 0), 21600));
    assertThrows(
        ProtocolException.class,
        () -> EraHeaderPoint.fromByronHeader(1, byronHeader(0, -1L), 21600));
  }
}

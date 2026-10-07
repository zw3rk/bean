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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * WS23. A hole vetoes epoch {@code e+1} when {@code hole + window < firstSlot(e+1)}, using the
 * fold's era window: {@code ceil(3k/f)} for Shelley through Babbage, {@code ceil(4k/f)} from
 * Conway. Epoch length 100, k = 2, f = 1/2, so the Babbage freeze is slot 88 and the Conway freeze
 * is slot 84. Slot 85 sits in that band. A block with no era word still vetoes.
 */
final class Regression_ws23_eta_babbage_window {

  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE1);

  /**
   * (−) Babbage hole at slot 85, later folded block at slot 90. The Conway window treats 85 as
   * post-freeze and serves epoch 1. The Babbage window still includes it in the candidate.
   */
  @Test
  void aBabbageHoleInsideTheThreeKWindowVetoesTheNextEpoch() {
    FromGenesisEpochNonce live = engine();
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(85, filled(0xB5)), babbageHole());
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    live.applyBlock(point(190, filled(0x04)), block(190, filled(0x04)));

    assertNull(
        live.forEpoch(1),
        "slot 85 + ceil(3k/f) is still before epoch 1, so the missing Babbage VRF taints η");
  }

  /**
   * (+) A Babbage hole after its own freeze, with a later folded block, does not veto the next
   * epoch. The candidate had already stopped tracking.
   */
  @Test
  void aBabbageHoleAfterItsOwnFreezeDoesNotVetoTheNextEpoch() {
    FromGenesisEpochNonce live = engine();
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(90, filled(0xB6)), babbageHole());
    live.applyBlock(point(95, filled(0x05)), block(95, filled(0x05)));
    live.applyBlock(point(190, filled(0x04)), block(190, filled(0x04)));

    assertNotNull(
        live.forEpoch(1),
        "slot 90 is after the Babbage freeze at 88 and slot 95 still supplies lab");
  }

  /** (−) No era word at all. Do not assume Conway: epoch 1 stays vetoed. */
  @Test
  void aHoleWithNoEraWordVetoesTheNextEpoch() {
    FromGenesisEpochNonce live = engine();
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(85, filled(0xFF)), new byte[] {(byte) 0xFF, 0x00, 0x13});
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    live.applyBlock(point(190, filled(0x04)), block(190, filled(0x04)));

    assertNull(live.forEpoch(1), "a hole with no era word vetoes; it is not a Conway post-freeze hole");
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(
        ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> 90L);
  }

  /** Arm 6. {@code BlockView} records the era and does not parse the body. */
  private static byte[] babbageHole() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.BABBAGE.blockArm())
        .writeUInt(0)
        .toByteArray();
  }

  private static LedgerPoint point(long slot, byte[] out) {
    return new LedgerPoint(slot, Blake2b.hash256(block(slot, out)));
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] block(long slot, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0)
            .writeUInt(slot);
    hb.writeNull();
    hb.writeBytes(fill(32, 0xC0))
        .writeBytes(fill(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(java.util.Arrays.copyOf(vrfOutput, 64)) // OutputVRF is 64 bytes
        .writeBytes(fill(80, 0x44))
        .writeUInt(0)
        .writeBytes(fill(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0);
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArr)
        .writeNull()
        .writeNull()
        .toByteArray();
  }
}

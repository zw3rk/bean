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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD158: a K-ETASWALLOW hole block (adopted, never folded) has no folded hash, so its re-delivery
 * on a reconnect used to be counted as a CON-16 same-slot equivocation. It is skipped as before,
 * but no longer raises the divergence counter or alarm; a genuine conflict at a folded slot still
 * does.
 */
final class Regression_zd158_hole_redelivery_is_not_an_equivocation {

  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled32(0xE0);

  private static byte[] filled32(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] vrf64(int b) {
    return fill(64, b);
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(
        ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given fields. */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter().writeArrayHeader(2).writeArrayHeader(10).writeUInt(0).writeUInt(slot);
    if (prevHashOrNull == null) {
      hb.writeNull();
    } else {
      hb.writeBytes(prevHashOrNull);
    }
    hb.writeBytes(fill(32, 0xC0))
        .writeBytes(fill(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(vrfOutput)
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

  private static void fold(FromGenesisEpochNonce e, long slot, byte[] prevHash, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, prevHash, vrfOutput);
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }


  /** A Shelley-era (arm 2) block this fold cannot read: recorded as a K-ETASWALLOW hole. */
  private static void foldUnreadableShelley(FromGenesisEpochNonce e, long slot) {
    byte[] block =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeArrayHeader(0).toByteArray();
    e.applyBlock(new LedgerPoint(slot, filled32(0x5A)), block);
  }

  @Test
  void aRedeliveredHoleBlockIsNotCountedAsADivergence() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    foldUnreadableShelley(e, 20); // hole at slot 20
    assertEquals(1, e.unfoldedBlocks(), "the unreadable block is recorded as a hole");
    fold(e, 30, null, vrf64(0x02)); // the chain moves on past the hole

    foldUnreadableShelley(e, 20); // reconnect re-delivers the hole block

    assertEquals(0L, e.divergentBlocks(), "a hole re-delivery is not an equivocation");
    assertEquals(1, e.unfoldedBlocks(), "the hole stays recorded (vetoes the taint) until healed");
  }

  @Test
  void aConflictAtAFoldedSlotNextToAHoleStillAlarms() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    foldUnreadableShelley(e, 20);
    fold(e, 30, null, vrf64(0x02));

    fold(e, 30, null, vrf64(0x03)); // different block at the folded slot 30

    assertEquals(1L, e.divergentBlocks());
  }

  @Test
  void aNonHoleSlotWithNoFoldedHashStillAlarms() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    fold(e, 30, null, vrf64(0x02));

    fold(e, 20, null, vrf64(0x03)); // never folded, not a hole: an out-of-order conflicting block

    assertEquals(1L, e.divergentBlocks());
  }

  @Test
  void aDifferentBlockAtTheHoleSlotIsStillCountedAsAnEquivocation() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    foldUnreadableShelley(e, 20); // hole block (hash 0x5A..) at slot 20
    fold(e, 30, null, vrf64(0x02));

    // A DIFFERENT unreadable block at the same slot: not the recorded hole block.
    byte[] other =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeArrayHeader(0).toByteArray();
    e.applyBlock(new LedgerPoint(20, filled32(0x5B)), other);

    assertEquals(1L, e.divergentBlocks(), "a different block at a hole slot is an equivocation");
    assertEquals(1, e.unfoldedBlocks());
  }
}

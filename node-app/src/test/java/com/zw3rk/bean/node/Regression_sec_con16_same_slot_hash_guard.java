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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CON-16 — the η fold's idempotency guard compares the block hash, not just the slot. A
 * re-delivered block is idempotent only when its hash matches the hash folded at its slot; a
 * conflicting block at an already-folded slot without an intervening rollback is a divergence alarm
 * (counted), never folded — folding it would double-count a VRF contribution into the
 * evolving/candidate nonce and corrupt η, while the old slot-only guard silently ignored it.
 */
final class Regression_sec_con16_same_slot_hash_guard {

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

  @Test
  void aRedeliveredBlockIsIdempotent() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    byte[] projected = e.nextEpochNonce();

    fold(e, 10, null, vrf64(0x01)); // byte-identical re-delivery (catch-up/live overlap)

    assertEquals(0L, e.divergentBlocks(), "a same-hash re-delivery is not a divergence");
    assertArrayEquals(projected, e.nextEpochNonce(), "the re-delivery folds nothing");
  }

  @Test
  void aConflictingBlockAtAFoldedSlotAlarmsAndNeverFolds() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));
    byte[] projected = e.nextEpochNonce();

    fold(e, 10, null, vrf64(0x02)); // same slot, different block, no rollback

    assertEquals(1L, e.divergentBlocks(), "the conflict is recorded, not silently ignored");
    assertArrayEquals(projected, e.nextEpochNonce(), "the conflicting contribution never enters η");
    assertEquals(0, e.currentEpoch(), "no phantom epoch motion");
  }

  @Test
  void rollbackThenReapplyIsNotADivergence() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, vrf64(0x01));

    e.rollbackTo(new LedgerPoint(5, filled32(0x99)));
    fold(e, 10, null, vrf64(0x02)); // the winning branch's block at the reopened slot

    assertEquals(0L, e.divergentBlocks(), "post-rollback re-application is legitimate");
    assertEquals(0, e.currentEpoch());
  }
}

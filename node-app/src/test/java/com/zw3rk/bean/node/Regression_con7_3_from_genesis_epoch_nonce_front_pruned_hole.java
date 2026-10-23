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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON7-3: rebuilding (or refolding) from a front-pruned store records a hole. A store that no
 * longer holds the genesis prefix — snapshot-bootstrapped or pruned below the oldest retained block
 * — is missing every earlier block's VRF contribution, so the refolded η is not the canonical
 * nonce. Pre-fix the rebuild folded the retained suffix and served it as η with no hole, so the
 * node would forge against a prefix-less nonce the network rejects.
 */
final class Regression_con7_3_from_genesis_epoch_nonce_front_pruned_hole {

  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(32, 0xE0);

  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Dijkstra ranking block with a 10-field Praos header (as {@code FromGenesisEpochNonceTest}).
   */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter().writeArrayHeader(2).writeArrayHeader(10).writeUInt(0).writeUInt(slot);
    if (prevHashOrNull == null) {
      hb.writeNull();
    } else {
      hb.writeBytes(prevHashOrNull);
    }
    hb.writeBytes(filled(32, 0xC0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(vrfOutput)
        .writeBytes(filled(80, 0x44))
        .writeUInt(0)
        .writeBytes(filled(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0);
    byte[] header = hb.writeBytes(filled(448, 0x77)).toByteArray();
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

  private static FromGenesisEpochNonce engine(ChainDb db) {
    return new FromGenesisEpochNonce(
        ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> db.tip().orElseThrow().slotNo());
  }

  /**
   * (−) A store whose oldest block is block 5 rebuilds with a hole. Pre-fix the suffix folded with
   * no hole recorded, serving a prefix-less η.
   */
  @Test
  void rebuildFromAFrontPrunedStoreRecordsAHole(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[] prev = new byte[0];
      for (long b = 5; b < 9; b++) {
        byte[] body = dijkstraBlock(10 + b, prev.length == 0 ? null : prev, vrf64((int) b));
        byte[] hash = Blake2b.hash256(body);
        db.addBlock(new ChainDb.Block(b, 10 + b, hash, prev, new byte[] {(byte) b}, body));
        prev = hash;
      }

      FromGenesisEpochNonce rebuilt = engine(db);
      long folded = rebuilt.rebuild(db);

      assertEquals(4L, folded, "all four retained blocks still fold");
      assertTrue(
          rebuilt.unfoldedBlocks() > 0,
          "a store starting at block 5 is missing the genesis prefix — η must carry a hole");
    }
  }

  /** (+) A store holding block 0 rebuilds with no hole. */
  @Test
  void rebuildFromAGenesisHoldingStoreRecordsNoHole(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[] prev = new byte[0];
      for (long b = 0; b < 4; b++) {
        byte[] body = dijkstraBlock(10 + b, prev.length == 0 ? null : prev, vrf64((int) b));
        byte[] hash = Blake2b.hash256(body);
        db.addBlock(new ChainDb.Block(b, 10 + b, hash, prev, new byte[] {(byte) b}, body));
        prev = hash;
      }

      FromGenesisEpochNonce rebuilt = engine(db);

      assertEquals(4L, rebuilt.rebuild(db), "all four blocks fold");
      assertEquals(0, rebuilt.unfoldedBlocks(), "a genesis-holding store leaves no hole");
    }
  }
}

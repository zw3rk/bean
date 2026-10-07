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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#119, live): the from-genesis nonce fold could not decode magic-164's <b>Dijkstra
 * (arm-8) blocks</b>. The first cut decoded via {@code SegwitBlock.decode}, which does NOT strip
 * the BlockFetch <b>tag-24</b> wrapper {@code #6.24(bstr .cbor block)} that <em>fetched</em> blocks
 * are stored with (bean's own <em>forged</em> blocks are stored bare). So on the live boot only 968
 * of 122536 blocks folded — the bare (forged) ones — and every fetched Dijkstra block threw
 * "malformed era block"; the derived η was bit-identical to the unevolved η₀.
 *
 * <p>The fix decodes via {@code BlockView} (the same decoder #117's CertState replay uses — it
 * strips the tag-24 wrapper and parses the Dijkstra 6-segment arm-8 ranking block) and folds from
 * the Praos header. This test drives the boot rebuild over a {@link ChainDb} of <b>tag-24-wrapped
 * Dijkstra</b> blocks crossing an epoch boundary: every block must fold and the epoch-1 η must be
 * the evolved network nonce, not η₀.
 */
final class Regression_119_dijkstra_tag24_block_nonce_fold_decode {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5; // window = ceil(4k/f) = 16

  private static final byte[] ETA0 = eta(0xE0);
  private static final byte[] OUT0 = vrf64(0x01);
  private static final byte[] OUT1 = vrf64(0x02);
  private static final byte[] OUTTAIL = vrf64(0x09);

  private static byte[] eta(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Dijkstra (arm-8) ranking block: 10-field Praos header + four Conway + two Leios segments. */
  private static byte[] dijkstraBlock(long slot, byte[] vrfOutput) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(fill(32, 0xC0))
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
            .writeUInt(0)
            .writeBytes(fill(448, 0x77))
            .toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra arm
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

  /**
   * Wrap a block in the BlockFetch tag-24 wrapper, as fetched (vs bare forged) blocks are stored.
   */
  private static byte[] fetched(long slot, byte[] vrfOutput) {
    return new CborWriter().writeCborInCbor(dijkstraBlock(slot, vrfOutput)).toByteArray();
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void tag24WrappedDijkstraBlocksFoldOnTheBootRebuild(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      // The local chain as the live node stores it: fetched (tag-24-wrapped) Dijkstra blocks.
      addStored(db, 0, 10, fetched(10, OUT0)); // epoch 0, pre-freeze
      addStored(db, 1, 50, fetched(50, OUT1)); // epoch 0, pre-freeze
      addStored(db, 2, 130, fetched(130, OUTTAIL)); // epoch 1 (crosses the boundary)

      byte[] networkEta1 =
          new Nonce(ETA0)
              .combine(Nonce.fromVrfOutput(OUT0))
              .combine(Nonce.fromVrfOutput(OUT1))
              .value();

      FromGenesisEpochNonce engine =
          new FromGenesisEpochNonce(ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
      long folded = engine.rebuild(db);

      assertEquals(
          3L,
          folded,
          "#119 live fix: ALL tag-24-wrapped Dijkstra blocks fold (before: SegwitBlock.decode threw"
              + " 'malformed era block' and most were skipped)");
      assertEquals(1, engine.currentEpoch());
      assertArrayEquals(
          networkEta1,
          engine.forEpoch(1),
          "epoch-1 η is the evolved network nonce — the wrapped blocks' VRF contributions folded");
      assertFalse(
          Arrays.equals(ETA0, engine.forEpoch(1)),
          "η is NOT stuck at the unevolved η₀ (the live symptom)");
    }
  }
}

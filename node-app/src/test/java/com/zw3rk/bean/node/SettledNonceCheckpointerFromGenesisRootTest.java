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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A from-genesis {@link SettledNonceCheckpointer} may adopt the oldest retained block as the eta0
 * root only when that block is block 0. Praos eta evolves from EVERY block since genesis
 * (cardano-ledger a8202cd7f3, libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/
 * Updn.hs:60 — the nonce update folds each block's VRF output), so a fold over a front-pruned
 * suffix starting from eta0 is a wrong eta, and must neither be written nor replace a correct file.
 */
final class SettledNonceCheckpointerFromGenesisRootTest {

  private static final EpochSchedule EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long WINDOW = 2L;
  private static final long[] SLOTS = {5, 7, 8, 15, 17, 25};

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prev, int vrf) {
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeBytes(prev)
            .writeBytes(filled(32, 0xA0))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, vrf))
            .writeBytes(filled(80, 0x44))
            .writeUInt(1)
            .writeBytes(filled(32, 0xEE))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  /** A contiguous chain whose first block number is {@code firstNo} (0 = genesis-rooted). */
  private static void fill(ChainDb db, long firstNo) {
    byte[] prev = filled(32, firstNo == 0 ? 0x00 : 0xB0);
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] raw = hdr(firstNo + i, SLOTS[i], prev, 0x30 + i);
      BlockHeader h = BlockHeader.decode(raw);
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  firstNo + i, SLOTS[i], h.headerHash(), prev, raw, new byte[] {0x01})));
      prev = h.headerHash();
    }
    db.awaitSettled();
  }

  private static PraosNonces eta0() {
    Nonce n = new Nonce(filled(32, 0x01));
    return new PraosNonces(n, n, n, n, n);
  }

  /** The store no longer starts at block 0: nothing is written and a prior file survives. */
  @Test
  void aFrontPrunedStoreWritesNoCheckpointAndKeepsThePriorOne(@TempDir Path dir)
      throws IOException {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db, 7);
      assertFalse(db.holdsGenesis());
      Path file = dir.resolve("praos-nonce");
      byte[] priorHash = filled(32, 0x99);
      new PraosNonceCheckpoint(4, priorHash, 0, eta0(), java.util.Map.of()).writeTo(file);
      byte[] before = Files.readAllBytes(file);

      SettledNonceCheckpointer.fromGenesis(eta0(), EPOCHS, WINDOW, file).advance(db);

      assertArrayEquals(before, Files.readAllBytes(file), "the prior checkpoint is untouched");
    }
  }

  /** The valid neighbour: a store that holds block 0 still folds and writes. */
  @Test
  void aStoreHoldingBlockZeroStillWritesTheCheckpoint(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      fill(db, 0);
      assertTrue(db.holdsGenesis());
      Path file = dir.resolve("praos-nonce");

      SettledNonceCheckpointer.fromGenesis(eta0(), EPOCHS, WINDOW, file).advance(db);

      assertTrue(PraosNonceCheckpoint.readFrom(file).isPresent());
    }
  }
}

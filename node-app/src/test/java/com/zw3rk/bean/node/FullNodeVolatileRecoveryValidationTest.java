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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Production M-02 wiring over real linked, body-hash-correct Conway blocks. */
final class FullNodeVolatileRecoveryValidationTest {

  private static final int K = 2;

  /**
   * K-KPARAM: {@code openChainDb} now takes the network's own k. Mainnet's value is what these
   * cases got from the compiled constant before, so the recovery behaviour they pin is unchanged.
   */
  private static final int PRODUCTION_K =
      com.zw3rk.bean.consensus.ConsensusConstants.MAINNET_SECURITY_PARAM_K;
  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  @Test
  void fullNodeStartupRestoresSuffixAnchoredAtItsVerifiedSnapshot(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = filled(32, 0x21);
    SnapshotBundleLoader.Bundle snapshot = snapshot(dir, "state-a", 99, 100, snapshotHash);
    ChainDb.Block child = block(100, 101, snapshotHash);

    persistSnapshotAnchoredSuffix(dir, snapshot, child);

    try (ChainDb resumed =
        FullNodeMain.openChainDb(
            dir, null, NetworkTarget.resolve("preview"), snapshot, false, PRODUCTION_K)) {
      assertTrue(resumed.immutable().tip().isEmpty(), "the restart has no settled anchor");
      assertEquals(
          child.blockNo(),
          resumed.tip().orElseThrow().blockNo(),
          "the production startup wiring restores the valid snapshot-anchored suffix");
      assertTrue(
          resumed.get(child.hash()).isPresent(),
          "the recovered snapshot child remains locally available");
    }
  }

  @Test
  void fullNodeStartupRejectsSuffixAnchoredAtAnotherSnapshot(@TempDir Path dir) throws Exception {
    byte[] snapshotHash = filled(32, 0x21);
    SnapshotBundleLoader.Bundle snapshot = snapshot(dir, "state-a", 99, 100, snapshotHash);
    ChainDb.Block child = block(100, 101, snapshotHash);
    persistSnapshotAnchoredSuffix(dir, snapshot, child);
    SnapshotBundleLoader.Bundle otherSnapshot =
        snapshot(dir, "state-b", 99, 100, filled(32, 0x22));

    try (ChainDb resumed =
        FullNodeMain.openChainDb(
            dir, null, NetworkTarget.resolve("preview"), otherSnapshot, false, PRODUCTION_K)) {
      assertTrue(resumed.immutable().tip().isEmpty(), "the restart has no settled anchor");
      assertTrue(
          resumed.tip().isEmpty(),
          "the production startup wiring cannot graft a suffix onto another snapshot");
      assertTrue(
          resumed.get(child.hash()).isEmpty(), "no block from the rejected suffix is published");
    }
  }

  @Test
  void recoveryParentDoesNotEnableTheOwnerGatedAdmissionRule(@TempDir Path dir) throws Exception {
    SnapshotBundleLoader.Bundle snapshot =
        snapshot(dir, "state", 99, 100, filled(32, 0x21));
    ChainDb.Block legacyFirstBlock = block(100, 101, filled(32, 0x44));

    try (ChainDb db =
        FullNodeMain.openChainDb(
            dir, null, NetworkTarget.resolve("preview"), snapshot, false, PRODUCTION_K)) {
      assertTrue(
          db.addBlock(legacyFirstBlock),
          "a recovery anchor alone does not flip the default-OFF extension policy");
    }
  }

  @Test
  void validatedSuffixRestoresTheExactVolatileTip(@TempDir Path dir) {
    List<ChainDb.Block> chain = linkedChain(4);
    try (ChainDb db = open(dir)) {
      chain.forEach(block -> assertTrue(db.addBlock(block)));
      db.awaitSettled();
      assertEquals(1L, db.settledTip().orElseThrow().blockNo());
    }

    try (ChainDb resumed = open(dir)) {
      assertEquals(3L, resumed.tip().orElseThrow().blockNo());
      assertTrue(resumed.atNumber(2).isPresent(), "the validated suffix is locally available");
    }
  }

  @Test
  void oneBodyCommitmentFailureKeepsOnlyTheValidPrefix(@TempDir Path dir) {
    List<ChainDb.Block> chain = linkedChain(4);
    ChainDb.Block last = chain.get(3);
    byte[] corruptedBody = last.body();
    corruptedBody[corruptedBody.length - 1] ^= 1;
    ChainDb.Block corrupted =
        new ChainDb.Block(
            last.blockNo(),
            last.slotNo(),
            last.hash(),
            last.prevHash(),
            last.header(),
            corruptedBody);

    try (ChainDb db = open(dir)) {
      for (int i = 0; i < 3; i++) {
        assertTrue(db.addBlock(chain.get(i)));
      }
      assertTrue(db.addBlock(corrupted));
      db.awaitSettled();
    }

    try (ChainDb resumed = open(dir)) {
      // CN70: like the upstream VolatileDB parser, the reload keeps the validated blocks before the
      // first bad one (block 2) and drops the bad block and everything after it.
      assertEquals(2L, resumed.tip().orElseThrow().blockNo(), "the valid prefix survives");
      assertTrue(resumed.atNumber(2).isPresent(), "the validated block before the bad one is kept");
      assertTrue(resumed.atNumber(3).isEmpty(), "the block failing its body commitment is dropped");
    }
  }

  @Test
  void storedIdentityAndExpectedParentMustMatchTheDecodedHeader() {
    ChainDb.Block block = linkedChain(1).getFirst();
    ImmutableDb.StoredBlock stored =
        new ImmutableDb.StoredBlock(
            block.blockNo(), block.slotNo(), block.hash(), block.header(), block.body());
    assertTrue(FullNodeMain.validateRecoveredVolatileBlock(stored, block.prevHash()));
    assertFalse(
        FullNodeMain.validateRecoveredVolatileBlock(stored, new byte[32]),
        "a sidecar cannot graft onto a different parent");
    assertFalse(
        FullNodeMain.validateRecoveredVolatileBlock(
            new ImmutableDb.StoredBlock(
                block.blockNo() + 1,
                block.slotNo(),
                block.hash(),
                block.header(),
                block.body()),
            block.prevHash()),
        "claimed block identity must come from the decoded header");
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        K,
        dir.resolve("volatile-fragment"),
        FullNodeMain::validateRecoveredVolatileBlock);
  }

  private static void persistSnapshotAnchoredSuffix(
      Path dir, SnapshotBundleLoader.Bundle snapshot, ChainDb.Block child) {
    try (ChainDb db =
        FullNodeMain.openChainDb(
            dir, null, NetworkTarget.resolve("preview"), snapshot, false, PRODUCTION_K)) {
      assertTrue(db.immutable().tip().isEmpty(), "the fixture keeps the immutable store empty");
      assertTrue(db.addBlock(child), "the real validator accepts the snapshot child");
      assertEquals(child.blockNo(), db.tip().orElseThrow().blockNo());
    }
  }

  private static SnapshotBundleLoader.Bundle snapshot(
      Path dir, String name, long blockNo, long slot, byte[] hash) throws Exception {
    Path state = Files.write(dir.resolve(name), headerState(blockNo, slot, hash));
    return NodeBootstrap.loadSnapshotBundle(state, null, true);
  }

  private static byte[] headerState(long blockNo, long slot, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(blockNo)
        .toByteArray();
  }

  private static List<ChainDb.Block> linkedChain(int count) {
    java.util.ArrayList<ChainDb.Block> blocks = new java.util.ArrayList<>(count);
    byte[] prev = filled(32, 0x01);
    for (int i = 0; i < count; i++) {
      ChainDb.Block block = block(i, 101L + i, prev);
      blocks.add(block);
      prev = block.hash();
    }
    return List.copyOf(blocks);
  }

  private static ChainDb.Block block(long blockNo, long slot, byte[] prevHash) {
    byte[] bareHeader = bareHeader(blockNo, slot, prevHash);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + EMPTY_BODY.size())
            .writeEncoded(bareHeader);
    EMPTY_BODY.forEach(body::writeEncoded);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        body.toByteArray());
  }

  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash())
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
  }

  private static byte[] bodyHash() {
    byte[] concatenated = new byte[EMPTY_BODY.size() * 32];
    for (int i = 0; i < EMPTY_BODY.size(); i++) {
      System.arraycopy(Blake2b.hash256(EMPTY_BODY.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}

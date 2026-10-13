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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P23: an empty from-genesis store takes only the chain's first block as its first block.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3):
 *
 * <ul>
 *   <li>a Shelley-family chain starts with a header whose previous hash is the genesis marker:
 *       {@code lastAppliedHash Origin = GenesisHash} ({@code
 *       libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:459-461}), encoded as CBOR
 *       null ({@code :128-138});
 *   <li>a Byron chain starts with the epoch boundary block of epoch 0, whose previous hash is the
 *       configured genesis hash: the validation state starts at {@code Left (configGenesisHash
 *       config)} ({@code eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:189}), a
 *       boundary header carries a genesis hash only for epoch 0 ({@code Block/Header.hs:624}), and
 *       {@code updateChainBoundary} refuses every other pair ({@code Validation.hs:277-287}, {@code
 *       ChainValidationGenesisHashMismatch} and {@code ChainValidationExpectedGenesisHash}). A main
 *       block always names a block ({@code Block/Block.hs:620-624}).
 * </ul>
 *
 * The relays' revision (cardano-ledger-conway-1.22.1.0) has the same rules: the Byron files are
 * identical, and the header module is {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:454-456} and {@code
 * :123-133}. The running node enforces the pair in the header envelope (ouroboros-consensus {@code
 * HeaderValidation.hs}: {@code checkPrevHash' Origin GenesisHash = True}, any block hash at the
 * origin is refused).
 *
 * <p>The store compared a block's previous hash only once it had a tip, so on an empty database it
 * numbered whatever block came first from 0: a later chunk, or the first file of a chunk directory
 * that lacks chunk 0.
 */
final class Regression_p23_empty_store_takes_only_the_chain_start {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] GENESIS_MARKER = new byte[0];
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);

  private static byte[] conway(long blockNo, long slot, byte[] prevHash) {
    return SyntheticConwayChain.block(blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3);
  }

  private static ChainStore store(ImmutableDb db) {
    return new ChainStore(new MultiEraReplay(2_000_000L), db);
  }

  /** A store that knows the network's Byron genesis hash. */
  private static ChainStore anchoredStore(ImmutableDb db) {
    return new ChainStore(
        new MultiEraReplay(2_000_000L),
        db,
        ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
        BYRON_GENESIS_HASH);
  }

  private static byte[] chunkOf(byte[]... blocks) throws IOException {
    ByteArrayOutputStream chunk = new ByteArrayOutputStream();
    for (byte[] block : blocks) {
      chunk.write(block);
    }
    return chunk.toByteArray();
  }

  private static void refusedAsFirstBlock(Path dir, byte[] block, String why) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);

      ProtocolException halted =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(block)), why);
      assertTrue(
          halted.getMessage().contains("chain-link"),
          "the halt names the condition: " + halted.getMessage());
      assertEquals(1, store.chainLinkViolations(), "the break is counted");
      assertEquals(0, db.size(), "nothing was appended");
      assertTrue(db.tip().isEmpty(), "the store has no root");
    }
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void aShelleyFamilyBlockWithAParentIsNotTheFirstBlock(@TempDir Path dir) {
    byte[] parent = SyntheticConwayChain.filled(32, 0xC0);
    refusedAsFirstBlock(
        dir, conway(4_000, 80_000, parent), "its predecessor was never stored in this database");
  }

  @Test
  void aByronMainBlockIsNotTheFirstBlock(@TempDir Path dir) {
    refusedAsFirstBlock(
        dir,
        SyntheticByronChain.main(0, 0, BYRON_GENESIS_HASH),
        "a Byron chain starts with the boundary block of epoch 0, never with a main block");
  }

  @Test
  void aBoundaryBlockOfALaterEpochIsNotTheFirstBlock(@TempDir Path dir) {
    byte[] parent = SyntheticConwayChain.filled(32, 0xC0);
    refusedAsFirstBlock(
        dir,
        SyntheticByronChain.boundary(5, parent),
        "only the boundary block of epoch 0 names the genesis");
  }

  @Test
  void aChunkDirectoryWithoutItsFirstChunkIsNotImportedIntoAnEmptyStore(@TempDir Path dir)
      throws IOException {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 20, SyntheticConwayChain.hashOf(b0));
    byte[] b2 = conway(2, 30, SyntheticConwayChain.hashOf(b1));
    // Only the later chunk is on disk: DirChunkSource serves it at index 0.
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Files.write(immutable.resolve("00005.chunk"), chunkOf(b1, b2));

    try (ImmutableDb db = new ImmutableDb(dir.resolve("turbo.db"))) {
      TurboChunkSync turbo = new TurboChunkSync(new DirChunkSource(immutable), store(db), 2);

      assertThrows(RuntimeException.class, () -> turbo.run(0));
      assertEquals(0, db.size(), "a block whose predecessor is missing is not numbered from 0");
    }
  }

  @Test
  void aLaterStartChunkIsNotImportedIntoAnEmptyStore(@TempDir Path dir) throws IOException {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 20, SyntheticConwayChain.hashOf(b0));
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Files.write(immutable.resolve("00000.chunk"), chunkOf(b0));
    Files.write(immutable.resolve("00001.chunk"), chunkOf(b1));

    try (ImmutableDb db = new ImmutableDb(dir.resolve("turbo.db"))) {
      TurboChunkSync turbo = new TurboChunkSync(new DirChunkSource(immutable), store(db), 2);

      assertThrows(RuntimeException.class, () -> turbo.run(1), "the start chunk is not chunk 0");
      assertEquals(0, db.size(), "nothing was stored");
    }
  }

  @Test
  void aBoundaryBlockThatNamesAnotherGenesisIsNotTheFirstBlock(@TempDir Path dir) {
    byte[] otherGenesis = SyntheticConwayChain.filled(32, 0xD4);
    byte[] ebb = SyntheticByronChain.boundary(0, otherGenesis);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = anchoredStore(db);

      ProtocolException halted =
          assertThrows(
              ProtocolException.class,
              () -> store.applyAndStore(List.of(ebb)),
              "ChainValidationGenesisHashMismatch: not the configured genesis");
      assertTrue(
          halted.getMessage().contains("chain-link"),
          "the halt names the condition: " + halted.getMessage());
      assertEquals(1, store.chainLinkViolations(), "the break is counted");
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void aGenesisHashThatIsNotThirtyTwoBytesIsRefusedAtConstruction(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new ChainStore(
                  new MultiEraReplay(2_000_000L),
                  db,
                  ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
                  new byte[31]));
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void theBoundaryBlockThatNamesTheConfiguredGenesisStillStores(@TempDir Path dir) {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = anchoredStore(db);
      store.applyAndStore(List.of(ebb, main));

      assertEquals(2, db.size());
      assertEquals(0, store.chainLinkViolations());
    }
  }

  @Test
  void aConfiguredByronGenesisDoesNotAffectAShelleyFamilyChainStart(@TempDir Path dir) {
    // The genesis marker of a Shelley-family header carries no hash to compare.
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = anchoredStore(db);
      store.applyAndStore(List.of(b0));

      assertEquals(1, db.size());
      assertEquals(0, store.chainLinkViolations());
    }
  }

  @Test
  void theFirstBlockOfAShelleyFamilyChainStillStores(@TempDir Path dir) {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);
      store.applyAndStore(List.of(b0));

      assertEquals(1, db.size());
      assertEquals(0, store.chainLinkViolations());
      assertArrayEquals(SyntheticConwayChain.hashOf(b0), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void theBoundaryBlockOfEpochZeroStillStores(@TempDir Path dir) {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);
      store.applyAndStore(List.of(ebb, main));

      assertEquals(2, db.size());
      assertEquals(0, store.chainLinkViolations());
    }
  }

  @Test
  void aLaterStartChunkStillResumesAStoreThatHoldsItsPredecessor(@TempDir Path dir)
      throws IOException {
    byte[] b0 = conway(0, 10, GENESIS_MARKER);
    byte[] b1 = conway(1, 20, SyntheticConwayChain.hashOf(b0));
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Files.write(immutable.resolve("00000.chunk"), chunkOf(b0));
    Path file = dir.resolve("turbo.db");
    try (ImmutableDb db = new ImmutableDb(file)) {
      new TurboChunkSync(new DirChunkSource(immutable), store(db), 2).run(0);
      assertEquals(1, db.size(), "the first chunk is imported from the chain start");
    }
    Files.write(immutable.resolve("00001.chunk"), chunkOf(b1));
    try (ImmutableDb db = new ImmutableDb(file)) {
      TurboChunkSync.Result resumed =
          new TurboChunkSync(new DirChunkSource(immutable), store(db), 2).run(1);

      assertEquals(1, resumed.blocksStored(), "the resumed run stores the next chunk");
      assertEquals(2, db.size());
      assertArrayEquals(SyntheticConwayChain.hashOf(b1), db.tip().orElseThrow().hash());
    }
  }
}

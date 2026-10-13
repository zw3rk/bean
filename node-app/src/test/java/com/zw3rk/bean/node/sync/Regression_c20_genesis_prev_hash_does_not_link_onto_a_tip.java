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

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C20: a block whose {@code prev_hash} is the genesis marker (CBOR null) does not link onto a
 * stored block.
 *
 * <p>The rule is {@code prtlSeqChecks}: once a block has been applied, the next header's previous
 * hash must equal {@code lastAppliedHash}, and that is {@code BlockHash} of the last block, never
 * {@code GenesisHash}. At the pin (cardano-ledger a8202cd7f3): {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-238}, the comparison
 * at {@code :233}; {@code lastAppliedHash} at {@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:459-461}; null decodes to {@code
 * GenesisHash} at {@code :132-138}. The relays' revision (cardano-ledger-conway-1.22.1.0) has the
 * same rule at {@code Rules/Prtcl.hs:232-243} and {@code BHeader.hs:127-133, 454-456}. The running
 * node enforces it in the header envelope ({@code checkPrevHash'} in ouroboros-consensus {@code
 * HeaderValidation.hs}: an origin tip takes the genesis marker, a block tip takes that block's
 * hash, every other pair is refused).
 *
 * <p>Both stores exempted an empty {@code prev_hash} from the comparison, so such a block was
 * appended after the tip (from-genesis store) or had its header folded into the nonce before the
 * chain store refused it (residue store).
 */
final class Regression_c20_genesis_prev_hash_does_not_link_onto_a_tip {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] GENESIS_MARKER = new byte[0]; // encoded as CBOR null

  private static byte[] block(long blockNo, long slot, byte[] prevHash) {
    return SyntheticConwayChain.block(blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3);
  }

  // ------------------------------------------------------------------------- from-genesis store

  @Test
  void aBlockNamingTheGenesisIsRefusedOnceTheStoreHasATip(@TempDir Path dir) {
    byte[] first = block(0, 10, GENESIS_MARKER);
    byte[] unlinked = block(1, 20, GENESIS_MARKER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(first));
      assertEquals(1, db.size(), "precondition: the chain's first block is stored");

      ProtocolException halted =
          assertThrows(
              ProtocolException.class,
              () -> store.applyAndStore(List.of(unlinked)),
              "a block that names the genesis as its parent does not extend a stored tip");
      assertTrue(
          halted.getMessage().contains("chain-link"),
          "the halt names the condition: " + halted.getMessage());
      assertEquals(1, store.chainLinkViolations(), "the break is counted");
      assertEquals(1, db.size(), "nothing was appended");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(first),
          db.tip().orElseThrow().hash(),
          "the stored tip is unchanged");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(first),
          store.resumePoint().orElseThrow().hash(),
          "a restart resumes from the last linked block");
    }
  }

  @Test
  void aBlockNamingTheGenesisIsRefusedInsideABatch(@TempDir Path dir) {
    byte[] first = block(0, 10, GENESIS_MARKER);
    byte[] unlinked = block(1, 20, GENESIS_MARKER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(first, unlinked)),
          "the second block of a batch must link onto the first");
      assertEquals(0, db.size(), "the batch is refused as a whole");
      assertTrue(db.tip().isEmpty(), "no tip was created from the refused batch");
    }
  }

  @Test
  void aLinkedRunStillStoresAndItsFirstBlockMayNameTheGenesis(@TempDir Path dir) {
    byte[] b0 = block(0, 10, GENESIS_MARKER);
    byte[] b1 = block(1, 20, SyntheticConwayChain.hashOf(b0));
    byte[] b2 = block(2, 30, SyntheticConwayChain.hashOf(b1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(b0, b1));
      store.applyAndStore(List.of(b2));

      assertEquals(3, db.size(), "every linked block is stored");
      assertEquals(0, store.chainLinkViolations(), "a linked run reports no break");
      assertArrayEquals(SyntheticConwayChain.hashOf(b2), db.tip().orElseThrow().hash());
    }
  }

  // ------------------------------------------------------------------------------ residue store

  private static ResidueLedgerStore residueStore(
      ChainDb chainDb, SnapshotUtxoLsm lsm, AtomicInteger noncesFolded, Point snapshotPoint) {
    return new ResidueLedgerStore(
        chainDb,
        lsm,
        blocks -> 0L, // the synthetic blocks carry no transactions
        raw -> noncesFolded.incrementAndGet(),
        snapshotPoint);
  }

  @Test
  void aResidueBlockNamingTheGenesisIsRefusedBeforeItsHeaderIsFolded(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    Point snapshotPoint = Point.at(100, snapshotHash);
    byte[] first = block(0, 500, snapshotHash);
    byte[] unlinked = block(1, 505, GENESIS_MARKER);

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(
              null,
              0,
              rawBase,
              overlay,
              new LedgerPoint(snapshotPoint.slotNo(), snapshotPoint.hash()),
              2160,
              null);
      ResidueLedgerStore store = residueStore(chainDb, lsm, noncesFolded, snapshotPoint);

      assertThrows(
          ProtocolException.class,
          () -> store.applyAndStore(List.of(first, unlinked)),
          "a block that names the genesis as its parent does not extend the stored tip");

      assertEquals(
          1,
          noncesFolded.get(),
          "only the linked block's header reaches the nonce fold; the refused one never does");
      assertEquals(1, store.chainLinkViolations(), "the break is counted once");
      assertEquals(1, store.storedBlocks(), "only the linked block advanced the store");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(first),
          chainDb.tip().orElseThrow().hash(),
          "the chain store tip is the last linked block");
    }
  }

  @Test
  void aLinkedResidueRunStillFoldsEveryHeader(@TempDir Path dir) throws Exception {
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    Point snapshotPoint = Point.at(100, snapshotHash);
    byte[] b0 = block(0, 500, snapshotHash);
    byte[] b1 = block(1, 505, SyntheticConwayChain.hashOf(b0));

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(
              null,
              0,
              rawBase,
              overlay,
              new LedgerPoint(snapshotPoint.slotNo(), snapshotPoint.hash()),
              2160,
              null);
      ResidueLedgerStore store = residueStore(chainDb, lsm, noncesFolded, snapshotPoint);

      store.applyAndStore(List.of(b0, b1));

      assertEquals(2, store.storedBlocks(), "every linked block advanced the store");
      assertEquals(0, store.chainLinkViolations(), "a linked run reports no break");
      assertEquals(2, noncesFolded.get(), "the nonce is folded once per stored header");
    }
  }
}

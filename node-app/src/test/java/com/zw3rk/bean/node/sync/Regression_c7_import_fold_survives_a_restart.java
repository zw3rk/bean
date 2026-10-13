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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.FoldCheckpoint;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Tx;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, second step: the fold of the import store follows the stored chain across a restart.
 *
 * <p>The rule is the ledger's: a transaction is judged against the UTxO that results from every
 * block before it, {@code inputs ⊆ dom utxo} (cardano-ledger a8202cd7f3 {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:468-476}, {@code
 * validateBadInputsUTxO}; relays' revision cardano-ledger-conway-1.22.1.0 {@code Utxo.hs:466-474}),
 * and the UTxO is state the node keeps: it never starts a block from an empty one.
 *
 * <p>Every start of the import tools built a new fold with no output, so the first transaction
 * after a restart that spent an output produced before it did not resolve.
 */
final class Regression_c7_import_fold_survives_a_restart {

  private static final Key FUND_OWNER = Key.of(0x11);
  private static final Key K2 = Key.of(0x12);
  private static final Key K3 = Key.of(0x13);
  private static final Key K4 = Key.of(0x14);
  private static final long FUND = 5_000_000L;
  private static final long FEE = 200_000L;

  /** Three linked Conway blocks, each spending the single output of the one before it. */
  private record Chain(byte[] b0, byte[] b1, byte[] b2, Tx tx1, Tx tx2, Tx tx3) {}

  private static Tx pay(byte[] fromTxId, Key from, Key to, long coin) {
    return SyntheticTxChain.signed(
        SyntheticTxChain.body(
            List.of(new In(fromTxId, 0)), List.of(new Out(to.address(), coin)), FEE),
        from);
  }

  private static Chain chain() {
    Tx tx1 = pay(Blake2b.hash256(FUND_OWNER.address()), FUND_OWNER, K2, FUND - FEE);
    Tx tx2 = pay(tx1.id(), K2, K3, FUND - 2 * FEE);
    Tx tx3 = pay(tx2.id(), K3, K4, FUND - 3 * FEE);
    byte[] b0 = SyntheticTxChain.block(7, 0, 10, SyntheticTxChain.GENESIS_MARKER, tx1);
    byte[] b1 = SyntheticTxChain.block(7, 1, 20, SyntheticTxChain.hashOf(b0), tx2);
    byte[] b2 = SyntheticTxChain.block(7, 2, 30, SyntheticTxChain.hashOf(b1), tx3);
    return new Chain(b0, b1, b2, tx1, tx2, tx3);
  }

  private static Path shelleyGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolParams\":{\"keyDeposit\":2000000,\"poolDeposit\":500000000},"
            + "\"initialFunds\":{\""
            + HexFormat.of().formatHex(FUND_OWNER.address())
            + "\":"
            + FUND
            + "}}";
    return Files.writeString(dir.resolve("shelley-genesis.json"), json);
  }

  /** The store as the peer tool builds it: genesis files, and its fold checkpoint beside it. */
  private static ChainStore toolStore(ImmutableDb db, Path dir) throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic",
              "2",
              "--expected-utxo",
              "1024",
              "--db",
              dir.resolve("chain.db").toString(),
              "--shelley-genesis",
              shelleyGenesis(dir).toString()
            }),
        db);
  }

  /** A store that has the checkpoint file and no genesis: it cannot rebuild from the genesis. */
  private static ChainStore storeWithOnlyItsCheckpoint(ImmutableDb db, Path checkpoint) {
    return new ChainStore(
        new MultiEraReplay(2_000_000L),
        db,
        ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
        null,
        GenesisFoldSeed.NONE,
        checkpoint);
  }

  private static Path checkpointOf(Path dir) {
    return dir.resolve("chain.db.fold");
  }

  private static List<String> outputsOf(MultiEraReplay replay) {
    List<String> outputs = new ArrayList<>();
    replay.forEachUtxo(
        (txId, index, coin) ->
            outputs.add(HexFormat.of().formatHex(txId) + "#" + index + "=" + coin));
    outputs.sort(null);
    return outputs;
  }

  // ---------------------------------------------------------------------- the failure of the item

  @Test
  void aReopenedStoreResolvesAnOutputProducedBeforeTheRestart(@TempDir Path dir)
      throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      toolStore(db, dir).applyAndStore(List.of(c.b0()));
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b1()));

      assertEquals(
          0,
          store.replay().danglingInputs(),
          "the output of the block stored before the restart is in the fold after it");
      assertEquals(
          List.of(HexFormat.of().formatHex(c.tx2().id()) + "#0=" + (FUND - 2 * FEE)),
          outputsOf(store.replay()),
          "the fold is the UTxO of the stored chain");
      assertEquals(2, db.size());
    }
  }

  @Test
  void aReopenedStoreStartsFromItsFoldCheckpoint(@TempDir Path dir) throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b0()));
      store.checkpointFold();
    }
    FoldCheckpoint.Tip at = FoldCheckpoint.readTip(checkpointOf(dir)).orElseThrow();
    assertEquals(0, at.blockNo(), "the checkpoint stands at the stored tip");
    assertEquals(10, at.slot());
    assertArrayEquals(SyntheticTxChain.hashOf(c.b0()), at.hash());

    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = storeWithOnlyItsCheckpoint(db, checkpointOf(dir));
      store.applyAndStore(List.of(c.b1()));

      assertEquals(0, store.replay().danglingInputs(), "the checkpoint held the output");
      assertEquals(10, store.foldCheckpointSlot(), "the pruner's floor is the checkpoint's slot");
    }
  }

  @Test
  void aCheckpointBehindTheTipIsCompletedFromTheBlocksStoredAfterIt(@TempDir Path dir)
      throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b0()));
      store.checkpointFold();
      store.applyAndStore(List.of(c.b1())); // stored, and no checkpoint after it
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = storeWithOnlyItsCheckpoint(db, checkpointOf(dir));
      store.applyAndStore(List.of(c.b2()));

      assertEquals(0, store.replay().danglingInputs());
      assertEquals(
          List.of(HexFormat.of().formatHex(c.tx3().id()) + "#0=" + (FUND - 3 * FEE)),
          outputsOf(store.replay()));
    }
  }

  // ------------------------------------------------------------ a checkpoint that must not be used

  @Test
  void aDamagedCheckpointIsNotUsed(@TempDir Path dir) throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b0()));
      store.checkpointFold();
    }
    byte[] file = Files.readAllBytes(checkpointOf(dir));
    file[file.length - 12] ^= 0x01; // inside the one entry: its coin
    Files.write(checkpointOf(dir), file);
    assertTrue(FoldCheckpoint.readTip(checkpointOf(dir)).isEmpty(), "the checksum fails");

    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b1()));

      assertEquals(0, store.replay().danglingInputs(), "rebuilt from the genesis and block 0");
      assertEquals(
          List.of(HexFormat.of().formatHex(c.tx2().id()) + "#0=" + (FUND - 2 * FEE)),
          outputsOf(store.replay()),
          "no part of the damaged file is in the fold");
    }
  }

  @Test
  void aCheckpointThatStandsAtABlockOfAnotherChainIsNotUsed(@TempDir Path dir) throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      toolStore(db, dir).applyAndStore(List.of(c.b0()));
    }
    // A whole checkpoint, of a fold that holds one foreign output, at a block this store lacks.
    MultiEraReplay foreign = new MultiEraReplay(2_000_000L, 500_000_000L, 1 << 10, true);
    foreign.seedOutput(SyntheticConwayChain.filled(32, 0xEE), 0, 9_000_000L);
    FoldCheckpoint.write(
        checkpointOf(dir),
        new FoldCheckpoint.Tip(0, 10, SyntheticConwayChain.filled(32, 0xC0)),
        foreign);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b1()));

      assertEquals(0, store.replay().danglingInputs(), "rebuilt from the genesis and block 0");
      assertEquals(
          List.of(HexFormat.of().formatHex(c.tx2().id()) + "#0=" + (FUND - 2 * FEE)),
          outputsOf(store.replay()),
          "the foreign output is not in the fold");
    }
  }

  // -------------------------------------------------------- a fold that is ahead of its store

  /** {@code tx2}'s body with a signature of another key under {@code K2}'s verification key. */
  private static Tx withAForgedSignature(Tx tx) {
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(K2.vkey())
            .writeBytes(Ed25519.sign(K3.secret(), tx.id()))
            .toByteArray();
    return new Tx(tx.body(), witnessSet);
  }

  @Test
  void aStoreThatRefusedABatchTakesNoFurtherBatchAndKeepsNoCheckpointOfIt(@TempDir Path dir)
      throws IOException {
    Chain c = chain();
    byte[] forged =
        SyntheticTxChain.block(
            7, 1, 20, SyntheticTxChain.hashOf(c.b0()), withAForgedSignature(c.tx2()));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b0()));
      assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(forged)));

      // The fold took the refused block's transaction: it is not the stored chain's fold any more.
      assertThrows(IllegalStateException.class, () -> store.applyAndStore(List.of(c.b1())));
      store.checkpointFold();
      assertFalse(Files.exists(checkpointOf(dir)), "a fold ahead of its store is not kept");
      assertEquals(1, db.size());
    }
    // The next open rebuilds the fold from the stored chain and takes the real block.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b1()));
      assertEquals(0, store.replay().danglingInputs());
      assertEquals(2, db.size());
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void theCheckpointHoldsExactlyTheFoldsOutputs(@TempDir Path dir) {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    for (int i = 0; i < 1_000; i++) {
      fold.seedOutput(Blake2b.hash256(new byte[] {(byte) i, (byte) (i >> 8)}), i % 7, 1_000L + i);
    }
    fold.seedOutput(SyntheticConwayChain.filled(32, 0x01), 0, 0); // a coin of zero is an output
    FoldCheckpoint.Tip tip = new FoldCheckpoint.Tip(41, 4_100, SyntheticConwayChain.filled(32, 9));
    Path file = dir.resolve("fold");
    FoldCheckpoint.write(file, tip, fold);

    MultiEraReplay loaded = new MultiEraReplay(2_000_000L);
    FoldCheckpoint.Tip at = FoldCheckpoint.load(file, loaded).orElseThrow();
    assertEquals(41, at.blockNo());
    assertEquals(4_100, at.slot());
    assertArrayEquals(tip.hash(), at.hash());
    assertEquals(outputsOf(fold), outputsOf(loaded));
    assertEquals(1_001, loaded.utxoSize());
  }

  @Test
  void aStoreWithNoCheckpointFileYetStoresItsChainFromTheStart(@TempDir Path dir)
      throws IOException {
    Chain c = chain();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(c.b0(), c.b1(), c.b2()));

      assertEquals(3, db.size());
      assertEquals(0, store.replay().danglingInputs());
      assertEquals(0, store.foldCheckpointSlot(), "no checkpoint yet: nothing may be pruned");
      assertTrue(FoldCheckpoint.readTip(checkpointOf(dir)).isEmpty());
    }
  }
}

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Tx;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, the first rule: the import store refuses a block that consumes an input which is not in the
 * UTxO.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): {@code validateBadInputsUTxO}, {@code inputs
 * ⊆ dom utxo}, else {@code BadInputsUTxO} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:468-476}). A transaction whose scripts
 * failed is judged by the same test and gives up its collateral ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:549}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:390}). A Byron transaction's inputs
 * are looked up in the UTxO the same way ({@code validateTxIn}, {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:263-278}, {@code
 * TxValidationMissingInput}). The relays' revision (cardano-ledger-conway-1.22.1.0) has the rule at
 * {@code Utxo.hs:466-474}, {@code Alonzo Utxo.hs:550}, {@code Babbage Utxo.hs:397}, and the same
 * Byron file.
 *
 * <p>The store counted such an input and appended the block: the outputs of a transaction that
 * spent nothing real were stored and became spendable in the fold.
 */
final class Regression_c7_import_store_refuses_an_input_outside_the_utxo {

  private static final Key FUND_OWNER = Key.of(0x11);
  private static final Key SECOND_OWNER = Key.of(0x15);
  private static final Key K2 = Key.of(0x12);
  private static final Key K3 = Key.of(0x13);
  private static final long FUND = 5_000_000L;
  private static final long SECOND_FUND = 3_000_000L;
  private static final long FEE = 200_000L;
  private static final byte[] NO_SUCH_TX = SyntheticConwayChain.filled(32, 0xEE);
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);
  private static final String BYRON_FUNDED =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";

  private static byte[] fund(Key owner) {
    return Blake2b.hash256(owner.address());
  }

  private static Path shelleyGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolParams\":{\"keyDeposit\":2000000,\"poolDeposit\":500000000},"
            + "\"initialFunds\":{\""
            + HexFormat.of().formatHex(FUND_OWNER.address())
            + "\":"
            + FUND
            + ",\""
            + HexFormat.of().formatHex(SECOND_OWNER.address())
            + "\":"
            + SECOND_FUND
            + "}}";
    return Files.writeString(dir.resolve("shelley-genesis.json"), json);
  }

  private static Path byronGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolConsts\":{\"k\":432,\"protocolMagic\":2},\"startTime\":1666656000,"
            + "\"nonAvvmBalances\":{\""
            + BYRON_FUNDED
            + "\":\"30000000000000000\"},\"avvmDistr\":{}}";
    return Files.writeString(dir.resolve("byron-genesis.json"), json);
  }

  /** The store as the peer tool builds it for a network with both genesis files. */
  private static ChainStore toolStore(ImmutableDb db, Path dir) throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic", "2",
              "--expected-utxo", "1024",
              "--db", dir.resolve("chain.db").toString(),
              "--genesis-hash", HexFormat.of().formatHex(BYRON_GENESIS_HASH),
              "--byron-genesis", byronGenesis(dir).toString(),
              "--shelley-genesis", shelleyGenesis(dir).toString()
            }),
        db);
  }

  private static Tx pay(byte[] fromTxId, Key from, Key to, long coin) {
    return SyntheticTxChain.signed(
        SyntheticTxChain.body(
            List.of(new In(fromTxId, 0)), List.of(new Out(to.address(), coin)), FEE),
        from);
  }

  private static byte[] first(Tx... txs) {
    return SyntheticTxChain.block(7, 0, 10, SyntheticTxChain.GENESIS_MARKER, txs);
  }

  private static byte[] second(byte[] first, Tx... txs) {
    return SyntheticTxChain.block(7, 1, 20, SyntheticTxChain.hashOf(first), txs);
  }

  private static ProtocolException refused(ChainStore store, List<byte[]> batch, String why) {
    ProtocolException halted =
        assertThrows(ProtocolException.class, () -> store.applyAndStore(batch), why);
    assertTrue(
        halted.getMessage().contains("BadInputsUTxO"),
        "the halt names the rule: " + halted.getMessage());
    return halted;
  }

  private static boolean holds(MultiEraReplay replay, byte[] txId, long index) {
    boolean[] found = {false};
    replay.forEachUtxo(
        (id, ix, coin) -> {
          if (ix == index && Arrays.equals(id, txId)) {
            found[0] = true;
          }
        });
    return found[0];
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void aTransactionSpendingAnInputThatDoesNotExistIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] block = first(pay(NO_SUCH_TX, K2, K3, 45_000_000L));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);

      ProtocolException halted = refused(store, List.of(block), "an input outside the UTxO");
      assertTrue(
          halted.getMessage().contains(HexFormat.of().formatHex(NO_SUCH_TX) + "#0"),
          "and the input: " + halted.getMessage());
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void anOutputIsNotSpentTwice(@TempDir Path dir) throws IOException {
    byte[] b0 = first(pay(fund(FUND_OWNER), FUND_OWNER, K2, FUND - FEE));
    byte[] again = second(b0, pay(fund(FUND_OWNER), FUND_OWNER, K3, FUND - FEE));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(b0));

      refused(store, List.of(again), "the fund was spent by the block before");
      assertEquals(1, db.size(), "only the first block is stored");
    }
  }

  @Test
  void aBatchIsRefusedWholeWhenALaterBlockOfItSpendsAnOutputTwice(@TempDir Path dir)
      throws IOException {
    byte[] b0 = first(pay(fund(FUND_OWNER), FUND_OWNER, K2, FUND - FEE));
    byte[] again = second(b0, pay(fund(FUND_OWNER), FUND_OWNER, K3, FUND - FEE));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), List.of(b0, again), "the second block spends the fund again");
      assertEquals(0, db.size(), "the batch is refused as a whole");
    }
  }

  @Test
  void aByronTransactionSpendingAnInputThatDoesNotExistIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] to = ByronAddress.fromBase58(BYRON_FUNDED).toCbor();
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main =
        SyntheticTxChain.byronMain(
            0,
            0,
            SyntheticByronChain.hashOf(ebb),
            SyntheticTxChain.byronTx(NO_SUCH_TX, 0, to, 45_000_000L));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), List.of(ebb, main), "TxValidationMissingInput");
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void aFailedTransactionWhoseCollateralDoesNotExistIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER), 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(13, SyntheticTxChain.inputList(new In(NO_SUCH_TX, 0))));
    byte[] block =
        SyntheticTxChain.block(
            7,
            0,
            10,
            SyntheticTxChain.GENESIS_MARKER,
            List.of(0),
            SyntheticTxChain.signed(body, FUND_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), List.of(block), "collateral outside the UTxO");
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void aStoreWhoseBlocksDoNotFoldOntoItsGenesisIsNotContinued(@TempDir Path dir)
      throws IOException {
    byte[] b0 = first(pay(fund(FUND_OWNER), FUND_OWNER, K2, FUND - FEE));
    Tx tx1 = pay(fund(FUND_OWNER), FUND_OWNER, K2, FUND - FEE);
    byte[] b1 = second(b0, pay(tx1.id(), K2, K3, FUND - 2 * FEE));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      toolStore(db, dir).applyAndStore(List.of(b0));
    }
    // Reopened with no genesis and no checkpoint: block 0's input is not in the rebuilt fold.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);

      assertThrows(IllegalStateException.class, () -> store.applyAndStore(List.of(b1)));
      assertEquals(1, db.size(), "nothing is appended onto a fold that is not the chain's");
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void anOutputOfAnEarlierTransactionOfTheSameBlockIsSpendable(@TempDir Path dir)
      throws IOException {
    Tx tx1 = pay(fund(FUND_OWNER), FUND_OWNER, K2, FUND - FEE);
    Tx tx2 = pay(tx1.id(), K2, K3, FUND - 2 * FEE);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(first(tx1, tx2)));

      assertEquals(1, db.size());
      assertEquals(0, store.replay().danglingInputs());
      assertTrue(holds(store.replay(), tx2.id(), 0));
      assertFalse(holds(store.replay(), tx1.id(), 0));
    }
  }

  @Test
  void aFailedTransactionWithItsCollateralInTheUtxoIsStoredAndGivesItUp(@TempDir Path dir)
      throws IOException {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER), 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(
                13, SyntheticTxChain.inputList(new In(fund(SECOND_OWNER), 0)),
                16, SyntheticTxChain.output(new Out(K3.address(), SECOND_FUND - 500_000L))));
    Tx failed = SyntheticTxChain.signed(body, FUND_OWNER, SECOND_OWNER);
    byte[] block =
        SyntheticTxChain.block(7, 0, 10, SyntheticTxChain.GENESIS_MARKER, List.of(0), failed);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(block));

      MultiEraReplay replay = store.replay();
      assertEquals(1, db.size());
      assertEquals(0, replay.danglingInputs());
      assertTrue(holds(replay, fund(FUND_OWNER), 0), "its inputs are not consumed");
      assertFalse(holds(replay, fund(SECOND_OWNER), 0), "its collateral is");
      assertTrue(
          holds(replay, failed.id(), 1), "the collateral return is the output after the last");
      assertFalse(holds(replay, failed.id(), 0), "its outputs are not produced");
    }
  }

  // ---------------------------------------------------------------- CN17: inputs ∪ collateral

  /** A valid transaction spending {@code fund(FUND_OWNER)} with the given collateral input. */
  private static Tx validWithCollateral(In collateral) {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER), 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(13, SyntheticTxChain.inputList(collateral)));
    return SyntheticTxChain.signed(body, FUND_OWNER);
  }

  // CN17 (-): validateBadInputsUTxO runs over inputs ∪ collateral (Alonzo Utxo.hs:526-549), so a
  // VALID transaction whose collateral input is absent is refused, although the collateral is not
  // consumed. The fold probed only the consumed side and stored the block.
  @Test
  void cn17_aValidTransactionWhoseCollateralDoesNotExistIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] block =
        SyntheticTxChain.block(
            7, 0, 10, SyntheticTxChain.GENESIS_MARKER, validWithCollateral(new In(NO_SUCH_TX, 0)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ProtocolException halted = refused(toolStore(db, dir), List.of(block), "absent collateral");
      assertTrue(
          halted.getMessage().contains(HexFormat.of().formatHex(NO_SUCH_TX) + "#0"),
          "and the collateral input: " + halted.getMessage());
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  // CN17 (-): and a FAILED transaction whose regular input is absent (its collateral is present).
  @Test
  void cn17_aFailedTransactionWhoseRegularInputDoesNotExistIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(NO_SUCH_TX, 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(13, SyntheticTxChain.inputList(new In(fund(SECOND_OWNER), 0))));
    byte[] block =
        SyntheticTxChain.block(
            7,
            0,
            10,
            SyntheticTxChain.GENESIS_MARKER,
            List.of(0),
            SyntheticTxChain.signed(body, FUND_OWNER, SECOND_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), List.of(block), "absent regular input of a failed transaction");
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  // CN17 (+): a valid transaction whose collateral exists is stored, and its collateral is NOT
  // consumed; a collateral that is also one of its inputs is present before the inputs are spent.
  @Test
  void cn17_aValidTransactionWithItsCollateralInTheUtxoKeepsTheCollateral(@TempDir Path dir)
      throws IOException {
    Tx tx = validWithCollateral(new In(fund(SECOND_OWNER), 0));
    Tx sameAsInput = validWithCollateral(new In(fund(FUND_OWNER), 0));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(first(tx)));
      assertEquals(1, db.size());
      assertEquals(0, store.replay().danglingInputs());
      assertTrue(holds(store.replay(), fund(SECOND_OWNER), 0), "collateral is not consumed");
      assertFalse(holds(store.replay(), fund(FUND_OWNER), 0), "the input is");
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain2.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(first(sameAsInput)));
      assertEquals(0, store.replay().danglingInputs(), "same outRef as input and collateral");
    }
  }
}

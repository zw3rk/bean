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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, first step: the import fold starts from the genesis UTxO, so the first transaction that
 * spends a genesis output finds it.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3):
 *
 * <ul>
 *   <li>the Byron genesis UTxO holds one output per AVVM voucher and per non-AVVM balance, at
 *       {@code (Blake2b256(address CBOR), 0)}, a balance of zero included: {@code genesisUtxo}
 *       ({@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/GenesisUTxO.hs:16-32}), {@code
 *       fromBalances} and {@code fromTxOut} ({@code UTxO/UTxO.hs:121-131});
 *   <li>a Shelley genesis fund is the output {@code (Blake2b256(address bytes), 0)}: {@code
 *       registerInitialFunds} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:645-696}), {@code
 *       initialFundsPseudoTxIn} ({@code Shelley/Genesis.hs:660-662});
 *   <li>every input of a transaction is in the UTxO: {@code validateBadInputsUTxO} ({@code
 *       Shelley/Rules/Utxo.hs:468-476}).
 * </ul>
 *
 * The relays' revision (cardano-ledger-conway-1.22.1.0): identical Byron files, {@code
 * Transition.hs:474-523}, {@code Utxo.hs:466-474}. The funds are registered only when the initial
 * ledger state is not in the Byron era: ouroboros-consensus {@code Cardano/Node.hs:961-986} at
 * {@code 0ce94ef21}.
 *
 * <p>The peer tool built its fold with no genesis output at all, and the chunk tool with the Byron
 * balances only when asked: on real mainnet blocks the first three Shelley blocks left 36 inputs
 * unresolved.
 */
final class Regression_c7_import_fold_starts_from_the_genesis_utxo {

  // Two real Byron addresses (preview's byron-genesis): one funded, one with a balance of zero.
  private static final String FUNDED =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";
  private static final String ZERO =
      "FHnt4NL7yPXjpZtYj1YUiX9QYYUZGXDT9gA2PJXQFkTSMx3EgawXK5BUrCHdhe2";
  private static final byte[] VOUCHER_KEY = SyntheticConwayChain.filled(32, 0x7A);
  private static final Key FUND_OWNER = Key.of(0x11);
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);

  private static final long FUNDED_COIN = 30_000_000_000_000_000L;
  private static final long VOUCHER_COIN = 7_000_000L;
  private static final long FUND_COIN = 5_000_000L;

  private static Path byronGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolConsts\":{\"k\":432,\"protocolMagic\":2},\"startTime\":1666656000,"
            + "\"nonAvvmBalances\":{\""
            + FUNDED
            + "\":\""
            + FUNDED_COIN
            + "\",\""
            + ZERO
            + "\":\"0\"},\"avvmDistr\":{\""
            + Base64.getUrlEncoder().encodeToString(VOUCHER_KEY)
            + "\":\""
            + VOUCHER_COIN
            + "\"}}";
    return Files.writeString(dir.resolve("byron-genesis.json"), json);
  }

  private static Path shelleyGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolParams\":{\"keyDeposit\":2000000,\"poolDeposit\":500000000},"
            + "\"initialFunds\":{\""
            + HexFormat.of().formatHex(FUND_OWNER.address())
            + "\":"
            + FUND_COIN
            + "}}";
    return Files.writeString(dir.resolve("shelley-genesis.json"), json);
  }

  /** The store as the peer tool builds it for a network with both genesis files. */
  private static ChainStore toolStore(ImmutableDb db, Path dir) throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic", "2",
              "--expected-utxo", "1024",
              "--genesis-hash", HexFormat.of().formatHex(BYRON_GENESIS_HASH),
              "--byron-genesis", byronGenesis(dir).toString(),
              "--shelley-genesis", shelleyGenesis(dir).toString()
            }),
        db);
  }

  private static byte[] addressCbor(String base58) {
    return ByronAddress.fromBase58(base58).toCbor();
  }

  /** The genesis output of a non-AVVM balance: {@code (Blake2b256(address CBOR), 0)}. */
  private static byte[] balanceTxId(String base58) {
    return Blake2b.hash256(addressCbor(base58));
  }

  private static byte[] voucherTxId() {
    // CN130: this fixture is a magic-2 (preview-style) genesis; its redeem addresses carry the magic.
    return Blake2b.hash256(
        ByronGenesisUtxo.redeemAddress(VOUCHER_KEY, java.util.OptionalLong.of(2L)));
  }

  /** The genesis output of a Shelley fund: {@code (Blake2b256(address bytes), 0)}. */
  private static byte[] fundTxId() {
    return Blake2b.hash256(FUND_OWNER.address());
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

  @Test
  void aByronChainStartSpendsItsGenesisBalances(@TempDir Path dir) throws IOException {
    byte[] to = addressCbor(FUNDED);
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main =
        SyntheticTxChain.byronMain(
            0,
            0,
            SyntheticByronChain.hashOf(ebb),
            SyntheticTxChain.byronTx(balanceTxId(FUNDED), 0, to, FUNDED_COIN - 200_000),
            SyntheticTxChain.byronTx(voucherTxId(), 0, to, VOUCHER_COIN - 200_000),
            SyntheticTxChain.byronTx(balanceTxId(ZERO), 0, to, 0));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(ebb, main));

      MultiEraReplay replay = store.replay();
      assertEquals(3, replay.byronTxApplied());
      assertEquals(
          0,
          replay.danglingInputs(),
          "a funded balance, an AVVM voucher and a balance of zero are genesis outputs");
      assertEquals(2, db.size());
      assertFalse(
          holds(replay, fundTxId(), 0),
          "a chain that starts in Byron has no Shelley initialFunds output");
    }
  }

  @Test
  void aChainThatDoesNotStartInByronSpendsItsShelleyInitialFunds(@TempDir Path dir)
      throws IOException {
    Key receiver = Key.of(0x12);
    byte[] spend =
        SyntheticTxChain.body(
            List.of(new In(fundTxId(), 0)),
            List.of(new Out(receiver.address(), FUND_COIN - 200_000)),
            200_000);
    byte[] first =
        SyntheticTxChain.block(
            7, 0, 10, SyntheticTxChain.GENESIS_MARKER, SyntheticTxChain.signed(spend, FUND_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(first));

      MultiEraReplay replay = store.replay();
      assertEquals(1, replay.txApplied());
      assertEquals(0, replay.danglingInputs(), "the fund is a genesis output");
      assertEquals(0, replay.conservationViolations());
      assertEquals(1, db.size());
      assertTrue(
          holds(replay, balanceTxId(FUNDED), 0),
          "the Byron balances are outputs of every chain, whatever its first era");
      // The AVVM voucher does not survive into a post-Shelley first block: the Byron-to-Shelley
      // translation stashes the Byron UTxO's redeem outputs (cardano-ledger a8202cd7f3
      // Shelley/API/ByronTranslation.hs:111-118) and the Shelley-to-Allegra translation deletes
      // them, its coin going to the reserves (Allegra/Translation.hs:59-72,
      // returnRedeemAddrsToReserves; ouroboros-consensus 0ce94ef21 CanHardFork.hs:441-460). A
      // chain whose first block is Conway has passed both translations at epoch 0.
      assertFalse(
          holds(replay, voucherTxId(), 0), "the AVVM voucher went to the reserves at Allegra");
      assertEquals(1, replay.redeemReturnedOutputs());
      assertEquals(VOUCHER_COIN, replay.redeemReturnedLovelace());
    }
  }

  // ------------------------------------------------------------------- the valid neighbour

  @Test
  void aChainStartWithoutTransactionsStoresWithItsGenesisFiles(@TempDir Path dir)
      throws IOException {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(ebb, main));

      assertEquals(2, db.size());
      assertEquals(0, store.replay().danglingInputs());
    }
  }
}

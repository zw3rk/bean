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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Tx;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, the second rule: the import store refuses a block with a transaction that does not conserve
 * value.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): {@code validateValueNotConservedUTxO},
 * {@code consumed == produced}, else {@code ValueNotConservedUTxO} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:513-526}), with {@code consumed =
 * inputs + withdrawals + refunds} ({@code Shelley/UTxO.hs:145-159}) and {@code produced = outputs +
 * fee + deposits} ({@code Shelley/UTxO.hs:131-141}). The deposits are {@code keyDeposit} per stake
 * registration and {@code poolDeposit} per pool not yet registered ({@code
 * Shelley/TxCert.hs:611-630}); a deregistration refunds the deposit recorded for the credential
 * ({@code :633-660}). A failed transaction's collateral return is at most its collateral ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:348-361}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:30-41}); a Byron transaction's outputs
 * are at most its inputs ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:189-217}).
 *
 * <p>The relays' revision (cardano-ledger-conway-1.22.1.0): {@code Utxo.hs:511-524}, {@code
 * UTxO.hs:154-168} and {@code :140-150}, {@code TxCert.hs:607-626} and {@code :629-656}, {@code
 * Alonzo Utxo.hs:351-364}, the same Collateral and Byron files.
 *
 * <p>The store did not read the fold's value counter, the fold judged with a constant key deposit,
 * and it judged no transaction that registers a pool, no failed transaction and no Byron
 * transaction. What the fold still cannot judge is in {@code FoldValueRule}; the last test pins the
 * largest part of it, the withdrawals.
 */
final class Regression_c7_import_store_refuses_value_that_is_not_conserved {

  private static final Key FUND_OWNER = Key.of(0x11);
  private static final Key SECOND_OWNER = Key.of(0x15);
  private static final Key K2 = Key.of(0x12);
  private static final Key K3 = Key.of(0x13);
  private static final Key STAKE = Key.of(0x21);
  private static final Key POOL = Key.of(0x31);
  private static final Key OTHER_POOL = Key.of(0x32);
  private static final long FUND = 2_000_000_000L;
  private static final long SECOND_FUND = 3_000_000L;
  private static final long FEE = 200_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);
  private static final String BYRON_FUNDED =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";
  private static final long BYRON_COIN = 9_000_000L;

  private static byte[] fund(Key owner) {
    return Blake2b.hash256(owner.address());
  }

  private static Path shelleyGenesis(Path dir, long keyDeposit) throws IOException {
    String json =
        "{\"protocolParams\":{\"keyDeposit\":"
            + keyDeposit
            + ",\"poolDeposit\":"
            + POOL_DEPOSIT
            + "},\"initialFunds\":{\""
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
            + "\":\""
            + BYRON_COIN
            + "\"},\"avvmDistr\":{}}";
    return Files.writeString(dir.resolve("byron-genesis.json"), json);
  }

  private static ChainStore toolStore(ImmutableDb db, Path dir) throws IOException {
    return toolStore(db, dir, KEY_DEPOSIT);
  }

  /** The store as the peer tool builds it; its Shelley genesis sets the key deposit. */
  private static ChainStore toolStore(ImmutableDb db, Path dir, long keyDeposit)
      throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic", "2",
              "--expected-utxo", "1024",
              "--db", dir.resolve("chain.db").toString(),
              "--genesis-hash", HexFormat.of().formatHex(BYRON_GENESIS_HASH),
              "--byron-genesis", byronGenesis(dir).toString(),
              "--shelley-genesis", shelleyGenesis(dir, keyDeposit).toString()
            }),
        db);
  }

  private static byte[] first(Tx... txs) {
    return SyntheticTxChain.block(7, 0, 10, SyntheticTxChain.GENESIS_MARKER, txs);
  }

  /** The fund paid to {@code K2} with {@code coin}, a fee, and further body fields. */
  private static byte[] spendFund(long coin, Map<Integer, byte[]> furtherFields) {
    return SyntheticTxChain.body(
        List.of(new In(fund(FUND_OWNER), 0)),
        List.of(new Out(K2.address(), coin)),
        FEE,
        furtherFields);
  }

  private static CborWriter keyCredential(CborWriter w, Key key) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(key.hash());
  }

  /** {@code [[0, credential]]}: one stake registration of the Shelley form (no stated deposit). */
  private static byte[] stakeRegistration() {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(2).writeUInt(0);
    return keyCredential(w, STAKE).toByteArray();
  }

  /** {@code [[8, credential, refund]]}: one Conway deregistration that states its refund. */
  private static byte[] deregistrationRefunding(long refund) {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(3).writeUInt(8);
    return keyCredential(w, STAKE).writeUInt(refund).toByteArray();
  }

  /** {@code [[3, operator, vrf, pledge, cost, margin, reward account, owners, relays, nil]]}. */
  private static byte[] poolRegistrations(Key... operators) {
    CborWriter w = new CborWriter().writeArrayHeader(operators.length);
    for (Key operator : operators) {
      byte[] rewardAccount = new byte[29];
      rewardAccount[0] = (byte) 0xe0;
      System.arraycopy(operator.hash(), 0, rewardAccount, 1, 28);
      w.writeArrayHeader(10)
          .writeUInt(3)
          .writeBytes(operator.hash())
          .writeBytes(SyntheticConwayChain.filled(32, 0x44))
          .writeUInt(0) // pledge
          .writeUInt(340_000_000L) // cost
          .writeEncoded(new byte[] {(byte) 0xd8, 0x1e, (byte) 0x82, 0x01, 0x18, 0x64}) // 1/100
          .writeBytes(rewardAccount)
          .writeArrayHeader(0) // owners
          .writeArrayHeader(0) // relays
          .writeEncoded(new byte[] {(byte) 0xf6}); // no metadata
    }
    return w.toByteArray();
  }

  /** {@code {reward account: coin}}: one withdrawal from the reward account of {@code STAKE}. */
  private static byte[] withdrawal(long coin) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xe0;
    System.arraycopy(STAKE.hash(), 0, rewardAccount, 1, 28);
    return new CborWriter()
        .writeMapHeader(1)
        .writeBytes(rewardAccount)
        .writeUInt(coin)
        .toByteArray();
  }

  private static void refused(ChainStore store, ImmutableDb db, byte[] block, String why) {
    ProtocolException halted =
        assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(block)), why);
    assertTrue(
        halted.getMessage().contains("ValueNotConservedUTxO"),
        "the halt names the rule: " + halted.getMessage());
    assertEquals(0, db.size(), "nothing was appended");
  }

  private static void stored(ChainStore store, ImmutableDb db, byte[] block) {
    store.applyAndStore(List.of(block));
    assertEquals(1, db.size());
    assertEquals(0, store.replay().conservationViolations());
    assertEquals(0, store.replay().danglingInputs());
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void outputsAboveTheInputsAreNotStored(@TempDir Path dir) throws IOException {
    Tx mint = SyntheticTxChain.signed(spendFund(10 * FUND, Map.of()), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(mint), "consumed 2,000 ADA, produced 20,000");
    }
  }

  @Test
  void outputsAndFeeBelowTheInputsAreNotStored(@TempDir Path dir) throws IOException {
    Tx burn = SyntheticTxChain.signed(spendFund(FUND - 2 * FEE, Map.of()), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(burn), "the rule is an equality");
    }
  }

  @Test
  void aStakeRegistrationThatDoesNotPayTheDepositIsNotStored(@TempDir Path dir) throws IOException {
    Tx unpaid =
        SyntheticTxChain.signed(spendFund(FUND - FEE, Map.of(4, stakeRegistration())), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(unpaid), "produced lacks the key deposit");
    }
  }

  @Test
  void theKeyDepositIsTheOneOfTheShelleyGenesis(@TempDir Path dir) throws IOException {
    // The same transaction, paying mainnet's 2 ADA, on a network whose genesis says 3 ADA.
    Tx paysTwo =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE - KEY_DEPOSIT, Map.of(4, stakeRegistration())), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir, 3_000_000L), db, first(paysTwo), "the deposit is 3 ADA here");
    }
  }

  @Test
  void aDeregistrationThatStatesARefundAboveTheDepositIsNotStored(@TempDir Path dir)
      throws IOException {
    long claimed = 1_000_000_000L;
    Tx refund =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE + claimed, Map.of(4, deregistrationRefunding(claimed))),
            FUND_OWNER,
            STAKE);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(refund), "the refund is the recorded deposit");
    }
  }

  @Test
  void aPoolRegistrationDoesNotCoverAnArbitraryDifference(@TempDir Path dir) throws IOException {
    // One pool: the transaction may fall short of its inputs by 0 or by one pool deposit.
    Tx twoDeposits =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE - 2 * POOL_DEPOSIT, Map.of(4, poolRegistrations(POOL))),
            FUND_OWNER,
            POOL);
    Tx mint =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE + POOL_DEPOSIT, Map.of(4, poolRegistrations(POOL))),
            FUND_OWNER,
            POOL);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(twoDeposits), "one pool pays at most one deposit");
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("other.db"))) {
      refused(toolStore(db, dir), db, first(mint), "a pool registration produces no value");
    }
  }

  @Test
  void aByronTransactionWhoseOutputsExceedItsInputsIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] address = ByronAddress.fromBase58(BYRON_FUNDED).toCbor();
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main =
        SyntheticTxChain.byronMain(
            0,
            0,
            SyntheticByronChain.hashOf(ebb),
            SyntheticTxChain.byronTx(Blake2b.hash256(address), 0, address, BYRON_COIN + 1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      ProtocolException halted =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(ebb, main)));
      assertTrue(halted.getMessage().contains("ValueNotConservedUTxO"), halted.getMessage());
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void aFailedTransactionThatGetsBackMoreThanItsCollateralIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER), 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(
                13, SyntheticTxChain.inputList(new In(fund(SECOND_OWNER), 0)),
                16, SyntheticTxChain.output(new Out(K3.address(), SECOND_FUND + 1))));
    byte[] block =
        SyntheticTxChain.block(
            7,
            0,
            10,
            SyntheticTxChain.GENESIS_MARKER,
            List.of(0),
            SyntheticTxChain.signed(body, FUND_OWNER, SECOND_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, block, "the return is at most the collateral");
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void aTransactionThatPaysItsFeeAndItsKeyDepositIsStored(@TempDir Path dir) throws IOException {
    Tx paid =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE - KEY_DEPOSIT, Map.of(4, stakeRegistration())), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(paid));
    }
  }

  @Test
  void aDeregistrationThatStatesTheDepositAsItsRefundIsStored(@TempDir Path dir)
      throws IOException {
    Tx refund =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE + KEY_DEPOSIT, Map.of(4, deregistrationRefunding(KEY_DEPOSIT))),
            FUND_OWNER,
            STAKE);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(refund));
    }
  }

  @Test
  void aPoolRegistrationIsStoredWithAndWithoutItsDeposit(@TempDir Path dir) throws IOException {
    // A new pool pays the deposit; a registered pool that registers again pays none. The fold does
    // not know which pools are registered, so it takes both, for each pool of the transaction.
    Tx newPool =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE - POOL_DEPOSIT, Map.of(4, poolRegistrations(POOL))),
            FUND_OWNER,
            POOL);
    Tx again =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE, Map.of(4, poolRegistrations(POOL))), FUND_OWNER, POOL);
    Tx twoPools =
        SyntheticTxChain.signed(
            spendFund(
                FUND - FEE - 2 * POOL_DEPOSIT, Map.of(4, poolRegistrations(POOL, OTHER_POOL))),
            FUND_OWNER,
            POOL,
            OTHER_POOL);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("a.db"))) {
      stored(toolStore(db, dir), db, first(newPool));
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("b.db"))) {
      stored(toolStore(db, dir), db, first(again));
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("c.db"))) {
      stored(toolStore(db, dir), db, first(twoPools));
    }
  }

  /**
   * The limit that stays: a withdrawal is consumed value as the transaction states it. The ledger
   * requires it to empty a reward account, whose balance is the result of the reward calculation;
   * this fold carries the UTxO only.
   */
  @Test
  void aWithdrawalIsConsumedValueAsTheTransactionStatesIt(@TempDir Path dir) throws IOException {
    long withdrawn = 7_000_000L;
    Tx withdraws =
        SyntheticTxChain.signed(
            spendFund(FUND - FEE + withdrawn, Map.of(5, withdrawal(withdrawn))), FUND_OWNER, STAKE);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(withdraws));
    }
  }
}

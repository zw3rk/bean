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
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.conway.WitnessSet;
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
 * C7, the third rule: the import store refuses a block with a transaction that lacks a signature it
 * needs.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): {@code validateNeededWitnesses}, {@code
 * needed \ provided} is empty, else {@code MissingVKeyWitnessesUTXOW} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:423-434}). {@code needed} holds the
 * payment key of every spendable input at a key address and the root of every one at a Byron
 * address ({@code inputAuthors}, {@code Shelley/UTxO.hs:214-227}), the keys of the withdrawals, the
 * certificates and the pool owners ({@code :229-251}), the required signers ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:414-428}) and the key voters ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:172-195}). {@code provided} is the key hash of
 * every vkey witness and the address root of every bootstrap witness ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548}).
 *
 * <p>The relays' revision (cardano-ledger-conway-1.22.1.0): {@code Utxow.hs:421-432}, {@code
 * UTxO.hs:226-263}, {@code Alonzo/UTxO.hs:322-336}, {@code Conway/UTxO.hs:177-200}, {@code
 * Core.hs:506-512}.
 *
 * <p>The fold verified the signatures that were present and never asked whose were needed: it kept
 * an output's coin and not its address. A block could spend any output with an empty witness set.
 * What the fold still cannot judge is in {@code FoldWitnessRule}; the last test pins the largest
 * part of it, an output at a script address.
 */
final class Regression_c7_import_store_refuses_a_spend_without_the_owners_signature {

  private static final Key FUND_OWNER = Key.of(0x11);
  private static final Key SECOND_OWNER = Key.of(0x15);
  private static final Key K2 = Key.of(0x12);
  private static final Key K3 = Key.of(0x13);
  private static final Key STAKE = Key.of(0x21);
  private static final Key BYRON_OWNER = Key.of(0x41);
  private static final byte[] CHAIN_CODE = SyntheticConwayChain.filled(32, 0x42);
  private static final byte[] NO_ATTRIBUTES = {(byte) 0xa0};
  private static final long FUND = 2_000_000_000L;
  private static final long SECOND_FUND = 3_000_000L;
  private static final long BYRON_COIN = 9_000_000L;
  private static final long FEE = 200_000L;
  private static final byte[] SCRIPT_ADDRESS = scriptAddress();
  private static final long SCRIPT_FUND = 4_000_000L;

  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x70; // enterprise, script payment credential
    System.arraycopy(SyntheticConwayChain.filled(28, 0x5C), 0, address, 1, 28);
    return address;
  }

  /** The Byron address whose root the bootstrap witness of {@code BYRON_OWNER} rebuilds. */
  private static byte[] byronAddressCbor() {
    byte[] root =
        new WitnessSet.BootstrapWitness.Valid(
                BYRON_OWNER.vkey(), new byte[64], CHAIN_CODE, NO_ATTRIBUTES)
            .addressRoot();
    return ByronAddress.encode(root, NO_ATTRIBUTES, 0);
  }

  private static byte[] byronFund() {
    return Blake2b.hash256(byronAddressCbor());
  }

  private static byte[] fund(byte[] address) {
    return Blake2b.hash256(address);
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
            + ",\""
            + HexFormat.of().formatHex(SCRIPT_ADDRESS)
            + "\":"
            + SCRIPT_FUND
            + "}}";
    return Files.writeString(dir.resolve("shelley-genesis.json"), json);
  }

  private static Path byronGenesis(Path dir) throws IOException {
    String json =
        "{\"protocolConsts\":{\"k\":432,\"protocolMagic\":2},\"startTime\":1666656000,"
            + "\"nonAvvmBalances\":{\""
            + ByronAddress.decode(byronAddressCbor()).toBase58()
            + "\":\""
            + BYRON_COIN
            + "\"},\"avvmDistr\":{}}";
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
              "--byron-genesis", byronGenesis(dir).toString(),
              "--shelley-genesis", shelleyGenesis(dir).toString()
            }),
        db);
  }

  private static byte[] pay(byte[] fromTxId, Key to, long coin) {
    return SyntheticTxChain.body(
        List.of(new In(fromTxId, 0)), List.of(new Out(to.address(), coin)), FEE);
  }

  private static byte[] first(Tx... txs) {
    return SyntheticTxChain.block(7, 0, 10, SyntheticTxChain.GENESIS_MARKER, txs);
  }

  /** {@code body} with one bootstrap witness of {@code BYRON_OWNER}, signed by {@code signer}. */
  private static Tx withBootstrapWitness(byte[] body, Key signer) {
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeBytes(BYRON_OWNER.vkey())
            .writeBytes(Ed25519.sign(signer.secret(), new Tx(body, new byte[0]).id()))
            .writeBytes(CHAIN_CODE)
            .writeBytes(NO_ATTRIBUTES)
            .toByteArray();
    return new Tx(body, witnessSet);
  }

  private static void refused(ChainStore store, ImmutableDb db, byte[] block, String why) {
    ProtocolException halted =
        assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(block)), why);
    assertTrue(
        halted.getMessage().contains("MissingVKeyWitnessesUTXOW"),
        "the halt names the rule: " + halted.getMessage());
    assertEquals(0, db.size(), "nothing was appended");
  }

  private static void stored(ChainStore store, ImmutableDb db, byte[] block) {
    store.applyAndStore(List.of(block));
    assertEquals(1, db.size());
    assertEquals(0, store.replay().missingWitnesses());
    assertEquals(0, store.replay().danglingInputs());
    assertEquals(0, store.replay().conservationViolations());
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void aSpendWithAnEmptyWitnessSetIsNotStored(@TempDir Path dir) throws IOException {
    Tx theft = SyntheticTxChain.signed(pay(fund(FUND_OWNER.address()), K2, FUND - FEE));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      ProtocolException halted =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(first(theft))));
      assertTrue(
          halted.getMessage().contains(HexFormat.of().formatHex(FUND_OWNER.hash())),
          "the halt names the key that did not sign: " + halted.getMessage());
      assertEquals(0, db.size(), "nothing was appended");
    }
  }

  @Test
  void aSpendSignedByAnotherKeyIsNotStored(@TempDir Path dir) throws IOException {
    Tx theft = SyntheticTxChain.signed(pay(fund(FUND_OWNER.address()), K2, FUND - FEE), K2);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, first(theft), "the receiver's signature is not the owner's");
    }
  }

  @Test
  void anOutputOfTheChainIsNotSpentWithoutItsOwnersSignature(@TempDir Path dir) throws IOException {
    Tx toK2 = SyntheticTxChain.signed(pay(fund(FUND_OWNER.address()), K2, FUND - FEE), FUND_OWNER);
    Tx theft = SyntheticTxChain.signed(pay(toK2.id(), K3, FUND - 2 * FEE), K3);
    byte[] b0 = first(toK2);
    byte[] b1 = SyntheticTxChain.block(7, 1, 20, SyntheticTxChain.hashOf(b0), theft);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(b0));
      ProtocolException halted =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(b1)));
      assertTrue(halted.getMessage().contains("MissingVKeyWitnessesUTXOW"), halted.getMessage());
      assertEquals(1, db.size(), "only the first block is stored");
    }
  }

  @Test
  void anOutputAtAByronAddressIsNotSpentWithoutItsBootstrapWitness(@TempDir Path dir)
      throws IOException {
    byte[] body = pay(byronFund(), K2, BYRON_COIN - FEE);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(
          toolStore(db, dir),
          db,
          first(SyntheticTxChain.signed(body, BYRON_OWNER)),
          "a vkey witness of the key does not provide the address root");
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("other.db"))) {
      refused(
          toolStore(db, dir),
          db,
          first(withBootstrapWitness(body, K2)),
          "a bootstrap witness whose signature does not verify provides nothing");
    }
  }

  @Test
  void aWithdrawalWithoutTheRewardAccountsSignatureIsNotStored(@TempDir Path dir)
      throws IOException {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xe0;
    System.arraycopy(STAKE.hash(), 0, rewardAccount, 1, 28);
    byte[] withdrawal =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount)
            .writeUInt(7_000_000L)
            .toByteArray();
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER.address()), 0)),
            List.of(new Out(K2.address(), FUND - FEE + 7_000_000L)),
            FEE,
            Map.of(5, withdrawal));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(
          toolStore(db, dir),
          db,
          first(SyntheticTxChain.signed(body, FUND_OWNER)),
          "the reward account's key did not sign");
    }
  }

  @Test
  void aFailedTransactionDoesNotGiveUpCollateralItsOwnerDidNotSign(@TempDir Path dir)
      throws IOException {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(fund(FUND_OWNER.address()), 0)),
            List.of(new Out(K2.address(), FUND - FEE)),
            FEE,
            Map.of(13, SyntheticTxChain.inputList(new In(fund(SECOND_OWNER.address()), 0))));
    byte[] block =
        SyntheticTxChain.block(
            7,
            0,
            10,
            SyntheticTxChain.GENESIS_MARKER,
            List.of(0),
            SyntheticTxChain.signed(body, FUND_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      refused(toolStore(db, dir), db, block, "the collateral's owner did not sign");
    }
  }

  /**
   * The same rule on the fold's other path: a batch that holds Byron blocks is folded serially, a
   * batch of Shelley-family blocks only is folded per shard.
   */
  @Test
  void aBatchWithByronBlocksIsJudgedByTheSameRule(@TempDir Path dir) throws IOException {
    byte[] genesisHash = SyntheticConwayChain.filled(32, 0x5F);
    byte[] ebb = SyntheticByronChain.boundary(0, genesisHash);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    byte[] body = pay(byronFund(), K2, BYRON_COIN - FEE);
    byte[] theft =
        SyntheticTxChain.block(
            7, 2, 10, SyntheticByronChain.hashOf(main), SyntheticTxChain.signed(body, K2));
    byte[] paid =
        SyntheticTxChain.block(
            7, 2, 10, SyntheticByronChain.hashOf(main), withBootstrapWitness(body, BYRON_OWNER));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = toolStore(db, dir);
      ProtocolException halted =
          assertThrows(
              ProtocolException.class, () -> store.applyAndStore(List.of(ebb, main, theft)));
      assertTrue(halted.getMessage().contains("MissingVKeyWitnessesUTXOW"), halted.getMessage());
      assertEquals(0, db.size(), "the batch is refused as a whole");
    }
    try (ImmutableDb db = new ImmutableDb(dir.resolve("other.db"))) {
      ChainStore store = toolStore(db, dir);
      store.applyAndStore(List.of(ebb, main, paid));
      assertEquals(3, db.size());
      assertEquals(0, store.replay().missingWitnesses());
      assertEquals(0, store.replay().danglingInputs());
    }
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void aSpendSignedByItsOwnerIsStored(@TempDir Path dir) throws IOException {
    Tx paid = SyntheticTxChain.signed(pay(fund(FUND_OWNER.address()), K2, FUND - FEE), FUND_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(paid));
    }
  }

  @Test
  void anOutputAtAByronAddressIsSpentWithItsBootstrapWitness(@TempDir Path dir) throws IOException {
    Tx paid = withBootstrapWitness(pay(byronFund(), K2, BYRON_COIN - FEE), BYRON_OWNER);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(paid));
    }
  }

  /**
   * The limit that stays: an output at a script address is spent with no witness at all. The ledger
   * asks for the script and runs it; this fold runs no script.
   */
  @Test
  void anOutputAtAScriptAddressIsSpentWithoutAnyWitness(@TempDir Path dir) throws IOException {
    Tx spend = SyntheticTxChain.signed(pay(fund(SCRIPT_ADDRESS), K2, SCRIPT_FUND - FEE));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      stored(toolStore(db, dir), db, first(spend));
    }
  }
}

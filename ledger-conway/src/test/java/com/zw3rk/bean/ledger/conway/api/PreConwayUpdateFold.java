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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Test fixture: a from-genesis accounting fold in the Shelley era whose genesis names genesis keys,
 * and the transactions that propose a parameter update or re-delegate a genesis key.
 *
 * <p>The fold is the provider's own. The Shelley genesis is the one of {@code
 * LedgerAccountingGenesisSeedCodecTest} with two changes: {@code securityParam} 20, so the
 * stability window is {@value #STABILITY_WINDOW} slots ({@code 3k/f} with {@code f = 1/20}) inside
 * an epoch of {@value #EPOCH_SLOTS}, and a {@code genDelegs} block. Genesis key {@code i} ({@link
 * #genesisKey}) is key number {@code FIRST_GENESIS_KEY + i} of {@link GenesisKeysFixture} and
 * delegates to key number {@code FIRST_DELEGATE + i}; the update quorum is the fixture's 5.
 *
 * <p>The transactions chain on one unspent output, the largest Byron genesis output and then each
 * transaction's change. A transaction is only built here: the test folds its block and tells the
 * fixture when the block was applied ({@link #applied}).
 */
final class PreConwayUpdateFold {

  static final long EPOCH_SLOTS = 86_400L;
  static final long STABILITY_WINDOW = 1_200L;
  static final long GENESIS_MIN_FEE_A = 44L;

  /**
   * The key number that signs for genesis key 0; genesis key {@code i} has the {@code i}th next.
   */
  static final int FIRST_DELEGATE = 1;

  /** The key number of genesis key 0; genesis key {@code i} is the {@code i}th next. */
  static final int FIRST_GENESIS_KEY = 101;

  private static final HexFormat HEX = HexFormat.of();
  private static final long FEE = 200_000L;

  /** A built transaction: its body, its id, and the change output the next one spends. */
  record Tx(byte[] body, byte[] transactionId, long changeCoin) {}

  final LedgerAccountingProvider.ChainIdentity identity;
  final LedgerAccountingProvider provider;
  private LedgerAccountingProvider.Point tip;
  private long nextBlockNo;
  private InputRef unspent;
  private long unspentCoin;

  private PreConwayUpdateFold(
      LedgerAccountingProvider.ChainIdentity identity,
      LedgerAccountingProvider provider,
      Map.Entry<InputRef, Long> funding) {
    this.identity = identity;
    this.provider = provider;
    this.unspent = funding.getKey();
    this.unspentCoin = funding.getValue();
  }

  /** The hash of genesis key {@code index}, as hex. */
  static String genesisKey(int index) {
    return GenesisKeysFixture.keyHash(FIRST_GENESIS_KEY + index);
  }

  /** The hashes of genesis keys 0 to {@code count - 1}. */
  static String[] genesisKeys(int count) {
    String[] keys = new String[count];
    for (int index = 0; index < count; index++) {
      keys[index] = genesisKey(index);
    }
    return keys;
  }

  /** The key numbers that sign for genesis keys 0 to {@code count - 1}. */
  static int[] delegates(int count) {
    int[] numbers = new int[count];
    for (int index = 0; index < count; index++) {
      numbers[index] = FIRST_DELEGATE + index;
    }
    return numbers;
  }

  /** The genesis inputs of the fixture, naming {@code genesisKeyCount} genesis keys. */
  static LedgerAccountingProvider.GenesisInputs genesisInputs(int genesisKeyCount) {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
    LedgerAccountingProvider.GenesisInputs fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    String shelley =
        fixture
            .shelleyJson()
            .replace("\"securityParam\": 432,", "\"securityParam\": 20,")
            .replace(
                "\"updateQuorum\": 5,",
                "\"updateQuorum\": 5, \"genDelegs\": "
                    + GenesisKeysFixture.genDelegsJson(FIRST_DELEGATE, genesisKeys(genesisKeyCount))
                    + ",");
    assertNotEquals(fixture.shelleyJson(), shelley, "the fixture genesis was changed");
    return new LedgerAccountingProvider.GenesisInputs(
        fixture.byronJson(), shelley, fixture.alonzoJson(), fixture.conwayJson(), schedule);
  }

  /** A fold whose genesis names seven genesis keys, with one empty Shelley block applied. */
  static PreConwayUpdateFold fromGenesis() {
    LedgerAccountingProvider.GenesisInputs inputs = genesisInputs(7);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    return started(
        identity,
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs),
        inputs);
  }

  /** A fold over {@code provider}, a provider of {@code inputs}, with its first block applied. */
  static PreConwayUpdateFold started(
      LedgerAccountingProvider.ChainIdentity identity,
      LedgerAccountingProvider provider,
      LedgerAccountingProvider.GenesisInputs inputs) {
    PreConwayUpdateFold fold =
        new PreConwayUpdateFold(
            identity,
            provider,
            LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson())
                .entrySet()
                .stream()
                .max(Map.Entry.comparingByValue())
                .orElseThrow());
    LedgerAccountingProvider.Block first = fold.block(1L);
    provider.apply(first);
    fold.applied(first);
    return fold;
  }

  /** The Shelley block at {@code slot} that carries {@code transactions}, on the fold's tip. */
  LedgerAccountingProvider.Block block(long slot, Tx... transactions) {
    List<LedgerAccountingProvider.BlockTransaction> bodies = new ArrayList<>();
    for (Tx transaction : transactions) {
      bodies.add(
          new LedgerAccountingProvider.BodyTransaction(
              transaction.body(), true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY));
    }
    byte[] hash = ByteBuffer.allocate(32).putLong(24, slot).array();
    hash[0] = 0x50;
    return new LedgerAccountingProvider.Block(
        identity,
        nextBlockNo,
        Optional.ofNullable(tip),
        new LedgerAccountingProvider.Point(slot, hash),
        slot / EPOCH_SLOTS,
        2,
        0,
        null,
        bodies);
  }

  /** Records that {@code block}, carrying {@code transactions}, was applied by the provider. */
  void applied(LedgerAccountingProvider.Block block, Tx... transactions) {
    tip = block.point();
    nextBlockNo = block.blockNo() + 1;
    if (transactions.length > 0) {
      Tx last = transactions[transactions.length - 1];
      unspent = new InputRef(last.transactionId(), 0L);
      unspentCoin = last.changeCoin();
    }
  }

  /** Where the fold stands: what {@link #rollbackTo} needs to return to it. */
  record Position(
      LedgerAccountingProvider.Point tip, long nextBlockNo, InputRef unspent, long unspentCoin) {}

  Position position() {
    return new Position(tip, nextBlockNo, unspent, unspentCoin);
  }

  /** Rolls the provider back to {@code position} and continues the fold from there. */
  void rollbackTo(Position position) {
    provider.rollbackTo(
        LedgerAccountingProvider.Frontier.at(position.tip(), position.nextBlockNo() - 1L));
    tip = position.tip();
    nextBlockNo = position.nextBlockNo();
    unspent = position.unspent();
    unspentCoin = position.unspentCoin();
  }

  /** {@code minFeeA} of the parameters the provider serves. */
  long minFeeA() {
    return provider.protocol().orElseThrow().minFeeA();
  }

  /**
   * A transaction whose {@code update} has every one of {@code proposers} propose {@code {0:
   * minFeeA}} for {@code targetEpoch}.
   */
  Tx update(long targetEpoch, long minFeeA, String... proposers) {
    CborWriter update = new CborWriter().writeArrayHeader(2).writeMapHeader(proposers.length);
    for (String proposer : proposers) {
      update.writeBytes(HEX.parseHex(proposer)).writeMapHeader(1).writeUInt(0).writeUInt(minFeeA);
    }
    update.writeUInt(targetEpoch);
    return spend(null, update.toByteArray());
  }

  /**
   * A transaction whose {@code update} has every one of {@code proposers} propose {@code fields}
   * (each update key, in ascending order, with its encoded value) for {@code targetEpoch}.
   */
  Tx update(long targetEpoch, java.util.SortedMap<Integer, byte[]> fields, String... proposers) {
    CborWriter update = new CborWriter().writeArrayHeader(2).writeMapHeader(proposers.length);
    for (String proposer : proposers) {
      update.writeBytes(HEX.parseHex(proposer)).writeMapHeader(fields.size());
      fields.forEach((key, value) -> update.writeUInt(key).writeEncoded(value));
    }
    update.writeUInt(targetEpoch);
    return spend(null, update.toByteArray());
  }

  /**
   * A transaction with one {@code genesis_key_delegation = (5, genesis key, delegate, vrf)}
   * certificate.
   */
  Tx delegation(String genesisKey, String delegateKeyHash, String vrfHash) {
    return spend(
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(5)
            .writeBytes(HEX.parseHex(genesisKey))
            .writeBytes(HEX.parseHex(delegateKeyHash))
            .writeBytes(HEX.parseHex(vrfHash))
            .toByteArray(),
        null);
  }

  /**
   * A Shelley body {@code {0: inputs, 1: outputs, 2: fee, 3: ttl, ? 4: certificates, ? 6: update}}
   * that spends the unspent output and pays the fee and the change.
   */
  private Tx spend(byte[] certificates, byte[] update) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) 0x31);
    address[0] = 0x60; // an enterprise key address of the test network
    long change = unspentCoin - FEE;
    int fields = 4 + (certificates == null ? 0 : 1) + (update == null ? 0 : 1);
    CborWriter body = new CborWriter().writeMapHeader(fields);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(unspent.transactionId())
        .writeUInt(unspent.index());
    body.writeUInt(1).writeArrayHeader(1).writeArrayHeader(2).writeBytes(address).writeUInt(change);
    body.writeUInt(2).writeUInt(FEE);
    body.writeUInt(3).writeUInt(1_000_000_000L);
    if (certificates != null) {
      body.writeUInt(4).writeEncoded(certificates);
    }
    if (update != null) {
      body.writeUInt(6).writeEncoded(update);
    }
    byte[] encoded = body.toByteArray();
    return new Tx(encoded, Blake2b.hash256(encoded), change);
  }
}

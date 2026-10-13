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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Test fixture: one from-genesis accounting fold that tables a parameter change, has the genesis
 * committee approve it, and crosses the boundary that enacts it.
 *
 * <p>The fold is the provider's own, as in {@code
 * Regression_c24_from_genesis_fold_returns_proposal_deposits}: Byron genesis, one block and one
 * epoch per pre-Conway era, Conway from epoch 5 in its bootstrap phase (protocol version 9.0), so
 * the one genesis committee member's vote ratifies a change to a parameter outside the security
 * group. The transactions chain on one unspent output: the largest Byron genesis output, then each
 * transaction's change.
 */
final class EnactedUpdateFold {

  static final long CONWAY_EPOCH = 5L;

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 200_000L;
  private static final int RETURN_CREDENTIAL = 0x71;
  private static final int COMMITTEE_COLD = 0x73; // the fixture's one genesis committee member
  private static final int COMMITTEE_HOT = 0x74;

  final LedgerAccountingProvider.ChainIdentity identity;
  final LedgerAccountingProvider provider;
  private LedgerAccountingProvider.Point tip;
  private long nextBlockNo;
  private long tipEpoch = -1L;
  private int blocksInTipEpoch;
  private InputRef unspent;
  private long unspentCoin;

  private EnactedUpdateFold(
      LedgerAccountingProvider.ChainIdentity identity,
      LedgerAccountingProvider provider,
      Map.Entry<InputRef, Long> funding) {
    this.identity = identity;
    this.provider = provider;
    this.unspent = funding.getKey();
    this.unspentCoin = funding.getValue();
  }

  /** A fold through the five pre-Conway eras, ready for the first Conway block at epoch 5. */
  static EnactedUpdateFold throughBabbage() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
    LedgerAccountingProvider.GenesisInputs fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    String shelley =
        fixture
            .shelleyJson()
            .replace(
                "\"protocolVersion\": { \"major\": 2, \"minor\": 0 }",
                "\"protocolVersion\": { \"major\": 9, \"minor\": 0 }");
    assertNotEquals(fixture.shelleyJson(), shelley, "the fixture's protocol version was raised");
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            fixture.byronJson(), shelley, fixture.alonzoJson(), fixture.conwayJson(), schedule);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    EnactedUpdateFold fold =
        new EnactedUpdateFold(
            identity,
            LedgerAccountingProvider.fromGenesis(
                identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs),
            LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson())
                .entrySet()
                .stream()
                .max(Map.Entry.comparingByValue())
                .orElseThrow());
    int[] preConwayMajors = {2, 3, 4, 5, 7};
    for (int epoch = 0; epoch < preConwayMajors.length; epoch++) {
      fold.applyBuilt(fold.block(epoch, preConwayMajors[epoch], List.of()));
    }
    assertEquals("BABBAGE", fold.provider.state().era());
    return fold;
  }

  /**
   * Tables a parameter change whose {@code protocol_param_update} is {@code update}, has the
   * committee approve it, and folds one empty block per epoch until a boundary enacts it.
   *
   * @return the epoch that boundary entered
   */
  long enact(byte[] update) {
    byte[] change =
        tablingBody(
            List.of(registerReturnAccount(), authorizeCommitteeHotKey()), parameterChange(update));
    apply(CONWAY_EPOCH, change);
    apply(CONWAY_EPOCH, votingBody(committeeYes(Blake2b.hash256(change))));
    for (long epoch = CONWAY_EPOCH + 1; epoch <= CONWAY_EPOCH + 4; epoch++) {
      LedgerAccountingProvider.ApplyResult result = apply(epoch);
      if (!result.boundaries().getLast().enactedActionIds().isEmpty()) {
        return epoch;
      }
    }
    throw new AssertionError("the committee-approved parameter change was not enacted");
  }

  /** Folds one Conway block at {@code epoch} carrying {@code bodies}. */
  LedgerAccountingProvider.ApplyResult apply(long epoch, byte[]... bodies) {
    List<LedgerAccountingProvider.BlockTransaction> transactions = new ArrayList<>();
    for (byte[] body : bodies) {
      transactions.add(
          new LedgerAccountingProvider.BodyTransaction(
              body, true, LedgerStateEventProjection.BodyFormat.CONWAY));
    }
    return applyBuilt(block(epoch, 9, transactions));
  }

  /** The ledger half of the provider's state, read back from its checkpoint. */
  LedgerState.Snapshot ledger() {
    LedgerAccountingCheckpointCodec.Decoded decoded =
        LedgerAccountingCheckpointCodec.unwrap(provider.checkpoint());
    CborReader payload = new CborReader(MemorySegment.ofArray(decoded.payload()));
    assertEquals(20L, payload.readArrayHeader());
    for (int index = 0; index < 10; index++) {
      payload.skipValue();
    }
    return LedgerStateCheckpointCodec.decode(
        payload.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  private LedgerAccountingProvider.Block block(
      long epoch, int protocolMajor, List<LedgerAccountingProvider.BlockTransaction> bodies) {
    int ordinal = epoch == tipEpoch ? blocksInTipEpoch : 0;
    byte[] hash = filled(32, 0x40);
    hash[30] = (byte) ordinal;
    hash[31] = (byte) epoch;
    return new LedgerAccountingProvider.Block(
        identity,
        nextBlockNo,
        Optional.ofNullable(tip),
        new LedgerAccountingProvider.Point(epoch * EPOCH_SLOTS + 1L + ordinal, hash),
        epoch,
        protocolMajor,
        0,
        null,
        bodies);
  }

  private LedgerAccountingProvider.ApplyResult applyBuilt(LedgerAccountingProvider.Block block) {
    LedgerAccountingProvider.ApplyResult result = provider.apply(block);
    blocksInTipEpoch = block.epoch() == tipEpoch ? blocksInTipEpoch + 1 : 1;
    tipEpoch = block.epoch();
    tip = block.point();
    nextBlockNo = block.blockNo() + 1;
    return result;
  }

  /**
   * A body that spends the unspent output, tables {@code govAction} with its deposit returning to
   * the fixture's reward account, and pays the deposits, the fee and the change.
   */
  private byte[] tablingBody(List<byte[]> certificates, byte[] govAction) {
    long deposits =
        GOV_ACTION_DEPOSIT
            + certificates.stream().filter(c -> c[1] == 7).count() * KEY_DEPOSIT; // reg_cert
    byte[] proposals =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(GOV_ACTION_DEPOSIT)
            .writeBytes(rewardAccount())
            .writeEncoded(govAction)
            .writeArrayHeader(2)
            .writeText("https://example.invalid/enacted-update")
            .writeBytes(filled(32, 0x24))
            .toByteArray();
    return spend(unspentCoin - deposits - FEE, certificates, null, proposals);
  }

  /** A body that spends the unspent output and casts {@code votes}; it pays only the fee. */
  private byte[] votingBody(byte[] votes) {
    return spend(unspentCoin - FEE, List.of(), votes, null);
  }

  private byte[] spend(long change, List<byte[]> certificates, byte[] votes, byte[] proposals) {
    byte[] baseAddress = new byte[57];
    Arrays.fill(baseAddress, 1, 29, (byte) 0x60);
    Arrays.fill(baseAddress, 29, 57, (byte) RETURN_CREDENTIAL);
    int fields =
        3
            + (certificates.isEmpty() ? 0 : 1)
            + (votes == null ? 0 : 1)
            + (proposals == null ? 0 : 1);
    CborWriter body = new CborWriter().writeMapHeader(fields);
    body.writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(unspent.transactionId())
        .writeUInt(unspent.index());
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(baseAddress)
        .writeUInt(1)
        .writeUInt(change);
    body.writeUInt(2).writeUInt(FEE);
    if (!certificates.isEmpty()) {
      body.writeUInt(4).writeArrayHeader(certificates.size());
      certificates.forEach(body::writeEncoded);
    }
    if (votes != null) {
      body.writeUInt(19).writeEncoded(votes);
    }
    if (proposals != null) {
      body.writeUInt(20).writeEncoded(proposals);
    }
    byte[] encoded = body.toByteArray();
    unspent = new InputRef(Blake2b.hash256(encoded), 0L);
    unspentCoin = change;
    return encoded;
  }

  /** {@code reg_cert = (7, stake_credential, coin)} for the return account's key hash. */
  private static byte[] registerReturnAccount() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, RETURN_CREDENTIAL))
        .writeUInt(KEY_DEPOSIT)
        .toByteArray();
  }

  /**
   * {@code auth_committee_hot_cert = (14, committee_cold_credential, committee_hot_credential)}.
   */
  private static byte[] authorizeCommitteeHotKey() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(14)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, COMMITTEE_COLD))
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, COMMITTEE_HOT))
        .toByteArray();
  }

  /**
   * {@code parameter_change_action = (0, gov_action_id / nil, protocol_param_update, policy_hash /
   * nil)} carrying {@code update} byte for byte.
   */
  private static byte[] parameterChange(byte[] update) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeEncoded(update)
        .writeNull()
        .toByteArray();
  }

  /**
   * {@code voting_procedures}: the committee hot key (voter role 0) votes yes (1) on index 0 of
   * {@code actionTxId}.
   */
  private static byte[] committeeYes(byte[] actionTxId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, COMMITTEE_HOT))
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(actionTxId)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  private static byte[] rewardAccount() {
    byte[] rewardAccount = filled(29, RETURN_CREDENTIAL);
    rewardAccount[0] = (byte) 0xE0;
    return rewardAccount;
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}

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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.AccountingProviderTestFixture;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Regression for the public provider's per-action DRep and SPO stake-weighted tally. */
final class Regression_70_GovActionStakeWeightedTally {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final byte[] DREP_A = Fixtures.hash28(0xA0);
  private static final byte[] DREP_B = Fixtures.hash28(0xB0);
  private static final byte[] DREP_C = Fixtures.hash28(0xC0);
  private static final byte[] STAKER_1 = Fixtures.hash28(0x01);
  private static final byte[] STAKER_2 = Fixtures.hash28(0x02);
  private static final byte[] STAKER_3 = Fixtures.hash28(0x03);
  private static final byte[] POOL_P = Fixtures.hash28(0x70);
  private static final byte[] POOL_Q = Fixtures.hash28(0x71);

  private static LedgerAccountingProjection conwayAccounting() {
    LedgerAccountingProjection accounting = AccountingProviderTestFixture.accounting();
    int[] majors = {2, 3, 4, 5, 7, 9};
    for (int index = 0; index < majors.length; index++) {
      accounting.apply(
          new IngestBlock(
              Fixtures.point((index + 1L) * EPOCH_SLOTS, 0x40 + index),
              index,
              List.of(),
              majors[index],
              0));
    }
    return accounting;
  }

  private static IngestBlock block(
      long slot, int hash, long blockNo, List<BlockTransaction> transactions) {
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, transactions, 9, 0);
  }

  private static IngestBlock emptyBlock(long slot, int hash, long blockNo) {
    return block(slot, hash, blockNo, List.of());
  }

  private static byte[] baseAddress(byte[] stake, int paymentFill) {
    byte[] address = Fixtures.baseAddress(paymentFill, 0);
    System.arraycopy(stake, 0, address, 29, stake.length);
    return address;
  }

  private static void writeCredential(CborWriter writer, byte[] credential) {
    writer.writeArrayHeader(2).writeUInt(0).writeBytes(credential);
  }

  private static void writeDrep(CborWriter writer, byte[] drep) {
    writer.writeArrayHeader(2).writeUInt(0).writeBytes(drep);
  }

  private static void writePoolRegistration(CborWriter writer, byte[] pool, int vrfFill) {
    writer
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(pool)
        .writeBytes(Fixtures.hash32(vrfFill))
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(Fixtures.rewardAccount(0x21))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull();
  }

  private static BlockTransaction accountingSeedTransaction() {
    byte[][] stakers = {STAKER_1, STAKER_2, STAKER_3};
    long[] coins = {300L, 100L, 100L};
    byte[][] pools = {POOL_P, POOL_Q, POOL_Q};
    byte[][] dreps = {DREP_A, DREP_B, DREP_C};

    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(stakers.length);
    for (int index = 0; index < stakers.length; index++) {
      body.writeMapHeader(2).writeUInt(0).writeBytes(baseAddress(stakers[index], 0x11 + index));
      body.writeUInt(1).writeUInt(coins[index]);
    }
    body.writeUInt(2).writeUInt(0).writeUInt(4).writeArrayHeader(8);
    for (byte[] drep : dreps) {
      body.writeArrayHeader(4).writeUInt(16);
      writeCredential(body, drep);
      body.writeUInt(0).writeNull();
    }
    writePoolRegistration(body, POOL_P, 0x7E);
    writePoolRegistration(body, POOL_Q, 0x7F);
    for (int index = 0; index < stakers.length; index++) {
      body.writeArrayHeader(5).writeUInt(13);
      writeCredential(body, stakers[index]);
      body.writeBytes(pools[index]);
      writeDrep(body, dreps[index]);
      body.writeUInt(0);
    }
    byte[] cbor = body.toByteArray();
    return new BlockTransaction(
        ConwayTx.decodeBody(cbor), cbor, Fixtures.emptyWits(), new byte[0], null, true);
  }

  @Test
  void providerComputesTheHandCheckedDrepAndSpoRatios() {
    LedgerAccountingProjection accounting = conwayAccounting();
    accounting.apply(block(6L * EPOCH_SLOTS + 1L, 0x51, 6, List.of(accountingSeedTransaction())));
    accounting.apply(emptyBlock(7L * EPOCH_SLOTS, 0x52, 7));
    accounting.apply(emptyBlock(8L * EPOCH_SLOTS, 0x53, 8));

    ProposalProcedure proposal =
        new ProposalProcedure(0L, Fixtures.rewardAccount(0x31), new GovAction.InfoAction());
    BlockTransaction proposalTransaction =
        Fixtures.btxStateEvents(
            Fixtures.txGov(0x30, new TxGovernance(List.of(proposal), Map.of())));
    byte[] proposalId = Blake2b.hash256(proposalTransaction.bodyBytes());
    GovActionId action = new GovActionId(proposalId, 0);
    accounting.apply(block(8L * EPOCH_SLOTS + 1L, 0x54, 9, List.of(proposalTransaction)));

    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, DREP_A), Map.of(action, Vote.YES),
            new Voter(Role.DREP_KEY, DREP_B), Map.of(action, Vote.ABSTAIN),
            new Voter(Role.POOL_KEY, POOL_P), Map.of(action, Vote.YES));
    accounting.apply(
        block(
            8L * EPOCH_SLOTS + 2L,
            0x55,
            10,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txGov(0x31, new TxGovernance(List.of(), votes))))));

    ActionTallyView tally = accounting.actionTally(new ActionId(proposalId, 0)).orElseThrow();
    assertEquals(BigInteger.valueOf(3L), tally.drep().numerator());
    assertEquals(BigInteger.valueOf(4L), tally.drep().denominator());
    assertEquals(BigInteger.valueOf(3L), tally.spo().numerator());
    assertEquals(BigInteger.valueOf(5L), tally.spo().denominator());
  }
}

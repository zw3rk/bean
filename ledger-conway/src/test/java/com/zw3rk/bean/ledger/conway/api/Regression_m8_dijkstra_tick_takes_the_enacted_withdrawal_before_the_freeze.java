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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * M8: on a Dijkstra (W42) boundary the indexer hands the tick what RATIFY enacted, so the mark the
 * boundary freezes carries the enacted treasury withdrawal and the returned governance deposit
 * (cardano-ledger {@code Dijkstra/Rules/Epoch.hs:176-177,191-214}; the node does the same in {@code
 * LedgerStateTracker.advanceEpochTo}). Conway's order, SNAP first, is unchanged. The chain is the
 * P6 chain with the return account delegated to a registered pool, so its reward balance is stake.
 */
final class Regression_m8_dijkstra_tick_takes_the_enacted_withdrawal_before_the_freeze {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long CONWAY_EPOCH = 5L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long POOL_COST = 1_000_000_000L;
  private static final long FEE = 200_000L;
  private static final int RETURN_CREDENTIAL = 0x71;
  private static final int COMMITTEE_COLD = 0x73;
  private static final int COMMITTEE_HOT = 0x74;
  private static final byte[] POOL_ID = filled(28, 0x6C);

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * + Dijkstra (W42): the enacted withdrawal and the returned deposit are in the mark the enacting
   * boundary freezes, because the tick took them before SNAP. The twin chain is Conway's order.
   */
  @Test
  void dijkstraMarkIncludesTheEnactedCredits() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Chain dijkstra = Chain.inConway(true);
    long withdrawal = dijkstra.treasury();
    dijkstra.table(withdrawal);
    // The control: Conway blocks on the same W42 network cross with Conway's order (LED29-2).
    Chain conway = Chain.inConway(false);
    conway.table(withdrawal);

    for (long epoch = CONWAY_EPOCH + 1; epoch <= CONWAY_EPOCH + 3; epoch++) {
      LedgerAccountingProvider.ApplyResult d = dijkstra.applyLater(epoch);
      LedgerAccountingProvider.ApplyResult c = conway.applyLater(epoch);
      assertEquals(
          c.boundaries().getLast().enactedActionIds().size(),
          d.boundaries().getLast().enactedActionIds().size(),
          "the same boundary enacts in both orders");
      if (d.boundaries().getLast().enactedActionIds().isEmpty()) {
        continue;
      }
      assertEquals(conway.rewards(), dijkstra.rewards(), "paid once, in full, in both orders");
      assertEquals(withdrawal + GOV_ACTION_DEPOSIT, dijkstra.rewards());
      long dijkstraMark = dijkstra.markStake(epoch + 1);
      long conwayMark = conway.markStake(epoch + 1);
      assertEquals(
          withdrawal + GOV_ACTION_DEPOSIT,
          dijkstraMark - conwayMark,
          "Dijkstra freezes the credits (POOLREAP, withdrawals, returns, then SNAP); Conway's"
              + " SNAP ran first");
      return;
    }
    throw new AssertionError("the withdrawal is enacted within three boundaries");
  }

  /**
   * One from-genesis provider folded through the five pre-Conway eras (one block and one epoch
   * each) and one empty Conway block at epoch 5, so that the treasury of epoch 5 is the one the
   * test reads. It carries the one unspent output the test's transactions chain on.
   */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private final LedgerAccountingProvider provider;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;
    private long tipEpoch = -1L;
    private int blocksInTipEpoch;
    private InputRef unspent;
    private long unspentCoin;

    private final boolean dijkstra;

    private Chain(
        boolean dijkstra,
        LedgerAccountingProvider.ChainIdentity identity,
        LedgerAccountingProvider provider,
        Map.Entry<InputRef, Long> funding) {
      this.dijkstra = dijkstra;
      this.identity = identity;
      this.provider = provider;
      this.unspent = funding.getKey();
      this.unspentCoin = funding.getValue();
    }

    static Chain inConway(boolean dijkstra) {
      LedgerAccountingProvider.EpochSchedule schedule =
          new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
      LedgerAccountingProvider.GenesisInputs fixture =
          LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
      // Protocol version 9.0: the translated Conway array is in the bootstrap phase.
      String shelley =
          fixture
              .shelleyJson()
              .replace(
                  "\"protocolVersion\": { \"major\": 2, \"minor\": 0 }",
                  "\"protocolVersion\": { \"major\": 9, \"minor\": 0 }");
      assertTrue(!shelley.equals(fixture.shelleyJson()), "the protocol version was raised");
      LedgerAccountingProvider.GenesisInputs inputs =
          new LedgerAccountingProvider.GenesisInputs(
              fixture.byronJson(), shelley, fixture.alonzoJson(), fixture.conwayJson(), schedule);
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      Chain chain =
          new Chain(dijkstra, 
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
        chain.applyBuilt(chain.block(epoch, preConwayMajors[epoch], List.of()));
      }
      chain.apply(CONWAY_EPOCH);
      assertEquals("CONWAY", chain.provider.state().era());
      return chain;
    }

    long treasury() {
      return provider.state().pots().orElseThrow().treasury();
    }

    /**
     * Tables a withdrawal of {@code coin} to the test's reward account, registers that account and
     * authorizes the committee's hot key, then casts the committee's Yes. Returns the tabling body.
     */
    byte[] table(long coin) {
      byte[] proposals =
          new CborWriter()
              .writeArrayHeader(1)
              .writeArrayHeader(4)
              .writeUInt(GOV_ACTION_DEPOSIT)
              .writeBytes(rewardAccount())
              .writeEncoded(treasuryWithdrawal(coin))
              .writeArrayHeader(2)
              .writeText("https://example.invalid/p6")
              .writeBytes(filled(32, 0x26))
              .toByteArray();
      byte[] tabling =
          spend(
              unspentCoin - GOV_ACTION_DEPOSIT - KEY_DEPOSIT - POOL_DEPOSIT - FEE,
              List.of(
                  registerReturnAccount(),
                  authorizeCommitteeHotKey(),
                  registerPool(),
                  delegateReturnAccountToPool()),
              null,
              proposals);
      apply(CONWAY_EPOCH, tabling);
      apply(
          CONWAY_EPOCH,
          spend(unspentCoin - FEE, List.of(), committeeYes(Blake2b.hash256(tabling)), null));
      return tabling;
    }

    /** The block of {@code epoch} in the chain's era after the tabling: Dijkstra when asked. */
    LedgerAccountingProvider.ApplyResult applyLater(long epoch) {
      return applyBuilt(block(epoch, dijkstra ? 12 : 9, List.of()), dijkstra ? List.of() : null);
    }

    LedgerAccountingProvider.ApplyResult apply(long epoch, byte[]... bodies) {
      List<LedgerAccountingProvider.BlockTransaction> transactions = new ArrayList<>();
      for (byte[] body : bodies) {
        transactions.add(
            new LedgerAccountingProvider.BodyTransaction(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY));
      }
      return applyBuilt(block(epoch, 9, transactions));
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
      return applyBuilt(block, null);
    }

    /** {@code closure}: the certified closure a Dijkstra block must state, else {@code null}. */
    private LedgerAccountingProvider.ApplyResult applyBuilt(
        LedgerAccountingProvider.Block block,
        List<LedgerAccountingProvider.BlockTransaction> closure) {
      LedgerAccountingProvider.ApplyResult result = provider.apply(block, List.of(), closure);
      blocksInTipEpoch = block.epoch() == tipEpoch ? blocksInTipEpoch + 1 : 1;
      tipEpoch = block.epoch();
      tip = block.point();
      nextBlockNo = block.blockNo() + 1;
      return result;
    }

    /** A body that spends the unspent output into one change output; value is conserved. */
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

    long markStake(long epoch) {
      return provider.poolDistribution(epoch).orElseThrow().totalActiveStake();
    }

    long rewards() {
      return provider
          .account(new LedgerStateEventProjection.Credential(false, filled(28, RETURN_CREDENTIAL)))
          .rewards();
    }
  }

  /** {@code treasury_withdrawals_action = (2, {reward_account => coin}, policy_hash / nil)}. */
  private static byte[] treasuryWithdrawal(long coin) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeMapHeader(1)
        .writeBytes(rewardAccount())
        .writeUInt(coin)
        .writeNull()
        .toByteArray();
  }

  /** {@code pool_registration_cert = (3, pool_params)}, owned by and paying the return account. */
  private static byte[] registerPool() {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(POOL_ID)
        .writeBytes(filled(32, 0x6D))
        .writeUInt(0)
        .writeUInt(POOL_COST)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(100)
        .writeBytes(rewardAccount())
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(filled(28, RETURN_CREDENTIAL))
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  /** {@code stake_delegation_cert = (2, stake_credential, pool_keyhash)}. */
  private static byte[] delegateReturnAccountToPool() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, RETURN_CREDENTIAL))
        .writeBytes(POOL_ID)
        .toByteArray();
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

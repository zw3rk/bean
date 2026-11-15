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
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T5: RATIFY at a boundary takes the proposals, and the votes on them, as they stood at the
 * previous boundary. The accounting fold handed it the live proposals instead, so an action tabled
 * and voted during an epoch was enacted entering the next one, and a vote cast during an epoch
 * counted at the boundary that ends it: both one boundary before the chain.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/}: the
 * pulser created at the end of each boundary freezes the proposals of that moment, {@code
 * dpProposals = proposalsActions props} ({@code Conway/Governance.hs:510}, created by {@code
 * setFreshDRepPulsingState} at {@code Conway/Rules/Epoch.hs:376}). The next boundary takes RATIFY's
 * verdict from that pulser ({@code extractDRepPulsingState}, {@code Epoch.hs:300-301}) and only
 * applies it to the live proposals, which hold everything tabled and voted since ({@code
 * Epoch.hs:306-319}, the note above {@code proposalsApplyEnactment}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same rule ({@code Governance.hs:512}; {@code
 * Epoch.hs:303-304, :309-322, :379}).
 *
 * <p>The fold is the provider's own, as in the P6 regression: Byron genesis, one block per
 * pre-Conway era, Conway in its bootstrap phase from epoch 5, where the genesis committee member's
 * Yes ratifies a withdrawal (a pool may not vote on one, and the DRep gate is waived).
 */
final class Regression_t5_fold_ratifies_the_proposals_frozen_at_the_previous_boundary {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long CONWAY_EPOCH = 5L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 200_000L;
  private static final long WITHDRAWAL = 1_000_000_000L;
  private static final int RETURN_CREDENTIAL = 0x71;
  private static final int COMMITTEE_COLD = 0x73; // the fixture's one genesis committee member
  private static final int COMMITTEE_HOT = 0x74;

  // ---- fail before the fix -------------------------------------------------------------------

  /**
   * A withdrawal tabled in epoch 5 and voted Yes in epoch 5 is not in the set the boundary into
   * epoch 5 froze, so the boundary into epoch 6 does not ratify it. The boundary into epoch 6
   * freezes it with its vote, and the boundary into epoch 7 enacts it and pays it.
   */
  @Test
  void aWithdrawalTabledAndVotedInAnEpochIsNotEnactedEnteringTheNext() {
    Chain chain = Chain.inConway();
    byte[] tabling = chain.table(WITHDRAWAL);
    chain.voteYes(CONWAY_EPOCH, tabling);

    LedgerAccountingProvider.ApplyResult first = chain.apply(CONWAY_EPOCH + 1);

    assertEquals(
        List.of(),
        first.boundaries().getLast().enactedActionIds(),
        "the boundary into epoch 6 ratifies the proposals frozen entering epoch 5: none");
    assertEquals(0L, chain.rewards(), "nothing is paid entering epoch 6");

    LedgerAccountingProvider.ApplyResult second = chain.apply(CONWAY_EPOCH + 2);

    assertEnacted(tabling, second);
    assertEquals(WITHDRAWAL + GOV_ACTION_DEPOSIT, chain.rewards());
  }

  /**
   * The vote is frozen with the proposal: a withdrawal tabled in epoch 5 with no vote is frozen
   * without one entering epoch 6. The committee's Yes, cast in epoch 6, is not in that set, so the
   * boundary into epoch 7 does not enact the withdrawal; the boundary into epoch 8 does.
   */
  @Test
  void aVoteCastDuringAnEpochCountsOnlyFromTheBoundaryAfterItsEnd() {
    Chain chain = Chain.inConway();
    byte[] tabling = chain.table(WITHDRAWAL);
    assertEquals(
        List.of(), chain.apply(CONWAY_EPOCH + 1).boundaries().getLast().enactedActionIds());
    chain.voteYes(CONWAY_EPOCH + 1, tabling);

    LedgerAccountingProvider.ApplyResult frozenWithoutTheVote = chain.apply(CONWAY_EPOCH + 2);

    assertEquals(
        List.of(),
        frozenWithoutTheVote.boundaries().getLast().enactedActionIds(),
        "the set frozen entering epoch 6 holds the withdrawal without the Yes cast in epoch 6");
    assertEquals(0L, chain.rewards());

    LedgerAccountingProvider.ApplyResult frozenWithTheVote = chain.apply(CONWAY_EPOCH + 3);

    assertEnacted(tabling, frozenWithTheVote);
    assertEquals(WITHDRAWAL + GOV_ACTION_DEPOSIT, chain.rewards());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A withdrawal tabled and voted in epoch 5 is enacted once within the next two boundaries and
   * paid once, its deposit with it: what is frozen with its vote is ratified. Which of the two
   * boundaries enacts it is the subject of the tests above, not of this one. A checkpoint taken in
   * epoch 6 and restored folds the boundary into epoch 7 to the same verdict and the same pots as
   * the provider that was not restored.
   */
  @Test
  void aWithdrawalFrozenWithItsVoteIsEnactedOnceAndSurvivesACheckpoint() {
    Chain chain = Chain.inConway();
    Chain twin = Chain.inConway();
    byte[] tabling = chain.table(WITHDRAWAL);
    twin.table(WITHDRAWAL);
    chain.voteYes(CONWAY_EPOCH, tabling);
    twin.voteYes(CONWAY_EPOCH, tabling);

    int enactments = 0;
    for (long epoch = CONWAY_EPOCH + 1; epoch <= CONWAY_EPOCH + 2; epoch++) {
      LedgerAccountingProvider.ApplyResult applied = chain.apply(epoch);
      LedgerAccountingProvider.ApplyResult restored = twin.apply(epoch);
      assertEquals(
          applied.boundaries().getLast().enactedActionIds().size(),
          restored.boundaries().getLast().enactedActionIds().size(),
          "the restored provider enacts what the continuous one enacts");
      assertEquals(applied.state().pots(), restored.state().pots());
      if (!applied.boundaries().getLast().enactedActionIds().isEmpty()) {
        assertEnacted(tabling, applied);
        enactments++;
      }
      twin.restoreFromCheckpoint();
    }
    assertEquals(1, enactments, "enacted once");
    assertEquals(WITHDRAWAL + GOV_ACTION_DEPOSIT, chain.rewards(), "paid once, with the deposit");
    assertEquals(chain.rewards(), twin.rewards());
  }

  private static void assertEnacted(byte[] tabling, LedgerAccountingProvider.ApplyResult applied) {
    List<LedgerGovernanceProjection.ActionId> enacted =
        applied.boundaries().getLast().enactedActionIds();
    assertEquals(1, enacted.size(), "the withdrawal is enacted");
    assertEquals(
        java.util.HexFormat.of().formatHex(Blake2b.hash256(tabling)),
        java.util.HexFormat.of().formatHex(enacted.getFirst().txId()));
  }

  /**
   * One from-genesis provider folded through the five pre-Conway eras (one block and one epoch
   * each) and one empty Conway block at epoch 5. It carries the one unspent output the test's
   * transactions chain on.
   */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private LedgerAccountingProvider provider;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;
    private long tipEpoch = -1L;
    private int blocksInTipEpoch;
    private InputRef unspent;
    private long unspentCoin;

    private Chain(
        LedgerAccountingProvider.ChainIdentity identity,
        LedgerAccountingProvider provider,
        Map.Entry<InputRef, Long> funding) {
      this.identity = identity;
      this.provider = provider;
      this.unspent = funding.getKey();
      this.unspentCoin = funding.getValue();
    }

    static Chain inConway() {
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
          new Chain(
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

    /** Replace the provider by one restored from its own checkpoint. */
    void restoreFromCheckpoint() {
      provider = LedgerAccountingProvider.restore(identity, provider.checkpoint());
    }

    /**
     * In epoch 5: tables a withdrawal of {@code coin} to the test's reward account, registers that
     * account and authorizes the committee's hot key. Returns the tabling body.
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
              .writeText("https://example.invalid/t5")
              .writeBytes(filled(32, 0x25))
              .toByteArray();
      byte[] tabling =
          spend(
              unspentCoin - GOV_ACTION_DEPOSIT - KEY_DEPOSIT - FEE,
              List.of(registerReturnAccount(), authorizeCommitteeHotKey()),
              null,
              proposals);
      apply(CONWAY_EPOCH, tabling);
      return tabling;
    }

    /** In {@code epoch}: the committee's Yes on the action {@code tabling} tabled. */
    void voteYes(long epoch, byte[] tabling) {
      apply(
          epoch, spend(unspentCoin - FEE, List.of(), committeeYes(Blake2b.hash256(tabling)), null));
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
          new LedgerAccountingProvider.Point(
              // HC18: past the randomness stabilisation window, so every epoch has its reward
              // update, as an epoch of a live chain does.
              epoch * EPOCH_SLOTS
                  + LedgerAccountingGenesisSeedCodecTest.PULSER_WAITS_THROUGH
                  + 1L
                  + ordinal,
              hash),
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

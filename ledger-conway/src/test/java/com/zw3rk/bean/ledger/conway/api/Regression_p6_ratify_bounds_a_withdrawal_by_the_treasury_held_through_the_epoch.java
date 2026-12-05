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
 * P6: RATIFY bounds a treasury withdrawal by the treasury that was held through the completed
 * epoch, not by the treasury after the boundary's own reward update and donations. The fold ticked
 * the epoch first and handed RATIFY the pot it found afterwards, so a withdrawal above the frozen
 * treasury and within the grown one was enacted and paid.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/}:
 * {@code withdrawalCanWithdraw} is {@code fold m <= treasury} ({@code
 * Conway/Rules/Ratify.hs:292-295}) and RATIFY calls it with {@code ensTreasury} of its own enact
 * state ({@code :340}). That value is set when the pulser is created, at the end of the previous
 * boundary: {@code dpEnactState = mkEnactState govState & ensTreasuryL .~ epochState ^. treasuryL}
 * ({@code Conway/Governance.hs:505-509}, called at {@code Conway/Rules/Epoch.hs:376}). At the
 * boundary that consumes the pulser the reward update is applied before EPOCH ({@code
 * Conway/Rules/NewEpoch.hs:168-175}), the ratified withdrawals are taken from the pot ({@code
 * Epoch.hs:300-304}, {@code :239}) and only then do the donations and the unclaimed deposits enter
 * it ({@code Epoch.hs:354}). {@code cardano-ledger-conway-1.22.1.0} has the same rule ({@code
 * Ratify.hs:292-295, :340}; {@code Governance.hs:507-511}; {@code Epoch.hs:303-307, :242, :357,
 * :379}; {@code NewEpoch.hs:172-179}).
 *
 * <p>The fold here is the provider's own: Byron genesis, one block per pre-Conway era, Conway in
 * its bootstrap phase from epoch 5, where the genesis committee member's Yes ratifies a withdrawal.
 * Every reward update adds {@code floor(tau * (fees + deltaR1))} to the treasury, so the treasury
 * grows at every boundary. Through Alonzo the Shelley genesis's {@code decentralisationParam} 1 is
 * in force and {@code deltaR1 = floor(rho * reserves)}: about nine billion ada per epoch. From
 * Babbage {@code d} is 0 ({@code ppDG = to (const minBound)}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:199}) and {@code deltaR1} is {@code rho *
 * reserves} times the epoch's blocks made over the {@code 0.05 * 86400} expected ({@code
 * Shelley/LedgerState/PulsingReward.hs:126-138}), so every block carries an issuer, as every block
 * of a live chain does ({@link #ISSUER}): without one no block is made and the pot stops growing.
 */
final class Regression_p6_ratify_bounds_a_withdrawal_by_the_treasury_held_through_the_epoch {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long CONWAY_EPOCH = 5L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 200_000L;
  private static final int RETURN_CREDENTIAL = 0x71;
  private static final int COMMITTEE_COLD = 0x73; // the fixture's one genesis committee member
  private static final int COMMITTEE_HOT = 0x74;

  /** The issuer of every block: a key hash with no pool registered, which still makes blocks. */
  private static final byte[] ISSUER = filled(28, 0x7A);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * A withdrawal of one lovelace more than the treasury held through epoch 5, with the committee's
   * Yes. The boundary into epoch 6 adds its reward update to the treasury, and the withdrawal fits
   * the grown pot only: it stays tabled and nothing is paid. The boundary into epoch 7 ratifies
   * against the treasury held through epoch 6, which covers it.
   */
  @Test
  void aWithdrawalAboveTheTreasuryHeldThroughTheEpochStaysTabled() {
    Chain chain = Chain.inConway();
    long held = chain.treasury();
    long withdrawal = held + 1L;
    byte[] tabling = chain.table(withdrawal);

    LedgerAccountingProvider.ApplyResult first = chain.apply(CONWAY_EPOCH + 1);

    assertTrue(
        first.boundaries().getLast().enactedActionIds().isEmpty(),
        "ensTreasury is the treasury held through epoch 5: " + held + " < " + withdrawal);
    assertEquals(0L, chain.rewards(), "nothing is paid");
    long grown = first.state().pots().orElseThrow().treasury();
    assertTrue(grown >= withdrawal, "the withdrawal fits the treasury after the boundary");
    assertEquals(
        held,
        first.boundaries().getLast().completedEpoch().pots().treasury(),
        "the treasury epoch 5 was held with");

    LedgerAccountingProvider.ApplyResult second = chain.apply(CONWAY_EPOCH + 2);

    assertEnacted(tabling, second);
    assertEquals(withdrawal + GOV_ACTION_DEPOSIT, chain.rewards());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A withdrawal of exactly the treasury held through epoch 5 ({@code <=} is inclusive) is enacted,
   * taken from the pot and paid to its registered account, as before. Which boundary enacts it is
   * not this test's subject and is not fixed here: the treasury only grows in this fold, so the
   * withdrawal fits the bound of every boundary from the one into epoch 6 on. The twin chain
   * differs in the amount alone, which no treasury covers, so its pot is this chain's without the
   * withdrawal.
   */
  @Test
  void aWithdrawalOfTheTreasuryHeldThroughTheEpochIsEnactedAndPaid() {
    Chain chain = Chain.inConway();
    long held = chain.treasury();
    byte[] tabling = chain.table(held);
    Chain twin = Chain.inConway();
    twin.table(Long.MAX_VALUE / 4);

    for (long epoch = CONWAY_EPOCH + 1; epoch <= CONWAY_EPOCH + 3; epoch++) {
      LedgerAccountingProvider.ApplyResult applied = chain.apply(epoch);
      LedgerAccountingProvider.ApplyResult unpaid = twin.apply(epoch);
      assertTrue(unpaid.boundaries().getLast().enactedActionIds().isEmpty());
      if (applied.boundaries().getLast().enactedActionIds().isEmpty()) {
        assertEquals(0L, chain.rewards(), "nothing is paid before the enactment");
        continue;
      }
      assertEnacted(tabling, applied);
      assertEquals(held + GOV_ACTION_DEPOSIT, chain.rewards(), "the withdrawal and the deposit");
      assertEquals(
          unpaid.state().pots().orElseThrow().treasury() - held,
          applied.state().pots().orElseThrow().treasury(),
          "the pot after the boundary, less the withdrawal");
      return;
    }
    throw new AssertionError("the withdrawal is enacted within three boundaries");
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
              unspentCoin - GOV_ACTION_DEPOSIT - KEY_DEPOSIT - FEE,
              List.of(registerReturnAccount(), authorizeCommitteeHotKey()),
              null,
              proposals);
      apply(CONWAY_EPOCH, tabling);
      apply(
          CONWAY_EPOCH,
          spend(unspentCoin - FEE, List.of(), committeeYes(Blake2b.hash256(tabling)), null));
      return tabling;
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
          ISSUER,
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

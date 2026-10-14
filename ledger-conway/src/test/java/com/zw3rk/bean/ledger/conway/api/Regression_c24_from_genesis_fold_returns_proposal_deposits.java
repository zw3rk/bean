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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
 * C24: a governance proposal tabled in a <b>from-genesis</b> accounting fold gets its deposit back.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: the GOV rule stamps every tabled action with {@code
 * gasExpiresAfter = curEpoch + ppGovActionLifetime}, read from the protocol parameters in force
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:409-417, 562-563}); RATIFY
 * removes it once {@code gasExpiresAfter < reCurrentEpoch} ({@code Conway/Rules/Ratify.hs:357});
 * and the EPOCH rule returns the deposit of every removed action, expired or enacted, to its return
 * account ({@code Conway/Rules/Epoch.hs:183-197} {@code returnProposalDeposits}, applied to {@code
 * allRemovedGovActions} at {@code :331-333}). cardano-ledger-conway-1.22.1.0 has the same three
 * rules ({@code Gov.hs:420-428, 574-575}; {@code Ratify.hs:357}; {@code Epoch.hs:186-200,
 * 334-336}).
 *
 * <p>The fold here is the provider's own: Byron genesis, one block per pre-Conway era, Conway from
 * epoch 5. With the fixture's {@code govActionLifetime} of 30 a proposal tabled in epoch 5 expires
 * after epoch 35 and is removed at the boundary entering epoch 37.
 */
final class Regression_c24_from_genesis_fold_returns_proposal_deposits {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final long CONWAY_EPOCH = 5L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 200_000L;
  private static final int RETURN_CREDENTIAL = 0x71;
  private static final int COMMITTEE_COLD = 0x73; // the fixture's one genesis committee member
  private static final int COMMITTEE_HOT = 0x74;
  private static final long RAISED_LIFETIME = 40L;

  /**
   * The failing half, expiry. Before the fix the ledger half of the fold never learned the Conway
   * {@code govActionLifetime}, tracked no deposit, and credited nothing at the removal boundary.
   */
  @Test
  void aProposalTabledInAFromGenesisFoldGetsItsDepositBackWhenItExpires() {
    Chain chain = Chain.throughBabbage(false);
    long removalEpoch = CONWAY_EPOCH + chain.genesisLifetime + 2;
    byte[] tabling = chain.tablingBody(List.of(registerReturnAccount()), infoAction());
    chain.apply(CONWAY_EPOCH, tabling);

    // A checkpoint taken while the action is tabled must carry the locked deposit too.
    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(chain.identity, chain.provider.checkpoint());

    // P34: a block more than one epoch later crosses no boundary, so every epoch has a block.
    List<LedgerAccountingProvider.Block> epochs = new ArrayList<>();
    for (long epoch = CONWAY_EPOCH + 1; epoch < removalEpoch - 1; epoch++) {
      LedgerAccountingProvider.Block filler = chain.block(epoch);
      chain.applyBuilt(filler);
      epochs.add(filler);
    }
    LedgerAccountingProvider.Block quietBlock = chain.block(removalEpoch - 1);
    chain.applyBuilt(quietBlock);
    LedgerAccountingProvider.Frontier beforeRemoval = chain.provider.state().frontier();
    assertEquals(0L, chain.rewards(), "still locked one boundary before removal");

    LedgerAccountingProvider.Block removalBlock = chain.block(removalEpoch);
    LedgerAccountingProvider.ApplyResult removal = chain.applyBuilt(removalBlock);

    assertOnlyAction(tabling, removal.boundaries().getLast().expiredActionIds());
    assertEquals(
        GOV_ACTION_DEPOSIT,
        chain.rewards(),
        "the removed action's deposit is credited to its registered return account");

    // The return is part of the block's atomic fold: a rollback re-locks it, a replay re-pays it.
    byte[] refunded = chain.provider.checkpoint();
    chain.provider.rollbackTo(beforeRemoval);
    assertEquals(0L, chain.rewards(), "rollback across the boundary re-locks it");
    chain.provider.apply(removalBlock);
    assertArrayEquals(refunded, chain.provider.checkpoint(), "replay pays it exactly once");

    // The provider restored from the mid-life checkpoint reaches the same state.
    epochs.forEach(restored::apply);
    restored.apply(quietBlock);
    restored.apply(removalBlock);
    assertEquals(GOV_ACTION_DEPOSIT, chain.rewardsOf(restored));
    assertArrayEquals(refunded, restored.checkpoint());
  }

  /**
   * The failing half, enactment, and the lifetime that follows it. An enacted action is removed
   * like an expired one, so its deposit returns at the enacting boundary. The action here raises
   * {@code govActionLifetime} from 30 to 40: an action tabled afterwards carries the raised
   * lifetime ({@code Gov.hs:562-563} reads it from the parameters in force), so its deposit is
   * still locked at the boundary the old lifetime would have removed it at.
   */
  @Test
  void anEnactedActionReturnsItsDepositAndItsNewLifetimeSchedulesLaterDeposits() {
    Chain chain = Chain.throughBabbage(true);
    assertNotEquals(RAISED_LIFETIME, chain.genesisLifetime);
    byte[] change =
        chain.tablingBody(
            List.of(registerReturnAccount(), authorizeCommitteeHotKey()),
            lifetimeChange(RAISED_LIFETIME));
    chain.apply(CONWAY_EPOCH, change);
    chain.apply(CONWAY_EPOCH, chain.votingBody(committeeYes(Blake2b.hash256(change))));

    long enactedEntering = -1L;
    for (long epoch = CONWAY_EPOCH + 1; epoch <= CONWAY_EPOCH + 4 && enactedEntering < 0; epoch++) {
      LedgerAccountingProvider.ApplyResult result = chain.apply(epoch);
      if (!result.boundaries().getLast().enactedActionIds().isEmpty()) {
        assertOnlyAction(change, result.boundaries().getLast().enactedActionIds());
        enactedEntering = epoch;
      }
    }
    assertTrue(enactedEntering > 0, "the committee-approved parameter change is enacted");
    assertEquals(
        GOV_ACTION_DEPOSIT,
        chain.rewards(),
        "the enacted action's deposit is credited at the boundary that enacts it");

    byte[] later = chain.tablingBody(List.of(), infoAction());
    chain.apply(enactedEntering, later);

    LedgerAccountingProvider.ApplyResult superseded =
        chain.apply(enactedEntering + chain.genesisLifetime + 2);
    for (LedgerAccountingProvider.BoundaryResult boundary : superseded.boundaries()) {
      assertTrue(boundary.expiredActionIds().isEmpty(), "entering " + boundary.enteredEpoch());
    }
    assertEquals(
        GOV_ACTION_DEPOSIT,
        chain.rewards(),
        "the later action is not removed on the lifetime the enactment replaced");

    LedgerAccountingProvider.ApplyResult removal =
        chain.apply(enactedEntering + RAISED_LIFETIME + 2);
    assertOnlyAction(later, removal.boundaries().getLast().expiredActionIds());
    assertEquals(
        2 * GOV_ACTION_DEPOSIT,
        chain.rewards(),
        "it is removed on the lifetime it was tabled under");
  }

  /**
   * The valid neighbour: the deposit stays locked for the whole lifetime. Nothing is credited, and
   * nothing expires, up to and including the boundary just before the removal one ({@code
   * gasExpiresAfter < reCurrentEpoch} is strict, and {@code reCurrentEpoch} is the completed
   * epoch).
   */
  @Test
  void theDepositStaysLockedUntilTheRemovalBoundary() {
    Chain chain = Chain.throughBabbage(false);
    long removalEpoch = CONWAY_EPOCH + chain.genesisLifetime + 2;
    chain.apply(CONWAY_EPOCH, chain.tablingBody(List.of(registerReturnAccount()), infoAction()));

    LedgerAccountingProvider.AccountView tabled = chain.account(chain.provider);
    assertTrue(tabled.registered(), "the return account is registered by the same transaction");
    assertEquals(0L, tabled.rewards());
    assertEquals(chain.unspentCoin, tabled.utxoStake(), "the change output is the account's stake");

    LedgerAccountingProvider.ApplyResult quiet = chain.apply(removalEpoch - 1);

    assertEquals(removalEpoch - 1 - CONWAY_EPOCH, quiet.boundaries().size());
    for (LedgerAccountingProvider.BoundaryResult boundary : quiet.boundaries()) {
      assertTrue(
          boundary.expiredActionIds().isEmpty(),
          "no expiry at the boundary entering " + boundary.enteredEpoch());
    }
    assertEquals(0L, chain.rewards(), "no return before the removal boundary");
  }

  private static void assertOnlyAction(
      byte[] tablingBody, List<LedgerGovernanceProjection.ActionId> actions) {
    assertEquals(1, actions.size());
    assertArrayEquals(Blake2b.hash256(tablingBody), actions.getFirst().txId());
    assertEquals(0, actions.getFirst().index());
  }

  /**
   * One from-genesis provider folded through the five pre-Conway eras (one block and one epoch
   * each, because the protocol array is translated one shape per boundary), ready for the first
   * Conway block at epoch 5. It also carries the one unspent output the test's transactions chain
   * on: first the largest Byron genesis output, then each transaction's change.
   */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private final LedgerAccountingProvider provider;
    private final long genesisLifetime;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;
    private long tipEpoch;
    private int blocksInTipEpoch;
    private InputRef unspent;
    private long unspentCoin;

    private Chain(
        LedgerAccountingProvider.ChainIdentity identity,
        LedgerAccountingProvider provider,
        long genesisLifetime,
        Map.Entry<InputRef, Long> funding) {
      this.identity = identity;
      this.provider = provider;
      this.genesisLifetime = genesisLifetime;
      this.tipEpoch = -1L;
      this.unspent = funding.getKey();
      this.unspentCoin = funding.getValue();
    }

    /**
     * @param conwayBootstrap whether the genesis protocol version is 9.0, so that the translated
     *     Conway array is in the bootstrap phase a real chain enters Conway in (the array's version
     *     is otherwise the fixture's 2.0, carried verbatim through every translation)
     */
    static Chain throughBabbage(boolean conwayBootstrap) {
      LedgerAccountingProvider.EpochSchedule schedule =
          new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
      LedgerAccountingProvider.GenesisInputs inputs =
          LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
      if (conwayBootstrap) {
        String shelley =
            inputs
                .shelleyJson()
                .replace(
                    "\"protocolVersion\": { \"major\": 2, \"minor\": 0 }",
                    "\"protocolVersion\": { \"major\": 9, \"minor\": 0 }");
        assertNotEquals(inputs.shelleyJson(), shelley, "the fixture's protocol version was raised");
        inputs =
            new LedgerAccountingProvider.GenesisInputs(
                inputs.byronJson(), shelley, inputs.alonzoJson(), inputs.conwayJson(), schedule);
      }
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      Chain chain =
          new Chain(
              identity,
              LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs),
              LedgerAccountingGenesisSeed.conwayGenesisParams(inputs.conwayJson())
                  .govActionLifetime(),
              LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson())
                  .entrySet()
                  .stream()
                  .max(Map.Entry.comparingByValue())
                  .orElseThrow());
      int[] preConwayMajors = {2, 3, 4, 5, 7};
      for (int epoch = 0; epoch < preConwayMajors.length; epoch++) {
        chain.applyBuilt(chain.block(epoch, preConwayMajors[epoch], List.of()));
      }
      assertEquals("BABBAGE", chain.provider.state().era());
      return chain;
    }

    /** The next Conway block at {@code epoch}; building it does not move the chain. */
    LedgerAccountingProvider.Block block(long epoch, byte[]... bodies) {
      List<LedgerAccountingProvider.BlockTransaction> transactions = new ArrayList<>();
      for (byte[] body : bodies) {
        transactions.add(
            new LedgerAccountingProvider.BodyTransaction(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY));
      }
      return block(epoch, 9, transactions);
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

    /**
     * Apply a block at {@code epoch} carrying {@code bodies}, after one empty block in each epoch
     * between the tip's and {@code epoch}: a block more than one epoch after the fold's epoch
     * crosses no boundary (P34). The result holds the boundaries of all of them.
     */
    LedgerAccountingProvider.ApplyResult apply(long epoch, byte[]... bodies) {
      List<LedgerAccountingProvider.BoundaryResult> crossed = new ArrayList<>();
      for (long skipped = tipEpoch + 1; skipped < epoch; skipped++) {
        crossed.addAll(applyBuilt(block(skipped)).boundaries());
      }
      LedgerAccountingProvider.ApplyResult last = applyBuilt(block(epoch, bodies));
      crossed.addAll(last.boundaries());
      return new LedgerAccountingProvider.ApplyResult(
          last.state(), crossed, last.withdrawals(), last.transactions());
    }

    LedgerAccountingProvider.ApplyResult applyBuilt(LedgerAccountingProvider.Block block) {
      LedgerAccountingProvider.ApplyResult result = provider.apply(block);
      blocksInTipEpoch = block.epoch() == tipEpoch ? blocksInTipEpoch + 1 : 1;
      tipEpoch = block.epoch();
      tip = block.point();
      nextBlockNo = block.blockNo() + 1;
      return result;
    }

    /**
     * A body that spends the unspent output, tables {@code govAction} with its deposit returning to
     * the test's reward account, and pays the deposits, the fee and the change. Value is conserved.
     */
    byte[] tablingBody(List<byte[]> certificates, byte[] govAction) {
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
              .writeText("https://example.invalid/c24")
              .writeBytes(filled(32, 0x24))
              .toByteArray();
      return spend(unspentCoin - deposits - FEE, certificates, null, proposals);
    }

    /** A body that spends the unspent output and casts {@code votes}; it pays only the fee. */
    byte[] votingBody(byte[] votes) {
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

    LedgerAccountingProvider.AccountView account(LedgerAccountingProvider target) {
      return target.account(
          new LedgerStateEventProjection.Credential(false, filled(28, RETURN_CREDENTIAL)));
    }

    long rewards() {
      return rewardsOf(provider);
    }

    long rewardsOf(LedgerAccountingProvider target) {
      return account(target).rewards();
    }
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

  /** {@code info_action = (6)}. */
  private static byte[] infoAction() {
    return new CborWriter().writeArrayHeader(1).writeUInt(6).toByteArray();
  }

  /**
   * {@code parameter_change_action = (0, gov_action_id / nil, protocol_param_update, policy_hash /
   * nil)} whose update sets key 29, {@code govActionLifetime}.
   */
  private static byte[] lifetimeChange(long lifetime) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeMapHeader(1)
        .writeUInt(29)
        .writeUInt(lifetime)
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

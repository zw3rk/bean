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
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.Ws39SettledFixtures.credential;
import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * Fixtures of the reward-drift root-cause analysis (2026-10-13): a from-genesis node wired as
 * {@link Ws58ChainFixtures#boot} wires it, at protocol version 10 (past the Conway bootstrap
 * phase), with parameters small enough that a DRep expires and a pool default vote decides inside a
 * handful of epochs. Every chain goes through the production follow composite, so the recurring
 * RATIFY tally under test is the node's own ({@code GovernanceBoot.recurringRatifyInputs}, {@code
 * RatifyMonitor.assemble}).
 *
 * <p>The observable is σ's: an enacted action returns its deposit to the registered return account,
 * and a deposit is stake.
 */
final class RcaRatifyFixtures {

  private RcaRatifyFixtures() {}

  static final long EPOCH = 86_400L; // preview's linear schedule
  static final long DEPOSIT = 100_000_000_000L;
  static final long WITHDRAWAL = 1_000_000_000_000L;
  static final long TREASURY = 1_000_000_000_000_000L;
  static final long ADA = 1_000_000L;

  /** {@code dRepActivity}: a DRep that registers or votes in epoch e expires after e + 2. */
  static final long DREP_ACTIVITY = 2L;

  static final long LIFETIME = 6L;

  static final byte[] CC_COLD = filled(28, 0xC0);
  static final byte[] CC_HOT = filled(28, 0xC1);
  static final byte[] DREP_A = filled(28, 0xA0);
  static final byte[] DELEGATOR_A = filled(28, 0xA1);
  static final byte[] DREP_B = filled(28, 0xB0);
  static final byte[] DELEGATOR_B = filled(28, 0xB1);
  static final byte[] POOL_X = filled(28, 0x51);
  static final byte[] STAKER_X = filled(28, 0x52);
  static final byte[] REWARD_X = filled(28, 0x53);
  static final byte[] POOL_Y = filled(28, 0x61);
  static final byte[] STAKER_Y = filled(28, 0x62);
  static final byte[] REWARD_Y = filled(28, 0x63);
  static final byte[] RETURN_STAKE = filled(28, 0x11);
  static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);

  /** The pool the return account delegates to, so the account has a row in every snapshot. */
  static final byte[] RETURN_POOL = filled(28, 0x99);

  // ---- the boot --------------------------------------------------------------------------------

  /**
   * A cold from-genesis boot over an empty chain store, as {@link Ws58ChainFixtures#boot} does it,
   * with this fixture's genesis files and σ seed.
   */
  static Ws56GenesisChainFixtures.Node boot(
      Path dir, LedgerStateTracker sigma, ConwayGenesis conway, ShelleyGenesis shelley) {
    CollateralFeeStore fees = CollateralFeeStore.inMemory();
    sigma.setCollateralFeeSource(CollateralFeeSource.of(fees));
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null, // snapshotStateBytes: from genesis
            null, // snapshotQueryState: from genesis
            "preview",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null, // a snapshot-less boot has no block validator
            null,
            () -> sigma.ledgerState().pots().map(Pots::treasury).orElse(0L),
            Optional.of(conway),
            Optional.of(shelley));
    GovernanceTracker gov = wiring.governanceTracker();
    List<String> updates = new ArrayList<>();
    BiConsumer<Long, List<byte[]>> updatesSink =
        (epoch, list) ->
            updates.add(
                epoch
                    + ":"
                    + String.join("|", list.stream().map(HexFormat.of()::formatHex).toList()));
    FullNodeMain.seedFromGenesisDRepMajor(gov, sigma, Optional.of(shelley));
    RatifyMonitor monitor;
    try (ChainDb empty = Ws56GenesisChainFixtures.chain(dir.resolve("empty"), 0)) {
      monitor =
          LedgerStage.rebuildFromGenesis(
              empty,
              sigma,
              wiring,
              null,
              null,
              updatesSink,
              null,
              NodeConfig.LeiosWire.NONE,
              NetworkTarget.resolve("preview"),
              List.of(),
              fees,
              null,
              0,
              dir.resolve("scratch"));
    }
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            gov,
            null,
            null,
            sigma,
            null,
            monitor,
            null,
            null);
    return new Ws56GenesisChainFixtures.Node(sigma, wiring, monitor, sink, updates);
  }

  /**
   * σ in epoch 0. The return account is registered and delegated to a pool. Each DRep's delegator
   * holds its voting stake as a reward balance (as {@code Ws58ChainFixtures.sigma} does).
   */
  static LedgerStateTracker sigmaWithDRepStake(long stakeA, long stakeB) {
    LedgerState ls = baseState();
    Map<Credential, Long> rewards = new HashMap<>();
    rewards.put(Credential.keyHash(DELEGATOR_A), stakeA);
    if (stakeB > 0) {
      rewards.put(Credential.keyHash(DELEGATOR_B), stakeB);
    }
    ls.seedRewards(rewards);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /**
   * σ in epoch 0 with two registered pools: X holds {@code stakeX}, Y holds {@code stakeY}. Each
   * pool has its own registered reward account.
   */
  static LedgerStateTracker sigmaWithPools(long stakeX, long stakeY) {
    LedgerState ls = baseState();
    Map<Credential, byte[]> delegations = new HashMap<>();
    delegations.put(RETURN_CRED, RETURN_POOL);
    delegations.put(Credential.keyHash(STAKER_X), POOL_X);
    delegations.put(Credential.keyHash(STAKER_Y), POOL_Y);
    ls.seedDelegations(delegations);
    ls.seedRegisteredStake(List.of(Credential.keyHash(REWARD_X), Credential.keyHash(REWARD_Y)));
    ls.seedRewards(
        Map.of(Credential.keyHash(STAKER_X), stakeX, Credential.keyHash(STAKER_Y), stakeY));
    HexFormat hex = HexFormat.of();
    Map<String, byte[]> vrfs = new HashMap<>();
    vrfs.put(hex.formatHex(POOL_X), filled(32, 0x5F));
    vrfs.put(hex.formatHex(POOL_Y), filled(32, 0x6F));
    ls.seedPoolVrfKeys(vrfs);
    Map<String, PoolParameters> params = new HashMap<>();
    params.put(
        hex.formatHex(POOL_X),
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(REWARD_X), List.of()));
    params.put(
        hex.formatHex(POOL_Y),
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(REWARD_Y), List.of()));
    ls.seedPoolParams(params);
    ls.seedCurrentPoolParams(params);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static LedgerState baseState() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, RETURN_POOL)));
    ls.seedGovActionLifetime(LIFETIME); // live-tabled deposits are tracked (#158)
    return ls;
  }

  /**
   * One committee member at quorum 1/1. A treasury withdrawal needs 67 % of the DRep stake (the
   * mainnet value). {@code UpdateCommittee} and {@code NoConfidence} need 51 % of the pool stake
   * and no DRep vote. Every other threshold is 0.
   */
  static ConwayGenesis conwayGenesis() {
    return ConwayGenesis.parse(
        """
        {
          "poolVotingThresholds": {
            "motionNoConfidence": 0.51, "committeeNormal": 0.51, "committeeNoConfidence": 0.51,
            "hardForkInitiation": 0, "ppSecurityGroup": 0
          },
          "dRepVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "updateToConstitution": 0, "hardForkInitiation": 0, "ppNetworkGroup": 0,
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 0,
            "treasuryWithdrawal": 0.67
          },
          "committeeMinSize": 1,
          "committeeMaxTermLength": 1000,
          "govActionLifetime": %d,
          "govActionDeposit": %d,
          "dRepDeposit": 2000000,
          "dRepActivity": %d,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(LIFETIME, DEPOSIT, DREP_ACTIVITY, HexFormat.of().formatHex(CC_COLD)));
  }

  /** As {@link Ws56GenesisChainFixtures#shelleyGenesis}, at protocol version {@code major}.0. */
  static ShelleyGenesis shelleyGenesis(int major) {
    return ShelleyGenesis.parse(
        """
        {
          "networkMagic": 2,
          "networkId": "Testnet",
          "epochLength": 86400,
          "slotLength": 1,
          "activeSlotsCoeff": 0.05,
          "securityParam": 108,
          "slotsPerKESPeriod": 129600,
          "maxKESEvolutions": 62,
          "updateQuorum": 3,
          "maxLovelaceSupply": 45000000000000000,
          "systemStart": "2026-01-01T00:00:00Z",
          "genDelegs": {},
          "protocolParams": {
            "minFeeA": 44,
            "minFeeB": 155381,
            "maxBlockBodySize": 90112,
            "maxTxSize": 16384,
            "maxBlockHeaderSize": 1100,
            "keyDeposit": 2000000,
            "poolDeposit": 500000000,
            "minPoolCost": 0,
            "decentralisationParam": 0,
            "rho": 0.003,
            "tau": 0.2,
            "a0": 0.3,
            "nOpt": 150,
            "protocolVersion": { "major": %d, "minor": 0 }
          }
        }
        """
            .formatted(major));
  }

  // ---- the chain -------------------------------------------------------------------------------

  /** Feeds blocks to a node's follow sink, one slot after the other. */
  static final class Chain {
    private final BlockSink sink;
    private long blocks;

    Chain(BlockSink sink) {
      this.sink = sink;
    }

    /** One block in {@code epoch} carrying {@code txBodies}. The first block of an epoch ticks. */
    Chain block(long epoch, byte[]... txBodies) {
      blocks++;
      sink.applyBlock(
          new LedgerPoint(epoch * EPOCH + 5 + blocks, Ws39SettledFixtures.hashFor(blocks)),
          Ws58ChainFixtures.block(txBodies));
      return this;
    }

    /**
     * One more block in {@code epoch}, empty itself, that anchors an Endorser Block whose
     * transaction closure is {@code closure}: the follow sink's three-argument apply. The
     * governance fold applies a closure in the epoch of the block's parent, before the block's own
     * tick ({@code GovernanceTracker.foldAtTick}), so on a block that is not the first of its epoch
     * the closure is folded in {@code epoch}.
     */
    Chain blockAnchoring(long epoch, List<byte[]> closure) {
      blocks++;
      sink.applyBlock(
          new LedgerPoint(epoch * EPOCH + 5 + blocks, Ws39SettledFixtures.hashFor(blocks)),
          Ws58ChainFixtures.block(new byte[0][]),
          closure);
      return this;
    }
  }

  // ---- transactions ----------------------------------------------------------------------------

  static Governance.GovActionId id(byte[] txBody, int index) {
    return Ws58ChainFixtures.id(txBody, index);
  }

  /** {@code auth_committee_hot} for the one committee member. */
  static CborWriter committeeHotKey(CborWriter w) {
    w.writeArrayHeader(3).writeUInt(14);
    credential(w, CC_COLD);
    return credential(w, CC_HOT);
  }

  /** {@code reg_drep} for {@code drep} and a {@code vote_deleg} of {@code delegator} to it. */
  static CborWriter dRepWithDelegator(CborWriter w, byte[] drep, byte[] delegator) {
    w.writeArrayHeader(4).writeUInt(16); // reg_drep
    credential(w, drep);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9); // vote_deleg
    credential(w, delegator);
    return credential(w, drep);
  }

  /**
   * A transaction with the committee hot key, DRep A and DRep B, each with its delegator (five
   * certificates).
   */
  static byte[] committeeAndTwoDRepsTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(5);
    committeeHotKey(w);
    dRepWithDelegator(w, DREP_A, DELEGATOR_A);
    dRepWithDelegator(w, DREP_B, DELEGATOR_B);
    return w.toByteArray();
  }

  /**
   * {@code vote_deleg} of {@code staker} to a pseudo-DRep: {@code 2} is always-abstain, {@code 3}
   * is always-no-confidence (the {@code drep} group of the Conway CDDL).
   */
  static byte[] voteDelegationToPseudoDRepTx(byte[] staker, int pseudoDRep) {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(9);
    credential(w, staker);
    w.writeArrayHeader(1).writeUInt(pseudoDRep);
    return w.toByteArray();
  }

  /** An InfoAction: it never enacts, and while it is tabled no epoch is dormant. */
  static byte[] infoTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w).writeArrayHeader(1).writeUInt(6); // info_action
    anchor(w, 1);
    return w.toByteArray();
  }

  /** A TreasuryWithdrawals of {@link #WITHDRAWAL} to the return account. */
  static byte[] treasuryWithdrawalTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w)
        .writeArrayHeader(3)
        .writeUInt(2) // treasury_withdrawals_action
        .writeMapHeader(1)
        .writeBytes(rewardAccount())
        .writeUInt(WITHDRAWAL)
        .writeNull();
    anchor(w, 2);
    return w.toByteArray();
  }

  /** An UpdateCommittee that adds one member and keeps the quorum; the first of its chain. */
  static byte[] updateCommitteeTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w).writeArrayHeader(5).writeUInt(4).writeNull(); // update_committee
    w.writeArrayHeader(0); // nobody removed
    credential(w.writeMapHeader(1), filled(28, 0xC2)).writeUInt(1000L); // added, with its term
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(1); // quorum
    anchor(w, 3);
    return w.toByteArray();
  }

  /** A NoConfidence motion; the first of its chain. */
  static byte[] noConfidenceTx() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w).writeArrayHeader(2).writeUInt(3).writeNull(); // no_confidence
    anchor(w, 4);
    return w.toByteArray();
  }

  /** Voter roles of the Conway CDDL. */
  static final int ROLE_COMMITTEE_HOT_KEY = 0;

  static final int ROLE_DREP_KEY = 2;
  static final int ROLE_POOL = 4;

  /** One voter votes Yes on one action. */
  static byte[] yesVoteTx(int role, byte[] voter, Governance.GovActionId action) {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(19).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(role).writeBytes(voter);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1) // Yes
        .writeNull();
    return w.toByteArray();
  }

  static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(RETURN_STAKE, 0, a, 1, 28);
    return a;
  }

  /** {@code proposal_procedure = [deposit, reward_account, gov_action, anchor]}, open. */
  private static CborWriter proposal(CborWriter w) {
    return w.writeArrayHeader(4).writeUInt(DEPOSIT).writeBytes(rewardAccount());
  }

  private static CborWriter anchor(CborWriter w, int n) {
    return w.writeArrayHeader(2).writeText("u" + n).writeBytes(filled(32, n));
  }
}

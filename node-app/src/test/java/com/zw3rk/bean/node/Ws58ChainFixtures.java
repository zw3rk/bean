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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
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
 * WS58 fixtures: a from-genesis chain whose first enactment changes the parameters σ keeps itself,
 * and a boot wired as the production stages wire a from-genesis node ({@link
 * Ws56GenesisChainFixtures#boot} with a σ seed that carries the reward parameters).
 *
 * <p>The chain (preview's schedule; the blocks are applied straight to the follow composite):
 *
 * <ul>
 *   <li>epoch 0: the committee member's hot key, a DRep and its delegator; then a ParameterChange
 *       P1 ({@code rho = 1/100}, {@code govActionLifetime = 3}) and a TreasuryWithdrawals PW to the
 *       registered return account; then Yes votes on both from the committee and the DRep;
 *   <li>epoch 1: Conway entry's empty pulser, nothing enacts;
 *   <li>epoch 2: P1 and PW enact; then an InfoAction PX is tabled, which can only expire;
 *   <li>epochs 3–6: one block each;
 *   <li>epoch 7: PX is removed, {@code 2 + 3 + 2} (proposed in, the enacted lifetime, the two
 *       boundaries RATIFY lags by).
 * </ul>
 */
final class Ws58ChainFixtures {

  private Ws58ChainFixtures() {}

  static final long EPOCH = 86_400L; // preview's linear schedule
  static final long DEPOSIT = 100_000_000_000L;
  static final long WITHDRAWAL = 1_000_000_000_000L;
  static final long TREASURY = 1_000_000_000_000_000L;
  static final long GENESIS_LIFETIME = 100L;
  static final long ENACTED_LIFETIME = 3L;
  static final RewardParams GENESIS_REWARD_PARAMS =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 150);
  static final Ratio ENACTED_RHO = Ratio.of(1, 100);

  static final byte[] CC_COLD = filled(28, 0xC0);
  static final byte[] CC_HOT = filled(28, 0xC1);
  static final byte[] DREP = filled(28, 0xD0);
  static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  static final byte[] RETURN_STAKE = filled(28, 0x11);
  static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);

  static final byte[] PROPOSALS = proposalsTx();
  static final byte[] INFO = infoTx();
  static final Governance.GovActionId P1 = id(PROPOSALS, 0);
  static final Governance.GovActionId PW = id(PROPOSALS, 1);
  static final Governance.GovActionId PX = id(INFO, 0);

  static final long[] SLOTS = {
    10,
    20,
    30, // epoch 0
    EPOCH + 5, // epoch 1
    2 * EPOCH + 5, // epoch 2: P1 and PW enact
    2 * EPOCH + 10, // PX tabled
    3 * EPOCH + 5,
    4 * EPOCH + 5,
    5 * EPOCH + 5,
    6 * EPOCH + 5,
    7 * EPOCH + 5 // epoch 7: PX removed
  };

  /** Index of the block that enters epoch 2 (the enactment). */
  static final int ENACTING_BLOCK = 4;

  /** Index of the block that tables PX. */
  static final int PX_BLOCK = 5;

  /** Index of the block that enters epoch 7 (PX removed). */
  static final int PX_REMOVED_BLOCK = 10;

  static byte[][][] bodies() {
    return new byte[][][] {
      {certsTx()}, {PROPOSALS}, {votesTx()}, {}, {}, {INFO}, {}, {}, {}, {}, {}
    };
  }

  static LedgerPoint point(int i) {
    return new LedgerPoint(SLOTS[i], Ws39SettledFixtures.hashFor(i + 1));
  }

  /** Apply block {@code i} of this chain to {@code sink}. */
  static void apply(BlockSink sink, int i) {
    sink.applyBlock(point(i), block(bodies()[i]));
  }

  // ---- the boot --------------------------------------------------------------------------------

  /**
   * A cold from-genesis boot, wired as {@link Ws56GenesisChainFixtures#boot} wires it (LedgerStage
   * then ValidationStage then the follow composite), over an empty chain store under {@code dir}.
   */
  static Ws56GenesisChainFixtures.Node boot(Path dir) {
    LedgerStateTracker sigma = sigma();
    CollateralFeeStore fees = CollateralFeeStore.inMemory();
    sigma.setCollateralFeeSource(CollateralFeeSource.of(fees));
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null, // snapshotStateBytes — from genesis
            null, // snapshotQueryState — from genesis
            "preview",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null, // a snapshot-less boot has no block validator
            null,
            () -> sigma.ledgerState().pots().map(Pots::treasury).orElse(0L),
            Optional.of(conwayGenesis()),
            Optional.of(Ws56GenesisChainFixtures.shelleyGenesis()));
    GovernanceTracker gov = wiring.governanceTracker();
    List<String> updates = new ArrayList<>();
    BiConsumer<Long, List<byte[]>> updatesSink =
        (epoch, list) ->
            updates.add(
                epoch
                    + ":"
                    + String.join("|", list.stream().map(HexFormat.of()::formatHex).toList()));
    FullNodeMain.seedFromGenesisDRepMajor(
        gov, sigma, Optional.of(Ws56GenesisChainFixtures.shelleyGenesis()));
    RatifyMonitor monitor;
    try (ChainDb empty = Ws56GenesisChainFixtures.chain(dir.resolve("empty"), 0)) {
      monitor = rebuild(empty, sigma, wiring, updatesSink, fees, dir);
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

  private static RatifyMonitor rebuild(
      ChainDb empty,
      LedgerStateTracker sigma,
      FullNodeMain.GovernanceWiring wiring,
      BiConsumer<Long, List<byte[]>> updatesSink,
      CollateralFeeStore fees,
      Path dir) {
    return LedgerStage.rebuildFromGenesis(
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

  /**
   * Epoch 0; the DRep's delegator holds 1 ADA of rewards; the return account is registered; the
   * reward parameters are the Shelley genesis's.
   */
  static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, filled(28, 0x99))));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), 1_000_000L));
    ls.seedGovActionLifetime(GENESIS_LIFETIME); // live-tabled deposits are tracked (#158)
    ls.seedRewardParams(GENESIS_REWARD_PARAMS);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /**
   * One committee member at quorum 1/1. P1 touches the economic group (rho) and the governance
   * group (govActionLifetime); the DRep governance group binds at 1/1, the treasury withdrawal at
   * 1/2; every other threshold is 0.
   */
  static ConwayGenesis conwayGenesis() {
    return ConwayGenesis.parse(
        """
        {
          "poolVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "hardForkInitiation": 0, "ppSecurityGroup": 0
          },
          "dRepVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "updateToConstitution": 0, "hardForkInitiation": 0, "ppNetworkGroup": 0,
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 1,
            "treasuryWithdrawal": 0.5
          },
          "committeeMinSize": 1,
          "committeeMaxTermLength": 1000,
          "govActionLifetime": %d,
          "govActionDeposit": %d,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(GENESIS_LIFETIME, DEPOSIT, HexFormat.of().formatHex(CC_COLD)));
  }

  // ---- transactions ----------------------------------------------------------------------------

  static Governance.GovActionId id(byte[] txBody, int index) {
    return new Governance.GovActionId(ConwayTx.txId(txBody), index);
  }

  /** {@code { 0: [], 1: [], 2: 0 }} plus {@code extraKeys} more key/value pairs. */
  static CborWriter txBody(int extraKeys) {
    return new CborWriter()
        .writeMapHeader(3 + extraKeys)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0);
  }

  /** auth_committee_hot, reg_drep, vote_deleg: what the voters need before they can vote. */
  static byte[] certsTx() {
    CborWriter w = txBody(1).writeUInt(4).writeArrayHeader(3);
    w.writeArrayHeader(3).writeUInt(14); // auth_committee_hot
    credential(w, CC_COLD);
    credential(w, CC_HOT);
    w.writeArrayHeader(4).writeUInt(16); // reg_drep
    credential(w, DREP);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9); // vote_deleg
    credential(w, DREP_DELEGATOR);
    credential(w, DREP);
    return w.toByteArray();
  }

  /** P1: ParameterChange {10: rho, 29: govActionLifetime}; PW: TreasuryWithdrawals. */
  static byte[] proposalsTx() {
    CborWriter w = txBody(1).writeUInt(20).writeArrayHeader(2);
    proposal(w)
        .writeArrayHeader(4)
        .writeUInt(0) // parameter_change_action
        .writeNull()
        .writeMapHeader(2)
        .writeUInt(10) // expansion rate (rho)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(100)
        .writeUInt(29) // governance action validity period
        .writeUInt(ENACTED_LIFETIME)
        .writeNull();
    anchor(w);
    proposal(w)
        .writeArrayHeader(3)
        .writeUInt(2) // treasury_withdrawals_action
        .writeMapHeader(1)
        .writeBytes(rewardAccount())
        .writeUInt(WITHDRAWAL)
        .writeNull();
    anchor(w);
    return w.toByteArray();
  }

  /** PX: an InfoAction, which never enacts, so its deposit returns only when it expires. */
  static byte[] infoTx() {
    CborWriter w = txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w).writeArrayHeader(1).writeUInt(6); // info_action
    anchor(w);
    return w.toByteArray();
  }

  /** The committee hot key and the DRep vote Yes on P1 and PW. */
  static byte[] votesTx() {
    CborWriter w = txBody(1).writeUInt(19).writeMapHeader(2);
    votes(w, 0, CC_HOT);
    votes(w, 2, DREP);
    return w.toByteArray();
  }

  private static void votes(CborWriter w, int role, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(2);
    for (Governance.GovActionId action : List.of(P1, PW)) {
      w.writeArrayHeader(2)
          .writeBytes(action.txId())
          .writeUInt(action.index())
          .writeArrayHeader(2)
          .writeUInt(1) // Yes
          .writeNull();
    }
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

  private static CborWriter anchor(CborWriter w) {
    return w.writeArrayHeader(2).writeBytes(filled(8, 1)).writeBytes(filled(32, 2));
  }

  // ---- blocks (as Ws39SettledFixtures builds them) ---------------------------------------------

  /** A Conway block carrying {@code txBodies}, all valid, with a bare header. */
  static byte[] block(byte[][] txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}

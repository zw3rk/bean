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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyRules;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiConsumer;

/**
 * WS56 fixtures: a from-genesis chain that exercises every input the recurring RATIFY monitor feeds
 * into σ and governance, a boot wired as the production stages wire a from-genesis node, and the
 * state a warm restart must share with the cold fold.
 *
 * <p>The chain (preview's schedule, Conway blocks in a real {@link ChainDb}, k = 1):
 *
 * <ul>
 *   <li>epoch 0: a DRep and its delegator, the committee member's hot key; then a ParameterChange
 *       P1 with an unvoted sibling P2, a TreasuryWithdrawals P3 and a HardForkInitiation(10) P5;
 *       then Yes votes on P1, P3, P5 from the committee and the DRep;
 *   <li>epoch 1: Conway entry's empty pulser, nothing enacts;
 *   <li>epoch 2: P5 enacts (both DRep indexes migrate to major 10) and delays the rest;
 *   <li>epoch 3: P1 and P3 enact, P2 is removed as P1's sibling, all three deposits return; then an
 *       UpdateCommittee P4 that replaces the member is tabled;
 *   <li>epoch 5: P4 enacts, the old member's hot key is pruned, P4's deposit returns; the new
 *       member then authorizes its hot key;
 *   <li>epoch 6: one more boundary.
 * </ul>
 *
 * <p>{@link #state} compares, byte for byte or by value: σ ({@link LedgerStateCheckpointCodec} —
 * stake, rewards, deposits, pots), σ's DRep major and fold census, governance ({@link
 * GovStateCheckpointCodec}), the committee, its hot keys, the monitor's enacted relation, the
 * monitor's freeze ({@code exportPulserSidecar}), the parameters the monitor ratifies against, the
 * enacted parameter updates it delivered, and its skip counters.
 */
final class Ws56GenesisChainFixtures {

  private Ws56GenesisChainFixtures() {}

  static final long EPOCH = 86_400L; // preview's linear schedule
  static final long DEPOSIT = 100_000_000_000L;
  private static final long WITHDRAWAL = 1_000_000_000_000L;
  private static final long TREASURY = 1_000_000_000_000_000L;

  static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  static final byte[] CC2_COLD = filled(28, 0xC2);
  static final byte[] CC2_HOT = filled(28, 0xC3);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] RETURN_STAKE = filled(28, 0x11);
  static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);

  private static final byte[] PROPOSALS = proposalsTx();
  private static final byte[] UPDATE_COMMITTEE = updateCommitteeTx();
  static final Governance.GovActionId P1 = id(PROPOSALS, 0);
  static final Governance.GovActionId P2 = id(PROPOSALS, 1);
  static final Governance.GovActionId P3 = id(PROPOSALS, 2);
  static final Governance.GovActionId P5 = id(PROPOSALS, 3);
  static final Governance.GovActionId P4 = id(UPDATE_COMMITTEE, 0);

  static final long[] SLOTS = {
    10,
    20,
    30, // epoch 0
    EPOCH + 5, // epoch 1
    2 * EPOCH + 5, // epoch 2: P5 enacts
    3 * EPOCH + 5,
    3 * EPOCH + 10, // epoch 3: P1, P3 enact, P2 removed; P4 tabled
    4 * EPOCH + 5, // epoch 4
    5 * EPOCH + 5,
    5 * EPOCH + 10, // epoch 5: P4 enacts; the new member's hot key
    6 * EPOCH + 5 // epoch 6
  };

  static byte[][][] bodies() {
    return new byte[][][] {
      {certsTx()},
      {PROPOSALS},
      {votesTx()},
      {},
      {},
      {},
      {UPDATE_COMMITTEE},
      {},
      {},
      {newMemberHotKeyTx()},
      {}
    };
  }

  /** The whole chain, in a store under {@code dir}. */
  static ChainDb chain(Path dir) {
    return chain(dir, SLOTS.length);
  }

  /** Its first {@code stored} blocks: what a node that stopped there holds. */
  static ChainDb chain(Path dir, int stored) {
    return Ws39SettledFixtures.chain(
        dir, Arrays.copyOf(SLOTS, stored), Arrays.copyOf(bodies(), stored));
  }

  // ---- the checks ------------------------------------------------------------------------------

  /**
   * A node that stopped with {@code stored} blocks in its chain store restarts warm, then follows
   * the rest of the chain. At the restart and after every later block its state must equal the cold
   * fold's.
   */
  static void assertWarmRestartMatchesTheColdFold(
      int stored, Path dir, LedgerPoint basePoint, CollateralFeeStore fees, RawUtxoStore genesis) {
    try (ChainDb full = chain(dir.resolve("full"));
        ChainDb prefix = chain(dir.resolve("prefix"), stored)) {
      List<Map<String, String>> cold = coldFold(full, dir.resolve("cold"), basePoint);
      Node warm = boot(prefix, fees, genesis, dir.resolve("warm-scratch"), basePoint);
      assertEquals(
          cold.get(stored - 1),
          state(warm, Ws39SettledFixtures.point(full, stored - 1)),
          "the warm rebuild of " + stored + " stored block(s) must equal the cold fold there");
      for (int i = stored; i < SLOTS.length; i++) {
        LedgerPoint p = Ws39SettledFixtures.point(full, i);
        warm.sink().applyBlock(p, full.get(p.hash()).orElseThrow().body());
        assertEquals(
            cold.get(i),
            state(warm, p),
            "after a restart at " + stored + " block(s), block " + i + " folds to the cold state");
      }
      assertTrue(warm.sigma().sigmaFoldCensus().clean(), "σ is not quarantined");
    }
  }

  /**
   * The fixture is not vacuous: the cold fold really enacts, returns every deposit, replaces the
   * committee, prunes the old hot key, migrates the DRep major and delivers the enacted update.
   */
  static void assertTheColdFoldEnacts(Path dir, LedgerPoint basePoint) {
    try (ChainDb full = chain(dir.resolve("full"));
        ChainDb empty = chain(dir.resolve("empty"), 0)) {
      Node cold =
          boot(empty, CollateralFeeStore.inMemory(), null, dir.resolve("scratch"), basePoint);
      for (int i = 0; i < SLOTS.length; i++) {
        LedgerPoint p = Ws39SettledFixtures.point(full, i);
        cold.sink().applyBlock(p, full.get(p.hash()).orElseThrow().body());
      }
      GovernanceTracker gov = cold.wiring().governanceTracker();
      assertEquals(
          5 * DEPOSIT + WITHDRAWAL,
          cold.sigma().ledgerState().rewardBalanceOf(RETURN_CRED),
          "P5 (epoch 2), P1 + P3 + sibling P2 (epoch 3) and P4 (epoch 5) returned their deposits,"
              + " and the enacted treasury withdrawal to the same account was credited (upstream"
              + " applyEnactedWithdrawals)");
      assertTrue(gov.govState().tabledProposals().isEmpty(), "every proposal was removed");
      assertEquals(
          new RatifyRules.GovRelation(
              Optional.of(P4), Optional.empty(), Optional.of(P5), Optional.of(P1)),
          cold.monitor().relation(),
          "the enacted relation");
      assertEquals(
          Map.of(Credential.keyHash(CC2_COLD), 1000L),
          cold.wiring().ratifySeed().committee().members(),
          "P4 replaced the committee member");
      assertEquals(
          Map.of(Credential.keyHash(CC2_COLD), Optional.of(Credential.keyHash(CC2_HOT))),
          gov.committeeHotAuthorizations(),
          "the old member's hot key was pruned at epoch 5; the new member's was folded after");
      assertEquals(10, gov.delegationState().enactedMajor(), "governance migrated to major 10");
      assertEquals(
          10,
          cold.sigma().ledgerState().drepDelegationProtocolMajor(),
          "σ's DRep index migrated with it");
      assertTrue(
          cold.updates().stream().anyMatch(u -> u.startsWith("3:") && u.length() > 2),
          "P1's parameter update was delivered for epoch 3: " + cold.updates());
      assertTrue(cold.sigma().sigmaFoldCensus().clean(), "σ is not quarantined");
    }
  }

  // ---- the boot --------------------------------------------------------------------------------

  record Node(
      LedgerStateTracker sigma,
      FullNodeMain.GovernanceWiring wiring,
      RatifyMonitor monitor,
      BlockSink sink,
      List<String> updates) {}

  /** The cold reference: a boot over an empty chain store, then every block followed live. */
  static List<Map<String, String>> coldFold(ChainDb full, Path dir, LedgerPoint basePoint) {
    try (ChainDb empty = chain(dir.resolve("empty"), 0)) {
      Node cold =
          boot(empty, CollateralFeeStore.inMemory(), null, dir.resolve("scratch"), basePoint);
      List<Map<String, String>> states = new ArrayList<>();
      for (int i = 0; i < SLOTS.length; i++) {
        LedgerPoint p = Ws39SettledFixtures.point(full, i);
        cold.sink().applyBlock(p, full.get(p.hash()).orElseThrow().body());
        states.add(state(cold, p));
      }
      return states;
    }
  }

  /**
   * A from-genesis boot over {@code stored}, wired as the production stages wire it: LedgerStage
   * (the genesis DRep major, then {@link LedgerStage#rebuildFromGenesis}), ValidationStage (which
   * reuses that monitor), and the follow composite ({@code NodeBootstrap.composeFollowSink}).
   */
  static Node boot(
      ChainDb stored,
      CollateralFeeStore fees,
      RawUtxoStore genesis,
      Path scratch,
      LedgerPoint basePoint) {
    return boot(stored, fees, genesis, scratch, basePoint, null, null);
  }

  /**
   * As above; {@code extraSink} is fed the enacted updates after the recording sink and {@code
   * onArmed} sees the monitor before the refold (B1's shadow rides on both).
   */
  static Node boot(
      ChainDb stored,
      CollateralFeeStore fees,
      RawUtxoStore genesis,
      Path scratch,
      LedgerPoint basePoint,
      BiConsumer<Long, List<byte[]>> extraSink,
      java.util.function.Consumer<RatifyMonitor> onArmed) {
    LedgerStateTracker sigma = sigma();
    sigma.setCollateralFeeSource(CollateralFeeSource.of(fees));
    FullNodeMain.GovernanceWiring wiring = governance(sigma, basePoint);
    GovernanceTracker gov = wiring.governanceTracker();
    List<String> updates = new ArrayList<>();
    BiConsumer<Long, List<byte[]>> updatesSink =
        (epoch, list) -> {
          updates.add(
              epoch
                  + ":"
                  + String.join("|", list.stream().map(HexFormat.of()::formatHex).toList()));
          if (extraSink != null) {
            extraSink.accept(epoch, list);
          }
        };
    FullNodeMain.seedFromGenesisDRepMajor(gov, sigma, Optional.of(shelleyGenesis()));
    RatifyMonitor monitor =
        LedgerStage.rebuildFromGenesis(
            stored,
            sigma,
            wiring,
            null, // a snapshot-less boot has no block validator
            null,
            updatesSink,
            null,
            NodeConfig.LeiosWire.NONE,
            NetworkTarget.resolve("preview"),
            List.of(),
            fees,
            genesis,
            0,
            scratch,
            null,
            null,
            onArmed);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new InertUtxo(), null, gov, null, null, sigma, null, monitor, null, null);
    return new Node(sigma, wiring, monitor, sink, updates);
  }

  private static FullNodeMain.GovernanceWiring governance(
      LedgerStateTracker sigma, LedgerPoint basePoint) {
    return FullNodeMain.buildGovernance(
        null, // snapshotStateBytes — from genesis
        null, // snapshotQueryState — from genesis
        "preview",
        basePoint,
        false,
        new InertUtxo(),
        Optional.empty(),
        null, // a snapshot-less boot has no block validator
        null,
        () -> sigma.ledgerState().pots().map(Pots::treasury).orElse(0L),
        Optional.of(conwayGenesis()),
        Optional.of(shelleyGenesis()));
  }

  // ---- what is compared ------------------------------------------------------------------------

  static Map<String, String> state(Node n, LedgerPoint at) {
    GovernanceTracker gov = n.wiring().governanceTracker();
    Map<String, String> s = new LinkedHashMap<>();
    s.put("σ", hex(LedgerStateCheckpointCodec.encode(n.sigma().ledgerState().snapshot())));
    s.put("σ DRep major", Integer.toString(n.sigma().ledgerState().drepDelegationProtocolMajor()));
    s.put("σ census", n.sigma().sigmaFoldCensus().statusLine());
    s.put("governance", hex(GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState())));
    s.put(
        "committee hot keys",
        new TreeMap<>(stringKeys(gov.committeeHotAuthorizations())).toString());
    CommitteeMembership committee = n.wiring().ratifySeed().committee().membership();
    s.put(
        "committee",
        new TreeMap<>(stringKeys(committee.members()))
            + " quorum "
            + committee.quorum()
            + " present "
            + committee.present());
    s.put("relation", relationString(n.monitor().relation()));
    s.put(
        "freeze",
        n.monitor()
            .exportPulserSidecar(Point.at(at.slot(), at.hash()))
            .map(r -> hex(r))
            .orElse("-"));
    s.put("pparams", hex(n.wiring().ratifySeed().currentPParams().get()));
    s.put("enacted updates", String.join(",", n.updates()));
    s.put(
        "monitor",
        "skipped "
            + n.monitor().skippedEnactments()
            + " missing "
            + n.monitor().missingPulserEpochs()
            + " epoch "
            + n.monitor().observedTipEpoch());
    return s;
  }

  private static String relationString(RatifyRules.GovRelation r) {
    return "committee "
        + idString(r.committee())
        + " constitution "
        + idString(r.constitution())
        + " hardFork "
        + idString(r.hardFork())
        + " pparams "
        + idString(r.pparams());
  }

  private static String idString(Optional<Governance.GovActionId> id) {
    return id.map(g -> hex(g.txId()) + "#" + g.index()).orElse("-");
  }

  private static <V> Map<String, V> stringKeys(Map<Credential, V> m) {
    Map<String, V> out = new HashMap<>();
    m.forEach((k, v) -> out.put(k.toString(), v));
    return out;
  }

  private static String hex(byte[] b) {
    return b == null ? "null" : HexFormat.of().formatHex(b);
  }

  // ---- genesis ---------------------------------------------------------------------------------

  /** Epoch 0; the DRep's delegator holds 1 ADA of rewards; the return account is registered. */
  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, filled(28, 0x99))));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), 1_000_000L));
    ls.seedGovActionLifetime(100L); // live-tabled deposits are tracked (#158)
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /**
   * One committee member at quorum 1/1. The DRep governance group (P1, P2) binds at 1/1 and the
   * treasury withdrawal (P3) at 1/2; every other threshold is 0, so P5 needs only the committee and
   * P4 needs no vote at all.
   */
  private static ConwayGenesis conwayGenesis() {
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
          "govActionLifetime": 100,
          "govActionDeposit": 100000000000,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(HexFormat.of().formatHex(CC_COLD)));
  }

  /** Protocol version 9.0, so the HardForkInitiation to 10 is a legal successor. */
  static ShelleyGenesis shelleyGenesis() {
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
            "protocolVersion": { "major": 9, "minor": 0 }
          }
        }
        """);
  }

  // ---- transactions ----------------------------------------------------------------------------

  private static Governance.GovActionId id(byte[] txBody, int index) {
    return new Governance.GovActionId(ConwayTx.txId(txBody), index);
  }

  /** {@code { 0: [], 1: [], 2: 0 }} plus {@code extraKeys} more key/value pairs. */
  private static CborWriter txBody(int extraKeys) {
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
  private static byte[] certsTx() {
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

  /** The new member authorizes its hot key after it has been seated. */
  private static byte[] newMemberHotKeyTx() {
    CborWriter w = txBody(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(14);
    credential(w, CC2_COLD);
    credential(w, CC2_HOT);
    return w.toByteArray();
  }

  private static byte[] rewardAccount() {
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
    return w.writeArrayHeader(2).writeText("u").writeBytes(filled(32, 2));
  }

  /**
   * P1, P2: ParameterChange of govActionDeposit (governance and security groups), both on the root
   * of the parameter chain; P3: TreasuryWithdrawals to the return account; P5: HardForkInitiation
   * to 10.0.
   */
  private static byte[] proposalsTx() {
    CborWriter w = txBody(1).writeUInt(20).writeArrayHeader(4);
    for (long value : new long[] {200_000_000_000L, 300_000_000_000L}) {
      proposal(w)
          .writeArrayHeader(4)
          .writeUInt(0) // parameter_change_action
          .writeNull()
          .writeMapHeader(1)
          .writeUInt(30) // govActionDeposit
          .writeUInt(value)
          .writeNull();
      anchor(w);
    }
    proposal(w)
        .writeArrayHeader(3)
        .writeUInt(2) // treasury_withdrawals_action
        .writeMapHeader(1)
        .writeBytes(rewardAccount())
        .writeUInt(WITHDRAWAL)
        .writeNull();
    anchor(w);
    proposal(w)
        .writeArrayHeader(3)
        .writeUInt(1) // hard_fork_initiation_action
        .writeNull()
        .writeArrayHeader(2)
        .writeUInt(10)
        .writeUInt(0);
    anchor(w);
    return w.toByteArray();
  }

  /** P4: UpdateCommittee removing the genesis member and seating a new one, quorum 1/1. */
  private static byte[] updateCommitteeTx() {
    CborWriter w = txBody(1).writeUInt(20).writeArrayHeader(1);
    proposal(w).writeArrayHeader(5).writeUInt(4).writeNull(); // update_committee
    credential(w.writeArrayHeader(1), CC_COLD); // removed
    credential(w.writeMapHeader(1), CC2_COLD).writeUInt(1000L); // added, with its term
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(1); // quorum
    anchor(w);
    return w.toByteArray();
  }

  /** The committee hot key and the DRep vote Yes on P1, P3 and P5 (not on P2). */
  private static byte[] votesTx() {
    CborWriter w = txBody(1).writeUInt(19).writeMapHeader(2);
    votes(w, 0, CC_HOT);
    votes(w, 2, DREP);
    return w.toByteArray();
  }

  private static void votes(CborWriter w, int role, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(3);
    for (Governance.GovActionId action : List.of(P1, P3, P5)) {
      w.writeArrayHeader(2)
          .writeBytes(action.txId())
          .writeUInt(action.index())
          .writeArrayHeader(2)
          .writeUInt(1) // Yes
          .writeNull();
    }
  }

  /** {@code buildGovernance} consults the UTxO only for presence; the fold never reads it. */
  static final class InertUtxo implements LiveUtxo {
    @Override
    public Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> liveView() {
      return Map.of();
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {}

    @Override
    public LedgerPoint currentPoint() {
      return null;
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {}

    @Override
    public void persist() {}

    @Override
    public void reset(LedgerPoint base) {}

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      return new byte[0];
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      return new byte[0];
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}

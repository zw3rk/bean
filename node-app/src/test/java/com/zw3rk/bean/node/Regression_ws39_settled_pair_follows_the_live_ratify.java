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
import static com.zw3rk.bean.node.Ws39SettledFixtures.govBytes;
import static com.zw3rk.bean.node.Ws39SettledFixtures.sigmaBytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS38 H2. TRUST restores σ and governance from the settled checkpointer's own pair, and that pair
 * had no RATIFY wiring: it never returned an enacted action's deposit and never pruned the enacted
 * proposal ({@code GovernanceBoot.java:240,262-268} wire only the live pair). The checkpoint at a
 * settled point past an enacting boundary therefore had σ short by the deposit and governance still
 * tabling the enacted action, which a TRUST resume can ratify a second time.
 *
 * <p>The live side here is the production wiring: {@code buildGovernance} and {@code
 * buildRatifyMonitor} (the conway-genesis arm, the only arm a unit fixture can seed without a
 * snapshot) over {@code NodeBootstrap.composeFollowSink}, with the listener {@code ValidationStage}
 * attaches. The settled pair is armed through {@code LedgerStage.armSettledPair}.
 *
 * <p>(+) The checkpoint equals the live pair at the settled point, byte for byte, after an
 * enactment. (−) No checkpoint past a boundary the live pair has not finished, or has rolled back.
 */
final class Regression_ws39_settled_pair_follows_the_live_ratify {

  private static final long EPOCH = 86_400L; // preview's linear schedule
  private static final long DEPOSIT = 100_000_000_000L;
  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] RETURN_STAKE = filled(28, 0x11);
  private static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);

  /** b0 tables and ratifies; b1 enters epoch 1 (era-entry pulser); b2 enacts; b3 settles b2. */
  private static final long[] SLOTS = {10, EPOCH + 5, 2 * EPOCH + 5, 2 * EPOCH + 10};

  private static byte[][][] bodies() {
    byte[] proposal = proposalTx();
    Governance.GovActionId action = new Governance.GovActionId(ConwayTx.txId(proposal), 0);
    return new byte[][][] {{certsTx(), proposal, votesTx(action)}, {}, {}, {}};
  }

  /** The live pair, its monitor and its composite, wired as a boot wires them. */
  private record Live(
      LedgerStateTracker sigma,
      GovernanceTracker gov,
      LedgerStage.SettledArm arm,
      BlockSink sink) {}

  private static Live live(Path dir) {
    LedgerStateTracker sigma = sigma();
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null,
            null,
            "preview",
            new LedgerPoint(0L, filled(32, 0)),
            false,
            new InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> sigma.ledgerState().pots().map(p -> p.treasury()).orElse(0L),
            Optional.of(conwayGenesis()),
            Optional.empty());
    GovernanceTracker gov = wiring.governanceTracker();
    gov.onDRepProtocolMajor(
        major ->
            sigma.setDRepDelegationProtocolMajor(major, gov.delegationState().registeredDReps()));
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(wiring.ratifySeed(), gov, sigma, null, null, null);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");

    // The settled pair, built the way LedgerStage builds it beside this live pair.
    GovernanceTracker settledGov =
        new GovernanceTracker(
            GovState.EMPTY,
            VoteDelegationState.EMPTY,
            EpochSchedule.forNetwork("preview")::epochOf,
            wiring.liveGovActionLifetime());
    LedgerStage.SettledArm arm =
        LedgerStage.armSettledPair(
            sigma, gov, sigma(), settledGov, OptionalInt.empty(), dir, Ws39SettledFixtures.SEED);
    BlockSink composite =
        NodeBootstrap.composeFollowSink(
            new InertUtxo(), null, gov, null, null, sigma, null, monitor, null, null);
    return new Live(sigma, gov, arm, arm.bracket().apply(composite));
  }

  @Test
  void theCheckpointAfterAnEnactmentEqualsTheLivePair(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, bodies())) {
      Live live = live(dir);
      byte[][] atSettled = new byte[2][];
      Ws39SettledFixtures.follow(
          db,
          live.sink(),
          at -> {
            atSettled[0] = sigmaBytes(live.sigma());
            atSettled[1] = govBytes(live.gov());
          });
      // Fixture: the boundary into epoch 2 really enacted, returned the deposit and pruned.
      assertTrue(live.gov().govState().tabledProposals().isEmpty(), "fixture: live pruned");
      assertEquals(DEPOSIT, live.sigma().ledgerState().rewardBalanceOf(RETURN_CRED));

      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 2));
      assertTrue(live.arm().checkpointer().advance(db).isPresent());
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();

      assertTrue(
          GovStateCheckpointCodec.decode(written.governance()).gov().tabledProposals().isEmpty(),
          "the enacted action is not tabled in the checkpoint, so a resume cannot ratify it again");
      assertArrayEquals(atSettled[1], written.governance(), "gov equals the live pair's");
      assertArrayEquals(atSettled[0], written.sigma(), "σ, with the deposit returned, equals");
    }
  }

  @Test
  void noCheckpointPastABoundaryTheLivePairHasNotFinished(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, bodies())) {
      Live live = live(dir);
      // A boot: the store is already settled through b2, the live replay has reached b1 only.
      applyStored(db, live.sink(), 2);
      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 2));

      assertTrue(
          live.arm().checkpointer().advance(db).isEmpty(),
          "the enacting boundary's decisions do not exist yet: write nothing past it");
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty());

      byte[][] atSettled = new byte[2][];
      applyRest(db, live, 2, atSettled);
      assertTrue(live.arm().checkpointer().advance(db).isPresent(), "once finished, it writes");
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      assertArrayEquals(atSettled[1], written.governance());
      assertArrayEquals(atSettled[0], written.sigma());
    }
  }

  @Test
  void aRolledBackBoundaryIsNotConsumed(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, bodies())) {
      Live live = live(dir);
      applyStored(db, live.sink(), 3); // b0..b2: the enacting boundary is applied …
      live.sink().rollbackTo(Ws39SettledFixtures.point(db, 1)); // … and rolled back
      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 2));

      assertTrue(
          live.arm().checkpointer().advance(db).isEmpty(),
          "a rolled-back decision is not one to checkpoint past");
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty());

      byte[][] atSettled = new byte[2][];
      applyRest(db, live, 2, atSettled);
      assertTrue(live.arm().checkpointer().advance(db).isPresent());
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      assertArrayEquals(atSettled[1], written.governance());
      assertArrayEquals(atSettled[0], written.sigma());
    }
  }

  /**
   * The composite runs the one-shot enactor between the governance fold and the σ fold ({@code
   * NodeBootstrap.java:212-230}), so a major it enacts reaches σ's DRep index BEFORE σ folds that
   * block. Here block 0 re-delegates S from D1 to D2 and unregisters D1: under major 10 S keeps D2
   * (Deleg.hs:372-373); under the bootstrap rule S would sit in D1's set and be cleared
   * (Deleg.hs:366-368, GovCert.hs:246-254). The settled σ must see the major at the same point.
   */
  @Test
  void aMajorEnactedBetweenTheTwoFoldsReachesSettledSigmaBeforeItsFold(@TempDir Path dir) {
    byte[] staker = filled(28, 0x31);
    byte[] d1 = filled(28, 0x41);
    byte[] d2 = filled(28, 0x42);
    byte[][][] bodies = {
      {
        Ws39SettledFixtures.certsTx(
            Ws39SettledFixtures.voteDeleg(staker, d2), Ws39SettledFixtures.unregDRep(d1))
      },
      {},
      {}
    };
    try (ChainDb db =
        Ws39SettledFixtures.chain(dir.resolve("chain"), new long[] {101, 102, 103}, bodies)) {
      LedgerStateTracker liveSigma = Ws39SettledFixtures.sigma();
      GovernanceTracker liveGov = bootstrapDelegation(liveSigma, staker, d1, d2);
      liveGov.onDRepProtocolMajor(
          major ->
              liveSigma.setDRepDelegationProtocolMajor(
                  major, liveGov.delegationState().registeredDReps()));
      LedgerStateTracker settledSigma = Ws39SettledFixtures.sigma();
      GovernanceTracker settledGov = bootstrapDelegation(settledSigma, staker, d1, d2);
      LedgerStage.SettledArm arm =
          LedgerStage.armSettledPair(
              liveSigma,
              liveGov,
              settledSigma,
              settledGov,
              OptionalInt.empty(),
              dir,
              Ws39SettledFixtures.SEED);
      LedgerPoint first = Ws39SettledFixtures.point(db, 0);
      // What GovernanceBoot.oneShotEnactSink does to governance, at the one-shot's slot.
      BlockSink oneShot =
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (point.equals(first)) {
                liveGov.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
              }
            }

            @Override
            public void rollbackTo(LedgerPoint point) {}
          };
      byte[][] atSettled = new byte[2][];
      Ws39SettledFixtures.follow(
          db,
          arm.bracket()
              .apply(
                  new com.zw3rk.bean.consensus.runtime.CompositeBlockSink(
                      java.util.List.of(liveGov, oneShot, liveSigma))),
          at -> {
            atSettled[0] = sigmaBytes(liveSigma);
            atSettled[1] = govBytes(liveGov);
          });
      assertTrue(
          liveSigma.drepDelegatorsOf(Credential.keyHash(d2)).contains(Credential.keyHash(staker)),
          "fixture: live σ folded block 0 under major 10");

      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 1));
      assertTrue(arm.checkpointer().advance(db).isPresent());
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      assertArrayEquals(atSettled[0], written.sigma(), "σ equals the live pair's");
      assertArrayEquals(atSettled[1], written.governance(), "gov equals the live pair's");
      // The checkpoint does not carry σ's account pointers or cleared set, so compare them here.
      Credential s = Credential.keyHash(staker);
      assertEquals(
          liveSigma.drepDelegationCleared(s),
          settledSigma.drepDelegationCleared(s),
          "the settled σ folded block 0 under the same major: S is not cleared");
      assertEquals(
          liveSigma.ledgerState().drepDelegationProtocolMajor(),
          settledSigma.ledgerState().drepDelegationProtocolMajor());
    }
  }

  /** S → D1 recorded in both indexes under the bootstrap rule; D1 and D2 registered. */
  private static GovernanceTracker bootstrapDelegation(
      LedgerStateTracker sigma, byte[] staker, byte[] d1, byte[] d2) {
    sigma
        .ledgerState()
        .seedDRepDelegators(
            Map.of(Credential.keyHash(d1), java.util.Set.of(Credential.keyHash(staker))));
    return new GovernanceTracker(
        GovState.EMPTY,
        VoteDelegationState.restore(
            Map.of(
                Credential.keyHash(staker),
                new com.zw3rk.bean.ledger.conway.DelegationCerts.DRep.Credentialed(
                    Credential.keyHash(d1))),
            java.util.Set.of(Credential.keyHash(d1), Credential.keyHash(d2))));
  }

  /** Apply stored blocks {@code 0 .. count-1}. */
  private static void applyStored(ChainDb db, BlockSink sink, int count) {
    for (int i = 0; i < count; i++) {
      LedgerPoint p = Ws39SettledFixtures.point(db, i);
      sink.applyBlock(p, db.get(p.hash()).orElseThrow().body());
    }
  }

  /** Apply stored blocks from {@code from} on, taking the live encodes at the settled tip (b2). */
  private static void applyRest(ChainDb db, Live live, int from, byte[][] atSettled) {
    for (int i = from; i < SLOTS.length; i++) {
      LedgerPoint p = Ws39SettledFixtures.point(db, i);
      ImmutableDb.StoredBlock b = db.get(p.hash()).orElseThrow();
      live.sink().applyBlock(p, b.body());
      if (i == 2) {
        atSettled[0] = sigmaBytes(live.sigma());
        atSettled[1] = govBytes(live.gov());
      }
    }
  }

  // ---- fixture ---------------------------------------------------------------------------------

  /** Epoch 0; the DRep's delegator holds 1 ADA of rewards; the return account is registered. */
  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, filled(28, 0x99))));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), 1_000_000L));
    ls.seedGovActionLifetime(100L); // live-tabled deposits are tracked (#158)
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** One committee member at quorum 1/1; only the DRep governance group threshold binds. */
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
            "treasuryWithdrawal": 0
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
            .formatted(java.util.HexFormat.of().formatHex(CC_COLD)));
  }

  /** {@code { 0: [], 1: [], 2: 0 }} plus {@code extra} key/value pairs. */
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
    w.writeArrayHeader(3).writeUInt(14);
    credential(w, CC_COLD);
    credential(w, CC_HOT);
    w.writeArrayHeader(4).writeUInt(16);
    credential(w, DREP);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9);
    credential(w, DREP_DELEGATOR);
    credential(w, DREP);
    return w.toByteArray();
  }

  /** A 1e11-deposit ParameterChange of govActionLifetime (DRep governance group only). */
  private static byte[] proposalTx() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_STAKE, 0, rewardAccount, 1, 28);
    CborWriter w = txBody(1).writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(DEPOSIT)
        .writeBytes(rewardAccount)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeMapHeader(1)
        .writeUInt(29)
        .writeUInt(50)
        .writeNull()
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  /** The committee hot key and the DRep vote Yes on {@code action}. */
  private static byte[] votesTx(Governance.GovActionId action) {
    CborWriter w = txBody(1).writeUInt(19).writeMapHeader(2);
    vote(w, 0, CC_HOT, action);
    vote(w, 2, DREP, action);
    return w.toByteArray();
  }

  private static void vote(CborWriter w, int role, byte[] hash, Governance.GovActionId action) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull();
  }

  /** A UTxO slot that accepts every block and holds nothing: this regression is about σ + gov. */
  private static final class InertUtxo implements LiveUtxo {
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

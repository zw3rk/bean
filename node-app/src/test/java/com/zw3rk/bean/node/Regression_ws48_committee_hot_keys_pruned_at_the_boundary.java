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

import static com.zw3rk.bean.node.Ws39SettledFixtures.certsTx;
import static com.zw3rk.bean.node.Ws39SettledFixtures.credential;
import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyRules.Purpose;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS48 item 1. Upstream EPOCH replaces the committee with the one the pulser enacted and then
 * intersects the committee state (cold → hot authorizations) with that committee's members
 * (cardano-ledger {@code a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/
 * Epoch.hs:325,345-347} and {@code updateCommitteeState} at {@code :423-427}; Dijkstra applies the
 * same function, {@code Dijkstra/Rules/Epoch.hs:185,205}). The block that crosses the boundary is
 * applied after EPOCH, so its own certificates are not pruned. RATIFY counts a member only through
 * the hot key in that state ({@code Conway/Rules/Ratify.hs:143-163}); the next pulser snapshots it
 * at the boundary ({@code Governance.hs} {@code setFreshDRepPulsingState}, {@code dpCommitteeState
 * = vsCommitteeState vState}).
 *
 * <p>Bean only added (auth) and removed (resign) keys. A member that an enacted {@code
 * UpdateCommittee} removed and a later one re-added kept its old hot key, and a proposed member
 * that authorized before its {@code UpdateCommittee} was enacted kept a key upstream drops at every
 * boundary in between. Both were counted by bean and abstain upstream.
 *
 * <p>The live side is the production wiring ({@code buildGovernance}, {@code buildRatifyMonitor},
 * {@code NodeBootstrap.composeFollowSink}); each boundary's outcome is the monitor's seeded one, so
 * the fixture needs no electorate. Committee C1, C2. b0: C1, C2 and C4 authorize; UC_REMOVE (drop
 * C1) and UC_READD (add C1, C4, C5; its parent is UC_REMOVE) are tabled. b1 enters epoch 1 and
 * enacts UC_REMOVE; C5 authorizes in b1 itself. b2 enters epoch 2 and enacts UC_READD.
 */
final class Regression_ws48_committee_hot_keys_pruned_at_the_boundary {

  private static final long EPOCH = 86_400L; // preview's linear schedule
  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  private static final byte[] C1 = filled(28, 0xC1);
  private static final byte[] C2 = filled(28, 0xC2);
  private static final byte[] C4 = filled(28, 0xC4);
  private static final byte[] C5 = filled(28, 0xC5);
  private static final byte[] H1 = filled(28, 0xA1);
  private static final byte[] H2 = filled(28, 0xA2);
  private static final byte[] H4 = filled(28, 0xA4);
  private static final byte[] H5 = filled(28, 0xA5);

  private static final byte[] UC_REMOVE_TX = updateCommitteeTx(Optional.empty(), List.of(C1), 1);
  private static final GovActionId UC_REMOVE = new GovActionId(ConwayTx.txId(UC_REMOVE_TX), 0);
  private static final byte[] UC_READD_TX = updateCommitteeTx(Optional.of(UC_REMOVE), List.of(), 2);
  private static final GovActionId UC_READD = new GovActionId(ConwayTx.txId(UC_READD_TX), 0);

  /** b0 tables and authorizes; b1 enacts UC_REMOVE; b2 enacts UC_READD; b3 settles b2 (k = 1). */
  private static final long[] SLOTS = {10, EPOCH + 5, 2 * EPOCH + 5, 2 * EPOCH + 10};

  private static final byte[][][] BODIES = {
    {certsTx(authHot(C1, H1), authHot(C2, H2), authHot(C4, H4)), UC_REMOVE_TX, UC_READD_TX},
    {certsTx(authHot(C5, H5))},
    {},
    {}
  };

  /** The live pair, its monitor and its composite, wired as a boot wires them. */
  private record Live(
      GovernanceTracker gov,
      RatifyMonitor monitor,
      GovernanceBoot.RatifySeed seed,
      LedgerStage.SettledArm arm,
      BlockSink sink) {}

  @Test
  void aRemovedMemberReAddedWithoutANewKeyAbstains(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, BODIES)) {
      Live live = live(dir);
      live.monitor().seedSnapshotOutcome(1, outcome(live, UC_REMOVE));
      apply(db, live, 0);
      assertEquals(
          keys(C1, H1, C2, H2, C4, H4),
          live.gov().committeeHotAuthorizations(),
          "fixture: b0 authorized C1, C2 and C4");

      apply(db, live, 1);
      assertEquals(
          keys(C2, H2, C5, H5),
          live.gov().committeeHotAuthorizations(),
          "entering epoch 1: C1 (removed) and C4 (proposed, not enacted) lose their keys; C5"
              + " authorized in the crossing block itself, which upstream applies after EPOCH");

      live.monitor().seedSnapshotOutcome(2, outcome(live, UC_READD));
      apply(db, live, 2);
      assertEquals(
          keys(C2, H2, C5, H5),
          live.gov().committeeHotAuthorizations(),
          "re-adding C1 and C4 does not bring back the keys the earlier boundary pruned");

      List<Optional<Credential>> seats =
          live.seed().bestEffortInputs().apply(3).committee().members().stream()
              .map(CommitteeMember::hotCredential)
              .sorted(
                  java.util.Comparator.comparingInt(o -> o.map(c -> c.hash()[0] & 0xFF).orElse(-1)))
              .toList();
      assertEquals(
          List.of(
              Optional.<Credential>empty(),
              Optional.<Credential>empty(),
              Optional.of(key(H2)),
              Optional.of(key(H5))),
          seats,
          "the next tally seats C1 and C4 without a hot key: they abstain, as upstream");
    }
  }

  @Test
  void aRollbackBelowTheBoundaryRestoresThePrunedKeys(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, BODIES)) {
      Live live = live(dir);
      live.monitor().seedSnapshotOutcome(1, outcome(live, UC_REMOVE));
      apply(db, live, 0);
      apply(db, live, 1);
      assertEquals(keys(C2, H2, C5, H5), live.gov().committeeHotAuthorizations(), "fixture");

      live.sink().rollbackTo(Ws39SettledFixtures.point(db, 0));
      assertEquals(
          keys(C1, H1, C2, H2, C4, H4),
          live.gov().committeeHotAuthorizations(),
          "the prune belongs to the boundary block: a rollback below it restores every key");

      apply(db, live, 1);
      assertEquals(
          keys(C2, H2, C5, H5),
          live.gov().committeeHotAuthorizations(),
          "re-crossing the boundary prunes the same keys again");
    }
  }

  @Test
  void theSettledCheckpointCarriesThePrunedKeys(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, BODIES)) {
      Live live = live(dir);
      live.arm().checkpointer().setPulserSidecar(live.monitor()::exportPulserSidecar);
      live.monitor().seedSnapshotOutcome(1, outcome(live, UC_REMOVE));
      apply(db, live, 0);
      apply(db, live, 1);
      live.monitor().seedSnapshotOutcome(2, outcome(live, UC_READD));
      apply(db, live, 2);
      Map<Credential, Optional<Credential>> atSettled = live.gov().committeeHotAuthorizations();
      apply(db, live, 3);

      LedgerPoint settled = Ws39SettledFixtures.point(db, 2);
      Ws39SettledFixtures.writeEtaCheckpoint(dir, settled);
      assertTrue(live.arm().checkpointer().advance(db).isPresent(), "fixture: written at b2");

      assertEquals(keys(C2, H2, C5, H5), atSettled, "fixture: the live keys at b2");
      assertEquals(
          Optional.of(atSettled),
          PulserFreezeSidecarStore.loadCommitteeHotKeys(
              dir, Point.at(settled.slot(), settled.hash())),
          "the settled governance replays the same prunes, so a TRUST resume starts from them");
    }
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static Live live(Path dir) {
    LedgerStateTracker sigma = Ws39SettledFixtures.sigma();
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
            () -> 0L,
            Optional.of(conwayGenesis()),
            Optional.empty());
    GovernanceTracker gov = wiring.governanceTracker();
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(wiring.ratifySeed(), gov, sigma, null, null, null);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    GovernanceTracker settledGov =
        LedgerStage.settledGovernance(
            Optional.empty(),
            null,
            VoteDelegationState.EMPTY,
            EPOCHS,
            wiring.liveGovActionLifetime(),
            Optional.empty());
    LedgerStage.SettledArm arm =
        LedgerStage.armSettledPair(
            sigma,
            gov,
            Ws39SettledFixtures.sigma(),
            settledGov,
            OptionalInt.empty(),
            dir,
            Ws39SettledFixtures.SEED);
    BlockSink composite =
        NodeBootstrap.composeFollowSink(
            new InertUtxo(), null, gov, null, null, sigma, null, monitor, null, null);
    return new Live(gov, monitor, wiring.ratifySeed(), arm, arm.bracket().apply(composite));
  }

  private static void apply(ChainDb db, Live live, int blockNo) {
    LedgerPoint p = Ws39SettledFixtures.point(db, blockNo);
    live.sink().applyBlock(p, db.get(p.hash()).orElseThrow().body());
  }

  /** The boundary's RATIFY outcome: {@code enacted}, with the seed's parameters unchanged. */
  private static RatifyLoop.Outcome outcome(Live live, GovActionId enacted) {
    return new RatifyLoop.Outcome(
        live.seed().currentPParams().get(),
        GovRelation.ROOT.withEnacted(Purpose.COMMITTEE, enacted),
        List.of(enacted),
        List.of());
  }

  /** Committee C1, C2 (term 1000) at quorum 1/2. */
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
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 0,
            "treasuryWithdrawal": 0
          },
          "committeeMinSize": 1,
          "committeeMaxTermLength": 1000,
          "govActionLifetime": 100,
          "govActionDeposit": 100000000000,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000, "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 2 }
          }
        }
        """
            .formatted(
                java.util.HexFormat.of().formatHex(C1), java.util.HexFormat.of().formatHex(C2)));
  }

  /**
   * {@code auth_committee_hot_cert = (14, committee_cold_credential, committee_hot_credential)}.
   */
  private static CborWriter authHot(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    return credential(w, hot);
  }

  /**
   * A transaction tabling {@code update_committee = (4, prev, removed, added, quorum)}. {@code
   * variant} 1 removes {@code removed}; 2 adds C1, C4 and C5 with term 1000 at quorum 2/3.
   */
  private static byte[] updateCommitteeTx(
      Optional<GovActionId> prev, List<byte[]> removed, int variant) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x11 + variant), 0, rewardAccount, 1, 28);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(20)
            .writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(100_000_000_000L).writeBytes(rewardAccount);
    w.writeArrayHeader(5).writeUInt(4);
    if (prev.isPresent()) {
      w.writeArrayHeader(2).writeBytes(prev.get().txId()).writeUInt(prev.get().index());
    } else {
      w.writeNull();
    }
    w.writeArrayHeader(removed.size());
    for (byte[] cold : removed) {
      credential(w, cold);
    }
    List<byte[]> added = variant == 2 ? List.of(C1, C4, C5) : List.of();
    w.writeMapHeader(added.size());
    for (byte[] cold : added) {
      credential(w, cold);
      w.writeUInt(1000);
    }
    w.writeTag(30).writeArrayHeader(2).writeUInt(variant == 2 ? 2 : 1).writeUInt(3);
    w.writeArrayHeader(2).writeBytes(filled(8, variant)).writeBytes(filled(32, variant));
    return w.toByteArray();
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static Map<Credential, Optional<Credential>> keys(byte[]... coldHot) {
    Map<Credential, Optional<Credential>> out = new java.util.LinkedHashMap<>();
    for (int i = 0; i < coldHot.length; i += 2) {
      out.put(key(coldHot[i]), Optional.of(key(coldHot[i + 1])));
    }
    return out;
  }

  /** A UTxO slot that accepts every block and holds nothing: this regression is about gov. */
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

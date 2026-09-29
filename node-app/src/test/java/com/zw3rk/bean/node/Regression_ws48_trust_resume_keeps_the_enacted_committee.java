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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyRules.Purpose;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS48 item 2. The recurring monitor tallies against the committee its enacted chain has evolved
 * ({@code FullNodeMain.LiveCommittee}): upstream ENACT replaces the committee on an enacted {@code
 * UpdateCommittee} or {@code NoConfidence} (cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Enact.hs}), EPOCH puts it in the governance state ({@code Rules/Epoch.hs:325}), and
 * the next pulser ratifies against it. That committee was monitor-local and a TRUST resume rebuilt
 * it from the snapshot's governance seed, so an {@code UpdateCommittee} enacted between the
 * snapshot and the checkpoint was lost: the first freeze taken after the resume seated the
 * snapshot's members at the snapshot's quorum (WS46 decision 3).
 *
 * <p>Now each pulser freeze carries the committee it was taken with, the sidecar carries the
 * freeze, and installing it on a TRUST resume restores the committee. A sidecar whose freeze does
 * not say which committee it seats, and every sidecar of the previous format (whose hot keys were
 * never pruned at a boundary, WS48 item 1), is refused.
 *
 * <p>Fixture: committee C1, C2 at quorum 1/2 (the "snapshot"). b0: C2 and C3 authorize, UC (drop
 * C1, add C3, quorum 2/3) is tabled. b1 enters epoch 1 and enacts UC. b2 is the tip (k = 1), so the
 * checkpoint is at b1.
 */
final class Regression_ws48_trust_resume_keeps_the_enacted_committee {

  private static final long EPOCH = 86_400L; // preview's linear schedule
  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  private static final byte[] C1 = filled(28, 0xC1);
  private static final byte[] C2 = filled(28, 0xC2);
  private static final byte[] C3 = filled(28, 0xC3);
  private static final byte[] H2 = filled(28, 0xA2);
  private static final byte[] H3 = filled(28, 0xA3);

  private static final byte[] UC_TX = updateCommitteeTx();
  private static final GovActionId UC = new GovActionId(ConwayTx.txId(UC_TX), 0);

  private static final long[] SLOTS = {10, EPOCH + 5, EPOCH + 10};

  private static final byte[][][] BODIES = {
    {certsTx(authHot(C2, H2), authHot(C3, H3)), UC_TX}, {}, {}
  };

  @Test
  void aTrustResumeTalliesAgainstTheCommitteeEnactedBeforeTheCheckpoint(@TempDir Path dir) {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, BODIES)) {
      // The writing run.
      Wired writer = wired(dir, Optional.empty());
      writer.arm().checkpointer().setPulserSidecar(writer.monitor()::exportPulserSidecar);
      writer.monitor().seedSnapshotOutcome(1, outcome(writer));
      for (int i = 0; i < SLOTS.length; i++) {
        LedgerPoint p = Ws39SettledFixtures.point(db, i);
        writer.sink().applyBlock(p, db.get(p.hash()).orElseThrow().body());
      }
      LedgerPoint at = Ws39SettledFixtures.point(db, 1);
      Point settled = Point.at(at.slot(), at.hash());
      Ws39SettledFixtures.writeEtaCheckpoint(dir, at);
      assertTrue(writer.arm().checkpointer().advance(db).isPresent(), "fixture: written at b1");
      CommitteeState enacted = writer.seed().bestEffortInputs().apply(2).committee();
      assertEquals(Ratio.of(2, 3), enacted.quorum(), "fixture: the writer enacted UC");

      // The TRUST boot: the same seed (the snapshot's committee), then the sidecar.
      assertTrue(SnapshotBoot.trustLedger(true, dir, settled, EPOCHS), "the gate accepts");
      Wired resumed =
          wired(
              dir.resolve("resumed"),
              Optional.of(GovernanceBoot.resumedCommitteeHotKeys(dir, settled)));
      assertTrue(
          resumed
              .monitor()
              .installPulserSidecar(
                  settled, PulserFreezeSidecarStore.load(dir, settled).orElseThrow()));

      CommitteeState afterResume = resumed.seed().bestEffortInputs().apply(2).committee();
      assertEquals(
          Ratio.of(2, 3), afterResume.quorum(), "the enacted quorum, not the snapshot's 1/2");
      assertEquals(
          seats(enacted),
          seats(afterResume),
          "the enacted seats (C2, C3 with their keys), not the snapshot's (C1, C2)");
    }
  }

  @Test
  void aFreezeThatDoesNotNameItsCommitteeDoesNotTrustResume(@TempDir Path dir) throws Exception {
    Point settled = Point.at(EPOCH + 5, filled(32, 7));
    CommitteeState seated =
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(H2)), true)),
            Ratio.of(1, 2),
            true,
            true);
    PulserFreezeSidecarStore.write(
        dir, settled, payload(settled, seated), Map.of(key(C2), Optional.of(key(H2))));
    assertTrue(
        RatifyMonitor.checkpointCarriesPulserFreeze(dir, settled, EPOCHS),
        "fixture: the freeze and the keys are there");

    assertFalse(
        SnapshotBoot.trustLedger(true, dir, settled, EPOCHS),
        "a seat carries no cold credential or term: the committee cannot be rebuilt from it");
  }

  @Test
  void aSidecarOfThePreviousFormatIsRefused(@TempDir Path dir) throws Exception {
    Point settled = Point.at(EPOCH + 5, filled(32, 7));
    CommitteeState none = new CommitteeState(List.of(), Ratio.ZERO, false, false);
    writeFormatTwo(dir, settled, payload(settled, none), Map.of(key(C2), key(H2)));

    assertTrue(
        PulserFreezeSidecarStore.load(dir, settled).isEmpty(),
        "a sidecar written before WS48 does not load: its keys were never pruned at a boundary");
    assertFalse(SnapshotBoot.trustLedger(true, dir, settled, EPOCHS));
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private record Wired(
      RatifyMonitor monitor,
      GovernanceBoot.RatifySeed seed,
      LedgerStage.SettledArm arm,
      BlockSink sink) {}

  /** A boot's wiring; {@code resumedKeys} as a TRUST boot seeds them (WS46). */
  private static Wired wired(
      Path dir, Optional<Map<Credential, Optional<Credential>>> resumedKeys) {
    LedgerStateTracker sigma = Ws39SettledFixtures.sigma();
    FullNodeMain.GovernanceWiring wiring =
        GovernanceBoot.buildGovernance(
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
            Optional.empty(),
            (epoch, pp) -> {},
            resumedKeys);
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
    return new Wired(monitor, wiring.ratifySeed(), arm, arm.bracket().apply(composite));
  }

  private static RatifyLoop.Outcome outcome(Wired w) {
    return new RatifyLoop.Outcome(
        w.seed().currentPParams().get(),
        GovRelation.ROOT.withEnacted(Purpose.COMMITTEE, UC),
        List.of(UC),
        List.of());
  }

  /** The seats as a sorted multiset of (hot key, counts). */
  private static List<String> seats(CommitteeState c) {
    return c.members().stream()
        .map(m -> m.hotCredential().map(Credential::toString).orElse("-") + "/" + m.active())
        .sorted()
        .toList();
  }

  /** A decodable freeze for {@code point}'s epoch with {@code committee}. */
  private static byte[] payload(Point point, CommitteeState committee) {
    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            committee,
            id -> 0L,
            0L);
    return PulserFreezeSidecarCodec.encode(
        EPOCHS.epochOf(point.slotNo()),
        GovState.EMPTY,
        inputs,
        ConwayProtocolParams.pparams(),
        GovRelation.ROOT);
  }

  /**
   * The sidecar exactly as {@code PulserFreezeSidecarStore} wrote it at {@code d612b5607} (WS46):
   * {@code [magic, 2, slot, hash, payload, [[cold, hot], ...]]} followed by the SHA-256 of that
   * body; a credential is {@code [isScript, hash]}.
   */
  private static void writeFormatTwo(
      Path dir, Point point, byte[] payload, Map<Credential, Credential> keys) throws Exception {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(6)
            .writeText("bean-pulser-freeze")
            .writeUInt(2)
            .writeInt(point.slotNo())
            .writeBytes(point.hash())
            .writeBytes(payload)
            .writeArrayHeader(keys.size());
    keys.forEach(
        (cold, hot) ->
            w.writeArrayHeader(2)
                .writeArrayHeader(2)
                .writeBool(cold.isScript())
                .writeBytes(cold.hash())
                .writeArrayHeader(2)
                .writeBool(hot.isScript())
                .writeBytes(hot.hash()));
    byte[] body = w.toByteArray();
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
    byte[] file = Arrays.copyOf(body, body.length + digest.length);
    System.arraycopy(digest, 0, file, body.length, digest.length);
    Files.createDirectories(dir);
    Files.write(PulserFreezeSidecarStore.defaultPath(dir), file);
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

  private static CborWriter authHot(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    return credential(w, hot);
  }

  /** Tables {@code update_committee = (4, nil, [C1], {C3: 1000}, 2/3)}. */
  private static byte[] updateCommitteeTx() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x12), 0, rewardAccount, 1, 28);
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
    w.writeArrayHeader(5).writeUInt(4).writeNull();
    w.writeArrayHeader(1);
    credential(w, C1);
    w.writeMapHeader(1);
    credential(w, C3);
    w.writeUInt(1000);
    w.writeTag(30).writeArrayHeader(2).writeUInt(2).writeUInt(3);
    w.writeArrayHeader(2).writeBytes(filled(8, 3)).writeBytes(filled(32, 3));
    return w.toByteArray();
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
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

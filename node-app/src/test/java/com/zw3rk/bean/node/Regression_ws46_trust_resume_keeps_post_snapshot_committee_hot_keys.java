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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory.GovernanceSeed;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS46 (b). RATIFY counts a committee member only through its hot key ({@code
 * committeeAcceptedRatio}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Ratify.hs:143-163}; the pulser takes the committee state at the boundary, {@code
 * Governance/DRepPulser.hs:270,405}). Bean folds the cold → hot keys in {@code GovernanceTracker},
 * but the checkpoint's governance blob does not carry them, and a TRUST resume seeded the live
 * tracker from the snapshot's VState ({@code GovernanceBoot.buildGovernance}). Every {@code
 * auth_committee_hot} between the snapshot and the settled point was lost, and the next freeze
 * tallied that member's votes as abstentions (a re-keyed member's new hot key not at all). The
 * settled governance was not seeded from the snapshot either, so its keys were only the
 * post-snapshot ones.
 *
 * <p>Now the settled governance is seeded like the live one, the checkpoint's sidecar carries its
 * keys at the settled point, TRUST seeds both trackers from there, and a sidecar without them is
 * refused. (−) Snapshot C1→H1, C3→H3; chain C2→H2, C1→H1b: the resume holds C1→H1b, C2→H2, C3→H3.
 * (−) A sidecar without the keys does not TRUST-resume.
 */
final class Regression_ws46_trust_resume_keeps_post_snapshot_committee_hot_keys {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  private static final byte[] C1 = filled(28, 0xC1);
  private static final byte[] C2 = filled(28, 0xC2);
  private static final byte[] C3 = filled(28, 0xC3);
  private static final byte[] H1 = filled(28, 0xA1);
  private static final byte[] H1B = filled(28, 0xB1);
  private static final byte[] H2 = filled(28, 0xA2);
  private static final byte[] H3 = filled(28, 0xA3);

  /** The snapshot's VState: C1 → H1, C3 → H3. */
  private static final Map<Credential, Optional<Credential>> SNAPSHOT_KEYS =
      Map.of(key(C1), Optional.of(key(H1)), key(C3), Optional.of(key(H3)));

  /** What the chain holds at the settled point: C2 authorized, C1 re-keyed, C3 untouched. */
  private static final Map<Credential, Optional<Credential>> SETTLED_KEYS =
      Map.of(
          key(C1), Optional.of(key(H1B)),
          key(C2), Optional.of(key(H2)),
          key(C3), Optional.of(key(H3)));

  /** b0 authorizes C2, b1 re-keys C1, b2 is the volatile tip (k = 1). */
  private static final long[] SLOTS = {101, 102, 103};

  private static final byte[][][] BODIES = {
    {certsTx(authHot(C2, H2))}, {certsTx(authHot(C1, H1B))}, {}
  };

  @Test
  void aTrustResumeSeedsBothTrackersWithTheSettledCommittee(@TempDir Path dir) throws Exception {
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, BODIES)) {
      // The writing run: a snapshot boot's settled checkpointer.
      GovernanceTracker settled =
          LedgerStage.settledGovernance(
              Optional.empty(),
              GOV_SEED,
              VoteDelegationState.EMPTY,
              EPOCHS,
              () -> 0L,
              Optional.empty());
      SettledLedgerCheckpointer checkpointer =
          new SettledLedgerCheckpointer(
              Ws39SettledFixtures.sigma(), settled, dir, Ws39SettledFixtures.SEED);
      checkpointer.setPulserSidecar(p -> Optional.of(payload(p)));
      LedgerPoint at = Ws39SettledFixtures.point(db, 1);
      Point settledPoint = Point.at(at.slot(), at.hash());
      Ws39SettledFixtures.writeEtaCheckpoint(dir, at);
      assertTrue(checkpointer.advance(db).isPresent(), "fixture: the checkpoint is written");

      assertEquals(
          Optional.of(SETTLED_KEYS),
          PulserFreezeSidecarStore.loadCommitteeHotKeys(dir, settledPoint),
          "the sidecar carries the committee at the settled point");

      // The TRUST boot.
      assertTrue(SnapshotBoot.trustLedger(true, dir, settledPoint, EPOCHS), "the gate accepts");
      Map<Credential, Optional<Credential>> resumed =
          GovernanceBoot.resumedCommitteeHotKeys(dir, settledPoint);
      LedgerCheckpointResume.Validated validated =
          new LedgerCheckpointResume.Validated(LedgerCheckpointStore.load(dir).orElseThrow(), at);
      GovernanceTracker live =
          GovernanceBoot.buildGovernance(
                  null,
                  null,
                  "preview",
                  Ws39SettledFixtures.SEED,
                  true,
                  new InertUtxo(),
                  Optional.of(validated),
                  null,
                  null,
                  () -> 0L,
                  Optional.empty(),
                  Optional.empty(),
                  (epoch, pp) -> {},
                  Optional.of(resumed))
              .governanceTracker();
      GovernanceTracker settledAgain =
          LedgerStage.settledGovernance(
              Optional.of(validated),
              GOV_SEED,
              VoteDelegationState.EMPTY,
              EPOCHS,
              () -> 0L,
              Optional.of(resumed));

      assertEquals(SETTLED_KEYS, live.committeeHotAuthorizations(), "live: not the snapshot's");
      assertEquals(SETTLED_KEYS, settledAgain.committeeHotAuthorizations(), "settled: the same");
    }
  }

  @Test
  void aSidecarWithoutTheCommitteeDoesNotTrustResume(@TempDir Path dir) throws Exception {
    Point settledPoint = Point.at(102, filled(32, 7));
    PulserFreezeSidecarStore.write(dir, settledPoint, payload(settledPoint));
    assertTrue(
        RatifyMonitor.checkpointCarriesPulserFreeze(dir, settledPoint, EPOCHS),
        "fixture: the freeze itself is usable");

    assertFalse(
        SnapshotBoot.trustLedger(true, dir, settledPoint, EPOCHS),
        "without the committee a TRUST resume would tally with the snapshot's keys");
    assertThrows(
        IllegalStateException.class,
        () -> GovernanceBoot.resumedCommitteeHotKeys(dir, settledPoint),
        "and a boot past the gate without them fails closed");
  }

  @Test
  void theSidecarKeysRoundTripExactly(@TempDir Path dir) throws Exception {
    Point settledPoint = Point.at(102, filled(32, 7));
    PulserFreezeSidecarStore.write(dir, settledPoint, payload(settledPoint), SETTLED_KEYS);

    assertEquals(
        Optional.of(SETTLED_KEYS),
        PulserFreezeSidecarStore.loadCommitteeHotKeys(dir, settledPoint));
    assertEquals(
        Optional.empty(),
        PulserFreezeSidecarStore.loadCommitteeHotKeys(dir, Point.at(102, filled(32, 8))),
        "another point's keys are not this checkpoint's");
    assertTrue(SnapshotBoot.trustLedger(true, dir, settledPoint, EPOCHS));
  }

  private static final GovernanceSeed GOV_SEED =
      new GovernanceSeed(
          new SnapshotGovState(
              GovState.EMPTY,
              Map.of(),
              Ratio.of(1, 2),
              Map.of(),
              List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
              new DRepStakeDistribution(Map.of()),
              Map.of(),
              Map.of()),
          SNAPSHOT_KEYS,
          Map.of(),
          EPOCHS,
          0L,
          0L);

  /**
   * {@code auth_committee_hot_cert = (14, committee_cold_credential, committee_hot_credential)}.
   */
  private static CborWriter authHot(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    return credential(w, hot);
  }

  /** A decodable freeze for {@code point}'s epoch, so only the committee decides the gate. */
  private static byte[] payload(Point point) {
    Inputs none =
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, false),
            id -> 0L,
            0L);
    return PulserFreezeSidecarCodec.encode(
        EPOCHS.epochOf(point.slotNo()),
        GovState.EMPTY,
        none,
        ConwayProtocolParams.pparams(),
        GovRelation.ROOT);
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  /** The TRUST path of {@code buildGovernance} only needs a non-null overlay. */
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

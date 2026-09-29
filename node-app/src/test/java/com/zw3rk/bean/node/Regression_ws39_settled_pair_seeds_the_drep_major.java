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
import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static com.zw3rk.bean.node.Ws39SettledFixtures.govBytes;
import static com.zw3rk.bean.node.Ws39SettledFixtures.sigmaBytes;
import static com.zw3rk.bean.node.Ws39SettledFixtures.unregDRep;
import static com.zw3rk.bean.node.Ws39SettledFixtures.voteDeleg;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS37 H1. On a PV10 snapshot boot the live pair is seeded with the served major ({@code
 * StatefulValidationWiring.java:176-181}; the listener in {@code ValidationStage.java:76-79}
 * carries it to σ). The settled checkpointer's own pair was never seeded, so it folded vote
 * delegations with the PV9 rule ({@code Conway/Rules/Deleg.hs:366-368} at cardano-ledger {@code
 * a8202cd7f3}): a re-delegation left the staker in the old DRep's set, and that DRep's {@code
 * unreg_drep} then cleared a delegation the network keeps ({@code Deleg.hs:372-373}, {@code
 * GovCert.hs:246-254}). The checkpoint it wrote said major 9 and missed S → D2.
 *
 * <p>(+) The settled checkpoint equals the live pair at the settled point, byte for byte, keeps S →
 * D2 and records major 10.
 */
final class Regression_ws39_settled_pair_seeds_the_drep_major {

  private static final byte[] STAKER = filled(28, 0x11);
  private static final byte[] D1 = filled(28, 0x21);
  private static final byte[] D2 = filled(28, 0x22);

  @Test
  void aPv10SnapshotBootSettledCheckpointKeepsTheMovedDelegation(@TempDir Path dir) {
    long[] slots = {101, 102, 103, 104};
    byte[][][] bodies = {
      {certsTx(voteDeleg(STAKER, D1))},
      {certsTx(voteDeleg(STAKER, D2))},
      {certsTx(unregDRep(D1))},
      {}
    };
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), slots, bodies)) {
      // The live pair, seeded as ValidationStage seeds it from served pparams at major 10.
      LedgerStateTracker liveSigma = Ws39SettledFixtures.sigma();
      GovernanceTracker liveGov = governance();
      liveGov.onDRepProtocolMajor(
          major ->
              liveSigma.setDRepDelegationProtocolMajor(
                  major, liveGov.delegationState().registeredDReps()));
      liveGov.seedProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);

      // The settled pair: the same seed, armed the way LedgerStage arms it on a PV10 snapshot.
      LedgerStateTracker settledSigma = Ws39SettledFixtures.sigma();
      GovernanceTracker settledGov = governance();
      LedgerStage.SettledArm arm =
          LedgerStage.armSettledPair(
              liveSigma,
              liveGov,
              settledSigma,
              settledGov,
              OptionalInt.of(VoteDelegationState.POST_BOOTSTRAP_MAJOR),
              dir,
              Ws39SettledFixtures.SEED);

      byte[][] liveAtSettled = new byte[2][];
      Ws39SettledFixtures.follow(
          db,
          arm.bracket().apply(new CompositeBlockSink(List.of(liveGov, liveSigma))),
          at -> {
            liveAtSettled[0] = sigmaBytes(liveSigma);
            liveAtSettled[1] = govBytes(liveGov);
          });
      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 2));

      assertTrue(arm.checkpointer().advance(db).isPresent(), "the settled tip is checkpointed");
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();

      GovStateCheckpointCodec.GovStateCheckpoint gov =
          GovStateCheckpointCodec.decode(written.governance());
      assertEquals(
          VoteDelegationState.POST_BOOTSTRAP_MAJOR,
          gov.voteDelegation().enactedMajor(),
          "the checkpoint records the major the live pair folds under");
      assertEquals(
          new DRep.Credentialed(Credential.keyHash(D2)),
          gov.voteDelegation().delegationOf(Credential.keyHash(STAKER)).orElse(null),
          "PV10: unreg of the OLD DRep leaves the moved delegation to D2 in place");
      assertArrayEquals(liveAtSettled[1], written.governance(), "gov equals the live pair's");
      assertArrayEquals(liveAtSettled[0], written.sigma(), "σ equals the live pair's");
    }
  }

  /** D1 and D2 registered at the seed, as a snapshot's VState seeds them. */
  private static GovernanceTracker governance() {
    return new GovernanceTracker(
        GovState.EMPTY,
        VoteDelegationState.restore(
            Map.of(), Set.of(Credential.keyHash(D1), Credential.keyHash(D2))));
  }
}

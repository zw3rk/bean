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

import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static com.zw3rk.bean.node.Ws39SettledFixtures.govBytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS39. The governance fold reads {@code govActionLifetime} from the SERVED pparams at fold time
 * ({@code gasExpiresAfter = gasProposedIn + govActionLifetime}, cardano-ledger {@code a8202cd7f3}
 * {@code Conway/Rules/Gov.hs} {@code addAction} with the current pparams). The settled pair folds
 * the same block k blocks later, and in between an enacted ParameterChange can change the served
 * value. The settled governance must read the value the live fold read at that block, or the
 * checkpoint's proposal expiry differs from the live one.
 *
 * <p>And when a snapshot boot has no decodable governance seed, the live tracker is still built
 * with the byte-exact proposal meta capture ({@code GovernanceBoot.java:443-452}); the settled one
 * was built without it.
 */
final class Regression_ws39_settled_gov_reads_the_live_lifetime {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  @Test
  void aLifetimeEnactedAfterTheLiveFoldDoesNotReachTheSettledFold(@TempDir Path dir) {
    byte[] proposal = infoProposalTx();
    byte[][][] bodies = {{proposal}, {}, {}};
    try (ChainDb db =
        Ws39SettledFixtures.chain(dir.resolve("chain"), new long[] {101, 102, 103}, bodies)) {
      AtomicLong served = new AtomicLong(100); // the served pparams' govActionLifetime
      LedgerStateTracker liveSigma = Ws39SettledFixtures.sigma();
      GovernanceTracker liveGov = metaCapturing(served);
      LedgerStage.SettledArm arm =
          LedgerStage.armSettledPair(
              liveSigma,
              liveGov,
              Ws39SettledFixtures.sigma(),
              metaCapturing(served),
              OptionalInt.empty(),
              dir,
              Ws39SettledFixtures.SEED);
      byte[][] atSettled = new byte[1][];
      Ws39SettledFixtures.follow(
          db,
          arm.bracket().apply(new CompositeBlockSink(List.of(liveGov, liveSigma))),
          at -> atSettled[0] = govBytes(liveGov));
      Governance.GovActionId id = new Governance.GovActionId(ConwayTx.txId(proposal), 0);
      assertEquals(100L, liveGov.govState().proposalMeta(id).orElseThrow().expiresAfter());

      served.set(50); // an enacted ParameterChange reaches the served pparams afterwards
      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, 1));
      assertTrue(arm.checkpointer().advance(db).isPresent());
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      assertArrayEquals(
          atSettled[0], written.governance(), "the proposal expires where the live fold said");
    }
  }

  @Test
  void withoutAGovernanceSeedTheSettledTrackerStillCapturesProposalMeta(@TempDir Path dir) {
    byte[] proposal = infoProposalTx();
    byte[][][] bodies = {{proposal}, {}};
    try (ChainDb db =
        Ws39SettledFixtures.chain(dir.resolve("chain"), new long[] {101, 102}, bodies)) {
      GovernanceTracker settled =
          LedgerStage.settledGovernance(
              Optional.empty(), null, VoteDelegationState.EMPTY, PREVIEW, () -> 100L);
      LedgerPoint first = Ws39SettledFixtures.point(db, 0);
      settled.applyBlock(first, db.get(first.hash()).orElseThrow().body());

      Governance.GovActionId id = new Governance.GovActionId(ConwayTx.txId(proposal), 0);
      assertEquals(
          Optional.of(100L),
          settled.govState().proposalMeta(id).map(GovState.ProposalMeta::expiresAfter),
          "the same meta capture the live tracker has without a seed (GovernanceBoot:443-452)");
    }
  }

  /** As the live tracker is built without a snapshot seed: empty, with the meta capture. */
  private static GovernanceTracker metaCapturing(AtomicLong served) {
    return new GovernanceTracker(
        GovState.EMPTY, VoteDelegationState.EMPTY, PREVIEW::epochOf, served::get);
  }

  /** {@code { 0: [], 1: [], 2: 0, 20: [ info_action proposal ] }}. */
  private static byte[] infoProposalTx() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x11), 0, rewardAccount, 1, 28);
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0).writeArrayHeader(0).writeUInt(1).writeArrayHeader(0).writeUInt(2).writeUInt(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(100_000_000_000L)
        .writeBytes(rewardAccount)
        .writeArrayHeader(1)
        .writeUInt(6) // info_action
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }
}

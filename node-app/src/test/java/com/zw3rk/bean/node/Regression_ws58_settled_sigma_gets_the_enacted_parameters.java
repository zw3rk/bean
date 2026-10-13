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

import static com.zw3rk.bean.node.Ws39SettledFixtures.govBytes;
import static com.zw3rk.bean.node.Ws39SettledFixtures.sigmaBytes;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTED_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_BLOCK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS58: the parameter updates σ applies at a boundary reach the settled checkpointer's σ through
 * the WS39 decision log, like the deposit returns. Without the answer the settled σ kept the seeded
 * {@code govActionLifetime} and the checkpoint a TRUST resume restores from differed from the live
 * σ.
 *
 * <p>The live pair is the production wiring ({@code buildGovernance}, {@code buildRatifyMonitor},
 * {@code composeFollowSink}); the settled pair is armed through {@code LedgerStage.armSettledPair}.
 */
final class Regression_ws58_settled_sigma_gets_the_enacted_parameters {

  @Test
  void theCheckpointPastTheEnactmentEqualsTheLiveSigma(@TempDir Path dir) {
    int stored = PX_BLOCK + 2; // PX's block is the settled tip under k = 1
    long[] slots = Arrays.copyOf(Ws58ChainFixtures.SLOTS, stored);
    byte[][][] bodies = Arrays.copyOf(Ws58ChainFixtures.bodies(), stored);
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), slots, bodies)) {
      LedgerStateTracker sigma = Ws58ChainFixtures.sigma();
      FullNodeMain.GovernanceWiring wiring =
          FullNodeMain.buildGovernance(
              null,
              null,
              "preview",
              new LedgerPoint(0L, new byte[32]),
              false,
              new Ws56GenesisChainFixtures.InertUtxo(),
              Optional.empty(),
              null,
              null,
              () -> sigma.ledgerState().pots().map(Pots::treasury).orElse(0L),
              Optional.of(Ws58ChainFixtures.conwayGenesis()),
              Optional.of(Ws56GenesisChainFixtures.shelleyGenesis()));
      GovernanceTracker gov = wiring.governanceTracker();
      GovernanceBoot.followDRepMajor(gov, sigma);
      RatifyMonitor monitor =
          FullNodeMain.buildRatifyMonitor(wiring.ratifySeed(), gov, sigma, null, null, null);
      assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
      // Seeded as buildGovernance seeds the live tracker without a snapshot: a chain that starts in
      // Conway tracks its DRep expiries from the first block (GovernanceBoot.fromGenesisGovState).
      // The two trackers must start equal to end equal; production arms a settled pair on a
      // snapshot boot only, where both take the same seed.
      GovernanceTracker settledGov =
          new GovernanceTracker(
              GovernanceBoot.fromGenesisGovState(
                  null, Optional.of(Ws56GenesisChainFixtures.shelleyGenesis())),
              VoteDelegationState.EMPTY,
              EpochSchedule.forNetwork("preview")::epochOf,
              wiring.liveGovActionLifetime());
      LedgerStateTracker settledSigma = Ws58ChainFixtures.sigma();
      LedgerStage.SettledArm arm =
          LedgerStage.armSettledPair(
              sigma,
              gov,
              settledSigma,
              settledGov,
              OptionalInt.empty(),
              dir,
              Ws39SettledFixtures.SEED);
      BlockSink live =
          arm.bracket()
              .apply(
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
                      null));
      byte[][] atSettled = new byte[2][];
      Ws39SettledFixtures.follow(
          db,
          live,
          at -> {
            atSettled[0] = sigmaBytes(sigma);
            atSettled[1] = govBytes(gov);
          });
      assertEquals(
          ENACTED_LIFETIME, sigma.ledgerState().govActionLifetime(), "fixture: live σ follows");

      Ws39SettledFixtures.writeEtaCheckpoint(dir, Ws39SettledFixtures.point(db, PX_BLOCK));
      assertTrue(arm.checkpointer().advance(db).isPresent(), "the settled pair writes");
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      var restored = LedgerStateCheckpointCodec.decode(written.sigma());
      assertEquals(ENACTED_LIFETIME, restored.govActionLifetime(), "the settled σ followed too");
      assertEquals(
          2 + ENACTED_LIFETIME,
          restored.proposalDeposits().get(PX).expiresAfter(),
          "and gave PX the enacted expiry");
      assertArrayEquals(atSettled[0], written.sigma(), "σ equals the live σ at the settled point");
      assertArrayEquals(atSettled[1], written.governance(), "governance equals the live one");
    }
  }
}

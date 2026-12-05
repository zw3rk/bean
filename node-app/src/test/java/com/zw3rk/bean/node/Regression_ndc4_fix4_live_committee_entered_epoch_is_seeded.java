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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory.GovernanceSeed;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4: the committee's {@code enteredEpoch} starts at the epoch the boot did NOT monitor
 * ({@code RatifySeed.bootstrapEpoch}), on both seed shapes. A committee that started at "nothing
 * entered" would make every point pending until the first boundary, and one that started at the
 * tip's epoch would make a point past a not yet processed boundary look entered. The monitor the
 * boot builds then raises it.
 */
final class Regression_ndc4_fix4_live_committee_entered_epoch_is_seeded {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final byte[] C1 = filled(28, 0xC1);
  private static final byte[] C2 = filled(28, 0xC2);

  /** (+) The conway-genesis arm dates itself from the chain's origin: epoch 0. */
  @Test
  void theConwayGenesisSeedStartsAtItsBootstrapEpoch() {
    GovernanceBoot.RatifySeed seed = genesisSeed();

    assertEquals(0L, seed.bootstrapEpoch());
    assertEquals(seed.bootstrapEpoch(), seed.committee().enteredEpoch());
  }

  /** (+) The snapshot arm starts at the snapshot's bootstrap epoch, whatever that is. */
  @Test
  void theSnapshotSeedStartsAtItsBootstrapEpoch() {
    GovernanceSeed govSeed =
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
            Map.of(),
            Map.of(),
            EPOCHS,
            7L,
            1L);

    GovernanceBoot.RatifySeed seed =
        GovernanceBoot.buildRatifySeed(
            govSeed,
            new byte[0],
            new SnapshotNodeQueryState(null, null, null),
            new GovernanceTracker(),
            Optional.empty(),
            new AtomicReference<>(),
            EPOCHS,
            null,
            () -> 0L,
            Optional.empty());

    assertNotNull(seed, "fixture: the snapshot seed is built");
    assertEquals(7L, seed.bootstrapEpoch());
    assertEquals(7L, seed.committee().enteredEpoch());
  }

  /** (+) The monitor the boot builds publishes into that committee: a boundary raises it. */
  @Test
  void theBootsMonitorRaisesItAtTheFirstBoundary() {
    GovernanceBoot.RatifySeed seed = genesisSeed();
    GovernanceTracker gov = new GovernanceTracker();
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(seed, gov, Ws39SettledFixtures.sigma(), null, null, null);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    assertEquals(0L, seed.committee().enteredEpoch());

    monitor.applyBlock(new LedgerPoint(EPOCHS.firstSlotOf(1) + 5, filled(32, 9)), new byte[0]);

    assertEquals(1L, seed.committee().enteredEpoch());
  }

  private static GovernanceBoot.RatifySeed genesisSeed() {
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
            Optional.empty());
    return wiring.ratifySeed();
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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

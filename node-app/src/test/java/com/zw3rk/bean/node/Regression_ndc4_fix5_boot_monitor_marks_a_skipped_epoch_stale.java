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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (L2/R4): the monitor the boot builds ({@link FullNodeMain#buildRatifyMonitor}) tells the
 * committee seam about a boundary it skipped, so {@code LiveCommittee.staleFromEpoch} is set by the
 * production wiring and not only by a test's own sink. The conway-genesis arm boots at epoch 0, so
 * a first block in epoch 3 has no prior pulser (epoch 2 was never entered): a skipped boundary.
 */
final class Regression_ndc4_fix5_boot_monitor_marks_a_skipped_epoch_stale {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final byte[] C1 = filled(28, 0xC1);
  private static final byte[] C2 = filled(28, 0xC2);

  /** (-) A boundary without a prior pulser marks its epoch stale on the booted committee. */
  @Test
  void aSkippedBoundaryMarksTheBootedCommitteeStale() {
    GovernanceBoot.RatifySeed seed = genesisSeed();
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            seed, new GovernanceTracker(), Ws39SettledFixtures.sigma(), null, null, null);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    assertEquals(Long.MAX_VALUE, seed.committee().staleFromEpoch());

    monitor.applyBlock(new LedgerPoint(EPOCHS.firstSlotOf(3) + 5, filled(32, 9)), new byte[0]);

    assertEquals(1, monitor.missingPulserEpochs(), "fixture: the boundary was skipped");
    assertEquals(3L, seed.committee().staleFromEpoch());
    assertEquals(3L, seed.committee().enteredEpoch());
  }

  /** (+) The first boundary tallies (the seed's own capture answers it): nothing is stale. */
  @Test
  void aTalliedFirstBoundaryLeavesNothingStale() {
    GovernanceBoot.RatifySeed seed = genesisSeed();
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            seed, new GovernanceTracker(), Ws39SettledFixtures.sigma(), null, null, null);

    monitor.applyBlock(new LedgerPoint(EPOCHS.firstSlotOf(1) + 5, filled(32, 9)), new byte[0]);

    assertEquals(0, monitor.missingPulserEpochs());
    assertEquals(1L, seed.committee().enteredEpoch());
    assertEquals(Long.MAX_VALUE, seed.committee().staleFromEpoch());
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

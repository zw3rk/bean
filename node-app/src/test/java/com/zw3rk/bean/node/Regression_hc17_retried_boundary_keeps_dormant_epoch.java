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

import static com.zw3rk.bean.node.RcaRatifyFixtures.ADA;
import static com.zw3rk.bean.node.RcaRatifyFixtures.EPOCH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC17: a block that opens an epoch, refused by a sink after governance and folded again, keeps the
 * dormant epoch its tick counts.
 *
 * <p>Upstream EPOCH adds one to {@code vsNumDormantEpochs} at a boundary that leaves nothing to
 * vote on (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:199-205}, at {@code
 * :345}) as part of the TICK of the block that opens the epoch, atomically with the rest of that
 * transition. In bean the RATIFY monitor counts it from its pre-block capture, which runs inside
 * the governance sink's fold ({@code PreFoldGovernanceSink}) and lands in that fold's undo window.
 * When a later sink throws, the follow composite rewinds the sinks that saw the block, and so the
 * governance tracker takes the count back; the monitor, last in the fan-out, was never rewound, its
 * capture gate stayed at the new epoch, and the retried block captured nothing: the counter ended
 * one short, and every DRep expiry that adds it later one epoch short with it.
 */
final class Regression_hc17_retried_boundary_keeps_dormant_epoch {

  private static LedgerPoint point(long epoch, long n) {
    return new LedgerPoint(epoch * EPOCH + 5 + n, Ws39SettledFixtures.hashFor(n));
  }

  /** σ behind a sink that refuses {@code refuse} once, before σ folds it. */
  private static final class RefuseOnce implements BlockSink {
    private final BlockSink delegate;
    private LedgerPoint refuse;

    RefuseOnce(BlockSink delegate, LedgerPoint refuse) {
      this.delegate = delegate;
      this.refuse = refuse;
    }

    private void maybeRefuse(LedgerPoint point) {
      if (point.equals(refuse)) {
        refuse = null;
        throw new IllegalStateException("injected: a sink after governance refuses " + point);
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      maybeRefuse(point);
      delegate.applyBlock(point, rawBlock);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxBodies) {
      maybeRefuse(point);
      delegate.applyBlock(point, rawBlock, ebTxBodies);
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      maybeRefuse(pre.point());
      delegate.applyDecoded(pre);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      delegate.rollbackTo(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
    }
  }

  /** The from-genesis node of the reward-drift analysis, followed through its own composite. */
  private record Followed(GovernanceTracker gov, BlockSink sink) {
    void apply(LedgerPoint at, byte[]... txs) {
      sink.applyBlock(at, Ws58ChainFixtures.block(txs));
    }

    String checkpoint() {
      return HexFormat.of()
          .formatHex(GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState()));
    }
  }

  private static Followed boot(Path dir, LedgerPoint refuse) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    GovernanceTracker gov = node.wiring().governanceTracker();
    BlockSink sigma = refuse == null ? node.sigma() : new RefuseOnce(node.sigma(), refuse);
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            gov,
            null,
            null,
            sigma,
            null,
            node.monitor(),
            null,
            null);
    return new Followed(gov, sink);
  }

  @Test
  void aBoundaryBlockRefusedAfterGovernanceCountsItsDormantEpochWhenFoldedAgain(@TempDir Path dir) {
    LedgerPoint b1 = point(0, 1);
    LedgerPoint b2 = point(1, 2); // opens epoch 1: the boundary into 1 is dormant
    LedgerPoint b3 = point(2, 3); // opens epoch 2: dormant too

    Followed straight = boot(dir.resolve("straight"), null);
    straight.apply(b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    straight.apply(b2);
    straight.apply(b3);
    assertEquals(2, straight.gov().govState().drepActivity().numDormantEpochs(), "the control");

    Followed retried = boot(dir.resolve("retried"), b2);
    retried.apply(b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    assertThrows(IllegalStateException.class, () -> retried.apply(b2));
    assertEquals(
        0,
        retried.gov().govState().drepActivity().numDormantEpochs(),
        "the composite rewound governance: the refused block's count is gone with it");
    retried.apply(b2);
    assertEquals(
        1,
        retried.gov().govState().drepActivity().numDormantEpochs(),
        "the block folded again counts the boundary into 1 again (Epoch.hs:345)");
    retried.apply(b3);
    assertEquals(2, retried.gov().govState().drepActivity().numDormantEpochs());
    assertEquals(
        straight.checkpoint(),
        retried.checkpoint(),
        "a refused and retried boundary block leaves the governance state of the straight fold");
  }

  /** The valid neighbour: a block inside an epoch, refused and retried, changes nothing. */
  @Test
  void aBlockInsideAnEpochRefusedAndRetriedLeavesTheStraightState(@TempDir Path dir) {
    LedgerPoint b1 = point(0, 1);
    LedgerPoint b2 = point(1, 2);
    LedgerPoint b3 = point(1, 3); // inside epoch 1

    Followed straight = boot(dir.resolve("straight"), null);
    straight.apply(b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    straight.apply(b2);
    straight.apply(b3);

    Followed retried = boot(dir.resolve("retried"), b3);
    retried.apply(b1, RcaRatifyFixtures.committeeAndTwoDRepsTx());
    retried.apply(b2);
    assertThrows(IllegalStateException.class, () -> retried.apply(b3));
    retried.apply(b3);
    assertEquals(1, retried.gov().govState().drepActivity().numDormantEpochs());
    assertEquals(straight.checkpoint(), retried.checkpoint());
  }
}

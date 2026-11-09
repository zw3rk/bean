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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD217: {@link CheckpointVerifyingBlockSink} must forward {@link BlockSink#applyCertifiedBlock}
 * to its delegate. The interface default routes it through the plain 3-argument apply, which would
 * silently downgrade a quorum-certified closure to a local-authority apply at this decorator.
 */
final class Regression_zd217_verifying_sink_forwards_certified_authority {

  /** A sink that records which apply entry point each call arrived through. */
  private static final class Recording implements BlockSink {
    final List<String> calls = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls.add("applyBlock2");
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxBodies) {
      calls.add("applyBlock3");
    }

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      calls.add("applyCertifiedBlock");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static CheckpointVerifyingBlockSink wrap(Recording delegate) {
    // A checkpoint at a point the calls below never reach, so the verify stays PENDING.
    LedgerCheckpoint cp =
        new LedgerCheckpoint(Point.at(1_000_000, new byte[32]), new byte[0], new byte[0]);
    Validated validated = new Validated(cp, new LedgerPoint(1_000_000, new byte[32]));
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new CheckpointVerifyingBlockSink(
        delegate,
        validated,
        new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview")),
        new GovernanceTracker());
  }

  /** (-) A certified apply reaches the delegate as a certified apply. */
  @Test
  void aCertifiedApplyKeepsItsAuthority() {
    Recording delegate = new Recording();
    wrap(delegate).applyCertifiedBlock(new LedgerPoint(5, new byte[32]), new byte[0], List.of());
    assertEquals(List.of("applyCertifiedBlock"), delegate.calls);
  }

  /** (+) A plain 3-argument apply is still forwarded as such. */
  @Test
  void aPlainApplyIsStillForwardedAsPlain() {
    Recording delegate = new Recording();
    wrap(delegate).applyBlock(new LedgerPoint(5, new byte[32]), new byte[0], List.of());
    assertEquals(List.of("applyBlock3"), delegate.calls);
  }
}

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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import org.junit.jupiter.api.Test;

/**
 * HC53 — {@link GovernanceTracker}'s idempotency guard skipped every earlier-slot block silently.
 * Its twins fail loud when the retained history proves the block was never folded ({@code
 * LedgerStateTracker} "σ loss" via {@code LedgerState.journalProvesNovel}; {@code SnapshotUtxoLsm}
 * "UTxO loss"): a fork switch that reaches the tracker without a {@code rollbackTo} would otherwise
 * leave the governance view on the losing branch with no signal.
 */
final class Regression_hc53_governance_tracker_refuses_a_provably_novel_earlier_block {

  private static LedgerPoint point(long slot, int tag) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[1] = (byte) tag;
    return new LedgerPoint(slot, hash);
  }

  private static GovernanceTracker foldedThrough30(int maxHistory) {
    GovernanceTracker t =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, maxHistory);
    t.applyBlock(point(10, 0), conwayBlock());
    t.applyBlock(point(20, 0), conwayBlock());
    t.applyBlock(point(30, 0), conwayBlock());
    return t;
  }

  @Test
  void aNeverFoldedBlockInsideTheHistoryFailsLoud() {
    // (−) before: silently skipped.
    GovernanceTracker t = foldedThrough30(16);
    assertThrows(IllegalStateException.class, () -> t.applyBlock(point(25, 0), conwayBlock()));
    assertThrows(IllegalStateException.class, () -> t.applyBlock(point(20, 1), conwayBlock()));
  }

  @Test
  void reDeliveryAndBlocksBelowTheHistoryStaySkips() {
    // (+) control: the same point again, and an earlier block the history cannot judge.
    GovernanceTracker t = foldedThrough30(16);
    assertDoesNotThrow(() -> t.applyBlock(point(20, 0), conwayBlock()));
    assertDoesNotThrow(() -> t.applyBlock(point(5, 0), conwayBlock()));
    assertDoesNotThrow(() -> t.applyBlock(point(10, 1), conwayBlock()), "at the oldest checkpoint");

    GovernanceTracker shallow = foldedThrough30(2); // retains 20 and 30 only
    assertDoesNotThrow(() -> shallow.applyBlock(point(15, 0), conwayBlock()));
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}

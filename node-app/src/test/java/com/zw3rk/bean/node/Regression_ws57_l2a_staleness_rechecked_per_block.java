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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * WS52 L2 (a) / WS57: the async MONITOR worker checked a chunk's pin staleness ONCE, before the
 * whole chunk was judged — but a chunk can be up to a quarter of the network's k blocks, and
 * judging takes real time on one worker thread, so a flush can move the settled frontier past the
 * pin WHILE the chunk is being judged. From that point on, a lazy reward/cert-history lookup
 * silently falls through to whatever the moved settled store now answers instead of the pinned one
 * — the wrong state, with no exception to catch it by. Re-checking staleness before EVERY block
 * bounds the exposure to at most one block's worth of state movement.
 */
final class Regression_ws57_l2a_staleness_rechecked_per_block {

  @Test
  void aDirectJudgementStopsAtTheBlockWhereThePinGoesStale() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    List<BlockValidator.BranchBlock> branch =
        List.of(
            new BlockValidator.BranchBlock(1, new ConwayBlockBody(List.of())),
            new BlockValidator.BranchBlock(2, new ConwayBlockBody(List.of())),
            new BlockValidator.BranchBlock(3, new ConwayBlockBody(List.of())),
            new BlockValidator.BranchBlock(4, new ConwayBlockBody(List.of())));
    AtomicInteger checks = new AtomicInteger();
    // Fresh for the pre-checks of blocks 1 and 2, stale from block 3's pre-check on.
    BooleanSupplier staleFromTheThirdCheck = () -> checks.getAndIncrement() >= 2;

    BlockValidator.StaleAwareJudgement result =
        validator.judgeBranchFromLiveTip(branch, staleFromTheThirdCheck, null);

    assertEquals(
        2, result.blocksJudged(), "judging must stop the moment the pin reports stale, not after");
    assertTrue(result.judgement().clean(), "the two judged (empty) blocks have no divergence");
  }

  /**
   * End-to-end through the gate's async worker: a pin that goes stale partway through a chunk
   * leaves the REST of the chunk uncounted as {@code MONITOR_JUDGED}, and counts it {@code
   * MONITOR_STALE} instead — not force-judged as though the pin were still fresh for the whole
   * chunk (the pre-fix, once-per-chunk shape).
   */
  @Test
  void theGateCountsOnlyTheBlocksJudgedBeforeThePinWentStale() throws Exception {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    BlockValidator validator = new BlockValidator(live, null, -1);
    validator.setParentUtxoPin(() -> live);
    AtomicInteger checks = new AtomicInteger();
    // Fresh for the first two per-block checks, stale from the third.
    validator.setParentPinClock(parent -> () -> checks.getAndIncrement() >= 2);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    try {
      List<ReorgCoordinator.ForkBlock> branch =
          List.of(
              fork(101, emptyConwayBlock(101)),
              fork(102, emptyConwayBlock(102)),
              fork(103, emptyConwayBlock(103)),
              fork(104, emptyConwayBlock(104)));
      Object capture = gate.captureForMonitor(point(100), true, branch);
      gate.enqueueMonitor(capture);
      assertTrue(gate.awaitMonitor(Duration.ofSeconds(10)));
      assertEquals(
          2, gate.monitorJudged(), "only the first 2 blocks were judged before the pin went stale");
      assertEquals(
          2,
          gate.monitorStale(),
          MultiPeerBranchLedgerGate.MONITOR_STALE + ": the remaining 2 blocks, not force-judged");
      assertEquals(0, gate.divergentBranches());
    } finally {
      gate.close();
    }
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, hash(slot));
  }

  private static ReorgCoordinator.ForkBlock fork(long slot, byte[] raw) {
    byte[] hash = hash(slot);
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(slot, slot, hash, new byte[32], new byte[0], raw),
        new LedgerPoint(slot, hash),
        raw);
  }

  private static byte[] hash(long n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >>> 8);
    return h;
  }

  /** A decodable Conway block with zero transactions. */
  private static byte[] emptyConwayBlock(long slot) {
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(0).toByteArray(), // 0 transaction bodies
            new CborWriter().writeArrayHeader(0).toByteArray(), // 0 witness sets
            new CborWriter().writeMapHeader(0).toByteArray(), // no auxiliary data
            new CborWriter().writeArrayHeader(0).toByteArray()); // no invalid-tx indices
    byte[] header = BlockFixtures.conwayHeader(slot, 0, BlockFixtures.bodyHashOf(segments));
    return BlockFixtures.conwayBlock(header, segments);
  }
}

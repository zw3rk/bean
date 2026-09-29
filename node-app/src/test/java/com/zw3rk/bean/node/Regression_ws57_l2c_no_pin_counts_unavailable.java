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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS52 L2 (c) / WS57: {@code BlockValidator.captureParentFork} silently fell back to the LIVE
 * (moving) view when no UTxO pin was wired — a misconfiguration production never has ("Production
 * always wires the LSM pin today"), but a MONITOR job async-judged against it would be judged
 * against whatever the live view has become by the time the worker gets to it, not the parent it
 * was supposed to be pinned at. A forward-extend MONITOR job with no captured pin must count
 * unavailable instead, never silently validate (or falsely diverge) against that moving target.
 */
final class Regression_ws57_l2c_no_pin_counts_unavailable {

  @Test
  void aForwardExtendJobWithNoUtxoPinCountsUnavailableNotValidated() throws Exception {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    // Deliberately no setParentUtxoPin(...): this validator's live view can move under an async
    // judge exactly like a production validator's would if the LSM pin were ever left unwired.
    BlockValidator validator = new BlockValidator(live, null, -1);
    assertFalse(validator.hasParentUtxoPin());
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    try {
      Object capture =
          gate.captureForMonitor(point(100), true, List.of(fork(101, emptyConwayBlock(101))));
      assertNotNull(capture, "the follow thread must still hand off a job (queued, not dropped)");
      gate.enqueueMonitor(capture);
      assertTrue(gate.awaitMonitor(Duration.ofSeconds(10)));

      assertEquals(
          1,
          gate.unavailableBranches(),
          "no UTxO pin was captured: this must read STATE_UNAVAILABLE, not a judged verdict");
      assertEquals(0, gate.validatedBranches(), "must never silently pass as validated");
      assertEquals(0, gate.divergentBranches(), "must never silently report a (false) divergence");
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
            new CborWriter().writeArrayHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray());
    byte[] header = BlockFixtures.conwayHeader(slot, 0, BlockFixtures.bodyHashOf(segments));
    return BlockFixtures.conwayBlock(header, segments);
  }
}

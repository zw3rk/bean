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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A conceded closure must be a REPAIRABLE fault, not a permanent one. Before 2026-08-26 a body-only
 * fold latched {@code closureGapSuspension()} forever: bean kept following and forging while its σ
 * disagreed with the chain, and nothing in-process ever tried that closure again. It took a human
 * noticing 59 orphaned forges, a day later, to fix it with a from-genesis rebuild.
 */
final class LeiosClosureRepairTest {

  private static byte[] hash(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static LedgerPoint at(long slot, int b) {
    return new LedgerPoint(slot, hash(b));
  }

  /** Captures refold requests. */
  private static final class Refolds implements LeiosClosureRepair.RefoldRequest {
    final List<Long> slots = new ArrayList<>();

    @Override
    public boolean refoldNeeded(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
      slots.add(announceSlot);
      return true;
    }
  }

  @Test
  @DisplayName("(+) a conceded closure is retried, and recovery requests exactly one refold")
  void recoveryRequestsARefold() {
    Refolds refolds = new Refolds();
    AtomicInteger calls = new AtomicInteger();
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            (announceSlot, ebHash) -> calls.incrementAndGet() >= 3, // the 3rd retry finally lands
            refolds);

    repair.conceded(1581003L, hash(0x9d), at(1581015L, 0x31));
    assertEquals(1, repair.pending());

    repair.runOnce();
    assertEquals(1, repair.pending(), "still missing after the first retry");
    assertEquals(List.of(), refolds.slots);

    repair.runOnce();
    repair.runOnce();

    assertEquals(0, repair.pending(), "recovered entries leave the queue");
    assertEquals(1, repair.recovered());
    assertEquals(List.of(1581003L), refolds.slots, "recovery drives the refold");
  }

  @Test
  @DisplayName("(+) one rebuild fixes every taint, so a second recovery must NOT re-request")
  void aSecondRecoveryDoesNotRequestASecondRefold() {
    Refolds refolds = new Refolds();
    LeiosClosureRepair repair = new LeiosClosureRepair((announceSlot, ebHash) -> true, refolds);

    repair.conceded(100L, hash(1), at(111L, 2));
    repair.conceded(200L, hash(3), at(222L, 4));
    repair.runOnce();

    assertEquals(2, repair.recovered());
    assertEquals(
        1,
        refolds.slots.size(),
        "a from-genesis refold repairs the whole ledger — asking twice would rebuild twice");
  }

  @Test
  @DisplayName("(+) the same closure conceded twice (both fold sinks) is ONE queue entry")
  void concessionsAreDeduplicated() {
    LeiosClosureRepair repair =
        new LeiosClosureRepair((announceSlot, ebHash) -> false, new Refolds());

    // The UTxO and σ sinks both concede the SAME certified EB — that is one fault, not two.
    repair.conceded(1581003L, hash(0x9d), at(1581015L, 0x31));
    repair.conceded(1581003L, hash(0x9d), at(1581015L, 0x31));

    assertEquals(1, repair.pending());
  }

  @Test
  @DisplayName("(+) a different EB at the same announce slot is a DIFFERENT fault")
  void sameSlotDifferentEbAreDistinct() {
    LeiosClosureRepair repair =
        new LeiosClosureRepair((announceSlot, ebHash) -> false, new Refolds());

    repair.conceded(1581003L, hash(0x9d), at(1581015L, 0x31));
    repair.conceded(1581003L, hash(0xAB), at(1581015L, 0x31));

    assertEquals(
        2, repair.pending(), "the EB hash is part of the closure identity, not just the slot");
  }

  @Test
  @DisplayName("(-) a throwing fetcher is a miss, never an escape from the repair loop")
  void throwingFetcherIsContained() {
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            (announceSlot, ebHash) -> {
              throw new IllegalStateException("upstream error-kill");
            },
            new Refolds());
    repair.conceded(100L, hash(1), at(111L, 2));

    assertDoesNotThrow(repair::runOnce);
    assertEquals(1, repair.pending(), "still queued — a throw must not lose the fault");
  }

  @Test
  @DisplayName("(-) a throwing refold request must not lose the recovery")
  void throwingRefoldIsContained() {
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            (announceSlot, ebHash) -> true,
            (announceSlot, ebHash, certifyingPoint) -> {
              throw new IllegalStateException("refold wiring bug");
            });
    repair.conceded(100L, hash(1), at(111L, 2));

    assertDoesNotThrow(repair::runOnce);
    assertEquals(0, repair.recovered());
    assertEquals(1, repair.pending());
    org.junit.jupiter.api.Assertions.assertFalse(repair.refoldRequested());
  }

  @Test
  @DisplayName("(+) the status line names the outstanding repairs so it cannot go unnoticed")
  void statusLineReportsTheQueue() {
    LeiosClosureRepair repair =
        new LeiosClosureRepair((announceSlot, ebHash) -> false, new Refolds());
    assertEquals("", repair.statusLine(), "silent when there is nothing to repair");

    repair.conceded(1581003L, hash(0x9d), at(1581015L, 0x31));
    String line = repair.statusLine();
    assertTrue(line.contains("1"), "reports the pending count: " + line);
    assertTrue(line.toLowerCase(java.util.Locale.ROOT).contains("repair"), line);
  }

  @Test
  @DisplayName("(-) an empty queue does no work and asks for no refold")
  void emptyQueueIsANoOp() {
    Refolds refolds = new Refolds();
    AtomicInteger calls = new AtomicInteger();
    LeiosClosureRepair repair =
        new LeiosClosureRepair(
            (announceSlot, ebHash) -> {
              calls.incrementAndGet();
              return true;
            },
            refolds);

    repair.runOnce();

    assertEquals(0, calls.get());
    assertEquals(List.of(), refolds.slots);
  }

  @Test
  @DisplayName("AD41 (-) a rollback past the certifying block discards the fault: no refold")
  void ad41RollbackDiscardsFaultSoNoRefold() {
    Refolds refolds = new Refolds();
    LeiosClosureRepair repair = new LeiosClosureRepair((announceSlot, ebHash) -> true, refolds);
    repair.conceded(1000L, hash(0x01), at(1015L, 0x31));
    repair.conceded(500L, hash(0x02), at(515L, 0x32));
    repair.discardAbove(900L); // rolled back to slot 900: only the slot-1015 fold was unwound
    assertEquals(1, repair.pending());
    repair.runOnce();
    assertEquals(List.of(500L), refolds.slots, "only the surviving fault drives the refold");
  }

  @Test
  @DisplayName("AD41 (+) a rollback at or past the certifying block keeps the fault")
  void ad41RollbackAtCertPointKeepsFault() {
    Refolds refolds = new Refolds();
    LeiosClosureRepair repair = new LeiosClosureRepair((announceSlot, ebHash) -> true, refolds);
    repair.conceded(1000L, hash(0x01), at(1015L, 0x31));
    repair.discardAbove(1015L); // the cert block itself is retained
    assertEquals(1, repair.pending());
    repair.runOnce();
    assertEquals(List.of(1000L), refolds.slots);
  }

  @Test
  @DisplayName("AD41 regression: a rolled-back-then-recovered fault latches no refold marker")
  void ad41RegressionNoRefoldAfterRollback() {
    Refolds refolds = new Refolds();
    LeiosClosureRepair repair = new LeiosClosureRepair((announceSlot, ebHash) -> true, refolds);
    repair.conceded(1000L, hash(0x01), at(1015L, 0x31));
    repair.discardAbove(0L);
    repair.runOnce();
    assertEquals(List.of(), refolds.slots);
    assertEquals(0, repair.pending());
  }
}

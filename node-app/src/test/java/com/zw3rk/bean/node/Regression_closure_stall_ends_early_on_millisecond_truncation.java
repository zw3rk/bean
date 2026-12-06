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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T-STALLFLAKE (2026-09-25): {@code Regression_closure_stall_before_conceding_body_only} twice
 * measured a 2 000 ms stall as 1 999 ms. The cause is in the stall loop, not the test: before each
 * sleep it computed the time left as {@code (deadline - now) / 1_000_000}, which truncates. With
 * less than one millisecond left that is {@code 0}, the loop takes the {@code remaining <= 0}
 * break, and the stall concedes up to 1 ms before its deadline.
 *
 * <p>A fake clock makes the boundary exact: each dial costs 100 µs, so the third sleep is sized 499
 * ms for 499.7 ms left and wakes 0.7 ms early; the next round then sees 0.6 ms left.
 */
final class Regression_closure_stall_ends_early_on_millisecond_truncation {

  private static final long STALL_MILLIS = 2_000;
  private static final long DIAL_NANOS = 100_000;
  private static final long T0 = 1_000_000_000_000L;

  /** A monotonic clock that moves only when the code under test sleeps or dials. */
  private static final class FakeTimer implements EbFoldingBlockSink.StallTimer {
    long now = T0;

    @Override
    public long nanoTime() {
      return now;
    }

    @Override
    public void sleepMillis(long millis) {
      now += millis * 1_000_000L;
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a stall that never recovers concedes only at or after its deadline")
  void theStallNeverConcedesBeforeItsDeadline() {
    FakeTimer timer = new FakeTimer();
    long[] concededAt = {Long.MIN_VALUE};
    EbFoldingBlockSink.ClosureFetcher fetcher =
        new EbFoldingBlockSink.ClosureFetcher() {
          @Override
          public boolean fetch(long announceSlot, byte[] ebHash) {
            return false; // the ordinary rounds cost no fake time: the stall starts at T0
          }

          @Override
          public boolean fetchUnbudgeted(
              long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
            timer.now += DIAL_NANOS;
            return false;
          }

          @Override
          public void concedeBodyOnly(
              long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
            concededAt[0] = timer.now;
          }
        };
    int[] bodyOnly = {0};
    BlockSink rec =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            bodyOnly[0]++;
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.empty(), null, 0, fetcher);
    sink.setClosureDivergence(new LeiosClosureDivergence());
    sink.setStallTimer(timer);
    sink.setClosureStallMillis(STALL_MILLIS);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block()));

    assertEquals(1, bodyOnly[0], "announcer only: the CertRB is held (CN26), not applied");
    long stalledNanos = concededAt[0] - T0;
    assertTrue(
        stalledNanos >= STALL_MILLIS * 1_000_000L,
        "conceded "
            + (STALL_MILLIS * 1_000_000L - stalledNanos)
            + " ns before the stall deadline (stalled "
            + stalledNanos
            + " ns)");
  }
}

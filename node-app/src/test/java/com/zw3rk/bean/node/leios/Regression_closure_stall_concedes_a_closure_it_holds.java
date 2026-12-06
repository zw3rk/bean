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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>The stall could throw away a closure it was already holding.</b>
 *
 * <p>{@code stallForClosure} checks the store at the top of each round and again before sleeping,
 * then re-tests only the DEADLINE. When the deadline expires it logs STALL EXPIRED and returns
 * {@code null} unconditionally — so a closure deposited during the final sleep is conceded rather
 * than folded. {@code awaitClosure} does re-check before reporting a miss; the stall did not.
 *
 * <p>The window is the last sleep, and the backoff introduced with the unbudgeted stall dial
 * widened it eightfold (a fixed 1 s became up to 8 s). Conceding a HELD closure is strictly the
 * worst outcome available: it is the permanent ledger divergence of 2026-08-25, taken while the
 * data needed to avoid it sat in the store.
 */
final class Regression_closure_stall_concedes_a_closure_it_holds {

  private static final class Recording implements BlockSink {
    int bodyOnly;
    int folded;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      folded++;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ANNOUNCED_EB = filled(32, 0x0E);

  /**
   * 1500 ms of stall polls at 500 ms then 1000 ms, so the last in-loop store check is at ~500 ms
   * and the loop exits at ~1500 ms. A closure appearing at 1100 ms therefore lands squarely in the
   * final sleep — after the last check the stall makes, before it gives up.
   */
  private static final long STALL_MILLIS = 1_500;

  private static final long CLOSURE_ARRIVES_AFTER_MILLIS = 1_100;

  @Test
  @Timeout(60)
  @DisplayName("(-) a closure deposited during the final stall sleep must NOT be conceded")
  void aClosureHeldAtExpiryIsFoldedNotConceded() {
    Recording sink = new Recording();
    long t0 = System.nanoTime();
    EbFoldingBlockSink fold =
        new EbFoldingBlockSink(
            sink,
            (slot, eb) ->
                (System.nanoTime() - t0) / 1_000_000L >= CLOSURE_ARRIVES_AFTER_MILLIS
                    ? Optional.of(List.of(new byte[] {5, 5}))
                    : Optional.empty(),
            null,
            0,
            (announceSlot, ebHash) -> false); // every dial misses; only the deposit can save it
    fold.setClosureStallMillis(STALL_MILLIS);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ANNOUNCED_EB, 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());

    fold.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    fold.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block());

    assertEquals(
        1,
        sink.folded,
        "the stall conceded body-only while the closure was already in the store — the one"
            + " outcome that diverges the ledger for no reason at all");
    assertEquals(1, sink.bodyOnly, "only the announcing RB applies body-only");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) a genuinely absent closure still concedes — the stall must never wedge")
  void anAbsentClosureStillConcedesBodyOnly() {
    Recording sink = new Recording();
    EbFoldingBlockSink fold =
        new EbFoldingBlockSink(
            sink, (slot, eb) -> Optional.empty(), null, 0, (announceSlot, ebHash) -> false);
    fold.setClosureStallMillis(600);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ANNOUNCED_EB, 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());

    fold.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    org.junit.jupiter.api.Assertions.assertThrows(
        LeiosClosureNotHeldException.class,
        () -> fold.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block()));

    assertEquals(0, sink.folded, "nothing to fold");
    assertEquals(1, sink.bodyOnly, "announcer only: the CertRB is held (CN26), the stall bounded");
  }
}

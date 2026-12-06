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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Conceding a closure after ~30 s is what made 2026-08-25 unrecoverable. The closure for EB {@code
 * 9db9c96f625f} was NOT gone — the same upstream served it during the from-genesis rebuild — it
 * simply did not arrive inside the fetch budget. Applying BODY-ONLY at that point diverged the
 * ledger permanently: 59 consecutive orphaned forges and a terminal vote/certify suspension.
 *
 * <p>So before conceding, the fold now STALLS: it keeps sweeping every closure source for a bounded
 * window. Stalling the fold costs following latency, which is recoverable; folding body-only costs
 * ledger correctness, which is not.
 */
final class Regression_closure_stall_before_conceding_body_only {

  private static final class Recording implements BlockSink {
    int bodyOnly;
    int withClosure;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxs) {
      withClosure++;
      ebSeen = ebTxs;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /**
   * The announcing RB always applies body-only (it carries no closure of its own), so a conceded
   * CertRB is the SECOND body-only apply, not the first.
   */
  private static final int ANNOUNCER_BODY_ONLY = 1;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static LedgerPoint at(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  /**
   * CN26 (OWNER 2026-12-06): drive an announcer then a CertRB whose closure stays unobtainable. The
   * CertRB is HELD (refused, not applied body-only), whatever the stall.
   */
  private static void driveAnnounceThenHold(EbFoldingBlockSink sink, byte[] announcedEb) {
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
        () -> driveAnnounceThenCertify(sink, announcedEb));
  }

  /** Drive an announcer then its CertRB through {@code sink}. */
  private static void driveAnnounceThenCertify(EbFoldingBlockSink sink, byte[] announcedEb) {
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) stall disabled (the default): a miss holds the CertRB (CN26), nothing applied")
  void withoutAStallAMissStillConcedesImmediately() {
    Recording rec = new Recording();
    AtomicInteger fetches = new AtomicInteger();
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.empty(),
            null,
            0,
            (announceSlot, ebHash) -> {
              fetches.incrementAndGet();
              return false;
            });
    sink.setClosureDivergence(divergence);

    long start = System.nanoTime();
    driveAnnounceThenHold(sink, filled(32, 0x0E));
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

    assertEquals(ANNOUNCER_BODY_ONLY, rec.bodyOnly, "held, nothing applied for the CertRB");
    assertEquals(
        EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        fetches.get(),
        "no extra dials when the stall is off");
    assertEquals(1, divergence.count(LeiosClosureDivergence.Kind.UNOBTAINABLE));
    assertTrue(elapsedMillis < 5_000, "the default path must not have started stalling");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) THE FIX: a closure that lands during the stall folds cleanly, no divergence")
  void aClosureArrivingDuringTheStallIsFoldedNotConceded() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {9});
    AtomicReference<List<byte[]>> held = new AtomicReference<>(null);
    AtomicInteger fetches = new AtomicInteger();
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();

    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.ofNullable(held.get()),
            null,
            0,
            (announceSlot, ebHash) -> {
              // Misses the whole ordinary budget, then a later source finally answers — exactly
              // the 2026-08-25 shape, where the data existed but not inside the fetch window.
              if (fetches.incrementAndGet() <= EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS + 1) {
                return false;
              }
              held.set(closure);
              return true;
            });
    sink.setClosureDivergence(divergence);
    sink.setClosureStallMillis(30_000);

    driveAnnounceThenCertify(sink, filled(32, 0x0E));

    assertEquals(1, rec.withClosure, "the recovered closure folded at the cert block");
    assertEquals(
        ANNOUNCER_BODY_ONLY, rec.bodyOnly, "only the announcer — the CertRB was NEVER tainted");
    assertSame(closure, rec.ebSeen);
    assertEquals(
        0,
        divergence.count(LeiosClosureDivergence.Kind.UNOBTAINABLE),
        "a stall that recovers must record no fault at all");
    assertTrue(
        fetches.get() > EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        "the stall must keep DIALING, not merely poll the store");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) the stall is bounded — a closure that never arrives still holds the CertRB")
  void aStallThatNeverRecoversStillConcedesAndDoesNotWedge() {
    Recording rec = new Recording();
    AtomicInteger fetches = new AtomicInteger();
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.empty(),
            null,
            0,
            (announceSlot, ebHash) -> {
              fetches.incrementAndGet();
              return false;
            });
    sink.setClosureDivergence(divergence);
    sink.setClosureStallMillis(2_000);

    long start = System.nanoTime();
    driveAnnounceThenHold(sink, filled(32, 0x0E));
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

    assertEquals(
        ANNOUNCER_BODY_ONLY,
        rec.bodyOnly,
        "still held after the bounded stall: nothing applied for the CertRB (CN26)");
    assertEquals(1, divergence.count(LeiosClosureDivergence.Kind.UNOBTAINABLE));
    assertTrue(
        elapsedMillis >= 2_000, "it actually stalled for the window (was " + elapsedMillis + "ms)");
    assertTrue(elapsedMillis < 30_000, "and it did not overrun it");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) every conceded closure is handed to the repair queue for a later refold")
  void aConcededClosureIsQueuedForRepair() {
    Recording rec = new Recording();
    List<long[]> queued = new ArrayList<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> Optional.empty(), null, 0, (announceSlot, ebHash) -> false);
    sink.setClosureDivergence(new LeiosClosureDivergence());
    sink.setClosureRepairQueue(
        (announceSlot, ebHash, certifyingPoint) -> queued.add(new long[] {announceSlot}));

    driveAnnounceThenHold(sink, filled(32, 0x0E));

    assertEquals(ANNOUNCER_BODY_ONLY, rec.bodyOnly);
    assertEquals(1, queued.size(), "the taint must be recoverable later, not silently permanent");
    assertEquals(100L, queued.get(0)[0], "queued at the parent's announce slot");
  }
}

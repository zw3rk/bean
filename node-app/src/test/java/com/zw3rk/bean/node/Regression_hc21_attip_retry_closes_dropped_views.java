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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.Tip;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 leiosleak: {@link TrackerLiveLedger#atTip()} retried a capture whose point the chain had
 * outrun (header absent, applied point moved on) by silently dropping the view and looping — the
 * dropped view's {@code UTxO pin} stayed open in the {@code UtxoPinRegistry} forever, and every
 * later overlay-checkpoint fold logged into it. On darwin-2 one racing call left 56 such pins at
 * one slot; their undo logs grew ~6k entries/s until the heap OOMed.
 *
 * <p>The retry must close the stale view before looping: the pin is nobody's answer anymore, so
 * closing changes no read — it only returns the log.
 */
final class Regression_hc21_attip_retry_closes_dropped_views {

  @TempDir Path dir;

  /**
   * A racing tip: the first {@code tip()} read names {@code stale} (applied has since moved on
   * and the header never arrived), every later read names the live tip.
   */
  private static TrackerLiveLedger racingLedger(
      TrackerLiveLedgerFixtures.Stack stack, Tip stale, AtomicReference<Tip> live) {
    Deque<Tip> tips = new ArrayDeque<>(List.of(stale));
    return new TrackerLiveLedger(
        stack.tracker(),
        stack.governance(),
        stack.monitor(),
        stack.sink(),
        stack.ordering(),
        () -> {
          Tip next = tips.pollFirst();
          return next != null ? next : live.get();
        });
  }

  /** Apply the body of kit slot {@code s} without feeding its header (a stalled header lag). */
  private static void applyBodyOnly(TrackerLiveLedgerFixtures.Stack stack, long s) {
    stack.ordering().applyDecoded(
        PreDecodedBlock.reDecode(
            TrackerLiveLedgerFixtures.pointAt(s),
            TrackerLiveLedgerFixtures.rawBlock(s),
            List.of()));
  }

  /** Apply kit slot {@code s} through the normal header-then-body path. */
  private static void applyWithHeader(TrackerLiveLedgerFixtures.Stack stack, long s) {
    stack.ordering().applyDecoded(TrackerLiveLedgerFixtures.blockAt(stack, s));
  }

  @Test
  void atTipRetryClosesTheDroppedView() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 100)) {
      applyWithHeader(stack, 1);
      applyBodyOnly(stack, 2);
      applyWithHeader(stack, 3);
      Tip live = stack.publisher().tip();
      AtomicReference<Tip> liveRef = new AtomicReference<>(live);
      TrackerLiveLedger ledger = racingLedger(stack, staleAt(stack, 2), liveRef);

      // Validity gate: the stale point is capturable (retained journal + handle), so the
      // racing atTip really captures-then-drops it instead of failing before the pin.
      try (LedgerView probe =
          ledger.viewAt(TrackerLiveLedgerFixtures.pointAt(2)).orElseThrow()) {
        assertEquals(TrackerLiveLedgerFixtures.pointAt(2), probe.point());
      }
      assertEquals(0, stack.sink().pinCount());
      try (LedgerView view = ledger.atTip()) {
        assertEquals(live.point(), view.point(), "the retry converges on the live tip");
      }
      assertEquals(
          0,
          stack.sink().pinCount(),
          "the stale capture's pin is closed before the retry (leiosleak: 56 immortal pins)");
    }
  }

  private static Tip staleAt(TrackerLiveLedgerFixtures.Stack stack, long kitSlot) {
    // A tip record naming an older retained point: the race's stale read.
    Tip live = stack.publisher().tip();
    return new Tip(
        TrackerLiveLedgerFixtures.pointAt(kitSlot),
        live.blockNo(),
        live.epoch(),
        live.protocolMajor(),
        live.header(),
        live.accountsVersion(),
        live.treasury(),
        live.sigmaReady(),
        live.epochNonces());
  }

  @Test
  void repeatedRacingAtTipLeavesNoOpenPins() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 100)) {
      applyWithHeader(stack, 1);
      AtomicReference<Tip> liveRef = new AtomicReference<>(stack.publisher().tip());
      TrackerLiveLedger ledger =
          new TrackerLiveLedger(
              stack.tracker(),
              stack.governance(),
              stack.monitor(),
              stack.sink(),
              stack.ordering(),
              liveRef::get);
      for (long s = 2; s < 22; s += 2) {
        applyBodyOnly(stack, s);
        Tip stale = staleAt(stack, s);
        applyWithHeader(stack, s + 1);
        liveRef.set(stack.publisher().tip());
        // One racing read per pair: the first tip() read is stale, the rest are live.
        Deque<Tip> tips = new ArrayDeque<>(List.of(stale));
        TrackerLiveLedger racing =
            new TrackerLiveLedger(
                stack.tracker(),
                stack.governance(),
                stack.monitor(),
                stack.sink(),
                stack.ordering(),
                () -> {
                  Tip next = tips.pollFirst();
                  return next != null ? next : liveRef.get();
                });
        try (LedgerView view = racing.atTip()) {
          assertEquals(liveRef.get().point(), view.point());
        }
      }
      assertEquals(
          0,
          stack.sink().pinCount(),
          "pin count stays bounded under repeated catch-up races (leiosleak growth pattern)");
      assertEquals(
          0L,
          stack.sink().pinLogEntries(),
          "no undo-log entries accumulate from dropped retries");
      assertEquals(ledger.tip().point(), liveRef.get().point());
    }
  }

  @Test
  void openViewHoldsItsPinUntilCloseAndReadsFailClosedAfterwards() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 100)) {
      applyWithHeader(stack, 1);
      TrackerLiveLedger ledger = stack.ledger();
      LedgerView view = ledger.atTip();
      try {
        assertEquals(
            1, stack.sink().pinCount(), "an open view holds exactly one UTxO pin by design");
      } finally {
        view.close();
      }
      assertEquals(0, stack.sink().pinCount(), "close() releases the pin (the fix relies on it)");
      assertThrows(
          IllegalStateException.class,
          view::epoch,
          "reads after close fail closed, like reads on a closed pin");
    }
  }
}

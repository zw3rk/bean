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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.Acquisition;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * HC21 shadow, while {@link LocalStateQueryDispatcher#PAST_POINTS_PROPERTY} is off and a resolver
 * is bound: every acquire is also resolved by the {@link PastPointResolver}, and every query of a
 * session acquired at the tip is also answered by the pinned session at that point. The client
 * always gets the live answer. A query is compared only when the ledger tip is the pinned point
 * before and after the live answer (else the live state moved and the answers may differ by
 * right). The counters are the evidence the flag flips on: {@link #disagreed} must stay zero on
 * real traffic ("count first, then flip").
 */
final class PastPointShadow {

  private static final System.Logger LOG = System.getLogger(PastPointShadow.class.getName());

  /** A live answer larger than this is not recomputed from the pin (whole-UTxO class). */
  static final int MAX_COMPARED_BYTES = 4 << 20;

  static final AtomicLong compared = new AtomicLong();
  static final AtomicLong agreed = new AtomicLong();
  static final AtomicLong disagreed = new AtomicLong();
  static final AtomicLong skippedMoved = new AtomicLong();
  static final AtomicLong skippedLarge = new AtomicLong();
  static final AtomicLong outcomeDiffers = new AtomicLong();
  static final AtomicLong captureFailed = new AtomicLong();

  private static final int LOGGED_DISAGREEMENTS = 20;

  private PastPointShadow() {}

  /** The counters, for a status line or metrics. */
  static String summary() {
    return "lsq past-point shadow: compared "
        + compared.get()
        + ", agreed "
        + agreed.get()
        + ", disagreed "
        + disagreed.get()
        + ", skipped (tip moved) "
        + skippedMoved.get()
        + ", skipped (large) "
        + skippedLarge.get()
        + ", acquire outcome differs "
        + outcomeDiffers.get()
        + ", capture failed "
        + captureFailed.get();
  }

  static Acquisition observe(
      LocalStateQueryDispatcher dispatcher,
      PastPointResolver resolver,
      byte[] pointCbor,
      boolean immutableTip,
      Acquisition live) {
    PastPointResolver.Result shadow;
    try {
      shadow = resolver.acquire(pointCbor, immutableTip);
    } catch (RuntimeException e) {
      if (captureFailed.getAndIncrement() < LOGGED_DISAGREEMENTS) {
        LOG.log(System.Logger.Level.WARNING, "lsq past-point shadow: capture failed: " + e);
      }
      return live;
    }
    if (shadow.outcome() != live.outcome()) {
      // Expected while off for past points and ImmutableTip (the live path refuses them).
      outcomeDiffers.incrementAndGet();
      if (shadow.capture() != null) {
        shadow.capture().release().run();
      }
      return live;
    }
    if (live.outcome() != AcquireOutcome.ACQUIRED) {
      return live;
    }
    PastPointResolver.Capture capture = shadow.capture();
    Tip pinnedTip = capture.tip();
    LedgerPoint pinnedPoint =
        new LedgerPoint(pinnedTip.point().slotNo(), pinnedTip.point().hash());
    boolean sameTip = dispatcher.liveTip().map(pinnedTip::equals).orElse(false);
    LocalStateQueryHandler pinned = dispatcher.sessionAt(capture);
    LocalStateQueryHandler liveSession = live.session();
    LocalStateQueryHandler compare =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            return answer(queryCbor, () -> true);
          }

          @Override
          public byte[] answer(byte[] queryCbor, BooleanSupplier open) {
            Optional<LedgerPoint> before = resolver.tipPoint();
            byte[] answer = liveSession.answer(queryCbor, open);
            Optional<LedgerPoint> after = resolver.tipPoint();
            if (!sameTip
                || !before.equals(Optional.of(pinnedPoint))
                || !after.equals(Optional.of(pinnedPoint))) {
              skippedMoved.incrementAndGet();
              return answer;
            }
            if (answer != null && answer.length > MAX_COMPARED_BYTES) {
              skippedLarge.incrementAndGet();
              return answer;
            }
            compared.incrementAndGet();
            byte[] fromPin;
            try {
              fromPin = pinned.answer(queryCbor, open);
            } catch (RuntimeException e) {
              disagree(queryCbor, "the pinned session threw " + e);
              return answer;
            }
            if (Arrays.equals(answer, fromPin)) {
              agreed.incrementAndGet();
            } else {
              disagree(
                  queryCbor,
                  "live "
                      + (answer == null ? "null" : answer.length + " B")
                      + " vs pinned "
                      + (fromPin == null ? "null" : fromPin.length + " B"));
            }
            return answer;
          }
        };
    Runnable release =
        () -> {
          try {
            live.release().run();
          } finally {
            capture.release().run();
          }
        };
    return new Acquisition(AcquireOutcome.ACQUIRED, compare, release);
  }

  private static void disagree(byte[] queryCbor, String how) {
    if (disagreed.getAndIncrement() < LOGGED_DISAGREEMENTS) {
      String q = HexFormat.of().formatHex(queryCbor);
      LOG.log(
          System.Logger.Level.WARNING,
          "lsq past-point shadow: DISAGREEMENT on query "
              + (q.length() > 96 ? q.substring(0, 96) + "…" : q)
              + ": "
              + how);
    }
  }
}

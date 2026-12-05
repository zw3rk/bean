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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * HC21 shadow, opt-in ({@link LocalStateQueryDispatcher#SHADOW_PROPERTY}; the node binds a
 * resolver only when past points are served or shadowed), while {@link
 * LocalStateQueryDispatcher#PAST_POINTS_PROPERTY} is off. A tip acquire the live path grants is
 * also resolved by the {@link PastPointResolver}, and each query of that session is also answered
 * by the pinned session. The client always gets the live answer. A query is compared only while
 * the ledger tip is the pinned point before and after the live answer (else the live state moved
 * and the answers may differ by right). The counters are the evidence the flag flips on: {@link
 * #disagreed} must stay zero on real traffic ("count first, then flip"); they are exported with
 * {@link PastPointMetrics}.
 *
 * <p><b>Bounded.</b> An acquire the live path refuses (a past point, {@code ImmutableTip} once a
 * block is adopted) is counted and never captured. A capture is released as soon as it can no
 * longer compare: at acquire when the tip already moved, else at the first query after the tip
 * moved, and — for a session that stops querying — by a sweep every {@link #SWEEP_SECONDS} s; the
 * session then passes the live answers through. So a long-held session holds no pin for more than
 * a few seconds after the tip moves, and {@link #capturesHeld} counts the sessions still
 * comparing. The per-query tip check is lock-free. While the tip has not moved each compared
 * answer is computed twice (the shadow's cost, bounded by the tip's lifetime).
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
  static final AtomicLong skippedReleased = new AtomicLong();

  /** R3-2: queries not compared because the pinned UTxO scan gave up under settles. */
  static final AtomicLong skippedContended = new AtomicLong();

  static final AtomicLong captured = new AtomicLong();
  static final AtomicLong liveRefused = new AtomicLong();
  static final AtomicLong outcomeDiffers = new AtomicLong();
  static final AtomicLong lostWindow = new AtomicLong();
  static final AtomicLong captureFailed = new AtomicLong();
  static final AtomicLong releasedEarly = new AtomicLong();
  static final AtomicLong releasedBySweep = new AtomicLong();
  static final AtomicLong capturesHeld = new AtomicLong();

  /** How often the sweep releases the captures of sessions whose tip moved. */
  static final int SWEEP_SECONDS = 5;

  /** The captures still comparing, for the sweep. */
  private static final java.util.Set<Shadowed> HELD = ConcurrentHashMap.newKeySet();

  private static final AtomicBoolean SWEEPER_STARTED = new AtomicBoolean();

  /**
   * One captured session: its pins, the point they hold, and the lock that keeps a sweep from
   * releasing them under an in-flight comparison.
   */
  private static final class Shadowed {
    final PastPointResolver.Capture capture;
    final PastPointResolver resolver;
    final LedgerPoint pinnedPoint;
    final ReentrantLock lock = new ReentrantLock();
    final AtomicBoolean held = new AtomicBoolean(true);

    Shadowed(PastPointResolver.Capture capture, PastPointResolver resolver, LedgerPoint point) {
      this.capture = capture;
      this.resolver = resolver;
      this.pinnedPoint = point;
    }

    /** Release the pins once (idempotent). */
    void release() {
      if (held.compareAndSet(true, false)) {
        HELD.remove(this);
        capturesHeld.decrementAndGet();
        capture.release().run();
      }
    }

    boolean tipMoved() {
      return !resolver.tipPointLockFree().equals(Optional.of(pinnedPoint));
    }
  }

  /**
   * Release every capture whose tip moved and that is not comparing right now; returns how many.
   * Run by the sweeper; package-visible so tests need not wait for it.
   */
  static int sweepNow() {
    int released = 0;
    for (Shadowed s : HELD) {
      if (s.lock.tryLock()) {
        try {
          if (s.held.get() && s.tipMoved()) {
            s.release();
            releasedBySweep.incrementAndGet();
            released++;
          }
        } finally {
          s.lock.unlock();
        }
      }
    }
    return released;
  }

  private static void startSweeper() {
    if (SWEEPER_STARTED.compareAndSet(false, true)) {
      Thread.ofVirtual()
          .name("lsq-shadow-sweep")
          // WS78: node-wide; it catches runtime failures itself, so only an Error reaches this.
          .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
          .start(
              () -> {
                while (true) {
                  try {
                    Thread.sleep(SWEEP_SECONDS * 1000L);
                    sweepNow();
                  } catch (InterruptedException e) {
                    return;
                  } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "lsq past-point shadow: sweep: " + e);
                  }
                }
              });
    }
  }

  private static final int LOGGED_DISAGREEMENTS = 20;

  private PastPointShadow() {}

  /** The counters, for a status line. */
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
        + ", skipped (released) "
        + skippedReleased.get()
        + ", captured "
        + captured.get()
        + ", live refused "
        + liveRefused.get()
        + ", acquire outcome differs "
        + outcomeDiffers.get()
        + ", lost window "
        + lostWindow.get()
        + ", capture failed "
        + captureFailed.get()
        + ", released early "
        + releasedEarly.get()
        + ", released by sweep "
        + releasedBySweep.get()
        + ", captures held "
        + capturesHeld.get();
  }

  static Acquisition observe(
      LocalStateQueryDispatcher dispatcher,
      PastPointResolver resolver,
      byte[] pointCbor,
      boolean immutableTip,
      Acquisition live) {
    if (live.outcome() != AcquireOutcome.ACQUIRED) {
      // The live path refused (a past point, ImmutableTip after the first block): nothing to
      // compare against, so nothing is resolved, locked or pinned.
      liveRefused.incrementAndGet();
      return live;
    }
    PastPointResolver.Result shadow;
    try {
      shadow = resolver.acquire(pointCbor, immutableTip);
    } catch (RuntimeException e) {
      if (captureFailed.getAndIncrement() < LOGGED_DISAGREEMENTS) {
        LOG.log(System.Logger.Level.WARNING, "lsq past-point shadow: capture failed: " + e);
      }
      return live;
    }
    if (shadow.fallback() != null) {
      lostWindow.incrementAndGet(); // F4: the resolver would answer through the tip-only path too
      return live;
    }
    if (shadow.outcome() != AcquireOutcome.ACQUIRED) {
      outcomeDiffers.incrementAndGet(); // the live path granted a tip the resolver refused
      return live;
    }
    PastPointResolver.Capture capture = shadow.capture();
    captured.incrementAndGet();
    capturesHeld.incrementAndGet();
    Tip pinnedTip = capture.tip();
    LedgerPoint pinnedPoint =
        new LedgerPoint(pinnedTip.point().slotNo(), pinnedTip.point().hash());
    Shadowed shadowed = new Shadowed(capture, resolver, pinnedPoint);
    HELD.add(shadowed);
    startSweeper();
    Runnable releaseCapture = shadowed::release;
    if (!dispatcher.liveTip().map(pinnedTip::equals).orElse(false)) {
      releasedEarly.incrementAndGet(); // the tip moved between the live acquire and the capture
      releaseCapture.run();
      return live;
    }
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
            shadowed.lock.lock(); // a sweep never releases the pins under this comparison
            try {
              return compareLocked(queryCbor, open);
            } finally {
              shadowed.lock.unlock();
            }
          }

          private byte[] compareLocked(byte[] queryCbor, BooleanSupplier open) {
            if (!shadowed.held.get()) {
              skippedReleased.incrementAndGet();
              return liveSession.answer(queryCbor, open);
            }
            // Both tips, before and after the live answer: the chain store takes a block first,
            // then the UTxO applies it, and the ledger commits it last — so while the ledger tip
            // still names the pinned point the live UTxO can be a block ahead (re-check R2). The
            // chain store never trails the sinks, so its tip at the pinned point rules that out.
            Optional<LedgerPoint> before = resolver.tipPointLockFree();
            Optional<Tip> chainBefore = dispatcher.liveTip();
            byte[] answer = liveSession.answer(queryCbor, open);
            Optional<Tip> chainAfter = dispatcher.liveTip();
            Optional<LedgerPoint> after = resolver.tipPointLockFree();
            if (!before.equals(Optional.of(pinnedPoint))
                || !after.equals(Optional.of(pinnedPoint))
                || !chainBefore.equals(Optional.of(pinnedTip))
                || !chainAfter.equals(Optional.of(pinnedTip))) {
              // The tip moved: this session can never compare again, so its pins go now.
              skippedMoved.incrementAndGet();
              releasedEarly.incrementAndGet();
              releaseCapture.run();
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
            } catch (com.zw3rk.bean.consensus.utxo.UtxoPinScanContendedException e) {
              // R3-2: the pinned scan gave up under settles; nothing was compared.
              compared.decrementAndGet();
              skippedContended.incrementAndGet();
              return answer;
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
            releaseCapture.run();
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

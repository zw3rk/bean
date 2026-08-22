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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The <b>park → monitor auto-fallback</b> that makes the M9.2 Leios EB Gate-B ENFORCE flip
 * unconditionally safe (the single condition of {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §park-fallback). It converts a
 * <em>persistently</em>-parking certified RB from a permanent wedge into a bounded park that
 * converges (folds the certified closure + a loud banner) once the same CertRB has blocked forward
 * progress beyond a window.
 *
 * <h2>Why it exists</h2>
 *
 * In ENFORCE mode {@link LeiosEbValidatingGate} returns {@link EbFoldingBlockSink.Verdict#park park}
 * for a certified EB whose closure fails phase-1, and {@link EbFoldingBlockSink} throws {@link
 * LeiosCertRbParkedException}. That exception has <b>no catcher</b> other than the follow loop's
 * generic reconnect: it rolls back the chain store + ledger, reconnects, re-anchors via {@code
 * findIntersect}, and <b>re-fetches the SAME CertRB → parks again → forever</b> ({@code
 * NodeFollower.follow}'s {@code catch (RuntimeException) → reconnect} path). Post-#131/Option-E this
 * only fires on a <em>genuinely-invalid</em> certified EB, but on magic-164's {@code trustNoVerify}
 * net that is a non-zero tail with a severe, no-auto-recovery consequence on a live producer. The
 * park preserves the enforce benefit (refuse to fold divergent state, give the network/operator time
 * to resolve) only for a bounded first window; past it, staying live matters more than refusing the
 * one divergent EB, so we fold the CERTIFIED closure (exactly what MONITOR does) and continue.
 * Degrading to a body-only fold instead would have ended ENFORCE in the same silent content rewrite
 * MONITOR used to perform, two minutes later — a fallback has to converge, not diverge quietly.
 *
 * <h2>Threshold — wall-clock elapsed since first park</h2>
 *
 * The fallback fires once the same CertRB has been in park for at least {@link #windowMillis()}
 * <b>wall-clock</b> since it <em>first</em> parked. Wall-clock is preferred over a raw retry count
 * because the park → reconnect → re-fetch loop can spin many attempts in seconds (a fast relay), so
 * a count-based budget could burn in seconds and fall back on a merely-transient divergence; and
 * over a network-tip signal because it needs no peer-tip plumbing into the sink while still meaning
 * exactly "this CertRB has <em>persistently</em> blocked the follow for T" — the reconnect loop must
 * have been re-presenting it for the whole window. A transient divergence (a fork the peer rolls
 * back) stops being re-presented before the window elapses, so it never falls back. Configurable via
 * {@code -Dcardano.bean.leios.eb.park.fallback.millis}.
 *
 * <h2>The correctness crux — this state MUST survive reconnects</h2>
 *
 * The whole point is defeated if the first-park timestamp resets on every reconnect: the follow loop
 * re-presents the CertRB <em>across</em> a reconnect ({@code NodeFollower.follow} rebuilds the {@code
 * Mux} inside its {@code while (running)} loop but reuses the same {@link BlockSink}), so a counter
 * kept in a per-connection object would reset each cycle and the window would never be reached — a
 * permanent wedge with a false sense of safety. This tracker is therefore a <b>single long-lived
 * instance</b>, created once in {@code FullNodeMain} and injected into <em>both</em> {@link
 * EbFoldingBlockSink}s (UTxO + σ), so its per-CertRB state outlives every follow session. The
 * decision is <b>latched</b> per CertRB: once a point crosses the window it stays in fallback, so
 * the sibling σ sink (which runs after the UTxO sink for the same block) and any later re-present
 * route identically.
 *
 * <h2>Bounded</h2>
 *
 * Keyed by CertRB header hash; the map is capped at {@link #maxTracked} entries and evicts the
 * oldest (by first-park time) on overflow, so a long-running node cannot accumulate unbounded park
 * records (in practice the map holds at most a handful — only genuinely-invalid CertRBs ever park).
 *
 * <h2>Threading</h2>
 *
 * The follow loop is the single writer through the composite sink, so the two gate consultations per
 * certified EB are serialized on that thread. {@link #onPark} is nonetheless implemented with an
 * atomic {@link ConcurrentHashMap#compute} for defensive publication (the tracker is shared between
 * two sinks and referenced across reconnects).
 */
public final class LeiosParkFallbackTracker {

  /**
   * Default first-park window before a persistently-parking CertRB degrades to MONITOR. Two minutes
   * preserves the enforce benefit across a transient fork/rollback (which resolves in
   * seconds-to-a-minute and clears the park before this elapses) while bounding the wedge damage on
   * a live producer to a short window rather than forever.
   */
  // CLAUDE: tune — balance "give the network/operator time to resolve a transient divergence"
  // against "bound how long a genuinely-invalid CertRB can hold the follow behind before we
  // converge on the certificate". Longer = stricter enforce (more parking); shorter = faster
  // liveness.
  public static final long DEFAULT_FALLBACK_WINDOW_MILLIS = 120_000L;

  /** Overrides {@link #DEFAULT_FALLBACK_WINDOW_MILLIS} per-process. */
  public static final String FALLBACK_WINDOW_PROPERTY = "cardano.bean.leios.eb.park.fallback.millis";

  /** Cap on distinct parked CertRBs tracked at once (evict-oldest on overflow). */
  private static final int DEFAULT_MAX_TRACKED = 1_024;

  private final long windowMillis;
  private final int maxTracked;
  private final LongSupplier nowNanos;

  /** CertRB header hash (hex) → its live park record. */
  private final Map<String, ParkRecord> records = new ConcurrentHashMap<>();

  /** The mutable per-CertRB park state (guarded by the map's per-key {@code compute}). */
  private static final class ParkRecord {
    final long firstParkNanos;
    int attempts;
    boolean fellBack;

    ParkRecord(long firstParkNanos) {
      this.firstParkNanos = firstParkNanos;
      this.attempts = 1;
    }
  }

  /**
   * The verdict for one park consultation.
   *
   * @param fallback {@code true} ⇒ converge (fold the certified closure + continue); {@code false} ⇒
   *     stay parked (throw {@link LeiosCertRbParkedException} — the enforce benefit within the
   *     window)
   * @param firstTransition {@code true} only on the single consultation that crossed the window (so
   *     the loud fallback banner is emitted exactly once per CertRB, not on every later re-present)
   * @param elapsedMillis wall-clock ms since this CertRB first parked
   * @param attempts how many times this CertRB has parked (this consultation included)
   */
  public record Decision(
      boolean fallback, boolean firstTransition, long elapsedMillis, int attempts) {}

  /** Production tracker: the configured window, default max, and a real wall clock. */
  public LeiosParkFallbackTracker() {
    this(fallbackWindowMillisFromProperty(), DEFAULT_MAX_TRACKED, System::nanoTime);
  }

  /**
   * Full form for tests / explicit wiring.
   *
   * @param windowMillis first-park window before a CertRB degrades to MONITOR (0 ⇒ fall back on the
   *     first park; effectively MONITOR)
   * @param maxTracked cap on distinct parked CertRBs before evict-oldest
   * @param nowNanos monotonic clock in nanoseconds (inject a fake clock to test the window
   *     deterministically without sleeping)
   */
  public LeiosParkFallbackTracker(long windowMillis, int maxTracked, LongSupplier nowNanos) {
    this.windowMillis = Math.max(0, windowMillis);
    this.maxTracked = Math.max(1, maxTracked);
    this.nowNanos = nowNanos;
  }

  /** The first-park window (ms) after which a persistently-parking CertRB degrades to MONITOR. */
  public long windowMillis() {
    return windowMillis;
  }

  /**
   * Record a park of {@code certPoint}'s certified EB and decide whether to keep parking (within the
   * window) or degrade to MONITOR (past it). Latches to fallback once the window is crossed, so the
   * sibling σ sink and any later re-present of the same CertRB route identically.
   *
   * @param certPoint the parking CertRB's point (its header hash keys the per-CertRB state)
   * @param ebHash the certified EB's hash (for the banner; not part of the key)
   * @param gateReason the Gate-B rejection reason (for the banner)
   */
  public Decision onPark(LedgerPoint certPoint, byte[] ebHash, String gateReason) {
    long now = nowNanos.getAsLong();
    String key = HexFormat.of().formatHex(certPoint.hash());
    // compute is atomic per key: one park attempt updates the record and yields its decision without
    // a check-then-act race between the two fold sinks sharing this tracker.
    Decision[] out = new Decision[1];
    records.compute(
        key,
        (k, rec) -> {
          if (rec == null) {
            rec = new ParkRecord(now); // first park of this CertRB — anchor the window here
          } else {
            rec.attempts++;
          }
          if (rec.fellBack) {
            // Already converged: keep folding on the certificate (no second banner).
            out[0] = new Decision(true, false, elapsedMillis(rec, now), rec.attempts);
            return rec;
          }
          long elapsed = elapsedMillis(rec, now);
          if (elapsed >= windowMillis) {
            rec.fellBack = true; // latch: this CertRB has persistently blocked the follow — degrade
            out[0] = new Decision(true, true, elapsed, rec.attempts);
          } else {
            out[0] = new Decision(false, false, elapsed, rec.attempts); // still in the park window
          }
          return rec;
        });
    evictIfOversized();
    return out[0];
  }

  private static long elapsedMillis(ParkRecord rec, long now) {
    return (now - rec.firstParkNanos) / 1_000_000L;
  }

  /** Best-effort bound: while over cap, drop the record that parked longest ago. */
  private void evictIfOversized() {
    while (records.size() > maxTracked) {
      String oldest = null;
      long oldestNanos = Long.MAX_VALUE;
      for (Map.Entry<String, ParkRecord> e : records.entrySet()) {
        if (e.getValue().firstParkNanos < oldestNanos) {
          oldestNanos = e.getValue().firstParkNanos;
          oldest = e.getKey();
        }
      }
      if (oldest == null) {
        return;
      }
      records.remove(oldest);
    }
  }

  private static long fallbackWindowMillisFromProperty() {
    return Long.getLong(FALLBACK_WINDOW_PROPERTY, DEFAULT_FALLBACK_WINDOW_MILLIS);
  }
}

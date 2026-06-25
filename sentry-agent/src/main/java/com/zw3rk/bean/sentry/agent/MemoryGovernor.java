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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.protocol.PeerSelectionOutbound;
import java.util.List;

/**
 * Sheds outbound connections under memory pressure (and restores them when it eases). The OOMs were
 * transient RSS spikes — the Java heap committing toward {@code -Xmx} plus the native socket-I/O
 * heap growing — pushing a 207 MiB-usable microVM past the kernel kill line; every region runs the
 * same connection count, so the fix is per-machine and reactive, not a static cut. This polls the
 * process RSS against the effective limit and scales each network's active/established peer target
 * between its configured ceiling and a floor, so a machine that starts to spike drops connections
 * (cutting the native I/O memory) and rides it out, then reconnects from its still-wide discovery
 * pool once RSS recovers.
 *
 * <p>Down fast, up slow: it sheds the moment RSS crosses {@link #SHED_START_FRAC} and only restores
 * once RSS falls back under {@link #RESTORE_FRAC} — hysteresis so it can't flap at the boundary.
 */
public final class MemoryGovernor {

  // Fractions of the effective memory limit (MemTotal on a fly microVM). The kernel OOM-kills at
  // ~72% (java-rss ~150 / MemTotal ~207), so start shedding well before and reach the floor just
  // under
  // it; restore only once comfortably below.
  static final double SHED_START_FRAC = 0.62; // begin scaling down here
  static final double FLOOR_FRAC = 0.70; // at/above here, hold the minimum target
  static final double RESTORE_FRAC = 0.56; // only scale back up once RSS is below here
  private static final long POLL_MILLIS = 5_000;

  private final long limitBytes;
  private final int maxTarget;
  private final int minTarget;
  private final List<PeerSelectionOutbound> outbounds;
  private volatile boolean running = true;

  public MemoryGovernor(long limitBytes, int minTarget, List<PeerSelectionOutbound> outbounds) {
    this.limitBytes = limitBytes;
    this.outbounds = List.copyOf(outbounds);
    this.maxTarget =
        outbounds.stream().mapToInt(PeerSelectionOutbound::maxActiveTarget).max().orElse(1);
    this.minTarget = Math.max(1, Math.min(minTarget, maxTarget));
  }

  /**
   * The active target for a given RSS: full below SHED_START, linear down to the floor, then min.
   */
  static int targetForRss(long rssBytes, long limitBytes, int maxTarget, int minTarget) {
    if (limitBytes <= 0 || rssBytes <= 0) {
      return maxTarget;
    }
    double f = (double) rssBytes / limitBytes;
    if (f <= SHED_START_FRAC) {
      return maxTarget;
    }
    if (f >= FLOOR_FRAC) {
      return minTarget;
    }
    double t = (f - SHED_START_FRAC) / (FLOOR_FRAC - SHED_START_FRAC); // 0..1 across the band
    int v = (int) Math.round(maxTarget - t * (maxTarget - minTarget));
    return Math.max(minTarget, Math.min(maxTarget, v));
  }

  /**
   * Start the governor on a virtual thread; a no-op if there are no scalable outbounds or no limit.
   */
  public void start() {
    if (outbounds.isEmpty() || limitBytes <= 0) {
      return;
    }
    Thread.ofVirtual().name("sentry-memory-governor").start(this::loop);
  }

  public void stop() {
    running = false;
  }

  private void loop() {
    int applied = maxTarget; // start at the configured ceiling
    long restoreBytes = (long) (limitBytes * RESTORE_FRAC);
    while (running) {
      try {
        Thread.sleep(POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      long rssKb = MemoryWatch.parseVmRssKb(MemoryWatch.readProcSelfStatus());
      if (rssKb <= 0) {
        continue;
      }
      long rssBytes = rssKb << 10;
      int ideal = targetForRss(rssBytes, limitBytes, maxTarget, minTarget);
      int next = next(applied, ideal, rssBytes, restoreBytes);
      if (next != applied) {
        for (PeerSelectionOutbound out : outbounds) {
          out.setActiveTarget(next);
        }
        System.err.printf(
            "🧮 sentry: memory governor RSS=%dMiB → active target %d/net (was %d)%n",
            rssKb >> 10, next, applied);
        applied = next;
      }
    }
  }

  /**
   * Hysteresis: shed immediately (ideal &lt; applied); restore only once RSS is below the restore
   * band.
   */
  static int next(int applied, int ideal, long rssBytes, long restoreBytes) {
    if (ideal < applied) {
      return ideal; // pressure rising — cut now
    }
    if (ideal > applied && rssBytes < restoreBytes) {
      return ideal; // comfortably low — allow growth back toward the ceiling
    }
    return applied; // hold
  }
}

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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.relay.LoadSheddable;
import com.zw3rk.bean.node.ProcessMemory;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Keeps a light fan-out relay's RSS under a fly 256 MB microVM's kernel kill line by actively
 * CAPPING and SHEDDING inbound connections under memory pressure, and restoring the fan-out once it
 * eases.
 *
 * <p>This is the relay-side port of the sentry's {@code MemoryGovernor} (sentry-agent). The relays
 * group serving preview+preprod on 256 MB restart-looped with {@code exit 137} — a kernel SIGKILL
 * on a page-commit fault, NOT a heap OOM (the JVM's {@code -Xmx} + {@code +ExitOnOutOfMemoryError}
 * would exit cleanly). Config right-sizing could not fit the two-network working set +
 * per-connection native socket/mux buffers under the ~150 MiB line reliably; the sentry only fits
 * 256 MB via this same active shed. The sentry sheds <i>outbound</i> peer targets; the relay's
 * dominant off-heap driver is <i>inbound</i> fan-out connections, so the actuator here is {@link
 * LoadSheddable}: lower each server's effective inbound cap (bounding future accepts) AND close the
 * excess now (reclaiming the per-connection native buffers immediately). Peers reconnect from the
 * still-wide swarm/discovery pool once RSS recovers.
 *
 * <p><b>Down fast, up slow</b> (hysteresis): shed the moment RSS crosses {@link #SHED_START_FRAC},
 * restore only once it falls back under {@link #RESTORE_FRAC}, so it cannot flap at the boundary.
 * The shed/floor/restore fractions are ported verbatim from the sentry's governor (same MemTotal
 * basis, same measured ~72% kill point).
 */
public final class RelayMemoryGovernor {

  // Fractions of the effective memory limit (MemTotal on a fly microVM). Ported from the sentry
  // MemoryGovernor: the kernel OOM-kills at ~72% (java-rss ~150 / MemTotal ~207), so start shedding
  // well before, reach the floor just under it, restore only once comfortably below.
  static final double SHED_START_FRAC = 0.62; // begin scaling the inbound cap down here
  static final double FLOOR_FRAC = 0.70; // at/above here, hold the minimum inbound cap
  static final double RESTORE_FRAC = 0.56; // only scale back up once RSS is below here
  private static final long POLL_MILLIS = 5_000;

  private final long limitBytes;
  private final int maxTarget;
  private final int minTarget;
  private final List<LoadSheddable> servers;
  private final LongSupplier rss;
  private final long restoreBytes;
  private final Runnable memoryReclaim;
  private volatile int applied;
  private volatile boolean running = true;

  /**
   * @param limitBytes the effective memory limit (MemTotal on a fly microVM); {@code <= 0} disables
   *     the governor entirely (a no-op — the whole thing is inert on a large host).
   * @param minTarget the per-server inbound-connection floor to shed down to under peak pressure.
   * @param servers the inbound-serving surfaces to cap/shed (one {@link
   *     com.zw3rk.bean.network.protocols.relay.RelayServer} per network).
   * @param rss reads this process's current RSS in bytes (injectable for tests; production passes
   *     {@link ProcessMemory#residentBytes()}).
   */
  public RelayMemoryGovernor(
      long limitBytes, int minTarget, List<LoadSheddable> servers, LongSupplier rss) {
    this(limitBytes, minTarget, servers, rss, System::gc);
  }

  /**
   * As above, with an injectable {@code memoryReclaim} hook run once after each SHED to return the
   * freed heap to the OS (production passes {@link System#gc()}; tests inject a probe).
   * Package-private.
   */
  RelayMemoryGovernor(
      long limitBytes,
      int minTarget,
      List<LoadSheddable> servers,
      LongSupplier rss,
      Runnable memoryReclaim) {
    this.limitBytes = limitBytes;
    this.servers = List.copyOf(servers);
    this.rss = rss;
    this.memoryReclaim = memoryReclaim;
    this.maxTarget = this.servers.stream().mapToInt(LoadSheddable::maxConnections).max().orElse(1);
    this.minTarget = Math.max(1, Math.min(minTarget, maxTarget));
    this.restoreBytes = (long) (limitBytes * RESTORE_FRAC);
    this.applied = maxTarget; // start at the configured ceiling
  }

  /** Production convenience: read this process's own RSS via {@link ProcessMemory}. */
  public RelayMemoryGovernor(long limitBytes, int minTarget, List<LoadSheddable> servers) {
    this(limitBytes, minTarget, servers, ProcessMemory::residentBytes);
  }

  /**
   * The per-server inbound cap for a given RSS: full below {@link #SHED_START_FRAC}, linear down to
   * the floor across the band, then the minimum at/above {@link #FLOOR_FRAC}. Unknown RSS/limit
   * ({@code <= 0}) never sheds.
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

  /** Hysteresis: shed immediately (ideal &lt; applied); restore only once RSS is below the band. */
  static int next(int applied, int ideal, long rssBytes, long restoreBytes) {
    if (ideal < applied) {
      return ideal; // pressure rising — cut now
    }
    if (ideal > applied && rssBytes < restoreBytes) {
      return ideal; // comfortably low — allow growth back toward the ceiling
    }
    return applied; // hold
  }

  /**
   * One governance step: read RSS, compute the hysteresis-guarded target, and — when it changes —
   * apply it to every server (lower/raise the effective cap AND shed the excess now).
   * Package-private so the loop and the tests drive the same code.
   */
  void tick() {
    if (limitBytes <= 0 || servers.isEmpty()) {
      return;
    }
    long rssBytes = rss.getAsLong();
    if (rssBytes <= 0) {
      return; // RSS unavailable on this platform — never shed blind
    }
    int ideal = targetForRss(rssBytes, limitBytes, maxTarget, minTarget);
    int nextTarget = next(applied, ideal, rssBytes, restoreBytes);
    if (nextTarget == applied) {
      return;
    }
    boolean shedding = nextTarget < applied; // pressure rising (vs a restore toward the ceiling)
    for (LoadSheddable s : servers) {
      s.setEffectiveMaxConnections(nextTarget); // bound future accepts
      s.shedExcess(
          nextTarget); // close the excess connections now (frees their native + heap objects)
    }
    if (shedding) {
      // Return the freed heap to the OS. shedExcess drops the connections' per-mux buffers/objects,
      // but SerialGC only hands committed heap back on a FULL collection — so without forcing one
      // the
      // RSS would not actually fall despite the shed (the objects are dead but the pages stay
      // committed). Only on a SHED (never a restore), so this stop-the-world pass is paid solely
      // when
      // it is cheaper than the kernel OOM-kill it prevents.
      memoryReclaim.run();
    }
    System.err.printf(
        "🧮 relay: memory governor RSS=%dMiB → inbound cap %d/net (was %d)%n",
        rssBytes / (1024 * 1024), nextTarget, applied);
    applied = nextTarget;
  }

  /** Start the governor on a virtual thread; a no-op if there is no limit or nothing to shed. */
  public void start() {
    if (limitBytes <= 0 || servers.isEmpty()) {
      return;
    }
    Thread.ofVirtual().name("relay-memory-governor").start(this::loop);
  }

  public void stop() {
    running = false;
  }

  private void loop() {
    while (running) {
      try {
        Thread.sleep(POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        tick();
      } catch (RuntimeException e) {
        // A governance step must never kill the governor — log and keep polling.
        System.err.println("relay: memory governor tick failed, continuing: " + e);
      }
    }
  }
}

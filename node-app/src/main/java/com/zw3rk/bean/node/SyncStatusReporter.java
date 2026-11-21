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

import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Logs {@link SyncStatus} every 30 s on every node kind, and once, loudly, when no block has been
 * adopted in the first five minutes after boot (mithril-boot-stall, 2026-11-18).
 *
 * <p>INFO while advancing or quiet at the tip, WARNING otherwise. The one-shot ERROR names the
 * dominant reason over the whole window since boot, so a stalled first sync explains itself in the
 * log the operator already has, without metrics.
 */
final class SyncStatusReporter {

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  /** How often the status line is logged. */
  static final long PERIOD_MILLIS = 30_000L;

  /** How long after boot no adoption at all is worth one loud line. */
  static final long NO_ADOPTION_ALARM_MILLIS = 300_000L;

  private final Supplier<SyncStatus.Sample> sampler;
  private SyncStatus.Sample boot;
  private SyncStatus.Sample prev;
  private boolean alarmFired;

  SyncStatusReporter(Supplier<SyncStatus.Sample> sampler) {
    this.sampler = sampler;
  }

  /**
   * Start the loop on a virtual thread; it ends when {@code running} reads false. A diagnostic: a
   * failed sample is logged and skipped ({@link #tick}), never a reason to halt the node.
   */
  static void start(Supplier<SyncStatus.Sample> sampler, BooleanSupplier running) {
    SyncStatusReporter reporter = new SyncStatusReporter(sampler);
    Thread.ofVirtual()
        .name("sync-status")
        // WS78: node-wide. tick() logs and skips a failed sample, so only an Error reaches this.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              reporter.tick();
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(PERIOD_MILLIS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                reporter.tick();
              }
            });
  }

  /** Take one sample and log what it says. Package-visible for the test. */
  synchronized void tick() {
    SyncStatus.Sample now;
    try {
      now = sampler.get();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "📶 sync: status unavailable: " + e);
      return;
    }
    if (boot == null) {
      boot = now;
      prev = now;
      return; // the first sample is the baseline; the first line comes one period later
    }
    SyncStatus.Reason reason = SyncStatus.reason(prev, now);
    LOG.log(
        reason.healthy() ? System.Logger.Level.INFO : System.Logger.Level.WARNING,
        SyncStatus.line(prev, now, reason));
    String alarm = alarm(now);
    if (alarm != null) {
      LOG.log(System.Logger.Level.ERROR, alarm);
    }
    prev = now;
  }

  /** The one-shot no-adoption line, or null. Package-visible for the test. */
  String alarm(SyncStatus.Sample now) {
    if (alarmFired || now.nowMillis() - boot.nowMillis() < NO_ADOPTION_ALARM_MILLIS) {
      return null;
    }
    if (SyncStatus.advanced(boot, now)) {
      alarmFired = true; // something was adopted: the alarm is never needed this process
      return null;
    }
    SyncStatus.Reason since = SyncStatus.reason(boot, now);
    if (since.healthy()) {
      return null; // quiet at the tip; look again next tick
    }
    alarmFired = true;
    return String.format(
        "⛔ sync: NO BLOCK ADOPTED in the %d min since boot — %s. Last status: %s",
        (now.nowMillis() - boot.nowMillis()) / 60_000L,
        since.text(),
        SyncStatus.line(boot, now, since));
  }
}

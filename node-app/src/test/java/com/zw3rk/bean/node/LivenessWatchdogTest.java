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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The <b>liveness watchdog</b> (#23) — the "self-inflicted-starvation" failure class. Distinct from
 * {@link FollowStallWatchdog} / the partition watch (delivery droughts) and {@link
 * AdoptStuckWatchdog} (peers-ahead-but-cannot-adopt): here the adopted tip is frozen WHILE the node
 * is busy diffusing (a non-empty mempool), so consensus is starved by our own best-effort
 * tx-serving load rather than by any network problem. A ~57 tx/s flood froze a live leios producer's
 * follow this way (~305 s; the RCA records no restart — #23's shed recovered it) and none of the
 * pre-existing watchdogs fired.
 *
 * <p>A small pure state machine (no clock, no I/O): the follow loop drives it every health tick
 * with the {@code ChainDb.tipVersion()}, a "busy" flag (mempool non-empty), and wall-clock millis.
 * It fires once busy has held with the adopted tip frozen longer than the window. These are the
 * positive + guardrail specs (each guardrail is called out).
 */
final class LivenessWatchdogTest {

  private static final long WINDOW = 75_000; // the live self-inflicted-stall window

  @Test
  void firesWhenBusyAndTipFrozenPastTheWindow() {
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(5L, true, 60_000L), "60s frozen-and-busy — within the window");
    assertFalse(wd.stalled(5L, true, WINDOW), "exactly the window — not yet");
    assertTrue(
        wd.stalled(5L, true, WINDOW + 1),
        "one ms past the window, tip frozen while busy ⇒ self-inflicted stall");
  }

  @Test
  void tipAdvancingUnderLoadNeverFires() {
    // GUARDRAIL: while the adopted tip keeps advancing (tipVersion changes) consensus IS making
    // progress — never a self-inflicted stall, even under continuous load (busy=true) and even when
    // the gap between ticks far exceeds the window. This is the healthy-under-load case.
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(6L, true, 100_000L), "tip 5→6 (adopting) ⇒ reset, no fire");
    assertFalse(wd.stalled(7L, true, 200_000L), "tip 6→7 ⇒ reset again, no fire");
    assertFalse(wd.stalled(8L, true, 300_000L), "tip 7→8 ⇒ reset again, no fire");
  }

  @Test
  void emptyMempoolNeverFires_idleNetIsNotAStall() {
    // GUARDRAIL: a frozen tip on a QUIET net (empty mempool ⇒ not busy) is not a self-inflicted
    // stall — there is no diffusion load to blame. That quiet-frozen case belongs to the
    // delivery-drought watchdogs; this one must stay silent so the classes never mask each other.
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(5L, false, 100_000L), "tip frozen but idle (no mempool) ⇒ never fires");
    assertFalse(wd.stalled(5L, false, 10_000_000L), "still idle after ages ⇒ still never fires");
  }

  @Test
  void conditionMustPersist_aBusyBlipResetsTheWindow() {
    // A transient idle moment (the mempool briefly drains) restarts the window — only a SUSTAINED
    // frozen-and-busy run fires.
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(5L, true, 50_000L), "building");
    assertFalse(wd.stalled(5L, false, 60_000L), "mempool drained ⇒ not busy ⇒ window resets");
    assertFalse(wd.stalled(5L, true, 120_000L), "busy again but only 60s of sustained stall");
    assertTrue(wd.stalled(5L, true, 140_000L), "…now a full window of sustained frozen-and-busy");
  }

  @Test
  void doesNotHammer_atMostOncePerWindow() {
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertTrue(wd.stalled(5L, true, WINDOW + 1), "first fire past the window");
    assertFalse(
        wd.stalled(5L, true, WINDOW + 30_000), "does not refire within the window (rearmed)");
    assertTrue(wd.stalled(5L, true, 2 * WINDOW + 2), "fires again only after another full window");
    assertTrue(
        wd.stalledForMillis(2 * WINDOW + 2) >= 2 * WINDOW,
        "stalledForMillis reports the TOTAL freeze (for the alarm), not time since the last fire");
  }
}

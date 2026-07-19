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

/**
 * Detects a <b>keepalive-masked ChainSync stall</b> (#69): the follow's chain tip stops advancing
 * while peers are still "connected", because a peer keeps the mux alive (the KeepAlive
 * mini-protocol, id 8) yet stops serving RollForwards — so the mux-level read timeout never fires.
 * The BEAN6 4400466 wedge sat ~6 min frozen this way: one peer's hung BlockFetch held the
 * cross-peer selection monitor (the mux died at 266 s, far past the 60 s read timeout), starving
 * adoption.
 *
 * <p>The watchdog is a small, pure state machine — no clock, no I/O — so the follow loop drives it
 * with the {@link com.zw3rk.bean.storage.ChainDb#tipVersion() tip version}, a "have peers"
 * flag, and a wall-clock millis on each reconcile tick. It fires once the tip has been frozen
 * longer than the stall window <em>with peers present</em>; the caller then force-closes the live
 * peer sessions, which throws in each {@code runPeer}'s blocking read and makes it reconnect —
 * breaking the hung read and re-anchoring via the multi-point intersect (#67). After firing it
 * restarts the window, so a sustained freeze triggers at most one reconnect per window (no churn
 * storm).
 *
 * <p>A genuine network-wide quiet stretch longer than the window also fires (no blocks ⇒ frozen
 * tip), costing one cheap reconnect — acceptable, since the producer's caught-up gate (#68) is what
 * guards against forging on a stale tip; this only tries to un-stall the follow.
 */
final class FollowStallWatchdog {

  private final long stallMillis;
  private long lastTipVersion;
  private long lastProgressMillis;

  /**
   * @param stallMillis how long the tip may stay frozen (with peers) before a stall is declared
   * @param tipVersion the current {@code ChainDb.tipVersion()} baseline
   * @param nowMillis the current wall-clock millis baseline
   */
  FollowStallWatchdog(long stallMillis, long tipVersion, long nowMillis) {
    this.stallMillis = stallMillis;
    this.lastTipVersion = tipVersion;
    this.lastProgressMillis = nowMillis;
  }

  /**
   * Record one reconcile tick. Returns {@code true} exactly when the tip has been frozen for longer
   * than the stall window while peers are present — the signal to force-reconnect. A tip change
   * resets the window; a fire also restarts it (so a sustained freeze fires at most once per
   * window).
   */
  boolean stalled(long tipVersion, boolean hasPeers, long nowMillis) {
    if (tipVersion != lastTipVersion) {
      lastTipVersion = tipVersion;
      lastProgressMillis = nowMillis;
      return false;
    }
    if (hasPeers && nowMillis - lastProgressMillis > stallMillis) {
      lastProgressMillis = nowMillis; // restart the window so we recover once, not every tick
      return true;
    }
    return false;
  }

  /**
   * Partition watch (the self-forge blind spot): restart the frozen-window baseline because an
   * <em>external</em> blunt recovery ({@code forceReconnectAll} taken by another watchdog on the
   * same loop) just ran — give the reconnect a full fresh window to show progress before this
   * watchdog may fire, so two blunt recoveries never stack within a few ticks of each other. Same
   * effect as the self-restart on a fire above, just triggered from outside.
   */
  void restartWindow(long nowMillis) {
    lastProgressMillis = nowMillis;
  }
}

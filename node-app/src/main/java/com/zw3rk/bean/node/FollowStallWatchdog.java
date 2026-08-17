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
 * with the {@link com.zw3rk.bean.storage.ChainDb#tipVersion() tip version}, a gate flag (for
 * this primary use, "have peers"), and a wall-clock millis on each reconcile tick. It fires once the
 * tip has been frozen longer than the stall window <em>while the gate held continuously</em> — a
 * false gate restarts the window, it does not merely suppress the fire (A-MED-06; see {@link
 * #stalled}), which is what makes the machine safe to reuse for transient gates like #177's
 * peer-ahead and #28's busy. The caller then force-closes the live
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
   * than the stall window while {@code gate} held <b>continuously</b> — the signal to recover. A tip
   * change or a false gate resets the window; a fire also restarts it (so a sustained freeze fires at
   * most once per window).
   *
   * <p><b>A-MED-06 (2026-08-17 catalogue): the gate is a window CONDITION, not a fire-mask.</b> Only
   * a {@code tipVersion} change used to reset {@code lastProgressMillis}, so the window kept
   * accumulating through every tick the gate was false — and the reuses whose gate is a transient
   * condition (#28 {@code busy}, #177 {@code peerAhead}, the single-peer FOLLOW-8 peer-ahead) fired on
   * the FIRST tick their gate turned true after any ordinary long inter-block gap, contradicting the
   * "must hold continuously past the window" contract each of them documents. #177's variant answers
   * with the blunt {@code forceReconnectAll}, so that mis-fire tore down every diffusion duplex on
   * ordinary Poisson variance. {@link LivenessWatchdog#stalled} already resets its run on a false
   * {@code busy}; this is the same semantics for the shared machine. Strictly fewer fires — a gate
   * that genuinely holds for a whole window still fires exactly as before.
   *
   * @param gate the window CONDITION for this reuse (peers present for #69, {@code peerAhead} for
   *     #177 / FOLLOW-8, the busy+no-peer-ahead+spares gate for #28); false restarts the window
   */
  boolean stalled(long tipVersion, boolean gate, long nowMillis) {
    if (tipVersion != lastTipVersion || !gate) {
      // The tip advanced (real progress) OR the condition does not hold right now — either way the
      // continuous run this watchdog measures has not started/has been broken. (Re)start it.
      lastTipVersion = tipVersion;
      lastProgressMillis = nowMillis;
      return false;
    }
    if (nowMillis - lastProgressMillis > stallMillis) {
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

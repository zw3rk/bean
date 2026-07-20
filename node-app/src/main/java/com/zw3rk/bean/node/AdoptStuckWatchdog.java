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
 * Detects the <b>adopt-stuck</b> failure class: peers are advertising and validating a strictly
 * longer chain, but bean cannot ADOPT it — a body-hash VERIFY-FAIL / short fetch / CANNOT_FETCH —
 * so the adopted tip freezes while the peers advance past us. This is the class that let a leios
 * producer silently strand ~223 blocks behind: the {@link FollowStallWatchdog} and the partition
 * watchdog key on <em>delivery droughts</em> (no peer offering, or zero network deliveries), but
 * here a longer chain WAS on offer — bean just kept rejecting its bodies — and nothing alarmed.
 *
 * <p><b>Distinct from the reconnect watchdogs, on purpose.</b> The #177 fast peer-ahead watchdog
 * also sees "peer ahead + frozen tip" and force-reconnects — which is the right cheap first move
 * for a genuinely blind ChainSync or a single bad-serving peer. But a <em>validation/codec
 * reject</em> (the real cause here) fails identically from every peer and after any reconnect, so a
 * reconnect loop achieves nothing and stays silent. This watchdog fires on the SUSTAINED residue
 * that a reconnect could not clear, and its job is to make that state LOUD and observable —
 * <b>not</b> to reconnect (auto-reconnect on a deterministic reject would just crash-loop; §fire in
 * {@code MultiPeerFollower}).
 *
 * <p>Like {@link FollowStallWatchdog} it is a small, pure state machine — no clock, no I/O — so the
 * follow loop drives it each health tick with:
 *
 * <ul>
 *   <li>{@code tipVersion} — the {@link com.zw3rk.bean.storage.ChainDb#tipVersion() adopted
 *       tip version}: it advances ONLY when we adopt (our own forge or a switched peer run), so any
 *       change means we are healthily catching up and the window resets.
 *   <li>{@code peerLead} — {@code bestPeerBlockNo − ourTipBlockNo}, the best VALIDATED cross-peer
 *       candidate's lead over our adopted tip in blocks, or {@link Long#MIN_VALUE} when either is
 *       unknown (no adopted tip / no candidate). A liar's unvalidatable headers cannot inflate it.
 *   <li>{@code adoptFailing} — whether the last adopt attempt was a fetch/verify failure (a recent
 *       {@code CANNOT_FETCH}), NOT a correctly-rejected {@code >k} deep fork nor a benign {@code
 *       KEPT}.
 * </ul>
 *
 * It fires once the {@code (peerLead ≥ leadThreshold) && adoptFailing} condition has persisted
 * <em>continuously</em> for longer than {@code windowMillis} without the adopted tip advancing; a
 * tip advance, a peer no longer ahead, or the failure clearing all restart the window. After a fire
 * it re-arms so a sustained stuck alarms at most once per window (no log storm).
 */
final class AdoptStuckWatchdog {

  private final long windowMillis;
  private final long leadThreshold;
  private long lastTipVersion;
  // When the current continuous (frozen tip + peer-ahead + adopt-failing) run began. Reset whenever
  // the tip advances or the stuck condition lapses; NOT reset on a fire (so stuckForMillis reports
  // the true total freeze for the alarm). Re-arm between fires is governed by lastFireMillis.
  private long stuckSinceMillis;
  private long lastFireMillis = Long.MIN_VALUE;

  /**
   * @param windowMillis how long the stuck condition must persist (with a frozen tip) before firing
   * @param leadThreshold the minimum peer lead in blocks to count as "meaningfully ahead"
   * @param tipVersion the current {@code ChainDb.tipVersion()} baseline
   * @param nowMillis the current wall-clock millis baseline
   */
  AdoptStuckWatchdog(long windowMillis, long leadThreshold, long tipVersion, long nowMillis) {
    this.windowMillis = windowMillis;
    this.leadThreshold = leadThreshold;
    this.lastTipVersion = tipVersion;
    this.stuckSinceMillis = nowMillis;
  }

  /**
   * Record one health tick. Returns {@code true} exactly when a peer has been meaningfully ahead
   * AND our adopts have been failing, continuously, for longer than the window while our adopted
   * tip stayed frozen — the signal to raise the (loud, observable) adopt-stuck alarm.
   *
   * @param tipVersion the current adopted-tip version (advances only when WE adopt)
   * @param peerLead {@code bestPeerBlockNo − ourTipBlockNo}, or {@link Long#MIN_VALUE} if unknown
   * @param adoptFailing whether the last adopt attempt was a fetch/verify failure (CANNOT_FETCH)
   * @param nowMillis current wall-clock millis
   */
  boolean stuck(long tipVersion, long peerLead, boolean adoptFailing, long nowMillis) {
    boolean peerAhead = peerLead != Long.MIN_VALUE && peerLead >= leadThreshold;
    boolean condition = peerAhead && adoptFailing;
    if (tipVersion != lastTipVersion || !condition) {
      // Our tip advanced (healthy catch-up) OR the stuck condition is absent (quiet / recovered /
      // peer no longer ahead / adopt no longer failing) → (re)start the run; cannot fire this tick.
      lastTipVersion = tipVersion;
      stuckSinceMillis = nowMillis;
      return false;
    }
    // The stuck condition has held since stuckSinceMillis without our tip advancing. Fire once the
    // window has elapsed, then re-arm so we alarm at most once per window (not every tick).
    boolean windowElapsed = nowMillis - stuckSinceMillis > windowMillis;
    boolean rearmed = lastFireMillis == Long.MIN_VALUE || nowMillis - lastFireMillis > windowMillis;
    if (windowElapsed && rearmed) {
      lastFireMillis = nowMillis;
      return true;
    }
    return false;
  }

  /**
   * How long the current adopt-stuck run has persisted (millis) — for the alarm's "tip frozen for
   * Ts". Unlike the re-arm clock this is measured from the start of the continuous run, so it keeps
   * growing across re-fires rather than resetting to zero on each alarm.
   */
  long stuckForMillis(long nowMillis) {
    return nowMillis - stuckSinceMillis;
  }
}

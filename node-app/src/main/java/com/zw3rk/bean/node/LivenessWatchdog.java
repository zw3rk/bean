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
 * Detects the <b>self-inflicted-starvation</b> failure class (#23): the node's adopted tip stops
 * advancing <em>while the node is otherwise busy</em> — a non-empty mempool driving wall-to-wall
 * TxSubmission2 diffusion — so consensus is starved by best-effort work rather than by any
 * network-delivery problem. A ~57 tx/s flood froze a live leios producer's follow/adoption this way
 * while the log was wall-to-wall {@code [txsub]}. NEITHER pre-existing follow watchdog fired — the
 * {@link FollowStallWatchdog} / partition watch key on
 * <em>delivery droughts</em> (no peer offering, or zero network deliveries), and {@link
 * AdoptStuckWatchdog} keys on <em>peers-ahead-but-cannot-adopt</em>. This is the missing THIRD
 * class: the node is neither in a drought nor unable to adopt — it is too busy diffusing to make
 * consensus progress.
 *
 * <p><b>Distinct from the other watchdogs, on purpose (they must never mask each other).</b> This
 * one keys on a signal none of the others look at — <em>the node is busy</em> (a non-empty mempool
 * / live tx-serve load) — and its action is a NEW one: shed best-effort tx-diffusion (see {@code
 * MultiPeerFollower.livenessTick}), not a reconnect and not merely an alarm. On a genuinely idle /
 * quiet net the tip is legitimately frozen but the node is NOT busy (empty mempool, no serve load),
 * so this stays silent — that quiet-frozen case belongs to the delivery-drought watchdogs, never
 * here.
 *
 * <p>Like the sibling watchdogs it is a small, pure state machine — no clock, no I/O — so the
 * follow loop drives it each health tick with:
 *
 * <ul>
 *   <li>{@code tipVersion} — the {@link com.zw3rk.bean.storage.ChainDb#tipVersion() adopted
 *       tip version}: it advances whenever we adopt (our own forge or a switched peer run), so any
 *       change means consensus IS making progress and the window resets (the healthy-under-load
 *       guardrail).
 *   <li>{@code busy} — whether the node is under diffusion load right now (a non-empty mempool). An
 *       empty mempool means there is nothing to diffuse, so a frozen tip then is a quiet net, not a
 *       self-inflicted stall — the window resets and it can never fire (the idle-net guardrail).
 * </ul>
 *
 * It fires once {@code busy} has held with the adopted tip frozen <em>continuously</em> for longer
 * than {@code windowMillis} AND the caller has corroborating block evidence; a tip advance or the
 * mempool draining to empty restarts the window. After a fire it re-arms so a sustained stall alarms
 * at most once per window (no log storm), while {@link #stalledForMillis} keeps reporting the true
 * total freeze for the alarm.
 *
 * <p><b>Why the window alone is not a detector (2026-08-12 mainnet review).</b> The elapsed-time
 * window says only <em>when to look</em>. Mainnet inter-block gaps are exponential with a ~20.209 s
 * mean, so {@code P(gap ≥ 75 s) ≈ 2.4%} and a producer whose mempool is never empty crosses the
 * window {@code Σ⌊gap/75 s⌋ ≈ 110×/day} on ordinary variance — the plateau of 93-102 fires/day
 * measured on the live producer. Worse, no threshold rescues it: ~1 false positive/day needs {@code
 * T ≈ 170 s}. So the live loop must supply {@code corroborated} — evidence that the frozen tip means
 * something (a peer provably holds a block we have not adopted, or the blockless freeze has become
 * statistically implausible at the network's density). See {@code
 * MultiPeerFollower.livenessCorroborated}.
 *
 * <p><b>What the recorded incident actually was, and which watchdog owns it (BEAN-ADR-20260817-08,
 * corrected against {@code lode/research/performance/follow-stall-under-diffusion-load.md}).</b> This
 * class used to describe the event as "tip + mempool frozen ~90 s (a restart was needed)". Both
 * numbers are wrong. The RCA records a ~305 s freeze under a ~57 tx/s flood, and <b>no restart</b>:
 * #23 fired, shed outbound TxSubmission2 serving, and the node recovered on its own. It also records
 * that only 2 ChainSync peers were connected, both parked in {@code MuxChannel.receive} with
 * RequestNext already sent — <b>zero RollForwards</b>, so every peer's candidate fragment froze with
 * our tip and no peer was ever "ahead by height". The positive-evidence arm therefore could not have
 * covered that event; only the statistical arm could, and at f=0.05 it clears at ~240 s — inside a
 * 305 s freeze, ~65 s before the event ended on its own.
 *
 * <p><b>Why the 75 s latency is deliberately not restored.</b> Detecting that shape at 75 s means
 * firing on the window alone whenever no peer is ahead, which is the 110/day rule this gate replaced.
 * The obvious-looking third corroboration — "mempool non-empty AND growing" — does not discriminate:
 * during ANY inter-block gap nothing removes txs from the mempool while ingest keeps adding them, so
 * a growing mempool is the signature of an ordinary gap, not of a stall (measured in {@code
 * Regression_ADR08_liveness_incident_shape_coverage}). The RCA reached the same conclusion from the
 * other direction and shipped the remedy: <b>#28's delivery-drought watchdog owns this shape at
 * 45 s</b> — busy + no-peer-ahead + fresh spares reachable, exactly the dump's state — and its action
 * is an additive re-diversifying top-up, which is thrash-safe where a shed or a reconnect is not. #23
 * stays the late, cheap backstop the RCA asked it to be, not the primary recovery path.
 */
final class LivenessWatchdog {

  private final long windowMillis;
  private long lastTipVersion;
  // When the current continuous (frozen tip + busy) run began. Reset to `now` on every tick where
  // the tip advanced OR the node is not busy, so once the frozen-and-busy condition holds this
  // retains the instant it began — the true freeze start for stalledForMillis. NOT reset on a fire
  // (so the alarm reports the total freeze); re-arm between fires is governed by lastFireMillis.
  private long busySinceMillis;
  private long lastFireMillis = Long.MIN_VALUE;

  /**
   * @param windowMillis how long the tip may stay frozen WHILE the node is busy before a
   *     self-inflicted stall is declared
   * @param tipVersion the current {@code ChainDb.tipVersion()} baseline
   * @param nowMillis the monotonic watchdog-clock baseline (see {@code
   *     MultiPeerFollower.watchdogNowMillis}) — NOT the wall clock: this window feeds a statistical
   *     claim about the network, so an NTP step must not be able to manufacture or disarm a stall
   */
  LivenessWatchdog(long windowMillis, long tipVersion, long nowMillis) {
    this.windowMillis = windowMillis;
    this.lastTipVersion = tipVersion;
    this.busySinceMillis = nowMillis;
  }

  /**
   * The RAW window predicate — the state machine's own spec, with corroboration assumed. Retained
   * for the state-machine unit tests; the live follow loop must use {@link #stalled(long, boolean,
   * boolean, long)} so an ordinary inter-block gap cannot raise the alarm.
   */
  boolean stalled(long tipVersion, boolean busy, long nowMillis) {
    return stalled(tipVersion, busy, true, nowMillis);
  }

  /**
   * Record one health tick. Returns {@code true} exactly when the node has been continuously busy
   * with its adopted tip frozen for longer than the window <em>and</em> the freeze is corroborated
   * by block evidence — the signal to raise the loud liveness alarm and shed tx-diffusion.
   *
   * <p>An UNCORROBORATED window is suppressed without side effects: the freeze clock keeps running
   * (so {@link #stalledForMillis} still reports the true total) and the re-arm is NOT spent, so the
   * instant evidence does arrive the alarm fires on that very tick rather than waiting out another
   * window. That is what keeps the never-wedge backstop's latency bounded.
   *
   * @param tipVersion the current adopted-tip version (advances whenever WE adopt)
   * @param busy whether the node is under diffusion load (a non-empty mempool)
   * @param corroborated whether block evidence says the frozen tip is a real stall rather than
   *     ordinary inter-block variance (see {@code MultiPeerFollower.livenessCorroborated})
   * @param nowMillis the monotonic watchdog clock (see {@code MultiPeerFollower.watchdogNowMillis})
   */
  boolean stalled(long tipVersion, boolean busy, boolean corroborated, long nowMillis) {
    if (tipVersion != lastTipVersion || !busy) {
      // The tip advanced (consensus IS progressing — healthy, even under load) OR the node is idle
      // (empty mempool — a quiet net, not a self-inflicted stall) → (re)start the run; no fire.
      lastTipVersion = tipVersion;
      busySinceMillis = nowMillis;
      return false;
    }
    // Busy AND the tip has stayed frozen since busySinceMillis. Fire once the window has elapsed,
    // then re-arm so a sustained stall alarms at most once per window (not every tick).
    boolean windowElapsed = nowMillis - busySinceMillis > windowMillis;
    boolean rearmed = lastFireMillis == Long.MIN_VALUE || nowMillis - lastFireMillis > windowMillis;
    if (windowElapsed && rearmed && corroborated) {
      lastFireMillis = nowMillis;
      return true;
    }
    return false;
  }

  /**
   * How long the current frozen-and-busy run has persisted (millis) — for the alarm's "consensus
   * stalled Ts". Measured from the start of the continuous run, so it keeps growing across re-fires
   * rather than resetting to zero on each alarm.
   */
  long stalledForMillis(long nowMillis) {
    return nowMillis - busySinceMillis;
  }
}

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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The shared, reversible <b>tx-diffusion shed switch</b> that links the {@link LivenessWatchdog}
 * (#23) to every outbound TxSubmission2 serve path. When the follow loop detects a self-inflicted
 * consensus stall — the adopted tip frozen while the node is busy diffusing — it {@link
 * #engage(long) engages} this switch; each per-peer {@code MempoolTxProvider} reads {@link
 * #shedding()} and, while it is set, announces/serves NOTHING to its peer, so the diffusion load
 * that was starving consensus is paused. Once the tip advances (or the mempool drains) the follow
 * loop {@link #release() releases} it and diffusion resumes — the shed is always temporary and
 * reversible, never a permanent throttle.
 *
 * <p><b>One shared instance, many readers.</b> One controller is created at the composition root
 * and handed BOTH to the follower's health loop (the single writer that engages/releases) and, as a
 * {@code BooleanSupplier}-shaped {@link #shedding()} read, to every {@code MempoolTxProvider}
 * (potentially dozens of tx-diffuse virtual threads). It is therefore fully thread-safe: the flag
 * is an {@link AtomicBoolean} so a reader on any virtual thread observes the writer's
 * engage/release without tearing, and the counters are lock-free.
 *
 * <p><b>Conservative by default.</b> A follow that wires no controller simply never sheds (the
 * providers get a constant {@code () -> false}); a wired controller starts <em>released</em>, so it
 * can only ever stall diffusion after the watchdog has fired on a sustained, busy, frozen-tip stall
 * — it can never wrongly throttle a healthy node.
 */
public final class LivenessShedController {

  /** The shed flag — false (diffusion flowing) until the watchdog engages it. */
  private final AtomicBoolean shedding = new AtomicBoolean(false);

  /** How many times the shed has been engaged (observability — a monotone incident count). */
  private final AtomicLong engagements = new AtomicLong();

  /** The watchdog-clock instant of the most recent engagement (0 until first engaged). */
  private volatile long engagedAtMillis;

  /** Whether tx-diffusion is currently being shed (read by every {@code MempoolTxProvider}). */
  public boolean shedding() {
    return shedding.get();
  }

  /**
   * Engage the shed (pause tx-diffusion). Idempotent: a second engage while already shedding is a
   * no-op and returns {@code false}, so the follow loop can call it every fire without double
   * counting.
   *
   * @return {@code true} iff this call transitioned released → shedding (a fresh incident)
   */
  public boolean engage(long nowMillis) {
    if (shedding.compareAndSet(false, true)) {
      engagedAtMillis = nowMillis;
      engagements.incrementAndGet();
      return true;
    }
    return false;
  }

  /**
   * Release the shed (resume tx-diffusion). Idempotent: releasing an already-released switch is a
   * no-op and returns {@code false}.
   *
   * @return {@code true} iff this call transitioned shedding → released (diffusion just resumed)
   */
  public boolean release() {
    return shedding.compareAndSet(true, false);
  }

  /** The monotone count of shed engagements since construction (observability). */
  public long engagements() {
    return engagements.get();
  }

  /**
   * The watchdog-clock instant of the most recent engagement, or 0 if never engaged
   * (observability). Whatever clock the follow loop drives the liveness watchdog on — monotonic
   * millis since BEAN-ADR-20260817-20 — so it is a relative instant, not a timestamp.
   */
  public long engagedAtMillis() {
    return engagedAtMillis;
  }
}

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

import java.util.Locale;

/**
 * P3.2 (6.3): the <b>producer-side relay-egress health</b> for one configured {@code --relay}. The
 * producer dials its relay ({@link RelayUpstreamClient}) and serves its chain over that
 * upstream link; this shared, thread-safe holder makes the link's liveness answerable from a log
 * line instead of a {@code netstat} hunt — the exact blind spot behind P0.2 (a rejected v1 cert
 * leaves the egress silently dead, so forged blocks never fan out through the relay swarm).
 *
 * <p>It carries three things the {@link RelayUpstreamClient} serve loop updates: whether an egress
 * session is currently {@code connected}, the {@code lastServedBlockNo} (the tip block number we
 * are offering the relay over an established session), and the age of that served tip (how long
 * since it last advanced — a stale served tip on an UP link is a backhaul stall). When the link is
 * down it tracks how long it has been down and why, and {@link #heartbeatLine} raises a named ALARM
 * once the downtime crosses a threshold.
 *
 * <p>Reference: {@code cardano-node}'s {@code TraceLabelPeer} attaches per-peer liveness to the
 * trace; this is the bean-idiomatic per-relay equivalent — a small immutable-ish value with a pure
 * {@link #heartbeatLine} renderer, so the format is unit-testable without a live TCP round trip.
 *
 * <p><b>Thread-safety.</b> The serve loop updates this from its own virtual thread; the transition
 * fields ({@code connected}/{@code downSinceNanos}) mutate under {@code this} monitor so a state
 * change is atomic, and the read paths ({@link #heartbeatLine}/accessors) read {@code volatile}
 * fields. A documented, per-relay confined mutable instance — never static state.
 */
public final class RelayEgressStatus {

  /** Sentinel: no timestamp captured yet (never served / never transitioned). */
  private static final long UNSET = Long.MIN_VALUE;

  private final String host;
  private final int port;

  private volatile boolean connected;
  private volatile long lastServedBlockNo = -1;
  private volatile long lastServedNanos = UNSET; // when lastServedBlockNo last advanced
  // When the current DOWN period began (boot, or the last drop). Kept across repeated markDown so
  // the reported down-duration is honest; reset only on the connected→disconnected transition.
  private volatile long downSinceNanos;
  private volatile String downReason = "not yet connected";
  // When a served-tip read failure was last logged (UNSET = none since the last good read).
  private long lastTipFailureLogNanos = UNSET;

  /** A fresh status is DOWN since {@code nowNanos} (nothing served, never connected). */
  public RelayEgressStatus(String host, int port, long nowNanos) {
    this.host = host;
    this.port = port;
    this.downSinceNanos = nowNanos;
  }

  /** An egress session came up (authenticated + serving). Clears the down state. */
  public synchronized void markUp(long nowNanos) {
    connected = true;
    downReason = null;
    // Re-anchor the served-tip gauge on this new session: the strict > guard in markServed would
    // otherwise reject the reconnect seed for an unchanged tip and leave the age growing from the
    // previous session (ZD226). The caller seeds the gauge right after.
    lastServedBlockNo = -1;
    lastServedNanos = UNSET;
  }

  /**
   * Record the tip block number we are serving the relay right now. Advancing the block number
   * refreshes the served-tip age; an unchanged block number lets the age grow (a stale served tip
   * on an UP link is the backhaul-stall signal). No-op for a lower/equal block number.
   */
  public void markServed(long blockNo, long nowNanos) {
    if (blockNo > lastServedBlockNo) {
      lastServedBlockNo = blockNo;
      lastServedNanos = nowNanos;
    }
  }

  /**
   * Whether a served-tip read failure should be logged now: true for the first failure after a
   * success (or ever), then at most once per {@code intervalNanos} while it keeps failing (ZD107).
   */
  public synchronized boolean tipFailureLogDue(long nowNanos, long intervalNanos) {
    if (lastTipFailureLogNanos == UNSET || nowNanos - lastTipFailureLogNanos >= intervalNanos) {
      lastTipFailureLogNanos = nowNanos;
      return true;
    }
    return false;
  }

  /** A served-tip read succeeded: the next failure is a fresh one and logs at once. */
  public synchronized void tipReadOk() {
    lastTipFailureLogNanos = UNSET;
  }

  /**
   * The egress dropped (or a connect attempt failed) for {@code reason}. Records the reason and, on
   * the first transition into DOWN, stamps the down-since instant; a later markDown while already
   * down keeps the original instant so the down-duration is cumulative and honest.
   */
  public synchronized void markDown(String reason, long nowNanos) {
    if (connected) {
      connected = false;
      downSinceNanos = nowNanos;
    }
    downReason = reason;
  }

  public boolean connected() {
    return connected;
  }

  public long lastServedBlockNo() {
    return lastServedBlockNo;
  }

  /**
   * Milliseconds since the served tip last advanced or the egress last (re)connected (the age
   * re-anchors on every {@link #markUp}), or {@code -1} if nothing has been served.
   */
  public long lastServedAgeMillis(long nowNanos) {
    return lastServedNanos == UNSET ? -1 : (nowNanos - lastServedNanos) / 1_000_000L;
  }

  /** True iff the egress has been continuously DOWN for longer than {@code thresholdMillis}. */
  public boolean alarmed(long thresholdMillis, long nowNanos) {
    return !connected && (nowNanos - downSinceNanos) / 1_000_000L > thresholdMillis;
  }

  /**
   * The one-line, greppable heartbeat. UP: {@code 📤 relay-egress host:port UP served=<blk>
   * age=<s>s}. DOWN: {@code 📤 relay-egress host:port DOWN reason=<r> (down <s>s)}, with a named
   * {@code ⚠ ALARM} suffix once the downtime passes {@code alarmThresholdMillis} — so a dead egress
   * (P0.2 v1-cert reject, a backhaul stall) is a self-announcing log line.
   */
  public String heartbeatLine(long nowNanos, long alarmThresholdMillis) {
    if (connected) {
      long ageMs = lastServedAgeMillis(nowNanos);
      String served = lastServedBlockNo < 0 ? "-" : Long.toString(lastServedBlockNo);
      String age = ageMs < 0 ? "n/a" : (ageMs / 1000L) + "s";
      return String.format(
          Locale.ROOT, "📤 relay-egress %s:%d UP served=%s age=%s", host, port, served, age);
    }
    long downS = (nowNanos - downSinceNanos) / 1_000_000_000L;
    String alarm =
        alarmed(alarmThresholdMillis, nowNanos)
            ? " ⚠ ALARM (no established egress — forged blocks not fanning out via this relay)"
            : "";
    return String.format(
        Locale.ROOT,
        "📤 relay-egress %s:%d DOWN reason=%s (down %ds)%s",
        host,
        port,
        downReason,
        downS,
        alarm);
  }
}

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

import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import java.time.Duration;
import java.util.Optional;

/**
 * Glue between a periodic KeepAlive prober and the shared {@link RttTracker}: probe a peer once,
 * record the measured RTT, and format the per-peer RTT log line. Shared by the single-peer {@code
 * NodeFollower} and the multi-peer {@code MultiPeerFollower} provers so the measure→record→log wire
 * is written once.
 */
final class KeepAliveRtt {

  private KeepAliveRtt() {}

  /**
   * Which end of the connection we are, from this node's point of view — the inbound-vs-outbound
   * split that the RTT log surfaces. The provers here all <b>dial out</b>, so they are {@link
   * #OUTBOUND}; an outbound dial may itself traverse the operator's reverse SSH forward to reach a
   * tunnelled relay. An {@link #INBOUND} peer is one that dialed us (served by the responder side);
   * its RTT — once that side measures it — includes the reverse SSH tunnel, which is the whole point
   * of measuring.
   */
  enum Direction {
    OUTBOUND,
    INBOUND;

    /** Short, log-friendly tag. */
    String tag() {
      return this == OUTBOUND ? "out" : "in";
    }
  }

  /**
   * Probe {@code peerId} once with {@code cookie} and fold the measured RTT into {@code tracker}.
   * Returns the measured RTT so a caller can decide whether to log. Any {@code probeRtt} failure
   * (cookie mismatch, dropped channel) propagates — the caller's loop already handles a thrown probe
   * as a disconnect.
   */
  static Duration probeAndRecord(
      KeepAliveClient keepAlive, RttTracker tracker, String peerId, int cookie) {
    Duration rtt = keepAlive.probeRtt(cookie);
    tracker.record(peerId, rtt);
    return rtt;
  }

  /**
   * Format a per-peer RTT log line, e.g. {@code [keepalive] out 1.2.3.4:3001 rtt=12.3ms
   * (ewma 11.8ms)} — the latest sample plus the smoothed value, tagged with the direction so the
   * inbound (SSH-tunnelled) peers are distinguishable from outbound dials once both are measured.
   */
  static String logLine(Direction direction, String peerId, RttTracker tracker) {
    Optional<Duration> last = tracker.last(peerId);
    Optional<Duration> ewma = tracker.smoothed(peerId);
    return "[keepalive] "
        + direction.tag()
        + " "
        + peerId
        + " rtt="
        + last.map(KeepAliveRtt::millis).orElse("?")
        + " (ewma "
        + ewma.map(KeepAliveRtt::millis).orElse("?")
        + ")";
  }

  /** Render a duration as milliseconds with one decimal place (e.g. {@code 12.3ms}). */
  private static String millis(Duration d) {
    return String.format("%.1fms", d.toNanos() / 1_000_000.0);
  }
}

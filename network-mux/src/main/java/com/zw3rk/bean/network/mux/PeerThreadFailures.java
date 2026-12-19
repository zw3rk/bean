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
package com.zw3rk.bean.network.mux;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * WS78 — what an unhandled failure on a <b>per-connection</b> thread does: it ends that peer's
 * connection, is counted per thread role ({@code bean_peer_thread_failures_total} on {@code
 * /metrics}), and is logged with the peer and the cause. The rest of the node keeps running.
 *
 * <p><b>Upstream.</b> "Whenever a mini-protocol throws an exception, the bearer is closed"
 * (ouroboros-network {@code ouroboros-network-1.2.0.0} {@code
 * framework/lib/Ouroboros/Network/RethrowPolicy.hs:14-18}). The connection handler then applies the
 * rethrow policy ({@code ConnectionHandler.hs:292-307}); an exception that no policy names is
 * {@code ShutdownPeer} ({@code RethrowPolicy.hs:69-70, 95-103}), which ends only that connection.
 * Before WS78 such a thread here died with a stderr line, and a non-essential responder left its
 * bearer up with that mini-protocol dead (WS77, the TxSubmission2 ingest responder).
 *
 * <p>Each thread gets a handler from {@link #endsConnection} or {@link #endsConnectionOnError} as
 * its uncaught-exception handler. The handler runs on the dying thread after its body has thrown.
 * The role label is a fixed name per kind of thread, never a peer address, so the metric's label
 * set stays bounded; the peer is in the log line.
 *
 * <p>Process-wide by design, like {@code TxIngestActivity.shared()}: the counts are one registry
 * read per scrape, and the handlers are created where the threads are, with no wiring.
 */
public final class PeerThreadFailures {

  private static final System.Logger LOG = System.getLogger(PeerThreadFailures.class.getName());

  private static final PeerThreadFailures SHARED = new PeerThreadFailures();

  private final ConcurrentHashMap<String, LongAdder> byRole = new ConcurrentHashMap<>();

  PeerThreadFailures() {}

  /** The process-wide registry every handler counts into, and {@code /metrics} reads. */
  public static PeerThreadFailures shared() {
    return SHARED;
  }

  /**
   * The handler of a per-connection thread: any {@link Throwable} its body does not handle closes
   * {@code mux} (ending the connection), is counted under {@code role}, and is logged with the
   * mux's peer label.
   */
  public static Thread.UncaughtExceptionHandler endsConnection(String role, Mux mux) {
    return (t, e) -> SHARED.recordConnectionFailure(role, mux.peerLabel(), e, mux::close);
  }

  /**
   * As {@link #endsConnection(String, Mux)}, for a thread that owns a connection before (or
   * without) a {@link Mux}: closing {@code connection} ends it.
   */
  public static Thread.UncaughtExceptionHandler endsConnection(
      String role, String peer, AutoCloseable connection) {
    return (t, e) -> SHARED.recordConnectionFailure(role, peer, e, connection);
  }

  /**
   * The handler of a <b>non-essential</b> responder (TxSubmission2, the Leios relay responders): an
   * {@link Error} ends the connection, as {@link #endsConnection(String, Mux)}; a {@link
   * RuntimeException} — a bad message from the peer — ends only this mini-protocol and the bearer
   * keeps serving, the documented MUX-W2 exception ({@code RelayServer.startNonFatalResponder}). It
   * is still counted and logged.
   *
   * <p>The {@link RuntimeException} half is a deliberate difference from upstream, which closes the
   * bearer on any mini-protocol exception ({@code RethrowPolicy.hs:14-18}): BEAN-ADR-20260817-01
   * ({@code lode/reports/2026-08-17-adversarial-review-post-e39230ff2.md}) — an ingest verdict must
   * not collapse the bearer that carries the producer's block egress. Kept by the owner on
   * 2026-10-01 (WS81 item 2).
   */
  public static Thread.UncaughtExceptionHandler endsConnectionOnError(String role, Mux mux) {
    return (t, e) -> {
      if (e instanceof RuntimeException) {
        SHARED.recordProtocolEnded(role, mux.peerLabel(), e);
      } else {
        SHARED.recordConnectionFailure(role, mux.peerLabel(), e, mux::close);
      }
    };
  }

  /**
   * The same per-connection failure, caught where it happened rather than on a dying thread: the
   * failure came back to a node-wide thread from per-connection work it handed off (a peer's body
   * fetch on its pool), so that thread goes on and only the peer's connection ends.
   */
  public static void connectionFailed(
      String role, String peer, Throwable cause, AutoCloseable connection) {
    SHARED.recordConnectionFailure(role, peer, cause, connection);
  }

  /**
   * As {@link #connectionFailed} for a caller that logs the failure itself (rate-limited, ZD224
   * tx-diffuse): node-wide faults still halt, the failure is counted per role and the connection is
   * closed, but no per-failure ERROR line with a stack is written here.
   */
  public static void connectionFailedQuietly(
      String role, String peer, Throwable cause, AutoCloseable connection) {
    SHARED.recordConnectionFailureQuietly(role, peer, cause, connection);
  }

  void recordConnectionFailureQuietly(
      String role, String peer, Throwable cause, AutoCloseable connection) {
    NodeFatal.failIfNodeWide(role + " on " + peer, cause);
    count(role);
    quarantined(role, peer, cause);
    try {
      connection.close();
    } catch (Throwable closeFailed) {
      // best effort; the caller's own log line names the failure
    }
  }

  /**
   * Count, log, and close: the per-connection failure path. Closing is best effort; a close that
   * throws is logged with the failure, and the count is taken first so even an {@link
   * OutOfMemoryError} while logging is counted.
   */
  void recordConnectionFailure(
      String role, String peer, Throwable cause, AutoCloseable connection) {
    // WS81 item 3: a storage failure is node-wide even here (NodeFatal.failIfNodeWide); the rest of
    // this method runs only when the halt is not armed.
    NodeFatal.failIfNodeWide(role + " on " + peer, cause);
    count(role);
    String closeOutcome;
    try {
      connection.close();
      closeOutcome = "closed the connection";
    } catch (Throwable closeFailed) {
      closeOutcome = "closing the connection failed too (" + NodeFatal.describe(closeFailed) + ")";
    }
    try {
      LOG.log(
          System.Logger.Level.ERROR,
          "[peer-thread] "
              + role
              + " on "
              + peer
              + " died: "
              + NodeFatal.describe(cause)
              + quarantined(role, peer, cause)
              + " — "
              + closeOutcome
              + "; the node keeps running (bean_peer_thread_failures_total{thread=\""
              + role
              + "\"})",
          cause);
    } catch (Throwable logFailed) {
      // counted and closed; nothing else to do
    }
  }

  /** A non-essential responder ended on a {@link RuntimeException}: count and log, bearer kept. */
  void recordProtocolEnded(String role, String peer, Throwable cause) {
    NodeFatal.failIfNodeWide(role + " on " + peer, cause); // WS81 item 3, as above
    count(role);
    try {
      LOG.log(
          System.Logger.Level.WARNING,
          "[peer-thread] "
              + role
              + " on "
              + peer
              + " ended: "
              + NodeFatal.describe(cause)
              + quarantined(role, peer, cause)
              + " — this mini-protocol only; the bearer keeps serving (non-essential responder)"
              + " (bean_peer_thread_failures_total{thread=\""
              + role
              + "\"})");
    } catch (Throwable logFailed) {
      // counted; nothing else to do
    }
  }

  /**
   * OWNER 2026-12-18: bytes a failure carries ({@link Quarantine#attach}) are quarantined; the
   * suffix names the file for the log line. Empty when nothing is carried. Never throws.
   */
  private static String quarantined(String role, String peer, Throwable cause) {
    try {
      return Quarantine.quarantineCarried(cause, role, "peer-thread", peer)
          .map(r -> " [" + r.describe() + "]")
          .orElse("");
    } catch (RuntimeException e) {
      return "";
    }
  }

  private void count(String role) {
    byRole.computeIfAbsent(role, r -> new LongAdder()).increment();
  }

  /** Failures per role, sorted by role (a stable exposition order). */
  public Map<String, Long> counts() {
    Map<String, Long> out = new TreeMap<>();
    byRole.forEach((role, n) -> out.put(role, n.sum()));
    return out;
  }

  /** Failures under {@code role} so far (0 when none). */
  public long failures(String role) {
    LongAdder n = byRole.get(role);
    return n == null ? 0 : n.sum();
  }
}

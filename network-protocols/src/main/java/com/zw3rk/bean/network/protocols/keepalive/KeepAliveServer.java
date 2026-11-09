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
package com.zw3rk.bean.network.protocols.keepalive;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;

/**
 * Responder side of KeepAlive (mini-protocol 8): echo each peer's probe cookie so the peer's
 * liveness timer is satisfied and it does not drop us (~60s). Without this a relay's inbound peers
 * go unanswered and disconnect. Run {@link #run} on its own (virtual) thread; it returns when the
 * peer says it is done or the channel closes.
 */
public final class KeepAliveServer {

  /**
   * Client-agency idle timeout (upstream {@code timeLimitsKeepAlive SingClient = Just 97}): a peer
   * that holds agency (owes us a probe) must speak within this window or {@link #run} exits,
   * letting the connection supervisor tear the unresponsive peer down. Overridable via {@code
   * -Dcardano.bean.keepalive.serverIdleTimeoutMillis}; {@code <= 0} means untimed.
   */
  public static final long DEFAULT_IDLE_TIMEOUT_MILLIS = 97_000L;

  /**
   * The effective idle timeout: the system property above, or {@link #DEFAULT_IDLE_TIMEOUT_MILLIS}.
   */
  static long defaultIdleTimeoutMillis() {
    Long override = Long.getLong("cardano.bean.keepalive.serverIdleTimeoutMillis");
    return override == null ? DEFAULT_IDLE_TIMEOUT_MILLIS : override;
  }

  /**
   * Milliseconds to nanoseconds, saturating (ZD149). The plain product wraps negative for an
   * override above ~9.2e12 ms, and a non-positive timeout means "untimed" to {@code
   * MuxChannel.receive}. A huge override therefore clamps to a very long (~146 years) but still
   * finite deadline; the clamp stays below {@code Long.MAX_VALUE} so {@code nanoTime() + timeout}
   * cannot overflow either. A non-positive input stays "untimed" (0).
   */
  static long millisToNanos(long millis) {
    if (millis <= 0) {
      return 0L;
    }
    long max = Long.MAX_VALUE / 2;
    return millis > max / 1_000_000L ? max : millis * 1_000_000L;
  }

  private final MuxChannel channel;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final long idleTimeoutMillis;
  private final int maxRounds;

  public KeepAliveServer(MuxChannel channel) {
    this(channel, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so a malformed / out-of-protocol KeepAlive message from this peer is logged with
   * its identity and counted).
   */
  public KeepAliveServer(MuxChannel channel, String peer, ProtocolViolationLog violations) {
    this(channel, peer, violations, defaultIdleTimeoutMillis());
  }

  /**
   * As above, with an explicit client-agency idle timeout in milliseconds ({@code <= 0} means
   * untimed: block without a deadline).
   */
  public KeepAliveServer(
      MuxChannel channel, String peer, ProtocolViolationLog violations, long idleTimeoutMillis) {
    this(channel, peer, violations, idleTimeoutMillis, KeepAliveValidation.MAX_ROUNDS);
  }

  /**
   * As above, with an explicit bound on the answered probes (NET26-1). Package-visible so the bound
   * is unit-tested directly; production uses {@link KeepAliveValidation#MAX_ROUNDS}.
   */
  KeepAliveServer(
      MuxChannel channel,
      String peer,
      ProtocolViolationLog violations,
      long idleTimeoutMillis,
      int maxRounds) {
    this.channel = channel;
    this.peer = peer;
    this.violations = violations;
    this.idleTimeoutMillis = idleTimeoutMillis;
    this.maxRounds = maxRounds;
  }

  /** Answer probes until the peer is done or the channel closes. */
  public void run() {
    try {
      serve();
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (RuntimeException violation) {
      // F1: malformed / out-of-protocol message from the untrusted peer — end cleanly (MUX-W2),
      // attributing the violation to the peer so it is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "keep-alive", violation);
    }
  }

  /**
   * NET26-1: the responder loop — answer probes until the peer is done or the channel closes, and
   * enforce {@link KeepAliveValidation#MAX_ROUNDS}: once {@code rounds >= maxRounds} the protocol
   * ends with a {@link ProtocolException} instead of serving an unbounded session. The probe that
   * reaches the bound is still answered; {@code run} converts the throw into the clean
   * violation-attributed end above.
   */
  void serve() {
    int rounds = 0;
    while (true) {
      KeepAlive.Request request =
          idleTimeoutMillis > 0
              ? channel.receive(KeepAlive::decodeRequest, millisToNanos(idleTimeoutMillis))
              : channel.receive(KeepAlive::decodeRequest);
      switch (request) {
        case KeepAlive.Request.Probe probe -> {
          channel.send(KeepAlive.response(probe.cookie()));
          if (++rounds >= maxRounds) {
            throw new ProtocolException(
                "keep-alive: peer exceeded " + maxRounds + " answered probes");
          }
        }
        case KeepAlive.Request.Done ignored -> {
          return;
        }
      }
    }
  }
}

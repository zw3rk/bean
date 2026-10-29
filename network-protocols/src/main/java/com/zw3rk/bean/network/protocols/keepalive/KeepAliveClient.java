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
import java.time.Duration;
import java.util.function.LongSupplier;

/** Initiator side of KeepAlive: send a cookie and expect it echoed back. */
public final class KeepAliveClient {

  private static final System.Logger LOG = System.getLogger(KeepAliveClient.class.getName());

  /**
   * Default per-probe response deadline: once we have sent {@code MsgKeepAlive} the peer holds
   * agency and owes us a {@code MsgKeepAliveResponse}; if it does not arrive within this window the
   * peer is treated as hung and the probe fails (a transport-level {@link
   * com.zw3rk.bean.network.mux.MuxException}). 60 s matches ouroboros-network's {@code
   * timeLimitsKeepAlive} — {@code ServerAgency TokServer = Just 60} (KeepAlive/Codec.hs) — i.e. the
   * response-time limit while the server holds agency. Without a deadline a peer that accepts the
   * probe but never replies would block the probing (virtual) thread forever.
   */
  public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(60);

  private final MuxChannel channel;

  /** The per-probe response deadline; see {@link #DEFAULT_RESPONSE_TIMEOUT}. */
  private final Duration responseTimeout;

  /**
   * Nanosecond clock the round-trip is timed against — {@link System#nanoTime} in production, a
   * scripted source in tests so a "known delay" between the send and the validated response is
   * asserted deterministically (without a wall-clock sleep). {@code nanoTime} is the right source:
   * it is monotonic and unaffected by wall-clock adjustments, so the difference of two readings is
   * a sound elapsed-time measurement.
   */
  private final LongSupplier nanoClock;

  public KeepAliveClient(MuxChannel channel) {
    this(channel, DEFAULT_RESPONSE_TIMEOUT, System::nanoTime);
  }

  /**
   * As {@link #KeepAliveClient(MuxChannel)} but with an explicit per-probe response deadline (the
   * window a peer that holds agency has to answer our probe before it is treated as hung). A
   * non-positive duration disables the deadline (blocking waits, the prior behaviour).
   */
  public KeepAliveClient(MuxChannel channel, Duration responseTimeout) {
    this(channel, responseTimeout, System::nanoTime);
  }

  /**
   * Test seam: inject the response deadline and the nanosecond clock used to time the round-trip.
   */
  KeepAliveClient(MuxChannel channel, Duration responseTimeout, LongSupplier nanoClock) {
    this.channel = channel;
    this.responseTimeout = responseTimeout;
    this.nanoClock = nanoClock;
  }

  /**
   * Send a keep-alive with {@code cookie} and return the cookie the peer echoes. Also serves as a
   * round-trip-time probe to keep the bearer warm; use {@link #probeRtt} when the measured RTT is
   * wanted.
   */
  public int probe(int cookie) {
    return measure(cookie).echoed();
  }

  /**
   * Send a keep-alive with {@code cookie}, validate the echoed cookie, and return the measured
   * round-trip time — the interval between handing the probe to the bearer and decoding the
   * validated response. The provers call this on the outbound peers we dial, so it is the direct
   * round-trip to that upstream; it does NOT traverse (or measure) the inbound reverse-SSH-forward
   * tunnel. The cookie-mismatch contract is unchanged: a wrong echo is a {@link ProtocolException}.
   *
   * @return the measured RTT
   * @throws ProtocolException if the peer echoes the wrong cookie
   */
  public Duration probeRtt(int cookie) {
    return measure(cookie).rtt();
  }

  /**
   * Busy-link tolerance for {@link #probeRttTolerant}.
   *
   * @param softDeadline the response time after which a probe counts as <em>late</em>; a late
   *     probe is only fatal if the link is also silent
   * @param silenceBound a late probe fails once the peer has sent no SDU at all (any mini-protocol)
   *     for this long
   * @param hardLimit a probe unanswered this long fails even while the peer keeps sending (its
   *     KeepAlive responder is broken)
   * @param slice how long each internal wait on the channel lasts before the policy is re-checked
   */
  public record Tolerance(
      Duration softDeadline, Duration silenceBound, Duration hardLimit, Duration slice) {}

  /**
   * As {@link #probeRtt}, but tolerant of a busy link. A bulk transfer ahead of the response on the
   * same bearer (an EB closure, a block batch) delays it; the strict deadline of {@link
   * #probeRtt} then closes a healthy link. Here a response later than {@code
   * tolerance.softDeadline()} is logged at WARNING (with its RTT) and the wait continues as long as
   * the peer keeps delivering SDUs, i.e. {@code lastLinkIngressNanos} (a {@link System#nanoTime}
   * reading, see {@code Mux.lastIngressNanos}) stays within {@code tolerance.silenceBound()}. A
   * peer silent for that long, or one that never answers within {@code tolerance.hardLimit()}, is
   * still dropped with a {@link MuxException}.
   */
  public Duration probeRttTolerant(
      int cookie, LongSupplier lastLinkIngressNanos, Tolerance tolerance) {
    long startNanos = nanoClock.getAsLong();
    channel.send(KeepAlive.keepAlive(cookie));
    boolean late = false;
    int echoed;
    while (true) {
      try {
        echoed = channel.receive(KeepAlive::decodeResponse, tolerance.slice().toNanos());
        break;
      } catch (MuxException waiting) {
        if (channel.isClosed()) {
          throw waiting;
        }
        long now = nanoClock.getAsLong();
        long elapsed = now - startNanos;
        if (elapsed >= tolerance.hardLimit().toNanos()) {
          throw new MuxException(
              "keep-alive unanswered for "
                  + millis(elapsed)
                  + " ms (hard limit; the peer's keep-alive responder stopped answering?)",
              waiting);
        }
        if (elapsed >= tolerance.softDeadline().toNanos()) {
          long silence = now - lastLinkIngressNanos.getAsLong();
          if (silence >= tolerance.silenceBound().toNanos()) {
            throw new MuxException(
                "keep-alive unanswered for "
                    + millis(elapsed)
                    + " ms and the peer has sent nothing for "
                    + millis(silence)
                    + " ms (dead link)",
                waiting);
          }
          if (!late) {
            late = true;
            warnLate(now, tolerance, silence);
          }
        }
      }
    }
    long elapsedNanos = nanoClock.getAsLong() - startNanos;
    if (echoed != (cookie & 0xFFFF)) {
      throw new ProtocolException("keep-alive cookie mismatch: sent " + cookie + ", got " + echoed);
    }
    if (late) {
      LOG.log(
          System.Logger.Level.INFO,
          "keep-alive RTT " + millis(elapsedNanos) + " ms (late, link recovered)");
    }
    return Duration.ofNanos(elapsedNanos);
  }

  /** At most one late-reply WARNING per {@value #LATE_WARN_INTERVAL_MILLIS} ms per client. */
  private static final long LATE_WARN_INTERVAL_MILLIS = 60_000;

  private long lastLateWarnNanos;
  private boolean warnedLate;
  private int lateSinceWarn;

  private void warnLate(long nowNanos, Tolerance tolerance, long silenceNanos) {
    lateSinceWarn++;
    if (warnedLate && nowNanos - lastLateWarnNanos < LATE_WARN_INTERVAL_MILLIS * 1_000_000L) {
      return;
    }
    warnedLate = true;
    lastLateWarnNanos = nowNanos;
    LOG.log(
        System.Logger.Level.WARNING,
        "keep-alive response late (>"
            + tolerance.softDeadline().toMillis()
            + " ms); link busy, last SDU "
            + millis(silenceNanos)
            + " ms ago - still waiting ("
            + lateSinceWarn
            + " late repl"
            + (lateSinceWarn == 1 ? "y" : "ies")
            + " since the last warning)");
    lateSinceWarn = 0;
  }

  private static long millis(long nanos) {
    return nanos / 1_000_000L;
  }

  /** The internal outcome of one probe: the validated echoed cookie and the round-trip time. */
  private record Probe(int echoed, Duration rtt) {}

  private Probe measure(int cookie) {
    long startNanos = nanoClock.getAsLong();
    channel.send(KeepAlive.keepAlive(cookie));
    // Bounded wait: once the peer holds agency (it owes us the response) it must answer within the
    // response deadline, else it is hung and the bounded receive throws a transport-level
    // MuxException (the dead-peer signal callers — NodeFollower, the relay/sync followers — already
    // treat as a disconnect). A non-positive deadline disables the bound (prior blocking
    // behaviour).
    int echoed = channel.receive(KeepAlive::decodeResponse, responseTimeout.toNanos());
    long elapsedNanos = nanoClock.getAsLong() - startNanos;
    if (echoed != (cookie & 0xFFFF)) {
      throw new ProtocolException("keep-alive cookie mismatch: sent " + cookie + ", got " + echoed);
    }
    return new Probe(echoed, Duration.ofNanos(elapsedNanos));
  }
}

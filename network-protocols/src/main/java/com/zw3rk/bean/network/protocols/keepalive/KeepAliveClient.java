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
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.time.Duration;
import java.util.function.LongSupplier;

/** Initiator side of KeepAlive: send a cookie and expect it echoed back. */
public final class KeepAliveClient {

  private final MuxChannel channel;

  /**
   * Nanosecond clock the round-trip is timed against — {@link System#nanoTime} in production, a
   * scripted source in tests so a "known delay" between the send and the validated response is
   * asserted deterministically (without a wall-clock sleep). {@code nanoTime} is the right source:
   * it is monotonic and unaffected by wall-clock adjustments, so the difference of two readings is a
   * sound elapsed-time measurement.
   */
  private final LongSupplier nanoClock;

  public KeepAliveClient(MuxChannel channel) {
    this(channel, System::nanoTime);
  }

  /** Test seam: inject the nanosecond clock used to time the round-trip. */
  KeepAliveClient(MuxChannel channel, LongSupplier nanoClock) {
    this.channel = channel;
    this.nanoClock = nanoClock;
  }

  /**
   * Send a keep-alive with {@code cookie} and return the cookie the peer echoes.
   * Also serves as a round-trip-time probe to keep the bearer warm; use {@link #probeRtt} when the
   * measured RTT is wanted.
   */
  public int probe(int cookie) {
    return measure(cookie).echoed();
  }

  /**
   * Send a keep-alive with {@code cookie}, validate the echoed cookie, and return the measured
   * round-trip time — the interval between handing the probe to the bearer and decoding the
   * validated response. For an inbound peer reached through a reverse SSH forward this RTT includes
   * the tunnel, so it quantifies that tunnel's latency. The cookie-mismatch contract is unchanged: a
   * wrong echo is a {@link ProtocolException}.
   *
   * @return the measured RTT
   * @throws ProtocolException if the peer echoes the wrong cookie
   */
  public Duration probeRtt(int cookie) {
    return measure(cookie).rtt();
  }

  /**
   * The outcome of one probe: the validated echoed cookie and the round-trip time. Returned so a
   * caller can have both without a second probe (the periodic provers want the RTT; some call sites
   * still want the echoed cookie).
   */
  public record Probe(int echoed, Duration rtt) {}

  /** Convenience overload of {@link #probe} that also reports the RTT — see {@link #measure}. */
  public Probe probeRttResult(int cookie) {
    return measure(cookie);
  }

  private Probe measure(int cookie) {
    long startNanos = nanoClock.getAsLong();
    channel.send(KeepAlive.keepAlive(cookie));
    int echoed = channel.receive(KeepAlive::decodeResponse);
    long elapsedNanos = nanoClock.getAsLong() - startNanos;
    if (echoed != (cookie & 0xFFFF)) {
      throw new ProtocolException("keep-alive cookie mismatch: sent " + cookie + ", got " + echoed);
    }
    return new Probe(echoed, Duration.ofNanos(elapsedNanos));
  }
}

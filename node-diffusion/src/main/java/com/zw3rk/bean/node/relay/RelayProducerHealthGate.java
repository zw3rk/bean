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

import com.zw3rk.bean.network.protocols.Point;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * FAD-11 startup/forge gate for a producer-owned relay: the producer dials the relay's private
 * upstream-listen port (e.g. :4003), but peers pull forged blocks from the relay's public fan-out
 * port (e.g. :3003). Before a relay-backed producer is considered forge-safe, the fan-out endpoint
 * must handshake and prove via ChainSync intersect that it carries the producer's current tip.
 */
public final class RelayProducerHealthGate {

  private RelayProducerHealthGate() {}

  /** One gate evaluation. Healthy means every configured fan-out carries {@code producerTip}. */
  public record Verdict(
      boolean healthy, Point producerTip, List<RelayHealthCheck.Result> results, String detail) {
    public Verdict {
      results = List.copyOf(results);
    }
  }

  public static Verdict check(
      List<String> fanouts, long networkMagic, Point producerTip, Duration probeTimeout) {
    if (fanouts == null || fanouts.isEmpty()) {
      return new Verdict(true, producerTip, List.of(), "no relay-health endpoints configured");
    }
    if (producerTip == null || producerTip.isOrigin()) {
      return new Verdict(false, producerTip, List.of(), "producer tip is origin/unknown");
    }
    List<RelayHealthCheck.Result> results = new ArrayList<>(fanouts.size());
    for (String fanout : fanouts) {
      RelayHealthCheck.Endpoint relay;
      try {
        relay = parseFanout(fanout);
      } catch (RuntimeException malformed) {
        // The gate never throws: a malformed endpoint is an unhealthy verdict with a named cause,
        // not an uncaught exception on the gate thread (ZD228).
        return new Verdict(
            false,
            producerTip,
            results,
            "invalid --relay-health endpoint '" + fanout + "': " + malformed.getMessage());
      }
      results.add(
          RelayHealthCheck.probe("producer", "", relay, networkMagic, producerTip, probeTimeout));
    }
    List<String> bad =
        results.stream()
            .filter(r -> !r.reachable() || !r.carriesOurChain())
            .map(
                r ->
                    r.endpoint()
                        + " reachable="
                        + r.reachable()
                        + " carries="
                        + r.carriesOurChain()
                        + " detail="
                        + r.detail())
            .toList();
    if (bad.isEmpty()) {
      return new Verdict(
          true,
          producerTip,
          results,
          "all configured relay fan-outs carry producer tip slot " + producerTip.slotNo());
    }
    return new Verdict(false, producerTip, results, String.join("; ", bad));
  }

  public static Verdict waitForHealthy(
      List<String> fanouts,
      long networkMagic,
      Supplier<Point> producerTip,
      Duration startupTimeout,
      Duration probeTimeout,
      Duration pollInterval,
      Consumer<String> progressLog) {
    long deadline = System.nanoTime() + RelayHealthCheck.saturatedNanos(startupTimeout);
    Verdict last = new Verdict(false, Point.ORIGIN, List.of(), "relay-health gate not yet checked");
    while (true) {
      last = check(fanouts, networkMagic, producerTip.get(), probeTimeout);
      if (last.healthy()) {
        return last;
      }
      if (progressLog != null) {
        progressLog.accept(last.detail());
      }
      if (System.nanoTime() >= deadline) {
        return new Verdict(
            false,
            last.producerTip(),
            last.results(),
            "relay-health startup timeout after "
                + startupTimeout.toSeconds()
                + "s: "
                + last.detail());
      }
      try {
        Thread.sleep(Math.max(1L, pollInterval.toMillis()));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new Verdict(false, last.producerTip(), last.results(), "interrupted");
      }
    }
  }

  static RelayHealthCheck.Endpoint parseFanout(String endpoint) {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("--relay-health endpoint must be host:port");
    }
    String s = endpoint.trim();
    String host;
    String portText;
    if (s.startsWith("[")) {
      int close = s.indexOf(']');
      if (close <= 1 || close + 2 > s.length() || s.charAt(close + 1) != ':') {
        throw new IllegalArgumentException("--relay-health endpoint must be host:port, got: " + s);
      }
      host = s.substring(1, close);
      portText = s.substring(close + 2);
    } else {
      int colon = s.lastIndexOf(':');
      if (colon <= 0 || colon == s.length() - 1 || s.indexOf(':') != colon) {
        throw new IllegalArgumentException("--relay-health endpoint must be host:port, got: " + s);
      }
      host = s.substring(0, colon);
      portText = s.substring(colon + 1);
    }
    return new RelayHealthCheck.Host(host, Integer.parseInt(portText));
  }
}

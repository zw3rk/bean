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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD107 and ZD227 at their call sites. The earlier tests exercised the helpers only; these fail if
 * the park loop goes back to the un-rate-limited tip read, or if {@code probe} goes back to passing
 * a zero connect timeout (an unbounded connect) to the TCP dial.
 */
final class Regression_zd107_zd227_call_sites_are_wired {

  private static ChainReader failingReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        throw new IllegalStateException("store is closed");
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static int count(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }

  /** (-) ZD107: the park loop's per-tick refresh logs a failing tip read once per relay. */
  @Test
  void theParkLoopRefreshRateLimitsTheServedTipWarning() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    ChainReader failing = failingReader();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      for (int tick = 0; tick < 25; tick++) {
        RelayUpstreamClient.markServed(status, failing);
      }
    } finally {
      System.setErr(saved);
    }
    String log = err.toString();
    assertEquals(1, count(log, "served-tip read failed"), log);
  }

  /** (-) ZD107: the (re)connect seed shares the same per-relay limiter as the park loop. */
  @Test
  void aReconnectSeedAndTheParkLoopShareOneLimiter() {
    RelayEgressStatus status = new RelayEgressStatus("h", 1, 0);
    ChainReader failing = failingReader();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      RelayUpstreamClient.markUp(status, failing);
      for (int tick = 0; tick < 5; tick++) {
        RelayUpstreamClient.markServed(status, failing);
      }
    } finally {
      System.setErr(saved);
    }
    assertEquals(1, count(err.toString(), "served-tip read failed"), err.toString());
  }

  /** (-) ZD227: a zero probe budget must fail promptly, not dial with an unbounded connect. */
  @Test
  @Timeout(10)
  void aZeroDurationProbeOfAnUnroutableAddressFailsPromptly() {
    // TEST-NET-3 (RFC 5737): never routed; a connect there only ends by its timeout.
    RelayHealthCheck.Result result =
        RelayHealthCheck.probe(
            "pool",
            "pool1",
            new RelayHealthCheck.Address(new byte[] {(byte) 203, 0, 113, 1}, 3001),
            164L,
            Point.ORIGIN,
            Duration.ZERO);
    assertFalse(result.reachable(), result.describe());
    assertTrue(result.latencyMillis() < 5_000, "took " + result.latencyMillis() + " ms");
  }
}

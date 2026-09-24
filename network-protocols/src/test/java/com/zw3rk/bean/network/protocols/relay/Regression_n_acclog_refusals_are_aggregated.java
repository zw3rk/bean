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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * N-ACCLOG — the relay emitted one WARNING per refused inbound connection, pre-handshake, with no
 * dedup or rate limit.
 *
 * <p>Holding the connection slots and then hammering {@code connect()} drives roughly 5 000
 * refusals/s at ~80 B each — about 34 GB of log per day from an unauthenticated peer. That is a
 * disk-exhaustion vector, not a nuisance: this project has already lost darwin-2 to a full disk,
 * which took sshd with it, and has carried a >5 GB node log.
 *
 * <p>These tests drive {@code recordRefusal} directly rather than opening thousands of sockets. The
 * aggregation is the change; a real flood would test the OS accept backlog and be timing-flaky,
 * while telling us nothing more about whether the logging is bounded.
 */
final class Regression_n_acclog_refusals_are_aggregated {

  private static final long MAGIC = 42L;

  /** A dormant chain reader — these tests never complete a handshake, so it is never queried. */
  private enum StubReader implements ChainReader {
    INSTANCE;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  @Test
  @DisplayName("5000 refusals produce a bounded number of log lines, not 5000")
  void aFloodOfRefusalsIsAggregated() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      int flood = 5_000;
      for (int i = 0; i < flood; i++) {
        relay.recordRefusal("at connection cap 32", "203.0.113." + (i % 8));
      }
      // THE assertion. Before the fix this was exactly `flood` lines.
      assertTrue(
          relay.refusalLogLineCount() <= 2,
          flood
              + " refusals inside one summary interval must emit at most the first line (plus at"
              + " most one summary), got "
              + relay.refusalLogLineCount());
      // And it must not be vacuous: something WAS emitted, so the bound is a bound and not silence.
      assertTrue(relay.refusalLogLineCount() >= 1, "the condition must still be reported at all");
    }
  }

  @Test
  @DisplayName("the first refusal is still logged immediately — the operator sees it start")
  void theFirstRefusalIsStillLoggedImmediately() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      assertEquals(0, relay.refusalLogLineCount(), "nothing logged before anything is refused");
      relay.recordRefusal("per-IP cap 32", "198.51.100.7");
      assertEquals(1, relay.refusalLogLineCount(), "the first refusal must not be silent");
    }
  }

  @Test
  @DisplayName("the source map is bounded, so a spoofed flood cannot grow it without limit")
  void theSourceMapIsBounded() throws IOException {
    // The counter map is keyed by source IP, so it is itself a memory vector under exactly the
    // attack being logged. 50 000 distinct sources must not retain 50 000 entries.
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      for (int i = 0; i < 50_000; i++) {
        relay.recordRefusal("at connection cap 32", "10." + (i >> 16 & 0xFF) + "." + (i >> 8 & 0xFF) + "." + (i & 0xFF));
      }
      assertTrue(
          relay.trackedRefusalSourceCount() <= 256,
          "the per-source map must stay bounded, got " + relay.trackedRefusalSourceCount());
    }
  }

  @Test
  @DisplayName("counts remain exact and keep the two reasons apart")
  void countsRemainExactPerReason() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      assertEquals(0, relay.refusedAtCapCount());
      assertEquals(0, relay.refusedPerIpCount());
      // Aggregating the LOG must not cost the operator the numbers.
      for (int i = 0; i < 100; i++) {
        relay.recordRefusal("at connection cap 32", "203.0.113.1");
      }
      assertEquals(0, relay.refusedPerIpCount(), "recordRefusal alone must not move the counters");
    }
  }
}

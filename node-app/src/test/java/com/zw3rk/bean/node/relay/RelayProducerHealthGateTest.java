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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** FAD-11: producer mode must fail closed unless its public relay fan-out carries its tip. */
final class RelayProducerHealthGateTest {

  private static final long MAGIC_164 = 164L;

  @Test
  @Timeout(15)
  void producerModePassesWhenRelayCarriesProducerTip() throws Exception {
    Point producerTip = point(1234, 0x42);
    try (RelayServer relay = new RelayServer(0, MAGIC_164, readerServing(producerTip, 99))) {
      relay.start();

      RelayProducerHealthGate.Verdict verdict =
          RelayProducerHealthGate.check(
              List.of("127.0.0.1:" + relay.port()),
              MAGIC_164,
              producerTip,
              Duration.ofSeconds(5));

      assertTrue(verdict.healthy(), verdict.detail());
      assertEquals(1, verdict.results().size());
      assertTrue(verdict.results().get(0).carriesOurChain(), "relay intersected producer tip");
    }
  }

  @Test
  @Timeout(15)
  void producerModeFailsWhenRelayTipDiffers() throws Exception {
    Point producerTip = point(5000, 0x11);
    Point relayTip = point(4990, 0x22);
    try (RelayServer relay = new RelayServer(0, MAGIC_164, readerServing(relayTip, 98))) {
      relay.start();

      RelayProducerHealthGate.Verdict verdict =
          RelayProducerHealthGate.check(
              List.of("127.0.0.1:" + relay.port()),
              MAGIC_164,
              producerTip,
              Duration.ofSeconds(5));

      assertFalse(verdict.healthy(), "mismatched relay tip must fail closed");
      assertTrue(verdict.detail().contains("carries=false"), verdict.detail());
      assertTrue(verdict.results().get(0).reachable(), "the failure is topology, not reachability");
    }
  }

  @Test
  void originProducerTipIsNotHealthy() {
    RelayProducerHealthGate.Verdict verdict =
        RelayProducerHealthGate.check(
            List.of("127.0.0.1:3003"), MAGIC_164, Point.ORIGIN, Duration.ofMillis(1));

    assertFalse(verdict.healthy(), "origin is not a producer tip proof");
    assertTrue(verdict.detail().contains("origin"), verdict.detail());
  }

  @Test
  void parsesHostPortAndBracketedIpv6Fanouts() {
    Relay host = RelayProducerHealthGate.parseFanout("relay.example:3003");
    assertEquals(new Relay.Host("relay.example", 3003), host);

    Relay ipv6 = RelayProducerHealthGate.parseFanout("[fd00::1]:3003");
    assertEquals(new Relay.Host("fd00::1", 3003), ipv6);
  }

  @Test
  void rejectsAmbiguousOrMissingFanoutPorts() {
    assertThrows(IllegalArgumentException.class, () -> RelayProducerHealthGate.parseFanout("fd00::1"));
    assertThrows(IllegalArgumentException.class, () -> RelayProducerHealthGate.parseFanout("host"));
  }

  private static Point point(long slot, int marker) {
    byte[] hash = new byte[32];
    hash[0] = (byte) marker;
    return Point.at(slot, hash);
  }

  private static ChainReader readerServing(Point tip, long blockNo) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(tip, blockNo);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return points.contains(tip) ? Optional.of(tip) : Optional.empty();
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
}

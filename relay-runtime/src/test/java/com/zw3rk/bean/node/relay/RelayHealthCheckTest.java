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
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The relay self-health probe must answer, for a pool's <b>registered</b> relay, "is it reachable
 * and does it carry our chain?" — proven here against a real local {@link RelayServer} (handshake +
 * ChainSync intersect over a TCP socket), with graceful results on unreachable / SRV endpoints.
 */
final class RelayHealthCheckTest {

  private static final long MAGIC = 2L;

  /** A reader whose chain is a single known tip; findIntersect recognises exactly that point. */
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

  @Test
  @Timeout(15)
  void probesALocalRelayAndConfirmsItCarriesOurTip() throws Exception {
    byte[] hash = new byte[32];
    hash[0] = 7;
    Point tip = Point.at(1234, hash);

    try (RelayServer relay = new RelayServer(0, MAGIC, readerServing(tip, 42))) {
      relay.start();
      RelayHealthCheck.Result r =
          RelayHealthCheck.probe(
              "BEAN1",
              "deadbeef",
              new RelayHealthCheck.Host("127.0.0.1", relay.port()),
              MAGIC,
              tip,
              Duration.ofSeconds(5));

      assertTrue(r.reachable(), "the local relay handshakes: " + r.detail());
      assertTrue(r.version() > 0, "a version was negotiated");
      assertTrue(r.carriesOurChain(), "IntersectFound at our tip ⇒ the relay carries our chain");
      assertEquals(1234, r.relayTipSlot(), "reports the relay's tip slot");
      assertEquals(HexFormat.of().formatHex(hash), r.tipHashHex(), "reports the relay's tip hash");
      assertEquals(42L, r.tipBlockNo(), "reports the relay's tip block number");
      assertEquals("127.0.0.1:" + relay.port(), r.endpoint());
    }
  }

  @Test
  @Timeout(15)
  void reportsReachableButNotCarryingWhenTheRelayLacksOurTip() throws Exception {
    byte[] ourHash = new byte[32];
    ourHash[0] = 9;
    Point ourTip = Point.at(5000, ourHash); // a tip the relay does NOT have

    byte[] otherHash = new byte[32];
    otherHash[0] = 1;
    Point relayTip = Point.at(40, otherHash);

    try (RelayServer relay = new RelayServer(0, MAGIC, readerServing(relayTip, 3))) {
      relay.start();
      RelayHealthCheck.Result r =
          RelayHealthCheck.probe(
              "BEAN2",
              "cafe",
              new RelayHealthCheck.Host("127.0.0.1", relay.port()),
              MAGIC,
              ourTip,
              Duration.ofSeconds(5));

      assertTrue(r.reachable(), "still reachable (handshake ok)");
      assertFalse(r.carriesOurChain(), "the relay does not carry our tip");
      assertEquals(40, r.relayTipSlot(), "still learns the relay's own tip from IntersectNotFound");
      assertEquals(
          HexFormat.of().formatHex(otherHash),
          r.tipHashHex(),
          "still learns the relay's own tip hash from IntersectNotFound");
      assertEquals(3L, r.tipBlockNo(), "still learns the relay's own tip block number");
    }
  }

  @Test
  @Timeout(10)
  void unreachableEndpointBecomesAResultNeverThrows() {
    // Port 1 is privileged/closed; the probe must fail closed into a Result.
    RelayHealthCheck.Result r =
        RelayHealthCheck.probe(
            "BEAN3",
            "f00d",
            new RelayHealthCheck.Host("127.0.0.1", 1),
            MAGIC,
            Point.at(1, new byte[32]),
            Duration.ofSeconds(2));

    assertFalse(r.reachable(), "a closed port is unreachable");
    assertFalse(r.carriesOurChain());
    assertEquals("", r.tipHashHex(), "no tip hash on an unreachable endpoint");
    assertEquals(-1L, r.tipBlockNo(), "no tip block number on an unreachable endpoint");
    assertEquals("127.0.0.1:1", r.endpoint());
  }

  @Test
  void mapsRelayKindsToDialableEndpoints() {
    assertEquals(
        Optional.of(List.of("x.zw3rkpool.com", "3001")),
        RelayHealthCheck.hostPort(new RelayHealthCheck.Host("x.zw3rkpool.com", 3001))
            .map(a -> List.of(a[0], a[1])));
    assertEquals(
        Optional.of(List.of("127.0.0.1", "3001")),
        RelayHealthCheck.hostPort(new RelayHealthCheck.Address(new byte[] {127, 0, 0, 1}, 3001))
            .map(a -> List.of(a[0], a[1])));
    assertTrue(
        RelayHealthCheck.hostPort(new RelayHealthCheck.Srv("_cardano._tcp.example.com")).isEmpty(),
        "SRV needs a lookup — not directly dialable");
  }
}

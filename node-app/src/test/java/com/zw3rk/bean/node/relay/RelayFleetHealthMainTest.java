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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.HealthRow;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The unified relay-fleet health probe (package C of the relay-metrics plan) must (a) parse a
 * compact per-network target spec, (b) round-trip its per-machine rows through a TSV wire so the
 * per-machine {@code fly ssh} probes can be aggregated on the dev box, (c) compute each machine's
 * lag against the fleet-leading tip, and (d) render a one-screen fleet table. All of that is pure
 * and tested here; a final case proves the transport end-to-end against a real local {@link
 * RelayServer}, exactly as a peer (or the fleet probe) reaches a machine's localhost.
 */
final class RelayFleetHealthMainTest {

  // --- (a) target-spec parsing ------------------------------------------------

  @Test
  void parsesANetHostPortMagicSpec() {
    Target t = RelayFleetHealthMain.parseTarget("preview:127.0.0.1:3001:2");
    assertEquals("preview", t.net());
    assertEquals("127.0.0.1", t.host());
    assertEquals(3001, t.port());
    assertEquals(2L, t.magic());
  }

  @Test
  void rejectsAMalformedSpec() {
    assertThrows(
        IllegalArgumentException.class, () -> RelayFleetHealthMain.parseTarget("preview:3001"));
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayFleetHealthMain.parseTarget("preview:h:notaport:2"));
  }

  // --- (b) TSV round-trip (per-machine probe -> dev-box aggregate) -------------

  @Test
  void tsvRoundTripsARow() {
    HealthRow r =
        new HealthRow(
            "fra",
            "preview",
            true,
            14,
            1234L,
            "aabbccdd11223344aabbccdd11223344aabbccdd11223344aabbccdd112233",
            99L,
            -1L,
            false,
            7,
            42L,
            "reachable, ok tip");
    Optional<HealthRow> back = RelayFleetHealthMain.parseTsv(RelayFleetHealthMain.toTsv(r));
    assertTrue(back.isPresent(), "a ROW line parses back");
    HealthRow p = back.get();
    assertEquals("fra", p.region());
    assertEquals("preview", p.net());
    assertTrue(p.reachable());
    assertEquals(14, p.version());
    assertEquals(1234L, p.tipSlot());
    assertEquals(
        "aabbccdd11223344aabbccdd11223344aabbccdd11223344aabbccdd112233",
        p.tipHash(),
        "tip hash round-trips over the appended TSV column");
    assertEquals(99L, p.tipBlockNo(), "tip block number round-trips over the appended TSV column");
    assertEquals(7, p.externalPeers());
    assertEquals(42L, p.latencyMillis());
    assertEquals("reachable, ok tip", p.detail());
  }

  @Test
  void tsvRoundTripsAnUnknownTipHashAndBlockNo() {
    // The SRV / handshake-refused / exception paths report "" / -1 for the tip hash + block no;
    // that must round-trip cleanly too (not become a parse failure or a bogus non-empty hash).
    HealthRow r = new HealthRow("fra", "preview", false, 0, -1L, "", -1L, -1L, false, -1, 5L, "");
    Optional<HealthRow> back = RelayFleetHealthMain.parseTsv(RelayFleetHealthMain.toTsv(r));
    assertTrue(back.isPresent());
    assertEquals("", back.get().tipHash());
    assertEquals(-1L, back.get().tipBlockNo());
  }

  @Test
  void parseTsvIgnoresNonRowNoise() {
    // fly ssh banners / blank lines must never become fleet rows.
    assertTrue(RelayFleetHealthMain.parseTsv("").isEmpty());
    assertTrue(RelayFleetHealthMain.parseTsv("Connecting to fdaa:0:1::3 ...").isEmpty());
    assertTrue(RelayFleetHealthMain.parseTsv("ROW\ttoo\tfew\tfields").isEmpty());
  }

  // --- (c) fleet lag ----------------------------------------------------------

  @Test
  void computesLagAgainstThePerNetLeadingTip() {
    List<HealthRow> in =
        List.of(
            row("fra", "preview", true, 100L),
            row("iad", "preview", true, 90L), // 10 behind the fra leader
            row("nrt", "preview", false, -1L), // unreachable: lag stays unknown
            row("fra", "preprod", true, 500L)); // sole preprod machine -> leader, lag 0

    List<HealthRow> out = RelayFleetHealthMain.withFleetLag(in);

    assertEquals(0L, find(out, "fra", "preview").lagSlots(), "the leader is 0 behind itself");
    assertEquals(10L, find(out, "iad", "preview").lagSlots(), "10 slots behind the preview leader");
    assertEquals(-1L, find(out, "nrt", "preview").lagSlots(), "unreachable -> lag unknown");
    assertEquals(0L, find(out, "fra", "preprod").lagSlots(), "the sole preprod machine leads");
  }

  // --- (d) rendered fleet table ----------------------------------------------

  @Test
  void rendersAOneScreenTableWithStatusPerRow() {
    String table =
        RelayFleetHealthMain.aggregate(
            List.of(
                RelayFleetHealthMain.toTsv(
                    new HealthRow(
                        "fra", "preview", true, 14, 100L, "aa11", 7L, -1L, false, 5, 12L, "ok")),
                RelayFleetHealthMain.toTsv(
                    new HealthRow(
                        "iad", "preview", true, 14, 90L, "aa11", 6L, -1L, false, 0, 30L, "ok")),
                RelayFleetHealthMain.toTsv(
                    new HealthRow(
                        "nrt",
                        "preview",
                        false,
                        0,
                        -1L,
                        "",
                        -1L,
                        -1L,
                        false,
                        -1,
                        0L,
                        "unreachable")),
                "a noisy banner line that must be dropped"));

    assertTrue(table.contains("REGION"), "has a header");
    assertTrue(table.contains("TIPHASH"), "has the tip-hash column");
    assertTrue(table.contains("preview"), "lists the network");
    assertTrue(table.contains("fra"), "lists the leader region");
    assertTrue(table.contains("BEHIND"), "flags the machine that trails the leader (iad, +10)");
    assertTrue(table.contains("UNREACHABLE"), "flags the down machine (nrt)");
    assertFalse(table.contains("noisy banner"), "banner noise never leaks into the table");
    assertTrue(table.contains("⑂ FORK"), "aggregate mode always prints the fork section");
    assertTrue(
        table.contains("no forks: all reachable relays agree at each block height"),
        "fra/iad agree on the same hash at their (different) heights -> no fork flagged");
  }

  // --- transport end-to-end (reuses RelayHealthCheck against a real RelayServer)

  @Test
  @Timeout(15)
  void probesALocalRelayAndLearnsItsServedTip() throws Exception {
    byte[] hash = new byte[32];
    hash[0] = 7;
    Point tip = Point.at(1234, hash);

    try (RelayServer relay = new RelayServer(0, 2L, readerServing(tip, 42))) {
      relay.start();
      HealthRow r =
          RelayFleetHealthMain.probe(
              "local",
              new Target("preview", "127.0.0.1", relay.port(), 2L),
              Point.ORIGIN,
              Duration.ofSeconds(5));

      assertTrue(r.reachable(), "the local relay handshakes: " + r.detail());
      assertTrue(r.version() > 0, "a version was negotiated");
      assertEquals(1234L, r.tipSlot(), "learns the relay's served tip slot over ChainSync");
      assertEquals(HexFormat.of().formatHex(hash), r.tipHash(), "learns the relay's tip hash");
      assertEquals(42L, r.tipBlockNo(), "learns the relay's tip block number");
      assertEquals("preview", r.net());
      assertEquals("local", r.region());
    }
  }

  @Test
  @Timeout(10)
  void probeOfAClosedPortBecomesAnUnreachableRowNeverThrows() {
    HealthRow r =
        RelayFleetHealthMain.probe(
            "local",
            new Target("preview", "127.0.0.1", 1, 2L),
            Point.ORIGIN,
            Duration.ofSeconds(2));
    assertFalse(r.reachable(), "a closed port is unreachable");
    assertEquals(-1L, r.tipSlot(), "no served tip on an unreachable machine");
    assertEquals("", r.tipHash(), "no served tip hash on an unreachable machine");
    assertEquals(-1L, r.tipBlockNo(), "no served block number on an unreachable machine");
  }

  // --- helpers ---------------------------------------------------------------

  private static HealthRow row(String region, String net, boolean reachable, long tip) {
    return new HealthRow(
        region, net, reachable, reachable ? 14 : 0, tip, "", -1L, -1L, false, -1, 1L, "");
  }

  private static HealthRow find(List<HealthRow> rows, String region, String net) {
    return rows.stream()
        .filter(r -> r.region().equals(region) && r.net().equals(net))
        .findFirst()
        .orElseThrow();
  }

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
}

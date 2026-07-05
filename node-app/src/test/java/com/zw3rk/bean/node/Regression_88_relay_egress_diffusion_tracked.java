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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.relay.RelayUpstreamClient;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for the measured #88 blind spot: the producer's {@code --relay} egress (the producer →
 * fly-relay upstream link, {@link RelayUpstreamClient}) served the relay a bare {@code
 * ChainDbChainReader}, so a block whose <b>only</b> egress was the relay logged {@code
 * announce=blank,n_pulls=0} in {@code forge-diffusion-<net>.csv} even though it LANDED. A2 wraps
 * the egress-served reader with a {@link DiffusionPath#RELAY_EGRESS}-tagged {@code
 * LoggingChainReader} (via {@link RelayUpstreamClient#egressReader}), so the relay's announce/pull
 * now populate the trailing {@code relay_announce_ms}/{@code relay_n_pulls} columns.
 *
 * <p>These tests drive the <em>production</em> wrap ({@link RelayUpstreamClient#egressReader}) into
 * a real {@link DiffusionTracker} — the exact predicate the plan calls out: a relay-only forge no
 * longer logs blank/0. Deterministic (a mutable nanos clock; no TCP), so the guard can't flake.
 */
final class Regression_88_relay_egress_diffusion_tracked {

  /**
   * A 32-byte block hash (content shared between register and the served Point so they key-match).
   */
  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[0] = (byte) b;
    h[31] = (byte) (b + 1);
    return h;
  }

  /** A minimal reader that serves a block for any point — the egress delegate under wrap. */
  private static final class FakeReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.of(new byte[] {(byte) point.slotNo()}); // present ⇒ a pull fires
    }

    @Override
    public List<byte[]> blockRange(Point from, Point to) {
      return List.of(new byte[] {1});
    }
  }

  @Test
  void relayOnlyEgressForgeRecordsRelayColumnsNotBlank() {
    // The exact blind spot: the ONLY egress is the relay upstream link. Post-A2 the relay columns
    // are populated (relay_announce_ms set, relay_n_pulls >= 1) while the legacy direct columns
    // stay
    // blank/0 (correct — no direct peer diffused it). Pre-A2 this row was announce=blank,n_pulls=0
    // with the relay columns also blank/0 — misleadingly "0 diffusion" for a block that landed.
    AtomicLong now = new AtomicLong();
    List<String> rows = new ArrayList<>();
    DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false);

    byte[] h = hash(0x4b);
    long slot = 115230955L;
    now.set(0); // forge instant
    tracker.register(h, slot, 4398374L);

    // The production egress wrap: exactly what RelayUpstreamClient.serve now hands N2nDuplex.
    ChainReader served =
        RelayUpstreamClient.egressReader(new FakeReader(), "10.0.0.7", 4001, tracker);

    now.set(6_000_000); // +6ms: the relay is rolled the forged header over ChainSync
    served.onServedForward(Point.at(slot, h));
    now.set(11_000_000); // +11ms: the relay pulls the block over BlockFetch
    assertTrue(served.block(Point.at(slot, h)).isPresent(), "the egress wrap serves transparently");

    tracker.flush(HexFormat.of().formatHex(h));

    assertEquals(1, rows.size());
    String[] c = rows.get(0).trim().split(",", -1);
    // P3.2 (6.1) appended two trailing columns (distinct_pulls, first_external_pull_ms) ⇒ 21 now;
    // the relay-egress columns (c[17]/c[18]) this test asserts keep their positions unchanged.
    assertEquals(21, c.length, rows.get(0));
    assertEquals("", c[4], "no direct peer ⇒ legacy announce_ms blank");
    assertEquals("0", c[5], "no direct peer ⇒ legacy n_pulls 0");
    assertEquals("6.000", c[17], "relay_announce_ms is now populated (the relay-egress announce)");
    assertTrue(
        Integer.parseInt(c[18]) >= 1, "relay_n_pulls >= 1 — the blind spot is closed: " + c[18]);
  }

  @Test
  void legacyServeWithoutObserverRecordsNoRelayMetric() {
    // Negative / pre-A2 shape: the legacy egress served a reader NOT wired to the tracker (the bare
    // ChainDbChainReader). Modelled here as an egress wrap fed the NOOP observer — the block is
    // still served transparently, but the tracker records nothing on the relay bucket, so the row
    // is
    // blank/0. This is the behaviour A2 replaces; keeping it as a guard proves the observer wiring
    // —
    // not merely the wrap — is what closes the gap.
    AtomicLong now = new AtomicLong();
    List<String> rows = new ArrayList<>();
    DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false);

    byte[] h = hash(0x77);
    now.set(0);
    tracker.register(h, 1L, 1L);

    ChainReader bare =
        RelayUpstreamClient.egressReader(
            new FakeReader(), "10.0.0.7", 4001, DiffusionObserver.NOOP);
    now.set(6_000_000);
    bare.onServedForward(Point.at(1L, h));
    now.set(11_000_000);
    assertTrue(bare.block(Point.at(1L, h)).isPresent(), "still serves the block transparently");

    tracker.flush(HexFormat.of().formatHex(h));

    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("", c[17], "no observer wired ⇒ relay_announce_ms blank (the pre-A2 blind spot)");
    assertEquals("0", c[18], "no observer wired ⇒ relay_n_pulls 0");
  }

  @Test
  void egressWrapDoesNotDisturbTheDirectColumns() {
    // A block that also reaches a direct peer (legacy path) keeps its direct columns; the egress
    // wrap only ADDS the relay columns. Proves A2 is additive: the relay attribution never steals
    // from announce_ms/n_pulls.
    AtomicLong now = new AtomicLong();
    List<String> rows = new ArrayList<>();
    DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false);

    byte[] h = hash(0x2a);
    long slot = 900L;
    now.set(0);
    tracker.register(h, slot, 12L);

    // A direct peer diffusion (legacy 3-arg calls bucket as direct).
    now.set(4_000_000);
    tracker.onAnnounce(h, slot, "socat:1.2.3.4");
    now.set(9_000_000);
    tracker.onPull(h, slot, "socat:1.2.3.4");

    // The relay egress, via the production wrap.
    ChainReader served =
        RelayUpstreamClient.egressReader(new FakeReader(), "10.0.0.7", 4001, tracker);
    now.set(6_000_000);
    served.onServedForward(Point.at(slot, h));
    now.set(11_000_000);
    served.block(Point.at(slot, h));

    tracker.flush(HexFormat.of().formatHex(h));

    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("4.000", c[4], "direct announce_ms preserved");
    assertEquals("1", c[5], "direct n_pulls preserved");
    assertEquals("6.000", c[17], "relay_announce_ms added independently");
    assertEquals("1", c[18], "relay_n_pulls added independently");
  }
}

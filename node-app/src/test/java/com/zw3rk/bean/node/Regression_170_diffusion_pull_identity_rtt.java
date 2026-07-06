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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;

/**
 * Task #170 / Lat-2 — forge→pull diffusion hop/time telemetry. The block-per-row {@code
 * forge-diffusion-<net>.csv} records <em>when</em> pulls landed but not <em>who</em> pulled or the
 * network RTT to them, so a ~70–200 ms announce→first-pull gap could not be attributed (fly relay
 * egress vs a direct SPO vs an outbound swarm peer) or decomposed into network RTT vs the peer's
 * fetch-decision latency.
 *
 * <p>The fix: {@link DiffusionTracker#onPull} records, per pull, the puller identity, the RTT (read
 * from the EXISTING per-peer {@code RttTracker} — task #49 — via an injected lookup, never a new
 * measurement), and the classified path, and flushes them to a sibling {@code
 * forge-pull-detail-<net>.csv}. This regression pins:
 *
 * <ul>
 *   <li>(a) {@code onPull} records the puller identity + RTT into the per-pull detail;
 *   <li>(b) the detail CSV carries per-pull {@code peer}, {@code pull_ms}, {@code rtt_ms}, {@code
 *       path};
 *   <li>(c) relay-egress vs direct-external vs swarm are classified correctly;
 *   <li>(d) the RTT is sourced from the injected tracker view (an unknown peer ⇒ a blank {@code
 *       rtt_ms}, i.e. the tracker had no sample — the tracker is not bypassed by a fresh clock
 *       read).
 * </ul>
 */
final class Regression_170_diffusion_pull_identity_rtt {

  private static final byte[] HASH = {0x4b, (byte) 0xb3, 0x1f};
  private static final String HASH_HEX = HexFormat.of().formatHex(HASH); // "4bb31f"

  /**
   * A tracker with the auto-flush timer off, a mutable nanos clock, a captured main-row sink and a
   * captured pull-detail sink, and an RTT lookup backed by a fixed map — the stand-in for the
   * shared {@code RttTracker}. A peer absent from the map yields {@link Double#NaN} (unknown / no
   * sample).
   */
  private static final class Fixture {
    final AtomicLong now = new AtomicLong();
    final List<String> rows = new ArrayList<>();
    final List<String> detail = new ArrayList<>();
    final DiffusionTracker tracker;

    Fixture(Map<String, Double> rttByPeer) {
      ToDoubleFunction<String> rttView =
          peer -> rttByPeer.getOrDefault(peer, Double.NaN); // reuse the tracker, never re-measure
      this.tracker =
          DiffusionTracker.forTest(
              now::get, rows::add, detail::add, 30_000, /* autoFlush= */ false, rttView);
    }
  }

  /**
   * Split a detail row into its 8 columns (forged_iso,slot,block_no,hash,pull_ms,peer,rtt_ms,path).
   */
  private static String[] cols(String row) {
    return row.trim().split(",", -1);
  }

  @Test
  void onPullRecordsPullerIdentityAndRttFromTheTracker() {
    // (a) + (b) + (d): a single outbound (swarm) peer pulls; the tracker view knows its RTT.
    Fixture f = new Fixture(Map.of("outbound:1.2.3.4:3001", 12.5));
    f.now.set(0); // forge instant
    f.tracker.register(HASH, 115_230_955L, 4_398_374L);
    f.now.set(70_000_000); // +70ms: the announce→first-pull gap we want to decompose
    f.tracker.onPull(
        HASH, 115_230_955L, "outbound:1.2.3.4:3001", DiffusionPath.OUTBOUND_BIDIRECTIONAL);

    f.tracker.flush(HASH_HEX);

    assertEquals(1, f.detail.size(), "one pull ⇒ one detail row");
    String[] c = cols(f.detail.get(0));
    assertEquals(8, c.length, f.detail.get(0));
    assertEquals("115230955", c[1]); // slot
    assertEquals("4398374", c[2]); // block_no
    assertEquals("4bb31f", c[3]); // hash
    assertEquals("70.000", c[4]); // pull_ms (forge-relative)
    assertEquals("outbound:1.2.3.4:3001", c[5]); // puller identity
    assertEquals("12.500", c[6]); // rtt_ms — sourced from the injected tracker view
    assertEquals("swarm", c[7]); // path
  }

  @Test
  void classifiesRelayVsDirectVsSwarm() {
    // (c): three pulls of the same block over the three paths — relay egress, a direct external SPO
    // (inbound), and an outbound swarm peer — each classified from its label + path.
    Fixture f =
        new Fixture(
            Map.of(
                "relay-egress:149.248.207.219:4001", 3.0,
                "outbound:2.3.4.5:3001", 40.0));
    f.now.set(0);
    f.tracker.register(HASH, 5L, 9L);
    f.now.set(10_000_000); // +10ms: the fly relay egress pulls first
    f.tracker.onPull(HASH, 5L, "relay-egress:149.248.207.219:4001", DiffusionPath.RELAY_EGRESS);
    f.now.set(80_000_000); // +80ms: a direct external SPO pulls (inbound, no probed RTT)
    f.tracker.onPull(HASH, 5L, "inbound:/127.0.0.1:40001", DiffusionPath.SOCAT_INBOUND);
    f.now.set(120_000_000); // +120ms: an outbound swarm peer pulls
    f.tracker.onPull(HASH, 5L, "outbound:2.3.4.5:3001", DiffusionPath.OUTBOUND_BIDIRECTIONAL);

    f.tracker.flush(HASH_HEX);

    assertEquals(3, f.detail.size());
    Map<String, String[]> byPath = new HashMap<>();
    for (String row : f.detail) {
      String[] c = cols(row);
      byPath.put(c[7], c);
    }
    assertTrue(byPath.containsKey("relay"), "relay-egress pull classified as relay");
    assertTrue(byPath.containsKey("ext"), "inbound direct SPO pull classified as ext");
    assertTrue(byPath.containsKey("swarm"), "outbound peer pull classified as swarm");

    assertEquals("relay-egress:149.248.207.219:4001", byPath.get("relay")[5]);
    assertEquals("3.000", byPath.get("relay")[6]); // relay RTT from the tracker
    assertEquals("10.000", byPath.get("relay")[4]); // relay pulled first (+10ms)

    // (d): the direct SPO has NO probed RTT in the tracker (an inbound responder-side peer we never
    // dial) — so rtt_ms is blank, proving the value comes from the tracker, not a fresh local read.
    assertEquals("", byPath.get("ext")[6], "unknown peer ⇒ blank rtt_ms (tracker had no sample)");
    assertEquals("40.000", byPath.get("swarm")[6]);
  }

  @Test
  void pureClassifierMapsLabelsAndPathToTokens() {
    // The classifier is pure + static so it is unit-checkable and shared with the plot's semantics.
    assertEquals(
        "relay", DiffusionTracker.classifyPullPath("relay-egress:1.2.3.4:4001", /* relay= */ true));
    assertEquals(
        "relay",
        DiffusionTracker.classifyPullPath("relay-egress:1.2.3.4:4001", /* relay= */ false),
        "a relay-egress label is relay even without the path flag");
    assertEquals("swarm", DiffusionTracker.classifyPullPath("outbound:2.3.4.5:3001", false));
    assertEquals("ext", DiffusionTracker.classifyPullPath("inbound:/127.0.0.1:40001", false));
    assertEquals(
        "internal",
        DiffusionTracker.classifyPullPath("inbound:/10.2.0.1:5555", false),
        "the WG producer↔relay tunnel is our own internal link, not a network peer");
    assertEquals("unknown", DiffusionTracker.classifyPullPath(null, false));
  }

  @Test
  void detailRowSurvivesTheAppendBeforeRegisterRace() {
    // The #102/FAD-16 append→register race applies to the detail too: a pull that arrives before
    // register() must still yield a detail row (with its identity/rtt/path) after register.
    Fixture f = new Fixture(Map.of("outbound:9.9.9.9:3001", 21.0));
    f.now.set(2_000_000); // pull at +2ms — BEFORE register
    f.tracker.onPull(HASH, 1L, "outbound:9.9.9.9:3001", DiffusionPath.OUTBOUND_BIDIRECTIONAL);
    f.now.set(5_000_000); // register at +5ms (forge baseline)
    f.tracker.register(HASH, 1L, 1L);

    f.tracker.flush(HASH_HEX);

    assertEquals(1, f.detail.size(), "pre-register pull still produces a detail row");
    String[] c = cols(f.detail.get(0));
    assertEquals("outbound:9.9.9.9:3001", c[5]);
    assertEquals("21.000", c[6]);
    assertEquals("swarm", c[7]);
    // A backfilled pull that predates the register baseline clamps to 0, never negative.
    assertEquals("0.000", c[4]);
  }
}

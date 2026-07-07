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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.relay.HeartbeatWavefront.HeartbeatSample;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link HeartbeatWavefront} — the dev-box projection of scraped {@code 💓}
 * heartbeat lines into the per-region convergence series (TW-1d / #180). Synthetic heartbeat TSV
 * lines whose net/region/blk/slot/timestamp are known by construction are parsed + projected to
 * CSV, and the result is asserted exactly (Synthetic ground truth — CLAUDE.md), with no fly/network
 * dependency.
 */
final class HeartbeatWavefrontTest {

  /**
   * A real relay heartbeat line, produced by the production emitter, wrapped as a scraped HB TSV.
   */
  private static String hb(String id, String region, String iso, String net, long slot, long blk) {
    // Build the exact production heartbeat via RelayHeartbeat.Sample so the parser is tested
    // against
    // the real emitted format, not a hand-typed approximation.
    String message =
        new RelayHeartbeat.Sample(
                0L, net, slot, blk, 5L, false, false, RelayHeartbeat.FLEET_MAX_UNKNOWN, 1, 2, 5, 7)
            .logLine();
    return HeartbeatWavefront.toHbTsv(id, region, iso, message);
  }

  @Test
  void parsesAHeartbeatLineIntoItsServedTip() {
    HeartbeatSample s =
        HeartbeatWavefront.parseHeartbeat(
                hb("framachine", "fra", "2022-11-05T12:00:00Z", "preview", 1000000, 50000))
            .orElseThrow();
    assertEquals("preview", s.net());
    assertEquals("fra", s.region());
    assertEquals("framachine", s.machineId());
    assertEquals(50000, s.blockNo());
    assertEquals(1000000, s.slot());
    assertEquals(Instant.parse("2022-11-05T12:00:00Z").toEpochMilli(), s.timestampMillis());
    assertEquals("2022-11-05T12:00:00Z", s.isoTimestamp());
  }

  @Test
  void nonHeartbeatAndMalformedLinesAreDropped() {
    // an OBS arrival line, a bare noise line, a blank, and a bad timestamp all yield empty.
    assertTrue(
        HeartbeatWavefront.parseHeartbeat("OBS\tm\tfra\t📥 [tip-arrival] net=preview").isEmpty());
    assertTrue(HeartbeatWavefront.parseHeartbeat("some fly banner line").isEmpty());
    assertTrue(HeartbeatWavefront.parseHeartbeat(null).isEmpty());
    assertTrue(
        HeartbeatWavefront.parseHeartbeat(
                "HB\tm\tfra\tnot-a-timestamp\t💓 [relay preview] tip blk=1")
            .isEmpty());
    // a well-formed timestamp but a message with no [relay …] marker ⇒ dropped
    assertTrue(
        HeartbeatWavefront.parseHeartbeat("HB\tm\tfra\t2022-11-05T12:00:00Z\tjust noise")
            .isEmpty());
  }

  @Test
  void toleratesFractionalSecondsAndNumericOffsetTimestamps() {
    long z = Instant.parse("2022-11-05T12:00:00Z").toEpochMilli();
    assertEquals(
        z + 123,
        HeartbeatWavefront.epochMillis("2022-11-05T12:00:00.123Z").getAsLong()); // fractional Z
    assertEquals(
        z, HeartbeatWavefront.epochMillis("2022-11-05T12:00:00+00:00").getAsLong()); // offset form
    assertTrue(HeartbeatWavefront.epochMillis("garbage").isEmpty());
  }

  @Test
  void hbCsvProjectsAllRegionsOrderedByTime() {
    // three regions, two ticks each; gru lags a block behind. Interleaved with an OBS + noise line
    // that the heartbeat projection must ignore.
    List<String> lines =
        List.of(
            "OBS\tframachine\tfra\t📥 [tip-arrival] net=preview blk=50000 slot=1 hash=aa via=pull"
                + " tms=1",
            hb("framachine", "fra", "2022-11-05T12:00:00Z", "preview", 1000000, 50000),
            hb("iadmachine", "iad", "2022-11-05T12:00:00Z", "preview", 1000000, 50000),
            hb("grumachine", "gru", "2022-11-05T12:00:00Z", "preview", 999985, 49999),
            "fly log banner noise",
            hb("framachine", "fra", "2022-11-05T12:00:15Z", "preview", 1000015, 50001),
            hb("iadmachine", "iad", "2022-11-05T12:00:15Z", "preview", 1000015, 50001),
            hb("grumachine", "gru", "2022-11-05T12:00:15Z", "preview", 1000000, 50000));
    String csv = HeartbeatWavefront.hbCsv(lines);
    String[] rows = csv.stripTrailing().split("\n");

    assertEquals(HeartbeatWavefront.HB_CSV_HEADER, rows[0]);
    assertEquals(7, rows.length); // header + 6 heartbeats (OBS + noise dropped)

    // all three regions are present (Panel B covers every machine, not just the ones that logged an
    // arrival).
    assertTrue(csv.contains(",fra,framachine,"), csv);
    assertTrue(csv.contains(",iad,iadmachine,"), csv);
    assertTrue(csv.contains(",gru,grumachine,"), csv);

    // ordered by (net, ts_ms): the three 12:00:00 ticks precede the three 12:00:15 ticks.
    long t0 = Instant.parse("2022-11-05T12:00:00Z").toEpochMilli();
    long t1 = Instant.parse("2022-11-05T12:00:15Z").toEpochMilli();
    assertTrue(rows[1].contains("," + t0 + ","), rows[1]);
    assertTrue(rows[3].contains("," + t0 + ","), rows[3]);
    assertTrue(rows[4].contains("," + t1 + ","), rows[4]);
    assertTrue(rows[6].contains("," + t1 + ","), rows[6]);
    // gru's first tick reports the lagging tip (blk 49999) — the convergence signal.
    assertTrue(
        csv.contains("preview,gru,grumachine," + t0 + ",2022-11-05T12:00:00Z,49999,999985"), csv);
  }

  @Test
  void hbCsvOnNoHeartbeatsIsHeaderOnly() {
    // Optional-safe: an arrival-only / empty stream ⇒ a header-only CSV (R keeps Panel B
    // empty-safe).
    assertEquals(
        HeartbeatWavefront.HB_CSV_HEADER + "\n",
        HeartbeatWavefront.hbCsv(List.of("noise", "OBS\tm\tfra\tnot a heartbeat")));
  }
}

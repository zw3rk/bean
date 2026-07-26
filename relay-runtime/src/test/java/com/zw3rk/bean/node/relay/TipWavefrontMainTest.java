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

import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link TipWavefrontMain} — the stdin aggregate entry point + arg parsing. */
final class TipWavefrontMainTest {

  @Test
  void runAggregatesObsLinesFromStdin() {
    String a = TipWavefront.toObsTsv("framachine0", "fra", tip(50000, 1000, "aabbccdd"));
    String b = TipWavefront.toObsTsv("iadmachine0", "iad", tip(50000, 1400, "aabbccdd"));
    String out = TipWavefrontMain.run(List.of("fly banner noise", a, b), 12);
    assertTrue(out.contains("aabbccdd"), out);
    assertTrue(out.contains("50000"), out);
    assertTrue(out.contains("400"), out); // spread / slowest-hop iad is +400ms behind fra
  }

  @Test
  void emptyInputRendersAHelpfulEmptyLine() {
    String out = TipWavefrontMain.run(List.of("noise", "more noise"), 12);
    assertTrue(out.contains("no [tip-arrival] lines"), out);
  }

  @Test
  void isCsvDetectsTheFlag() {
    assertTrue(TipWavefrontMain.isCsv(new String[] {"--csv"}));
    assertTrue(TipWavefrontMain.isCsv(new String[] {"--recent", "5", "--csv"}));
    assertFalse(TipWavefrontMain.isCsv(new String[] {"--aggregate"}));
    assertFalse(TipWavefrontMain.isCsv(new String[] {}));
    // --hb-csv is a distinct flag, not matched by isCsv (they route to different projections).
    assertFalse(TipWavefrontMain.isCsv(new String[] {"--hb-csv"}));
  }

  @Test
  void isHbCsvDetectsTheFlag() {
    assertTrue(TipWavefrontMain.isHbCsv(new String[] {"--hb-csv"}));
    assertFalse(TipWavefrontMain.isHbCsv(new String[] {"--csv"}));
    assertFalse(TipWavefrontMain.isHbCsv(new String[] {"--aggregate"}));
    assertFalse(TipWavefrontMain.isHbCsv(new String[] {}));
  }

  @Test
  void runHbCsvProjectsTheHeartbeatSeriesFromTheInterleavedStream() {
    // The collector interleaves OBS (arrivals) + HB (heartbeats); --hb-csv parses only the HB
    // lines.
    String arrival = TipWavefront.toObsTsv("framachine0", "fra", tip(50000, 1000, "aabbccdd"));
    String beat =
        HeartbeatWavefront.toHbTsv(
            "framachine0",
            "fra",
            "2022-11-05T12:00:00Z",
            new RelayHeartbeat.Sample(
                    0L,
                    "preview",
                    1000000,
                    50000,
                    5L,
                    false,
                    false,
                    RelayHeartbeat.FLEET_MAX_UNKNOWN,
                    1,
                    2,
                    5,
                    7)
                .logLine());
    String csv = TipWavefrontMain.runHbCsv(List.of("noise", arrival, beat));
    assertTrue(csv.startsWith(HeartbeatWavefront.HB_CSV_HEADER + "\n"), csv);
    assertTrue(csv.contains("preview,fra,framachine0,"), csv);
    assertTrue(csv.contains(",50000,1000000"), csv); // blk,slot from the heartbeat
  }

  @Test
  void runCsvEmitsTheAlignedWavefrontAsCsv() {
    String a = TipWavefront.toObsTsv("framachine0", "fra", tip(50000, 1000, "aabbccdd"));
    String b = TipWavefront.toObsTsv("iadmachine0", "iad", tip(50000, 1400, "aabbccdd"));
    String csv = TipWavefrontMain.runCsv(List.of("fly banner noise", a, b));
    assertTrue(csv.startsWith(TipWavefront.CSV_HEADER + "\n"), csv);
    assertTrue(csv.contains("fra,framachine0,pull,1000,0,true"), csv);
    assertTrue(csv.contains("iad,iadmachine0,pull,1400,400,false"), csv);
  }

  @Test
  void recentFromArgsParsesTheFlagAndDefaults() {
    assertEquals(5, TipWavefrontMain.recentFromArgs(new String[] {"--aggregate", "--recent", "5"}));
    assertEquals(
        TipWavefrontMain.DEFAULT_RECENT,
        TipWavefrontMain.recentFromArgs(new String[] {"--aggregate"}));
    assertEquals(
        TipWavefrontMain.DEFAULT_RECENT,
        TipWavefrontMain.recentFromArgs(new String[] {"--recent", "notanumber"}));
  }

  private static TipArrival tip(long blk, long tms, String hash8) {
    return new TipArrival("preview", blk, blk * 20, hash8, "pull", tms);
  }
}

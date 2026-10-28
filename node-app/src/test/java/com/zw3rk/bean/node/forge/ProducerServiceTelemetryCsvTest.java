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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The three NEW sibling telemetry CSVs (WP1 run provenance, WP2 schedule build, WP2/WP3b per-forge
 * stage detail). Locks each header's exact column order/count and a sample row, so the R report
 * side matches — and proves these are new files, never a widening of the stable forge-metrics CSV.
 */
final class ProducerServiceTelemetryCsvTest {

  private static ForgeLoop.Forged forged(long blockNo, long slot, byte[] hash) {
    return new ForgeLoop.Forged(
        blockNo, slot, hash, new byte[0], new byte[0], new byte[0], new byte[0]);
  }

  // --- WP1: forge-run-<net>.csv ---

  @Test
  void forgeRunHeaderHasThe17ProvenanceColumnsInOrder() {
    String[] cols = ProducerService.FORGE_RUN_HEADER.trim().split(",", -1);
    assertEquals(
        List.of(
            "ts_iso",
            "network",
            "bundle_sha",
            "git_sha",
            "protocol_major",
            "resolved_era",
            "leios_wire",
            "leios_produce",
            "forge_dijkstra",
            "forge_veto_mode",
            "pool_count",
            "listen_port",
            "peer_mode",
            "peer_rank",
            "follow_pipeline_depth",
            "jvm_xmx",
            "cmdline_hash"),
        List.of(cols),
        "the WP1 run-provenance header must match verbatim");
  }

  @Test
  void forgeRunRowMatchesTheHeaderShapeAndValues() {
    String row =
        ProducerService.forgeRunRow(
            "2026-07-04T09:00:00Z",
            "leios",
            "unknown",
            "5d5b1f56d",
            11,
            "Conway",
            "none",
            false,
            false,
            "off",
            2,
            3003,
            "single-target",
            "tip_delivery",
            16,
            "5g",
            "abc123def456");
    assertTrue(row.endsWith("\n"), "newline-terminated for append");
    String[] c = row.trim().split(",", -1);
    assertEquals(17, c.length, row);
    assertEquals("2026-07-04T09:00:00Z", c[0]);
    assertEquals("leios", c[1]);
    assertEquals("unknown", c[2]); // bundle_sha
    assertEquals("5d5b1f56d", c[3]); // git_sha
    assertEquals("11", c[4]); // protocol_major
    assertEquals("Conway", c[5]); // resolved_era (major 11 is Conway, NOT Dijkstra)
    assertEquals("none", c[6]); // leios_wire
    assertEquals("false", c[7]); // leios_produce
    assertEquals("false", c[8]); // forge_dijkstra
    assertEquals("off", c[9]); // forge_veto_mode
    assertEquals("2", c[10]); // pool_count
    assertEquals("3003", c[11]); // listen_port
    assertEquals("single-target", c[12]); // peer_mode
    assertEquals("tip_delivery", c[13]); // peer_rank
    assertEquals("16", c[14]); // follow_pipeline_depth
    assertEquals("5g", c[15]); // jvm_xmx
    assertEquals("abc123def456", c[16]); // cmdline_hash
  }

  @Test
  void peerModeClassifiesTheFollowTopology() {
    assertEquals("relay-backed", ProducerService.peerMode(true, false));
    assertEquals("relay-backed", ProducerService.peerMode(true, true), "relays win precedence");
    assertEquals("multi-peer", ProducerService.peerMode(false, true));
    assertEquals("single-target", ProducerService.peerMode(false, false));
  }

  @Test
  void resolveJvmXmxExtractsTheHeapBoundOrUnknown() {
    assertEquals("5g", ProducerService.resolveJvmXmx(List.of("-Xms256m", "-Xmx5g", "-XX:+UseZGC")));
    assertEquals("unknown", ProducerService.resolveJvmXmx(List.of("-XX:+UseZGC")));
  }

  @Test
  void loopHealthHeaderAndRowSurfaceSlotLeapsWithoutWideningForgeMetrics() {
    assertEquals(
        "ts_iso,network,from_slot,to_slot,leaped_slots\n",
        ProducerService.FORGE_LOOP_HEALTH_HEADER);

    String row =
        ProducerService.loopHealthRow(
            "2026-07-04T09:00:02Z", "preview", 115519392L, 115519453L, 60L);

    assertTrue(row.endsWith("\n"));
    String[] c = row.trim().split(",", -1);
    assertEquals(5, c.length, row);
    assertEquals("2026-07-04T09:00:02Z", c[0]);
    assertEquals("preview", c[1]);
    assertEquals("115519392", c[2]);
    assertEquals("115519453", c[3]);
    assertEquals("60", c[4]);
  }

  @Test
  void cmdlineHashIsStableTwelveHexAndSensitiveToTheLaunch() {
    String a = ProducerService.cmdlineHash(List.of("-Xmx5g"), "FullNodeMain --network leios");
    String b = ProducerService.cmdlineHash(List.of("-Xmx5g"), "FullNodeMain --network leios");
    String c = ProducerService.cmdlineHash(List.of("-Xmx5g"), "FullNodeMain --network preview");
    assertEquals(12, a.length(), "12 hex chars");
    assertEquals(a, b, "same launch ⇒ same hash (stable)");
    assertFalse(a.equals(c), "a different launch ⇒ a different hash");
  }

  // --- WP2/WP3b: forge-stage-detail-<net>.csv ---

  @Test
  void stageDetailHeaderHasThe30ColumnsInOrderWithPrebuiltAppended() {
    String[] cols = ProducerService.FORGE_STAGE_DETAIL_HEADER.trim().split(",", -1);
    assertEquals(
        List.of(
            "ts_iso",
            "slot",
            "block_no",
            "pool",
            "hash",
            "vrf_cache_status",
            "vrf_cache_hit",
            "schedule_epoch",
            "schedule_present",
            "schedule_covers_slot",
            "schedule_build_inflight",
            "vrf_ms",
            "kes_evolve_ms",
            "forge_gate_ms",
            "tip_read_ms",
            "body_build_ms",
            "body_hash_or_cert_ms",
            "header_body_ms",
            "kes_sign_ms",
            "enc_ms",
            "append_ms",
            // fullness columns are APPENDED at the END (never reordered) so old readers/goldens
            // hold.
            "block_bytes",
            "tx_count",
            "fullness_pct",
            "prebuilt",
            // append split, APPENDED after prebuilt (never reordered)
            "append_backlog_ms",
            "append_monitor_ms",
            "append_locked_ms",
            "append_commit_ms",
            "append_gc_ms"),
        List.of(cols),
        "the WP2/WP3b stage-detail header must match verbatim, with fullness appended");
  }

  @Test
  void stageDetailRowMatchesTheHeaderShapeWithSubMsStages() {
    // 45056-byte body, 12 txs, deployed maxBlockBodySize 90112 ⇒ exactly 50% full.
    ForgeLoop.Forged b =
        new ForgeLoop.Forged(
            4398374L,
            115230955L,
            new byte[] {0x4b, (byte) 0xb3, 0x1f},
            new byte[0],
            new byte[0],
            new byte[0],
            new byte[0],
            45056L,
            12);
    // vrf 0.8; kes split: evolve 0.1 gate 0.05 tip 0.2 body 0.3 hashCert 0.4 header 0.6 sign 12.0;
    // enc 0.05; append 4.1 ms.
    ForgeLoop.StageTiming st =
        new ForgeLoop.StageTiming(
            800_000L,
            100_000L,
            50_000L,
            200_000L,
            300_000L,
            400_000L,
            600_000L,
            12_000_000L,
            50_000L,
            4_100_000L);
    String row =
        ProducerService.stageDetailRow(
            "2026-07-04T09:00:01Z",
            b,
            "deadbeefcafef00d1234", // 20 chars ⇒ truncate to 16
            ForgeLoop.VrfCacheStatus.NO_SCHEDULE,
            1337L,
            true,
            false,
            true,
            st,
            90_112L, // deployed maxBlockBodySize
            "off");
    assertTrue(row.endsWith("\n"));
    String[] c = row.trim().split(",", -1);
    assertEquals(30, c.length, row);
    assertEquals("off", c[24]); // prebuilt
    // st is built through the 10-arg form, so the append split is all zero.
    for (int i = 25; i < 30; i++) {
      assertEquals("0.000", c[i], "append split column " + i);
    }
    assertEquals("2026-07-04T09:00:01Z", c[0]);
    assertEquals("115230955", c[1]); // slot
    assertEquals("4398374", c[2]); // block_no
    assertEquals("deadbeefcafef00d", c[3]); // pool truncated to 16
    assertEquals("4bb31f", c[4]); // hash hex
    assertEquals("no_schedule", c[5]); // vrf_cache_status (lowercase enum)
    assertEquals("false", c[6]); // vrf_cache_hit (NO_SCHEDULE is not a hit)
    assertEquals("1337", c[7]); // schedule_epoch
    assertEquals("true", c[8]); // schedule_present
    assertEquals("false", c[9]); // schedule_covers_slot
    assertEquals("true", c[10]); // schedule_build_inflight
    assertEquals("0.800", c[11]); // vrf_ms
    assertEquals("0.100", c[12]); // kes_evolve_ms
    assertEquals("0.050", c[13]); // forge_gate_ms
    assertEquals("0.200", c[14]); // tip_read_ms
    assertEquals("0.300", c[15]); // body_build_ms
    assertEquals("0.400", c[16]); // body_hash_or_cert_ms
    assertEquals("0.600", c[17]); // header_body_ms
    assertEquals("12.000", c[18]); // kes_sign_ms
    assertEquals("0.050", c[19]); // enc_ms
    assertEquals("4.100", c[20]); // append_ms
    assertEquals("45056", c[21]); // block_bytes (body size)
    assertEquals("12", c[22]); // tx_count
    assertEquals("50.000", c[23]); // fullness_pct = 100*45056/90112
  }

  @Test
  void fullnessPctIsHundredTimesBodyOverMaxAndSafeAtZeroDenominator() {
    assertEquals(50.0, ProducerService.fullnessPct(45056L, 90112L), 1e-9);
    assertEquals(100.0, ProducerService.fullnessPct(90112L, 90112L), 1e-9);
    assertEquals(0.0, ProducerService.fullnessPct(0L, 90112L), 1e-9);
    // A body larger than the parameter is reported honestly (> 100), not clamped.
    assertTrue(ProducerService.fullnessPct(100000L, 90112L) > 100.0);
    // Non-positive denominator ⇒ 0, never NaN/∞ in the CSV.
    assertEquals(0.0, ProducerService.fullnessPct(1234L, 0L), 1e-9);
  }

  @Test
  void stageDetailRowCarriesBlockBytesTxCountAndFullnessFromTheForgedBlock() {
    // An empty block (0 body bytes, 0 txs) ⇒ 0% full; the columns still populate.
    ForgeLoop.Forged empty =
        new ForgeLoop.Forged(
            9L, 10L, new byte[] {0x01}, new byte[0], new byte[0], new byte[0], null, 0L, 0);
    ForgeLoop.StageTiming zero = new ForgeLoop.StageTiming(0L, 0L, 0L, 0L);
    String[] c =
        ProducerService.stageDetailRow(
                "T",
                empty,
                "abcd",
                ForgeLoop.VrfCacheStatus.HIT,
                1L,
                true,
                true,
                false,
                zero,
                90_112L,
                "off")
            .trim()
            .split(",", -1);
    assertEquals("0", c[21], "block_bytes");
    assertEquals("0", c[22], "tx_count");
    assertEquals("0.000", c[23], "fullness_pct");
  }

  @Test
  void stageDetailHitStatusSetsVrfCacheHitTrue() {
    ForgeLoop.Forged b = forged(1L, 2L, new byte[] {(byte) 0xff});
    ForgeLoop.StageTiming zero = new ForgeLoop.StageTiming(0L, 0L, 0L, 0L);
    String row =
        ProducerService.stageDetailRow(
            "T",
            b,
            "abcd",
            ForgeLoop.VrfCacheStatus.HIT,
            5L,
            true,
            true,
            false,
            zero,
            90_112L,
            "hit");
    String[] c = row.trim().split(",", -1);
    assertEquals("hit", c[5]);
    assertEquals("true", c[6], "HIT ⇒ vrf_cache_hit true");
    assertEquals("abcd", c[3], "short pool id is not truncated");
  }

  // --- WP2: forge-schedule-build-<net>.csv ---

  @Test
  void scheduleBuildHeaderHasThe11ColumnsInOrder() {
    String[] cols = ProducerService.FORGE_SCHEDULE_BUILD_HEADER.trim().split(",", -1);
    assertEquals(
        List.of(
            "build_start_ts",
            "build_finish_ts",
            "build_ms",
            "schedule_epoch",
            "from_slot",
            "to_slot",
            "pool_count",
            "nonzero_sigma_pool_count",
            "vrf_proves_attempted",
            "leader_slots_found",
            "build_result"),
        List.of(cols),
        "the WP2 schedule-build header must match verbatim");
  }

  @Test
  void scheduleBuildRowMatchesTheHeaderShape() {
    LeadershipScheduleProvider.ScheduleBuild rec =
        new LeadershipScheduleProvider.ScheduleBuild(
            "2026-07-04T09:00:00Z",
            "2026-07-04T09:00:07Z",
            7123L,
            1337L,
            57_628_800L,
            58_060_800L,
            17,
            17,
            7_344_000L,
            2103,
            LeadershipScheduleProvider.BuildResult.INSTALLED);
    String row = ProducerService.scheduleBuildRow(rec);
    assertTrue(row.endsWith("\n"));
    String[] c = row.trim().split(",", -1);
    assertEquals(11, c.length, row);
    assertEquals("2026-07-04T09:00:00Z", c[0]);
    assertEquals("2026-07-04T09:00:07Z", c[1]);
    assertEquals("7123", c[2]); // build_ms
    assertEquals("1337", c[3]); // schedule_epoch
    assertEquals("57628800", c[4]); // from_slot
    assertEquals("58060800", c[5]); // to_slot
    assertEquals("17", c[6]); // pool_count
    assertEquals("17", c[7]); // nonzero_sigma_pool_count
    assertEquals("7344000", c[8]); // vrf_proves_attempted
    assertEquals("2103", c[9]); // leader_slots_found
    assertEquals("installed", c[10]); // build_result (lowercase enum)
  }

  @Test
  void scheduleBuildResultLabelsAreLowercaseWithUnderscores() {
    LeadershipScheduleProvider.ScheduleBuild deferred =
        new LeadershipScheduleProvider.ScheduleBuild(
            "T",
            "T",
            0L,
            1L,
            0L,
            50L,
            1,
            0,
            0L,
            0,
            LeadershipScheduleProvider.BuildResult.SIGMA_NOT_READY);
    assertEquals(
        "sigma_not_ready", ProducerService.scheduleBuildRow(deferred).trim().split(",", -1)[10]);
  }
}

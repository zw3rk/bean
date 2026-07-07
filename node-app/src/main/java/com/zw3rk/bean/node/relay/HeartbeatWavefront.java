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

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The dev-box projection of the relay's {@code 💓} heartbeat lines into a convergence-over-time
 * series (TW-1d / task #180) — the REGULAR, all-machine complement to the sparse {@code
 * [tip-arrival]} wavefront ({@link TipWavefront}).
 *
 * <p>Every relay machine emits a {@link RelayHeartbeat.Sample#logLine() heartbeat} (~every
 * 15&nbsp;s) carrying its currently-served tip {@code slot}/{@code blk}. Because these are periodic
 * and cover ALL machines (not just the handful that happened to log an arrival in the scrape
 * window), they are the right source for the CONVERGENCE panel: tip block-height per region over
 * wall-clock, all 6 fly regions. Heartbeats carry no block hash, so the x-axis is wall-clock (the
 * fly-log {@code .timestamp}) rather than a per-block alignment.
 *
 * <p>Mirrors {@link TipWavefront}'s collect/align/CSV split: the shell collector ({@code
 * scripts/relay-tip-wavefront.sh}) scrapes each machine's heartbeat lines into {@code HB}-tagged
 * TSV — {@code HB<TAB>short-id<TAB>region<TAB>iso-timestamp<TAB>the 💓 message} — and {@link
 * TipWavefrontMain} {@code --hb-csv} parses them (net/blk/slot out of the message, region/id/time
 * out of the TSV) into {@code reports/relay-wavefront/bean-relay-wavefront-hb.csv}, which the R
 * renderer reads for Panel&nbsp;B. Everything here is pure + deterministic (no fly/network), so the
 * projection is unit-tested against synthetic heartbeat lines whose expected series is known by
 * construction (Synthetic ground truth — CLAUDE.md).
 */
public final class HeartbeatWavefront {

  private HeartbeatWavefront() {}

  /** The TSV wire tag prefixing each per-machine heartbeat the collector streams to aggregate. */
  static final String HB_TAG = "HB";

  /**
   * The greppable marker every heartbeat line carries ({@code 💓 [relay <net>] tip …}); the parser
   * locates it to read the net and tolerate a leading log prefix. Kept ASCII (no emoji) so the
   * scrape/parse never depends on multi-byte matching.
   */
  static final String MARKER = "[relay ";

  /**
   * One machine's heartbeat reading: the served tip it was fanning out at a wall-clock instant.
   *
   * @param net short network name ({@code preview}/{@code preprod}/{@code leios}/{@code mainnet} or
   *     {@code magic-<n>})
   * @param region the machine's fly region
   * @param machineId the reporting machine's (short) id
   * @param timestampMillis the fly-log wall-clock (epoch ms) the heartbeat was emitted at
   * @param isoTimestamp the raw ISO-8601 timestamp (kept verbatim for provenance/debugging)
   * @param blockNo the served-tip block number the heartbeat reported
   * @param slot the served-tip slot the heartbeat reported ({@code -1} at origin)
   */
  public record HeartbeatSample(
      String net,
      String region,
      String machineId,
      long timestampMillis,
      String isoTimestamp,
      long blockNo,
      long slot) {}

  /**
   * Serialize one scraped heartbeat to a single {@code HB}-tagged TSV line (id, region, ISO
   * timestamp, then the verbatim {@code 💓} message) — the collector's wire, exposed here so the
   * projection round-trips in tests exactly as the shell emits it.
   */
  public static String toHbTsv(
      String machineId, String region, String isoTimestamp, String message) {
    return String.join("\t", HB_TAG, clean(machineId), clean(region), clean(isoTimestamp), message);
  }

  /**
   * Parse an {@code HB}-tagged TSV line back to a {@link HeartbeatSample}, or {@link
   * Optional#empty()} for any non-{@code HB}, blank, or malformed line (a non-heartbeat message, a
   * missing field, an unparseable timestamp, or a non-numeric {@code blk}/{@code slot}). So a
   * fly-log banner / an arrival line / noise never becomes a heartbeat sample.
   */
  public static Optional<HeartbeatSample> parseHeartbeat(String line) {
    if (line == null || !line.startsWith(HB_TAG + "\t")) {
      return Optional.empty();
    }
    String[] f = line.split("\t", 5);
    if (f.length != 5) {
      return Optional.empty();
    }
    String machineId = f[1];
    String region = f[2];
    String isoTs = f[3];
    String message = f[4];
    OptionalLong tsMillis = epochMillis(isoTs);
    if (tsMillis.isEmpty()) {
      return Optional.empty();
    }
    int at = message.indexOf(MARKER);
    if (at < 0) {
      return Optional.empty();
    }
    // net sits between "[relay " and the next ']' (e.g. "[relay preview] tip …").
    int close = message.indexOf(']', at + MARKER.length());
    if (close < 0) {
      return Optional.empty();
    }
    String net = message.substring(at + MARKER.length(), close).trim();
    Long blk = null;
    Long slot = null;
    for (String token : message.substring(close + 1).trim().split("\\s+")) {
      int eq = token.indexOf('=');
      if (eq <= 0) {
        continue;
      }
      switch (token.substring(0, eq)) {
        case "blk" -> blk = parseLong(token.substring(eq + 1));
        case "slot" -> slot = parseLong(token.substring(eq + 1));
        default -> {
          /* ignore Δ=, peers, flags — forward-compatible */
        }
      }
    }
    if (net.isEmpty() || blk == null || slot == null) {
      return Optional.empty();
    }
    return Optional.of(
        new HeartbeatSample(net, region, machineId, tsMillis.getAsLong(), isoTs, blk, slot));
  }

  // ---- CSV wire (aggregate -> the R convergence panel) -----------------------------------------

  /**
   * The header of the heartbeat CSV the R renderer reads for Panel&nbsp;B (a companion to {@link
   * TipWavefront#CSV_HEADER}, kept SEPARATE because heartbeats have no block hash / delta and are
   * time-indexed, not block-aligned). One row per {@code (machine, tick)}.
   */
  public static final String HB_CSV_HEADER = "net,region,machine,ts_ms,iso_ts,blk,slot";

  /**
   * The full CSV pipeline: parse the collected {@code HB} lines and emit the heartbeat series as
   * CSV — one row per {@code (machine, tick)}, ordered by {@code (net, ts_ms)} so the per-region
   * lines read left→right. Always emits the header; an empty/heartbeat-less input yields a
   * header-only CSV (the R renderer then keeps Panel&nbsp;B empty-safe, never a crash).
   */
  public static String hbCsv(List<String> lines) {
    List<HeartbeatSample> samples =
        lines.stream().map(HeartbeatWavefront::parseHeartbeat).flatMap(Optional::stream).toList();
    return toHbCsv(samples);
  }

  /**
   * Project heartbeat samples to CSV rows (header then one row per sample, {@code (net, ts)}
   * order).
   */
  public static String toHbCsv(List<HeartbeatSample> samples) {
    List<HeartbeatSample> sorted = new ArrayList<>(samples);
    sorted.sort(
        Comparator.comparing(HeartbeatSample::net)
            .thenComparingLong(HeartbeatSample::timestampMillis)
            .thenComparing(HeartbeatSample::region));
    StringBuilder sb = new StringBuilder();
    sb.append(HB_CSV_HEADER).append('\n');
    for (HeartbeatSample s : sorted) {
      sb.append(
          String.join(
              ",",
              csvCell(s.net()),
              csvCell(s.region()),
              csvCell(s.machineId()),
              Long.toString(s.timestampMillis()),
              csvCell(s.isoTimestamp()),
              Long.toString(s.blockNo()),
              Long.toString(s.slot())));
      sb.append('\n');
    }
    return sb.toString();
  }

  /**
   * Parse an ISO-8601 fly-log timestamp to epoch ms. Handles both the {@code Z} instant form
   * ({@code 2022-11-05T12:00:00Z}, with or without fractional seconds) and a numeric-offset form
   * ({@code …+00:00}); {@link Optional#empty()} on anything unparseable so a garbled line is
   * dropped, not fatal.
   */
  static OptionalLong epochMillis(String iso) {
    if (iso == null || iso.isBlank()) {
      return OptionalLong.empty();
    }
    try {
      return OptionalLong.of(Instant.parse(iso).toEpochMilli());
    } catch (RuntimeException ignored) {
      // fall through to the offset form
    }
    try {
      return OptionalLong.of(OffsetDateTime.parse(iso).toInstant().toEpochMilli());
    } catch (RuntimeException e) {
      return OptionalLong.empty();
    }
  }

  private static Long parseLong(String s) {
    try {
      return Long.parseLong(s.trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** Strip commas/tabs/newlines so a token can never break the single-line CSV/TSV row. */
  private static String csvCell(String s) {
    return clean(s).replace(',', ' ');
  }

  private static String clean(String s) {
    return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
  }
}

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

import java.util.HexFormat;
import java.util.Optional;

/**
 * One <b>per-block arrival</b> event: the instant a new block first entered a relay machine's
 * SERVED window (the tip-diffusion wavefront's raw signal, TW-1 / task #173). Emitted once — not
 * per heartbeat — the moment {@link WindowedChainReader} adopts a block through any ingest path
 * (pull-follow, SW-2 push, swarm header-gossip, or a swarm re-anchor), so the log-parse tooling can
 * ALIGN the same block hash across the fleet and measure how a block DIFFUSES machine-to-machine
 * (block N reached fra @ T0, iad @ T0+Δ1, …), the inter-machine delays, and the slowest hop.
 *
 * <p>The line mirrors {@link RelayHeartbeat.Sample#logLine()}'s structured, greppable, emoji-tagged
 * shape so the same {@code fly logs -j} pull ({@code scripts/relay-fly-telemetry.sh} {@code
 * fetch_logs}) scrapes both. It is intentionally cheap for the 256&nbsp;MB relay box: one small
 * record + one line per adopted block (a handful per minute on a ~20&nbsp;s-block chain), no
 * allocation storm.
 *
 * @param net short network name ({@code preview}/{@code preprod}/{@code leios}/{@code mainnet} or
 *     {@code magic-<n>})
 * @param blockNo the adopted block's number
 * @param slot the adopted block's slot
 * @param hash8 the first 4 bytes of the block hash as 8 hex chars — enough to align across the
 *     fleet while keeping the line short (see {@link #hash8(byte[])})
 * @param via the ingest path the block arrived by ({@code pull} / {@code push} / {@code swarm-hdr}
 *     / {@code reanchor}) — the diffusion-path annotation
 * @param timestampMillis the machine's wall-clock (epoch ms) at adoption — the wavefront's per-hop
 *     time base
 */
public record TipArrival(
    String net, long blockNo, long slot, String hash8, String via, long timestampMillis) {

  /**
   * The greppable marker every arrival line carries; the parser locates it, tolerating a prefix.
   */
  public static final String MARKER = "[tip-arrival]";

  private static final HexFormat HEX = HexFormat.of();

  public TipArrival {
    net = net == null ? "?" : net;
    hash8 = hash8 == null ? "" : hash8;
    via = via == null ? "?" : via;
  }

  /**
   * The one structured line the relay emits. Format (stable — the tooling parses it verbatim):
   *
   * <pre>
   * 📥 [tip-arrival] net=&lt;net&gt; blk=&lt;n&gt; slot=&lt;slot&gt; hash=&lt;hex8&gt; via=&lt;via&gt; tms=&lt;epoch_ms&gt;
   * </pre>
   */
  public String logLine() {
    return String.format(
        "📥 %s net=%s blk=%d slot=%d hash=%s via=%s tms=%d",
        MARKER, net, blockNo, slot, hash8, via, timestampMillis);
  }

  /** The first 4 bytes of {@code hash} as 8 lowercase hex chars (fewer if the array is shorter). */
  public static String hash8(byte[] hash) {
    if (hash == null || hash.length == 0) {
      return "";
    }
    int n = Math.min(4, hash.length);
    return HEX.formatHex(hash, 0, n);
  }

  /**
   * Parse one log message back to a {@link TipArrival}, or {@link Optional#empty()} for any line
   * that is not a well-formed arrival — a non-arrival line (no {@link #MARKER}), or a marked line
   * missing a required field / with a non-numeric {@code blk}/{@code slot}/{@code tms}. Tolerant of
   * leading noise (a log timestamp/level before the marker) so a fly-log scrape parses cleanly.
   */
  public static Optional<TipArrival> parse(String message) {
    if (message == null) {
      return Optional.empty();
    }
    int at = message.indexOf(MARKER);
    if (at < 0) {
      return Optional.empty();
    }
    String net = null;
    String hash8 = null;
    String via = null;
    Long blk = null;
    Long slot = null;
    Long tms = null;
    for (String token : message.substring(at + MARKER.length()).trim().split("\\s+")) {
      int eq = token.indexOf('=');
      if (eq <= 0) {
        continue;
      }
      String key = token.substring(0, eq);
      String value = token.substring(eq + 1);
      switch (key) {
        case "net" -> net = value;
        case "hash" -> hash8 = value;
        case "via" -> via = value;
        case "blk" -> blk = parseLong(value);
        case "slot" -> slot = parseLong(value);
        case "tms" -> tms = parseLong(value);
        default -> {
          /* ignore unknown tokens (forward-compatible) */
        }
      }
    }
    if (net == null || hash8 == null || via == null || blk == null || slot == null || tms == null) {
      return Optional.empty();
    }
    return Optional.of(new TipArrival(net, blk, slot, hash8, via, tms));
  }

  private static Long parseLong(String s) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}

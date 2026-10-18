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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.BlockTxsShape;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which {@code MsgLeiosBlockTxs} shape bean sends to each remote host on the W42 wire.
 *
 * <p>One node owns one instance, on its {@link LeiosRelayStore}. The follower records replies into
 * that instance and the fetch server constructed with the same store reads it. A second store is a
 * second registry. There is no process-wide map.
 *
 * <p>The request does not carry the choice. {@code MsgLeiosBlockTxsRequest} is {@code [3, point,
 * bitmaps]} at both revisions: ouroboros-consensus {@code be822b1f5650135412dcb0be870642749682ff50}
 * {@code LeiosDemoOnlyTestFetch.hs:317-321} and {@code 840e789b1cd112e161820a20d30d4546f30e6209}
 * {@code :314-318}. LeiosFetch has no version field. The two replies are:
 *
 * <ul>
 *   <li>{@link BlockTxsShape#TAG_PIN}: {@code [4, [* #6.24(bytes)]]} at {@code 840e789b} {@code
 *       LeiosDemoOnlyTestFetch.hs:319-323}, with {@code encodeLeiosTx} at {@code
 *       LeiosDemoTypes.hs:1220-1222}.
 *   <li>{@link BlockTxsShape#PUBLISHED}: {@code [4, point, bitmaps, [* bytes]]} at {@code be822b1f}
 *       {@code LeiosDemoOnlyTestFetch.hs:322-328}, with plain {@code encodeBytes} at {@code
 *       LeiosDemoTypes.hs:1220-1222}. {@code c1d3fb83}'s {@code #6.24} is that length-2 reply, not
 *       the published shape.
 * </ul>
 *
 * <p>The signal is the shape that host used in its own replies ({@link #observe}). The key is the
 * remote host with the role prefix and the port removed, so an outbound dial {@code out
 * 10.0.0.8:3001} and a later inbound fetch {@code inbound:/10.0.0.8:54321} are one peer. The port
 * on an accepted connection is the peer's ephemeral source port; keeping it made every reconnect a
 * new key and hid the shape learned on the dial. A bracketed IPv6 ({@code [2001:db8::1]}, the form
 * Java's socket address uses) drops its port the same way. A dialled hostname is not resolved, so
 * it does not match an inbound IP for the same machine. Until a reply has been seen, {@link
 * #answer} is {@link BlockTxsShape#TAG_PIN}.
 *
 * <p>The choice is logged once per host and again when it changes. The log-dedup map is capped
 * ({@link #MAX_LOGGED_HOSTS}); dropping an entry only repeats a log line. The observed-shape map is
 * one entry per host this store has fetched a reply from, and it is not capped: forgetting a shape
 * would make the next answer the tag pin, which a published-binary peer cannot decode.
 */
final class LeiosFetchReplyShapes {

  /** Bound on the log-dedup map. One slot per remote host, not per connection. */
  static final int MAX_LOGGED_HOSTS = 4096;

  private static final System.Logger LOG = System.getLogger(LeiosFetchReplyShapes.class.getName());

  private final ConcurrentHashMap<String, BlockTxsShape> observed = new ConcurrentHashMap<>();

  /** Last shape logged for a host, so a steady peer does not log on every reply. */
  private final ConcurrentHashMap<String, BlockTxsShape> logged = new ConcurrentHashMap<>();

  private final int loggedCap;

  LeiosFetchReplyShapes() {
    this(MAX_LOGGED_HOSTS);
  }

  /** {@code loggedCap} bounds only the dedup map. Tests pass a small cap. */
  LeiosFetchReplyShapes(int loggedCap) {
    if (loggedCap < 1) {
      throw new IllegalArgumentException("LeiosFetch reply-shape log cap");
    }
    this.loggedCap = loggedCap;
  }

  /** Record the shape {@code peerLabel} just used in a reply it sent us. */
  void observe(String peerLabel, BlockTxsShape shape) {
    String host = hostKey(peerLabel);
    if (shape == null || host == null) {
      return;
    }
    BlockTxsShape previous = observed.put(host, shape);
    if (previous != shape) {
      LOG.log(
          System.Logger.Level.INFO,
          "LeiosFetch MsgLeiosBlockTxs observed shape for peer "
              + host
              + ": "
              + shape
              + " (from that peer's reply)");
    }
  }

  /**
   * The shape to encode for this peer. {@code peer} is the server's label; {@code muxLabel} is
   * {@code Mux.peerLabel()} on the same connection. Either may be blank. Both are reduced to a
   * remote host before the lookup.
   */
  BlockTxsShape answer(String peer, String muxLabel) {
    String peerHost = hostKey(peer);
    String muxHost = hostKey(muxLabel);
    BlockTxsShape seen = peerHost == null ? null : observed.get(peerHost);
    if (seen == null && muxHost != null && !muxHost.equals(peerHost)) {
      seen = observed.get(muxHost);
    }
    BlockTxsShape chosen = seen == null ? BlockTxsShape.TAG_PIN : seen;
    String logKey = peerHost != null ? peerHost : muxHost;
    if (logKey == null) {
      logKey = "?";
    }
    logChoice(logKey, chosen, seen == null);
    return chosen;
  }

  /** Hosts whose reply shape this registry has recorded. */
  int observedHosts() {
    return observed.size();
  }

  /** Hosts for which an answer shape has been logged. */
  int loggedHosts() {
    return logged.size();
  }

  private void logChoice(String key, BlockTxsShape chosen, boolean fallback) {
    BlockTxsShape previous = logged.put(key, chosen);
    if (previous == chosen) {
      return;
    }
    trimLogged(key);
    LOG.log(
        System.Logger.Level.INFO,
        "LeiosFetch MsgLeiosBlockTxs answer shape for peer "
            + key
            + ": "
            + chosen
            + (fallback ? " (default; no reply observed from this peer)" : " (observed)"));
  }

  /** Keep the dedup map at {@code loggedCap}. Never drop {@code keep}, the line just written. */
  private void trimLogged(String keep) {
    while (logged.size() > loggedCap) {
      String victim = null;
      for (String candidate : logged.keySet()) {
        if (!candidate.equals(keep)) {
          victim = candidate;
          break;
        }
      }
      if (victim == null) {
        return;
      }
      logged.remove(victim);
    }
  }

  /**
   * Remote host of a mux or server label. {@code out 10.0.0.8:3001}, {@code in /10.0.0.8:54321},
   * {@code inbound:/10.0.0.8:54321}, and {@code 10.0.0.8:3001} are {@code 10.0.0.8}. A bracketed
   * IPv6 drops its port and its brackets. A label with more than one unbracketed colon is kept
   * whole, so an unbracketed IPv6 is not split on a hextet. {@code ?} and a blank label are no
   * host.
   */
  static String hostKey(String label) {
    if (label == null || label.isBlank() || "?".equals(label)) {
      return null;
    }
    String bare = stripRole(label);
    int start = 0;
    if (!bare.isEmpty() && bare.charAt(0) == '/') {
      start = 1;
    }
    if (start >= bare.length() || "?".equals(bare.substring(start))) {
      return null;
    }
    if (bare.charAt(start) == '[') {
      int end = bare.indexOf(']', start + 1);
      if (end < 0) {
        return null;
      }
      String host = bare.substring(start + 1, end);
      return host.isEmpty() ? null : host;
    }
    int colon = bare.indexOf(':', start);
    if (colon > start && bare.indexOf(':', colon + 1) < 0 && allDigits(bare, colon + 1)) {
      return bare.substring(start, colon);
    }
    return bare.substring(start);
  }

  private static boolean allDigits(String text, int from) {
    if (from >= text.length()) {
      return false;
    }
    for (int i = from; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /** {@code out host:port}, {@code in /addr}, and {@code inbound:/addr} share a host. */
  private static String stripRole(String label) {
    if (label.startsWith("out ")) {
      return label.substring(4);
    }
    if (label.startsWith("in ")) {
      return label.substring(3);
    }
    if (label.startsWith("inbound:")) {
      return label.substring("inbound:".length());
    }
    return label;
  }
}

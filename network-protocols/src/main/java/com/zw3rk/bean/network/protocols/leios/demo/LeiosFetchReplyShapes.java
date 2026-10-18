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
 * Which {@code MsgLeiosBlockTxs} shape bean sends to each peer on the W42 wire.
 *
 * <p>The request does not carry the choice. {@code MsgLeiosBlockTxsRequest} is {@code [3, point,
 * bitmaps]} at both revisions: ouroboros-consensus {@code be822b1f5650135412dcb0be870642749682ff50}
 * {@code LeiosDemoOnlyTestFetch.hs:317-321} and {@code 840e789b1cd112e161820a20d30d4546f30e6209}
 * {@code :314-318}. LeiosFetch has no version field ({@link
 * com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration} is chosen by the
 * armed generation, not read off this mini-protocol). The two replies are:
 *
 * <ul>
 *   <li>{@link BlockTxsShape#TAG_PIN}: {@code [4, [* #6.24(bytes)]]} at {@code 840e789b} {@code
 *       LeiosDemoOnlyTestFetch.hs:319-323}, with {@code encodeLeiosTx} at {@code
 *       LeiosDemoTypes.hs:1220-1222}.
 *   <li>{@link BlockTxsShape#PUBLISHED}: {@code [4, point, bitmaps, [* bytes]]} at {@code be822b1f}
 *       {@code LeiosDemoOnlyTestFetch.hs:322-328}, with plain {@code encodeBytes} at {@code
 *       LeiosDemoTypes.hs:1220-1222}. {@code c1d3fb83d1980425f763dfab5371692bc61c5949} changes that
 *       function to {@code #6.24} at the same lines, after the reply had already dropped the point
 *       and the bitmaps, so the tag is not part of the published shape.
 * </ul>
 *
 * <p>The signal is the shape that peer used in its own {@code MsgLeiosBlockTxs} replies ({@link
 * #observe}). Until one has been seen, {@link #answer} is {@link BlockTxsShape#TAG_PIN}. A peer
 * bean only serves, and has never fetched from, therefore receives the tag pin. The choice is
 * logged once per peer and again when it changes. The key is the mux peer label ({@code out
 * host:port} / {@code in /addr}) and the same text with that role prefix removed, so the outbound
 * fetch and the fetch server on that connection share one entry.
 */
final class LeiosFetchReplyShapes {

  private static final System.Logger LOG = System.getLogger(LeiosFetchReplyShapes.class.getName());

  private static final ConcurrentHashMap<String, BlockTxsShape> OBSERVED =
      new ConcurrentHashMap<>();

  /** Last shape logged for a key, so a steady peer does not log on every reply. */
  private static final ConcurrentHashMap<String, BlockTxsShape> LOGGED = new ConcurrentHashMap<>();

  private LeiosFetchReplyShapes() {}

  /** Record the shape {@code peerLabel} just used in a reply it sent us. */
  static void observe(String peerLabel, BlockTxsShape shape) {
    if (shape == null || peerLabel == null || peerLabel.isBlank() || "?".equals(peerLabel)) {
      return;
    }
    remember(peerLabel, shape);
    String bare = stripRole(peerLabel);
    if (!bare.equals(peerLabel)) {
      remember(bare, shape);
    }
  }

  /**
   * The shape to encode for this peer. {@code peer} is the server's label; {@code muxLabel} is
   * {@code Mux.peerLabel()} on the same connection. Either may be blank.
   */
  static BlockTxsShape answer(String peer, String muxLabel) {
    BlockTxsShape observed = find(peer);
    if (observed == null) {
      observed = find(muxLabel);
    }
    BlockTxsShape chosen = observed == null ? BlockTxsShape.TAG_PIN : observed;
    logChoice(firstKey(peer, muxLabel), chosen, observed == null);
    return chosen;
  }

  /** Drops every peer. Tests only. */
  static void clearForTesting() {
    OBSERVED.clear();
    LOGGED.clear();
  }

  private static void remember(String key, BlockTxsShape shape) {
    BlockTxsShape previous = OBSERVED.put(key, shape);
    if (previous != shape) {
      LOG.log(
          System.Logger.Level.INFO,
          "LeiosFetch MsgLeiosBlockTxs observed shape for peer "
              + key
              + ": "
              + shape
              + " (from that peer's reply)");
    }
  }

  private static BlockTxsShape find(String label) {
    if (label == null || label.isBlank() || "?".equals(label)) {
      return null;
    }
    BlockTxsShape direct = OBSERVED.get(label);
    if (direct != null) {
      return direct;
    }
    return OBSERVED.get(stripRole(label));
  }

  private static void logChoice(String key, BlockTxsShape chosen, boolean fallback) {
    BlockTxsShape previous = LOGGED.put(key, chosen);
    if (previous == chosen) {
      return;
    }
    LOG.log(
        System.Logger.Level.INFO,
        "LeiosFetch MsgLeiosBlockTxs answer shape for peer "
            + key
            + ": "
            + chosen
            + (fallback ? " (default; no reply observed from this peer)" : " (observed)"));
  }

  private static String firstKey(String peer, String muxLabel) {
    if (peer != null && !peer.isBlank() && !"?".equals(peer)) {
      return peer;
    }
    if (muxLabel != null && !muxLabel.isBlank()) {
      return muxLabel;
    }
    return "?";
  }

  /** {@code out host:port} and {@code in /addr} share a key with the server's label. */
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

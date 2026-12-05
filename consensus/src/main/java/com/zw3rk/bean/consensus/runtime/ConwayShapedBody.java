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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.List;

/**
 * Decode the transaction-bearing body of a followed block into the era-stable {@link
 * ConwayBlockBody}, transparently handling all three shapes bean adopts. One seam so every follow
 * sink (UTxO overlay, candidate ledgers, mempool prune) treats the Conway→Dijkstra fork identically
 * — matching the body-hash branch in {@code BlockView#computedBodyHash()} (task #184):
 *
 * <ul>
 *   <li><b>Conway</b> (arm 7, four segregated-witness segments) → {@link ConwayBlockBody#decode}.
 *   <li><b>Legacy segregated Leios ranking block</b> (arm 8, six segments) → read for replay and
 *       offline tools, but <b>refused at the fetch boundary</b> ({@link #ofFetched}, security-b
 *       follow-up (1)): upstream's Dijkstra block is {@code [header, block_body]}, so the network
 *       refuses this shape.
 *   <li><b>CIP-176 non-segregated Dijkstra body</b> (arm 8, a single {@code block_body} element) →
 *       {@link ConwayBlockBody#decodeNonSegregated} — the shape the respun magic-164 net forges
 *       after the fork, with exactly the three upstream fields (the retired 4-field w35 body is
 *       refused at the fetch boundary, {@link #ofFetched}). Decoding it as segregated segments
 *       {@code subList(0, 4)} threw {@code IndexOutOfBounds} (one element), which — once the fork-boundary block finally verified —
 *       would have re-wedged catch-up in the (rethrowing) reorg sink. Decoded at {@link
 *       LeiosSpecPin#ERA_PROTOCOL_MAJOR} (WS51 L1): a non-segregated body only exists on a Dijkstra
 *       tip, which IS enacted major 12 by era, so the PV 12 list-redeemer refusal applies on this
 *       follow path exactly as it does at admission.
 * </ul>
 *
 * <p>Caller contract: only invoke for a parsed (Conway or Dijkstra) block; a pre-Conway / unknown
 * era carries no Conway-shaped body here and must be filtered by the caller first.
 *
 * <p><b>A block one of whose transactions does not decode is refused here</b>: the decoder's
 * exception propagates to the caller ({@code ConwayBlockBody#pair}). In a Conway block the Conway
 * decoder decides; in a Dijkstra block the armed {@link TxLevelProjection} decides for a
 * transaction the Conway decoder refuses.
 */
public final class ConwayShapedBody {

  private ConwayShapedBody() {}

  /** The Conway-shaped transactions of {@code view}. See the class doc for the shape dispatch. */
  public static ConwayBlockBody of(BlockView view) {
    // Generic replay/sink decoding is deliberately not a live enforcement boundary. Only the
    // network fetch callers and mempool admission may opt in; otherwise enabling the property
    // would unexpectedly turn boot replay of already-settled local history into a reject path.
    return of(view, false);
  }

  /**
   * Decode with an explicit H-06 strict-wire posture. The strict checks apply only to a real Conway
   * segregated body: Dijkstra codecs remain staged and must not accidentally inherit Conway reject
   * rules.
   */
  public static ConwayBlockBody of(BlockView view, boolean strictWireEnforce) {
    return of(view, strictWireEnforce, TxLevelProjection.active());
  }

  /**
   * As {@link #of(BlockView, boolean)}, under an explicit Dijkstra era judge instead of the
   * process's armed one: {@code dijkstra} decides, for a Dijkstra block, whether a transaction the
   * Conway decoder refuses decodes at all, and the block is refused when it does not ({@link
   * ConwayBlockBody#decodeNonSegregated(byte[], int, TxLevelProjection)}). A fold that holds an
   * explicit projection decodes under the same one, so the projection that judges a hierarchy is
   * the one that folds it.
   */
  public static ConwayBlockBody of(
      BlockView view, boolean strictWireEnforce, TxLevelProjection dijkstra) {
    return of(view, strictWireEnforce, dijkstra, true);
  }

  /**
   * The decode at the <b>fetch / admission boundary</b> (the block a peer just sent, and the
   * branch gate that judges it): as {@link #of(BlockView, boolean)} but a Dijkstra block must have
   * the upstream shape, {@code [header, block_body]} with a 3-field body {@code [txs, leios_cert?,
   * peras_cert?]} (cardano-ledger {@code 9df9f98c}, {@code Dijkstra/Block.hs:29,:39}, {@code
   * Dijkstra/BlockBody/Internal.hs:184-208}). bean's own retired 6-segment segregated block and
   * 4-field w35 body are refused: the network refuses them (upstream refuses at BlockFetch,
   * {@code BlockFetch/ClientInterface.hs:179-181}), so adopting one would fork bean off. Replay of
   * stored history, fold sinks and offline tools keep the lenient {@link #of} readers.
   */
  public static ConwayBlockBody ofFetched(BlockView view, boolean strictWireEnforce) {
    return of(view, strictWireEnforce, TxLevelProjection.active(), false);
  }

  /**
   * As above with an explicit era judge and {@code allowLegacyDijkstraShapes}: {@code false} is the
   * fetch/admission posture of {@link #ofFetched}; {@code true} reads bean's retired shapes too.
   */
  public static ConwayBlockBody of(
      BlockView view,
      boolean strictWireEnforce,
      TxLevelProjection dijkstra,
      boolean allowLegacyDijkstraShapes) {
    List<byte[]> segments = view.bodySegments();
    if (view.isNonSegregatedDijkstra()) {
      return allowLegacyDijkstraShapes
          ? ConwayBlockBody.decodeNonSegregated(
              segments.get(0), LeiosSpecPin.ERA_PROTOCOL_MAJOR, dijkstra)
          : ConwayBlockBody.decodeNonSegregated(
              segments.get(0), LeiosSpecPin.ERA_PROTOCOL_MAJOR, dijkstra, false);
    }
    if (view.isDijkstra() && !allowLegacyDijkstraShapes) {
      // The Leios consensus reads the certificate from the body field (Shelley/Eras.hs:285,
      // Ledger/Leios.hs:264), never from a 7th segment.
      throw new IllegalStateException(
          "Dijkstra block must be [header, block_body]; refusing the legacy "
              + segments.size()
              + "-segment segregated form at the fetch boundary");
    }
    // Conway keeps exactly four segments; a legacy segregated ranking block has six — take the
    // Conway-shaped prefix in that case, and the whole list otherwise.
    List<byte[]> conwaySegments = segments.size() > 4 ? segments.subList(0, 4) : segments;
    StrictWireValidation.enforceBlock(conwaySegments, strictWireEnforce && view.isConway());
    // WS75: the parts are split at the block's era decoder version (Conway 9, Dijkstra 12).
    return ConwayBlockBody.decode(
        conwaySegments,
        false,
        view.isDijkstra()
            ? TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION
            : ConwayBlockBody.CONWAY_DECODER_VERSION,
        dijkstra);
  }
}

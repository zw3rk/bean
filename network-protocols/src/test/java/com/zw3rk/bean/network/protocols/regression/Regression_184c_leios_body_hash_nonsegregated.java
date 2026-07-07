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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Task #184 (LF-5): the respun magic-164 <b>Musashi</b> testnet crosses the Conway→Dijkstra hard
 * fork into a Dijkstra era whose ranking block uses the <b>CIP-176 non-segregated block body</b> —
 * {@code [8, [header, block_body]]} where {@code block_body = [invalid_transactions/nil,
 * [*transaction], leios_certificate/nil, peras_certificate/nil]} is a <em>single</em> element and
 * {@code block_body_hash = Blake2b256(block_body_bytes)} — a flat hash of the whole body, NOT the
 * Alonzo→Conway merkle-of-segments {@code Blake2b256(‖ Blake2b256(segᵢ))}.
 *
 * <p>bean's block-fetch verifier previously treated every arm-8 block as the legacy segregated
 * ranking block (6 segwit segments) and always recomputed the merkle hash, so it hashed the single
 * non-segregated body once more than the network did ({@code Blake2b256(Blake2b256(body))}) and
 * rejected the <b>fork-boundary block 17247</b> (slot 345621) with "block-fetch body hash mismatch",
 * wedging the whole leios catch-up (nothing past the fork committed).
 *
 * <p>Fixtures are the <b>real captured blocks</b> at the fork boundary (fetched live from {@code
 * leios-node.play.dev.cardano.org:3001}, magic 164): {@code blk-17246-conway.cbor} is the last
 * Conway (arm 7) block — it must still verify via the merkle path (no regression); {@code
 * rb-17247-dijkstra-nonseg.cbor} is the first Dijkstra (arm 8) block, non-segregated, whose declared
 * body hash equals {@code Blake2b256} of its single 5-byte body {@code [nil, [], nil, nil]}.
 */
final class Regression_184c_leios_body_hash_nonsegregated {

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_184c_leios_body_hash_nonsegregated.class.getResourceAsStream(
            "/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  /** The first Dijkstra block is non-segregated: one body element, hashed once (not merkle). */
  @Test
  void dijkstraNonSegregatedBodyHashMatchesHeader() throws IOException {
    BlockView view = BlockView.decode(resource("rb-17247-dijkstra-nonseg.cbor"));

    assertEquals(Era.DIJKSTRA.blockArm(), view.eraIndex(), "arm 8 = Dijkstra");
    assertTrue(view.isDijkstra(), "recognised as Dijkstra");
    assertEquals(
        1,
        view.bodySegments().size(),
        "the non-segregated block_body is a SINGLE element after the header");

    // The whole block_body is hashed ONCE: block_body_hash = Blake2b256(block_body_bytes).
    assertArrayEquals(
        Blake2b.hash256(view.bodySegments().get(0)),
        view.header().bodyHash(),
        "declared body hash must equal a single Blake2b256 of the whole body");

    // The production recomputation must produce that same value (was Blake2b256(Blake2b256(body))).
    assertArrayEquals(
        view.header().bodyHash(),
        view.computedBodyHash(),
        "recomputed non-segregated body hash must equal the header's committed hash");
  }

  /** The full production verify path (the wedge site) must now accept block 17247. */
  @Test
  void fetchedBlockVerifierAcceptsTheForkBoundaryBlock() throws IOException {
    byte[] raw = resource("rb-17247-dijkstra-nonseg.cbor");
    BlockHeader header = BlockView.decode(raw).header();
    Point point = Point.at(header.slot(), header.headerHash());
    // Before the fix this threw ProtocolException("block-fetch body hash mismatch …").
    assertDoesNotThrow(() -> FetchedBlockVerifier.verify(raw, header, point));
  }

  /** The last Conway block still verifies via the merkle-of-segments construction (no regression). */
  @Test
  void conwayBoundaryBlockStillVerifiesViaMerkle() throws IOException {
    BlockView view = BlockView.decode(resource("blk-17246-conway.cbor"));

    assertEquals(Era.CONWAY.blockArm(), view.eraIndex(), "arm 7 = Conway");
    assertTrue(view.isConway(), "recognised as Conway");
    assertTrue(view.bodySegments().size() >= 4, "Conway has 4 segregated-witness segments");
    assertArrayEquals(
        view.header().bodyHash(),
        view.computedBodyHash(),
        "Conway merkle-of-segments body hash must still match the header");
  }
}

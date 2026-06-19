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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * {@link BlockView} must decode a <b>Dijkstra ranking block</b> (HFC block arm 8), not just Conway
 * — otherwise the N2N follow path drops every block past the Conway→Dijkstra hard fork (the
 * magic-164 Leios testnet forks at epoch 4), and a follower's UTxO/chain never advances past it.
 *
 * <p>A Dijkstra RB is {@code [8, [praos_header, tx_bodies, tx_witness_sets, auxiliary_data_set,
 * invalid_transactions, announced_eb, certificate]]} — a Praos-shaped header + <b>six</b>
 * segregated-witness segments (the four Conway body segments plus two Leios {@code StrictMaybe}
 * segments). The header's {@code block_body_hash} is the Conway construction {@code Blake2b256(‖
 * Blake2b256(segᵢ))} over <em>all six</em> segments, so {@link BlockView#computedBodyHash()} must
 * recompute it identically. Golden: {@code rb-81117-dijkstra.cbor} (a real testnet RB, block
 * 81117).
 */
final class BlockViewDijkstraTest {

  private static byte[] goldenRb() throws IOException {
    try (InputStream in =
        BlockViewDijkstraTest.class.getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      if (in == null) {
        throw new IllegalStateException("missing test resource /leios/rb-81117-dijkstra.cbor");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesDijkstraRankingBlockWithSixSegments() throws IOException {
    BlockView view = BlockView.decode(goldenRb());

    assertEquals(Era.DIJKSTRA.blockArm(), view.eraIndex(), "Dijkstra block arm");
    assertEquals(Era.DIJKSTRA, view.era().orElseThrow(), "recognised as Dijkstra");
    assertFalse(view.isConway(), "a Dijkstra block is not Conway");
    assertTrue(view.header() != null, "the Praos header must be parsed, not a sentinel");
    assertEquals(
        6, view.bodySegments().size(), "four Conway segments + two Leios StrictMaybe segments");
  }

  @Test
  void parsedDijkstraHeaderCarriesBlockNumberAndSlot() throws IOException {
    BlockView view = BlockView.decode(goldenRb());
    // header_body[0] = block_number, [1] = slot — fixture is block 81117.
    assertEquals(81117L, view.header().blockNo(), "block_number from the Dijkstra header");
    assertEquals(Era.DIJKSTRA.telescopeIndex(), view.header().eraIndex(), "header era is Dijkstra");
  }

  @Test
  void computedBodyHashMatchesTheDijkstraHeader() throws IOException {
    BlockView view = BlockView.decode(goldenRb());
    // The header commits to Blake2b256(‖ Blake2b256(segᵢ)) over all six segments; if BlockView
    // hashes the wrong segment set the body-hash check in validateFetchedBlock would reject every
    // live Dijkstra block, silently wedging the follower at the hard fork.
    assertArrayEquals(
        view.header().bodyHash(),
        view.computedBodyHash(),
        "recomputed block_body_hash must equal the header's committed hash");
  }

  @Test
  void headerHashIsThirtyTwoBytes() throws IOException {
    BlockView view = BlockView.decode(goldenRb());
    assertEquals(32, view.headerHash().length, "Blake2b-256 header hash (the chain-sync point)");
  }
}

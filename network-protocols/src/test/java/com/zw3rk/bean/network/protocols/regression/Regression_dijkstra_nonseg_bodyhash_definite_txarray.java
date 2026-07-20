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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: bean stranded one block behind the magic-164 (Musashi) chain, rejecting a block the
 * network built on with a body-hash mismatch.
 *
 * <p><b>The byte.</b> The header commits {@code block_body_hash} / {@code block_body_size} over the
 * body whose {@code transactions} field is a <b>definite-length</b> array ({@code 0x99 01 4a} =
 * 330, 3 bytes), but the body circulating on the wire encodes it <b>indefinite-length</b> ({@code
 * 0x9f} + break {@code 0xff}, 2 bytes) — one byte short. Real fixture: block 67555 (slot 1657673),
 * 330 txs, declared {@code block_body_hash = 18246303…c47}, declared {@code block_body_size =
 * 66007}, on-wire {@code block_body} = 66006 bytes (verbatim hash {@code 510373…f5}). {@code
 * rb-67555-dijkstra-nonseg-330tx.cbor} is the real block, captured live via BlockFetch.
 *
 * <p><b>The two conventions are unsettled across implementations</b> (cardano-ledger / consensus /
 * cardano-node are being patched); see {@code lode/research/dijkstra/nonsegregated-bodyhash.md}.
 * bean routes produce + verify + serve through ONE {@link DijkstraNonSegregatedBody} switch,
 * defaulted to the network-empirical <b>definite</b> convention so it rejoins the live chain. This
 * regression pins that default:
 *
 * <ol>
 *   <li><b>verify-canonicalize (the unstick)</b> — {@link BlockView#computedBodyHash()}
 *       canonicalises the wire tx array to definite before hashing, so bean accepts the
 *       indefinite-served block 67555;
 *   <li><b>serve-egress emit-definite</b> — {@link BlockView#canonicalBareBlock} re-frames the body
 *       so bean forwards a body that matches the header, ceasing to propagate the corruption.
 * </ol>
 */
final class Regression_dijkstra_nonseg_bodyhash_definite_txarray {

  private static final byte[] DECLARED_BODY_HASH =
      HexFormat.of().parseHex("18246303cbdba081e2bd4cf2791c03fc6adcc3335cfa3cf32c90a28a39705c47");

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_dijkstra_nonseg_bodyhash_definite_txarray.class.getResourceAsStream(
            "/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] block67555() throws IOException {
    return resource("rb-67555-dijkstra-nonseg-330tx.cbor");
  }

  /** The header of the real block commits the expected hash + the +1-byte-larger declared size. */
  @Test
  void headerCommitsDefiniteFramingHashAndSize() throws IOException {
    BlockView view = BlockView.decode(block67555());
    assertEquals(1, view.bodySegments().size(), "non-segregated: one block_body element");
    assertArrayEquals(
        DECLARED_BODY_HASH, view.header().bodyHash(), "the header's committed block_body_hash");
    assertEquals(66007L, view.header().bodySize(), "declared block_body_size (definite framing)");
    assertEquals(
        66006, view.bodySegments().get(0).length, "on-wire block_body (indefinite tx array)");
  }

  /**
   * The FIX: {@link BlockView#computedBodyHash()} now reproduces the header's committed hash from
   * the real bytes. On master this returned {@code 510373bd…} (the verbatim-wire hash) and
   * mismatched.
   */
  @Test
  void computedBodyHashMatchesDeclaredForRealBlock() throws IOException {
    BlockView view = BlockView.decode(block67555());
    assertArrayEquals(
        DECLARED_BODY_HASH,
        view.computedBodyHash(),
        "recomputed non-segregated body hash must equal the header's committed hash");
    // And it equals the shared canonicalising codec's hash of the wire body.
    assertArrayEquals(
        DECLARED_BODY_HASH,
        DijkstraNonSegregatedBody.bodyHash(view.bodySegments().get(0)),
        "shared codec reproduces the committed hash");
  }

  /** The wedge site: the production block-fetch verifier now accepts the canonical block. */
  @Test
  void fetchedBlockVerifierAcceptsTheCanonicalBlock() throws IOException {
    byte[] raw = block67555();
    BlockHeader header = BlockView.decode(raw).header();
    Point point = Point.at(header.slot(), header.headerHash());
    assertDoesNotThrow(() -> FetchedBlockVerifier.verify(raw, header, point));
  }

  /**
   * Produce↔verify round-trip with zero external dependency: the verbatim-wire hash (what master
   * computed) is DIFFERENT from the declared hash, proving the bug is real; the canonicalising hash
   * matches. Guards against a future regression that reverts to hashing the wire body verbatim.
   */
  @Test
  void verbatimWireHashDiffersButCanonicalMatches() throws IOException {
    byte[] wireBody = BlockView.decode(block67555()).bodySegments().get(0);
    assertEquals(
        "510373bda06e8f9be9e2194b08b31331ad94e01a468ba27ae49b6298c8f603f5",
        HexFormat.of().formatHex(Blake2b.hash256(wireBody)),
        "hashing the wire body verbatim is the pre-fix (wrong) value");
    assertArrayEquals(
        DECLARED_BODY_HASH,
        DijkstraNonSegregatedBody.bodyHash(wireBody),
        "the definite-tx-array canonicalisation is the committed value");
  }

  /**
   * Serve-egress emit-definite: {@link BlockView#canonicalBareBlock} re-frames the real block's
   * indefinite body so the forwarded block's body hashes to the header — bean stops propagating the
   * corruption. The re-framed body is one byte longer (definite) and its computed hash matches.
   */
  @Test
  void serveEgressReframesRealBlockBodyToMatchHeader() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(block67555());
    byte[] served = BlockView.canonicalBareBlock(bare);
    BlockView servedView = BlockView.decode(served);
    assertEquals(
        66007,
        servedView.bodySegments().get(0).length,
        "forwarded body is the definite (66007) form");
    assertArrayEquals(
        servedView.header().bodyHash(),
        servedView.computedBodyHash(),
        "the forwarded block's body now hashes to its header");
    assertArrayEquals(
        DECLARED_BODY_HASH, servedView.computedBodyHash(), "…which is the committed hash");
    // Header identity is unchanged (only the body framing was normalised).
    assertArrayEquals(
        BlockView.decode(bare).header().headerHash(),
        servedView.header().headerHash(),
        "canonicalisation must not change the block's identity");
  }

  /** Guard: a Conway block is untouched by the serve-egress canonicalisation (byte-identical). */
  @Test
  void conwayBlockServeEgressUnchanged() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    assertArrayEquals(bare, BlockView.canonicalBareBlock(bare), "Conway block must be untouched");
  }

  /** Guard: a segregated (6-segment) Dijkstra ranking block is untouched (byte-identical). */
  @Test
  void segregatedDijkstraServeEgressUnchanged() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("rb-81117-dijkstra.cbor"));
    assertArrayEquals(
        bare, BlockView.canonicalBareBlock(bare), "segregated Dijkstra block must be untouched");
  }
}

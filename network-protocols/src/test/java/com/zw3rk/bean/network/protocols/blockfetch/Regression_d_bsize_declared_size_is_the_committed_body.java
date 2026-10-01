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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * D-BSIZE — the comparand of upstream's {@code WrongBlockBodySizeBBODY}.
 *
 * <p>Upstream BBODY ({@code validateBlockBodySize}, cardano-ledger {@code a8202cd7f3} and the Leios
 * pin {@code d93c6546}, {@code Shelley/Rules/Bbody.hs:251-273}) compares the declared {@code
 * block_body_size} with {@code blockBodySize}, which measures the same bytes {@code hashBlockBody}
 * hashes: the four verbatim segments of a segregated body, the memoized bytes of a non-segregated
 * Dijkstra body. bean accepts a non-segregated body under EITHER framing that hashes to its header
 * (verbatim, or the tx array rewritten definite — the old {@code LeiosWibble} repair), so its
 * comparand is the length of the framing the header committed.
 *
 * <p>The naive comparands are both wrong on real data. "Summed segments" (the received bytes) fails
 * block 67555: it declares 66 007, the definite framing its header committed, and arrives
 * indefinite in 66 006 bytes. "Definite length" fails every Haskell-forged block with more than 23
 * transactions: those commit the indefinite framing verbatim, so the definite rewrite is one byte
 * longer than the declared size.
 */
final class Regression_d_bsize_declared_size_is_the_committed_body {

  /** Every real block fixture in this module (the two w32 files are a header and a notify). */
  private static final String[] REAL_BLOCKS = {
    "blk-17246-conway.cbor",
    "rb-17247-dijkstra-nonseg.cbor",
    "rb-67555-dijkstra-nonseg-330tx.cbor",
    "rb-81117-dijkstra.cbor",
  };

  private static final String RB_67555 = "rb-67555-dijkstra-nonseg-330tx.cbor";

  /** {@code block_body_size = 66 007}: a 4-byte uint, the same width as every value below. */
  private static final byte[] DECLARED_66007 = {0x1a, 0x00, 0x01, 0x01, (byte) 0xd7};

  private static final byte[] DECLARED_66006 = {0x1a, 0x00, 0x01, 0x01, (byte) 0xd6};

  /** (+) Every real block fixture declares exactly the size of the body its header commits. */
  @Test
  void everyRealBlockDeclaresItsCommittedBodySize() throws Exception {
    for (String name : REAL_BLOCKS) {
      byte[] fetched = resource(name);
      BlockView view = decode(fetched);
      assertTrue(view.bodyHashMatches(view.header().bodyHash()), name + ": a genuine block");
      assertEquals(view.header().bodySize(), view.committedBodySize(), name);
      assertDoesNotThrow(
          () -> FetchedBlockVerifier.verifyDeclaredBodySize(pointOf(view), view), name);
    }
  }

  /**
   * (+) Block 67555 is measured in the framing its header committed (definite, 66 007), not as it
   * arrived (indefinite, 66 006). The naive "summed segments" comparand would reject it.
   */
  @Test
  void aHealedBodyIsMeasuredInTheFramingItsHeaderCommitted() throws Exception {
    byte[] fetched = resource(RB_67555);
    BlockView view = decode(fetched);
    assertEquals(66_006, view.bodySegments().get(0).length, "received indefinite");
    assertEquals(66_007L, view.header().bodySize(), "declared: the definite framing");

    assertEquals(66_007L, view.committedBodySize());
    assertDoesNotThrow(
        () -> FetchedBlockVerifier.verify(fetched, view.header(), pointOf(view), 90_112L));
  }

  /**
   * (+/−) A body whose header commits the indefinite framing verbatim (the Haskell forger's class
   * for more than 23 transactions) is measured as received. The same 330 transactions as block
   * 67555, with the header re-pointed at the verbatim body: the definite rewrite is now the wrong
   * length, and only a declared 66 006 agrees.
   */
  @Test
  void aVerbatimCommittedBodyIsMeasuredAsReceived() throws Exception {
    byte[] fetched = resource(RB_67555);
    byte[] wireBody = decode(fetched).bodySegments().get(0);
    byte[] verbatimHash = Blake2b.hash256(wireBody);

    BlockView agrees = decode(recommit(fetched, DECLARED_66006, verbatimHash));
    assertTrue(agrees.bodyHashMatches(agrees.header().bodyHash()), "commits the verbatim body");
    assertEquals(66_006L, agrees.committedBodySize());
    assertDoesNotThrow(() -> FetchedBlockVerifier.verifyDeclaredBodySize(pointOf(agrees), agrees));

    BlockView definiteDeclared = decode(recommit(fetched, DECLARED_66007, verbatimHash));
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                FetchedBlockVerifier.verifyDeclaredBodySize(
                    pointOf(definiteDeclared), definiteDeclared));
    assertTrue(ex.getMessage().contains("declared 66007, actual 66006"), ex.getMessage());
  }

  /**
   * (−) A declared size that disagrees with the committed body is a {@code WrongBlockBodySizeBBODY}
   * violation, naming both values. 67555 under-declared by the one byte its wire framing is short.
   */
  @Test
  void aDeclaredSizeThatDisagreesIsAViolation() throws Exception {
    byte[] fetched = resource(RB_67555);
    byte[] committedHash = decode(fetched).header().bodyHash();
    BlockView view = decode(recommit(fetched, DECLARED_66006, committedHash));

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () -> FetchedBlockVerifier.verifyDeclaredBodySize(pointOf(view), view));
    assertTrue(ex.getMessage().contains("declared 66006, actual 66007"), ex.getMessage());
    assertTrue(ex.getMessage().contains("WrongBlockBodySizeBBODY"), ex.getMessage());
  }

  /** (−) The segregated arm: a Conway block over-declared by one byte is a violation. */
  @Test
  void aSegregatedBlockThatOverDeclaresIsAViolation() throws Exception {
    byte[] fetched = resource("blk-17246-conway.cbor");
    BlockView genuine = decode(fetched);
    assertEquals(4L, genuine.header().bodySize());
    byte[] hash = genuine.header().bodyHash();
    byte[] fiveBytes = {0x05};
    BlockView view =
        decode(
            replace(
                fetched,
                concat(new byte[] {0x04}, hashField(hash)),
                concat(fiveBytes, hashField(hash))));

    assertEquals(5L, view.header().bodySize());
    assertEquals(4L, view.committedBodySize());
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () -> FetchedBlockVerifier.verifyDeclaredBodySize(pointOf(view), view));
    assertTrue(ex.getMessage().contains("declared 5, actual 4"), ex.getMessage());
  }

  /** (+) Measuring a healed body is side-effect free: it must not tick the heal telemetry. */
  @Test
  void measuringDoesNotTickTheHealTelemetry() throws Exception {
    BlockView view = decode(resource(RB_67555));
    long before = DijkstraNonSegregatedBody.healFiredCount();
    view.committedBodySize();
    assertEquals(before, DijkstraNonSegregatedBody.healFiredCount());
  }

  // ---- helpers -------------------------------------------------------------------------------

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_d_bsize_declared_size_is_the_committed_body.class.getResourceAsStream(
            "/leios/" + name)) {
      return in.readAllBytes();
    }
  }

  private static BlockView decode(byte[] fetched) {
    return BlockView.decode(BlockView.unwrapFetchedBlock(fetched));
  }

  private static Point pointOf(BlockView v) {
    return new Point(v.header().slot(), v.header().headerHash());
  }

  /**
   * Rewrite 67555's header to declare {@code size} and commit {@code bodyHash}. The two fields are
   * adjacent ({@code block_body_size}, then {@code block_body_hash}); both keep their encoded
   * width, so every offset and the body itself are untouched.
   */
  private static byte[] recommit(byte[] fetched, byte[] size, byte[] bodyHash) {
    byte[] committed = decode(fetched).header().bodyHash();
    return replace(
        fetched, concat(DECLARED_66007, hashField(committed)), concat(size, hashField(bodyHash)));
  }

  private static byte[] hashField(byte[] hash) {
    return concat(new byte[] {0x58, 0x20}, hash);
  }

  /** Replace the single occurrence of {@code needle} with a same-length {@code replacement}. */
  private static byte[] replace(byte[] haystack, byte[] needle, byte[] replacement) {
    assertEquals(needle.length, replacement.length);
    int at = indexOf(haystack, needle, 0);
    assertTrue(at >= 0, "the field must be locatable");
    assertEquals(-1, indexOf(haystack, needle, at + 1), "and occur exactly once");
    byte[] out = haystack.clone();
    System.arraycopy(replacement, 0, out, at, replacement.length);
    return out;
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    outer:
    for (int i = from; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}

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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.InputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * D-BSIZE — the AR4-02 receive-side body-size ceiling was applied only to the <em>declared</em>
 * {@code block_body_size}, a number the block's own author chooses, so it was bypassable by
 * under-declaring: a leader shipping a large body under {@code block_body_size = 1} passed both the
 * ceiling and the body-hash check (the hash commits to the bytes, not to the declared length).
 *
 * <p>These tests pin the half of the finding that is provably safe: the ceiling now also binds the
 * bytes actually delivered.
 *
 * <p><b>The other half is deliberately NOT implemented, and this class records why</b>, so it is not
 * "fixed" by someone reading the finding and adding the obvious assertion. D-BSIZE's fix direction
 * says to compare the declared size against the summed segment length. Measured against this
 * module's real on-chain fixtures, that equality is false: {@code
 * rb-67555-dijkstra-nonseg-330tx.cbor}, a genuine 330-transaction block, declares 66 007 against a
 * 66 006-byte body segment. {@link #realFixturesShowTheDeclaredSizeIsNotTheSummedSegmentLength}
 * pins that measurement, so the day someone makes the equality hold they will see this test fail and
 * know to re-check the framing rather than assume the fixture is stale.
 */
final class Regression_d_bsize_ceiling_binds_actual_body {

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_d_bsize_ceiling_binds_actual_body.class.getResourceAsStream("/leios/" + name)) {
      return in.readAllBytes();
    }
  }

  private static long summedSegments(BlockView v) {
    long n = 0;
    for (byte[] s : v.bodySegments()) {
      n += s.length;
    }
    return n;
  }

  /**
   * The adversarial leader's block: the 330-tx fixture with its declared {@code block_body_size}
   * rewritten from 66 007 to 1. The encoding {@code 1a 00 01 01 d7} occurs exactly once in the
   * fixture, and 1 encodes to the same five-byte width, so every offset — and therefore the body
   * itself — is untouched. This is precisely what a leader can sign: the body hash commits to the
   * body's bytes, not to the declared length, so the block is internally consistent.
   */
  private static byte[] underDeclaredBlock() throws Exception {
    byte[] b = resource("rb-67555-dijkstra-nonseg-330tx.cbor");
    byte[] declared66007 = {0x1a, 0x00, 0x01, 0x01, (byte) 0xd7};
    int at = indexOf(b, declared66007);
    assertTrue(at >= 0, "the declared block_body_size encoding must be locatable in the fixture");
    byte[] out = b.clone();
    out[at] = 0x1a;
    out[at + 1] = 0x00;
    out[at + 2] = 0x00;
    out[at + 3] = 0x00;
    out[at + 4] = 0x01; // block_body_size = 1
    return out;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  @Test
  @DisplayName("a large body under a tiny declared block_body_size is refused (the bypass)")
  void theCeilingBindsTheActualBodyNotTheDeclaredSize() throws Exception {
    byte[] fetched = underDeclaredBlock();
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(fetched));
    assertEquals(1L, view.header().bodySize(), "the crafted header declares 1 byte");
    long actual = summedSegments(view);
    assertTrue(actual > 60_000, "while the body it ships is ~66 kB: " + actual);

    // A realistic ceiling: above the declared 1, far below the real body. Before the fix this
    // passed both the declared-side ceiling AND the body-hash check, and bean applied the block.
    ProtocolException ex =
        org.junit.jupiter.api.Assertions.assertThrows(
            ProtocolException.class,
            () -> FetchedBlockVerifier.verify(fetched, view.header(), pointOf(view), 1_000L));
    assertTrue(
        ex.getMessage().contains(String.valueOf(actual)),
        "the rejection must name the ACTUAL body length: " + ex.getMessage());
  }

  @Test
  @DisplayName("a canonical block under the ceiling still verifies — no false reject")
  void aCanonicalBlockUnderTheCeilingStillVerifies() throws Exception {
    byte[] fetched = resource("rb-67555-dijkstra-nonseg-330tx.cbor");
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(fetched));
    // 90 112 = the real maxBlockBodySize on mainnet-class networks; comfortably above this body.
    assertDoesNotThrow(
        () -> FetchedBlockVerifier.verify(fetched, view.header(), pointOf(view), 90_112L),
        "a real on-chain block must still verify under a realistic ceiling");
  }

  @Test
  @DisplayName("the ceiling stays inert when unwired (maxBlockBodySize <= 0)")
  void theCeilingIsInertWhenUnwired() throws Exception {
    byte[] fetched = resource("rb-67555-dijkstra-nonseg-330tx.cbor");
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(fetched));
    assertDoesNotThrow(
        () -> FetchedBlockVerifier.verify(fetched, view.header(), pointOf(view), 0L));
  }

  @Test
  @DisplayName("MEASUREMENT: declared != summed segments on a real block — why D-BSIZE is partial")
  void realFixturesShowTheDeclaredSizeIsNotTheSummedSegmentLength() throws Exception {
    // This is the evidence that D-BSIZE's stated fix ("compare against the summed segment length")
    // cannot be applied as written. It is a measurement, not an aspiration: if it ever starts
    // failing, the framing changed and the equality half can be revisited — do not "fix" this test
    // by relaxing it.
    BlockView withContent =
        BlockView.decode(
            BlockView.unwrapFetchedBlock(resource("rb-67555-dijkstra-nonseg-330tx.cbor")));
    assertEquals(
        66_007L, withContent.header().bodySize(), "declared block_body_size of the 330-tx block");
    assertEquals(66_006L, summedSegments(withContent), "its summed body-segment length");
    assertTrue(
        withContent.isNonSegregatedDijkstra(), "the delta is on the non-segregated Dijkstra arm");

    // The fixtures where declared DOES equal summed are all empty blocks — one byte per segment —
    // so they are no evidence that the equality holds for a body with content.
    for (String empty :
        new String[] {"blk-17246-conway.cbor", "rb-81117-dijkstra.cbor"}) {
      BlockView v = BlockView.decode(BlockView.unwrapFetchedBlock(resource(empty)));
      assertEquals(
          v.header().bodySize(),
          summedSegments(v),
          empty + ": equality holds here, but every segment is 1 byte");
      for (byte[] seg : v.bodySegments()) {
        assertEquals(1, seg.length, empty + ": confirms this fixture is an EMPTY block");
      }
    }
  }

  private static Point pointOf(BlockView v) {
    return new Point(v.header().slot(), v.header().headerHash());
  }
}

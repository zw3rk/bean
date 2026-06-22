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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Decoding of a Leios-testnet <b>Ranking Block</b> (Dijkstra block arm 8). The golden fixture
 * {@code rb-81117-dijkstra.cbor} is a <b>real testnet RB</b> captured from {@code
 * leios-node.play.dev.cardano.org} (block 81117): a Praos header + the four Conway body segments +
 * the two Leios segments ({@code announced_eb}, {@code certificate}). Positive (real block, both
 * tag-24-wrapped and bare) + negative (wrong era arm, too few segments).
 */
final class DijkstraBlockTest {

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        DijkstraBlockTest.class.getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      return in.readAllBytes();
    }
  }

  @Test
  void decodesRealTestnetRankingBlock() throws IOException {
    DijkstraBlock rb = DijkstraBlock.decode(fixture());
    assertEquals(81117, rb.header().blockNo(), "block_no from the Praos header");
    assertEquals(1689116, rb.header().slot(), "slot from the Praos header");
    assertEquals(0, rb.transactionCount(), "block 81117 carries no transactions");
    // seg4 (leios_cert) is present here as an empty array (0x80, placeholder); seg5 (peras_cert) is
    // null. (The EB announcement is in the Praos header, not the body — see DijkstraBlock Javadoc.)
    assertTrue(rb.leiosCert().isPresent(), "seg4 leios_cert is present (non-null 0x80) in 81117");
    assertFalse(rb.perasCert().isPresent(), "seg5 peras_cert is null in 81117");
    // The keystone: bean's recomputed body hash matches the header's declared block_body_hash.
    assertTrue(rb.bodyHashValid(), "recomputed body hash matches the header");
  }

  @Test
  void decodesTheTag24WrappedForm() throws IOException {
    byte[] inner = fixture();
    CborWriter w = new CborWriter();
    w.writeTag(24).writeBytes(inner); // #6.24(bstr) — the on-the-wire BlockFetch form
    DijkstraBlock rb = DijkstraBlock.decode(w.toByteArray());
    assertEquals(81117, rb.header().blockNo());
    assertTrue(rb.bodyHashValid());
  }

  @Test
  void rejectsNonDijkstraEraArm() {
    // [7, [ [] ]] — a Conway (arm 7) block; DijkstraBlock must refuse it.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(7).writeArrayHeader(1).writeArrayHeader(0);
    assertThrows(IllegalArgumentException.class, () -> DijkstraBlock.decode(w.toByteArray()));
  }

  @Test
  void rejectsTooFewSegments() {
    // [8, [ [], [] ]] — Dijkstra arm but only two body segments (needs six).
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(8).writeArrayHeader(2).writeArrayHeader(0).writeArrayHeader(0);
    assertThrows(IllegalArgumentException.class, () -> DijkstraBlock.decode(w.toByteArray()));
  }
}

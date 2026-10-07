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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * CBD cluster {@code block-indef-outer-array-crash}: {@link ConwayShapedBody#of} on a view built
 * from an indefinite-length block record returns the same transactions as the definite form. The
 * record is Conway {@code [_ header b w a i]} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:47-55}, {@code const 5}) and Dijkstra
 * {@code [_ header block_body]} (Leios pin {@code d93c6546}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:34-42}, {@code const 2}). Before the
 * arity fix such a view held no body segments and the body decoder indexed an empty list. Inputs
 * re-frame repository-owned real blocks that carry transactions; no dataset bytes.
 */
final class Regression_cbd_block_indefinite_outer_shaped_body {

  private static BlockView real(String resource) throws Exception {
    try (InputStream in =
        Regression_cbd_block_indefinite_outer_shaped_body.class.getResourceAsStream(resource)) {
      return BlockView.decode(BlockView.unwrapFetchedBlock(in.readAllBytes()));
    }
  }

  /** {@code [era, [_ header, segment…, break]]}. */
  private static BlockView indefinite(BlockView v) {
    ByteArrayOutputStream outer = new ByteArrayOutputStream();
    outer.write(0x9f);
    outer.writeBytes(v.headerCbor());
    v.bodySegments().forEach(outer::writeBytes);
    outer.write(0xff);
    return BlockView.decode(
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(v.eraIndex())
            .writeEncoded(outer.toByteArray())
            .toByteArray());
  }

  private static void assertSameTransactions(BlockView definite) {
    BlockView indef = indefinite(definite);
    ConwayBlockBody want = ConwayShapedBody.of(definite);
    ConwayBlockBody got = ConwayShapedBody.of(indef);
    assertTrue(want.transactions().size() > 0, "the fixture carries transactions");
    assertEquals(want.transactions().size(), got.transactions().size());
    for (int i = 0; i < want.transactions().size(); i++) {
      var w = want.transactions().get(i);
      var g = got.transactions().get(i);
      assertArrayEquals(w.bodyBytes(), g.bodyBytes(), "body " + i);
      assertArrayEquals(w.witnessBytes(), g.witnessBytes(), "witnesses " + i);
      assertArrayEquals(w.auxBytes(), g.auxBytes(), "aux " + i);
      assertEquals(w.valid(), g.valid(), "valid " + i);
      assertEquals(w.decoded(), g.decoded(), "decoded " + i);
    }
  }

  @Test
  void conwayIndefiniteOuterGivesTheDefiniteFormsTransactions() throws Exception {
    BlockView def = real("/block/preview-conway-block-txs.cbor");
    assertTrue(def.isConway());
    assertFalse(def.isNonSegregatedDijkstra());
    assertSameTransactions(def);
  }

  @Test
  void dijkstraIndefiniteOuterGivesTheDefiniteFormsTransactions() throws Exception {
    BlockView def = real("/leios/rb-67555-dijkstra-nonseg-330tx.cbor");
    assertTrue(def.isNonSegregatedDijkstra());
    assertSameTransactions(def);
  }
}

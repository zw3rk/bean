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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A Dijkstra block with no transaction and a malformed certificate slot is refused by the body
 * decoder the node's follow admits blocks through ({@link ConwayShapedBody#of}), as the Haskell
 * block-body decoder refuses it (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695},
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-206}). Such a
 * block has no transaction, so no fold census entry would ever flag it: the refusal has to happen
 * at decode. Inputs are hand-built; the (-) case mirrors the dataset's {@code dijkstra/block_body}
 * zap samples that differ from a valid body only in the certificate slot.
 */
final class Regression_dijkstra_certificate_slots_refused_at_admission {

  private static BlockView viewOf(byte[] body) {
    return new BlockView(BlockView.DIJKSTRA_BLOCK, null, new byte[0], List.of(body), new byte[0]);
  }

  private static byte[] body(byte[] leios, byte[] peras) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(0)
        .writeEncoded(leios)
        .writeEncoded(peras)
        .toByteArray();
  }

  private static byte[] certWithSigners(int signers) {
    byte[] filled = new byte[signers];
    Arrays.fill(filled, (byte) 1);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(filled)
        .writeBytes(infinity())
        .toByteArray();
  }

  /** The compressed point at infinity of G1, a signature the Haskell decoder admits. */
  private static byte[] infinity() {
    byte[] point = new byte[48];
    point[0] = (byte) 0xc0;
    return point;
  }

  private static byte[] nil() {
    return new CborWriter().writeNull().toByteArray();
  }

  @Test
  void aBlockWithOversizedSignersAndNoTransactionIsRefused() {
    BlockView view = viewOf(body(certWithSigners(8193), nil()));
    assertThrows(IllegalStateException.class, () -> ConwayShapedBody.of(view));
    assertThrows(IllegalStateException.class, () -> ConwayShapedBody.of(view, true));
  }

  @Test
  void aBlockWithANonByteStringPerasSlotIsRefused() {
    byte[] floatSlot = {(byte) 0xf9, 0x3c, 0x00};
    BlockView view = viewOf(body(nil(), floatSlot));
    assertThrows(IllegalStateException.class, () -> ConwayShapedBody.of(view));
  }

  @Test
  void theSameBlockWithAWellFormedCertificateIsAdmitted() {
    BlockView view =
        viewOf(body(certWithSigners(8192), new CborWriter().writeBytes(new byte[3]).toByteArray()));
    assertEquals(0, ConwayShapedBody.of(view).transactions().size());
    assertEquals(0, ConwayShapedBody.of(viewOf(body(nil(), nil()))).transactions().size());
  }
}

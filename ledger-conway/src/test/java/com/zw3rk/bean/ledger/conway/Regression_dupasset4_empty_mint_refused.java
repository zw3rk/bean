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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * DUPASSET-4: a supplied empty mint ({@code 9: {}}) fails the body decode from Conway on.
 *
 * <p>Conway reads key 9 with {@code fieldGuarded (emptyFailure "Mint" "non-empty") (== mempty)}
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:214-218}, the same at {@code
 * a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0}); Dijkstra with {@code failOnMempty}
 * ({@code Dijkstra/TxBody.hs:384-390} at {@code d93c6546}, {@code 505fa722}, {@code 9df9f98c}), and
 * from decoder version 12 the outer map itself must be non-empty ({@code decodeDijkstra}, {@code
 * Mary/Value.hs:324}). bean decoded {@code 9: {}} as no mint. Mary to Babbage have no guard (the
 * mint is pruned, {@code decodeWithPrunning}), so a pre-Conway body keeps it.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_dupasset4_empty_mint_refused {

  private static final List<String> EMPTY = List.of("a0", "bfff");

  private static List<byte[]> blockSegments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  /** (-) An empty mint fails at decoder versions 9 and 12, on the wire and in a Conway block. */
  @Test
  void anEmptyMintIsRefused() {
    for (String empty : EMPTY) {
      byte[] body = bodyWith(9, hex(empty));
      for (int version : new int[] {9, 12}) {
        IllegalStateException refused =
            assertThrows(
                IllegalStateException.class,
                () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, version),
                empty + " at " + version);
        assertTrue(refused.getMessage().contains("'Mint' must be non-empty"), refused.getMessage());
      }
      for (int major : new int[] {9, 10, 11, 12}) {
        assertThrows(
            IllegalStateException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            empty + " on the wire at major " + major);
      }
      assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(blockSegments(body)));
    }
  }

  /** (+) A non-empty mint decodes; a pre-Conway body and the lenient re-read keep an empty one. */
  @Test
  void aNonEmptyMintAndPreConwayBodiesAreUnaffected() {
    byte[] mint = cat(hex("a1581c"), filled(28, 0x55), hex("a14001"));
    byte[] body = bodyWith(9, mint);
    for (int major : new int[] {9, 12}) {
      assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithBody(body), major));
    }
    byte[] empty = bodyWith(9, hex("a0"));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(empty, true, ConwayTx.BodyLevel.TOP_LEVEL, 9));
    assertDoesNotThrow(() -> ConwayBlockBody.decode(blockSegments(empty), true));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(empty));
  }
}

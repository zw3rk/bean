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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * ZD1: {@code required_signers} (body key 14) may be empty from Dijkstra on.
 *
 * <p>Conway's field is {@code fieldGuarded (emptyFailure "Required Signer Hashes" "non-empty")
 * null} (cardano-ledger {@code 9df9f98c}, {@code Conway/TxBody.hs:230-235}), so an empty set fails
 * the Conway decode. Dijkstra reads its guards with {@code decodeGuards}, which is {@code
 * decodeOSet} over the elements ({@code Dijkstra/TxBody.hs:1662-1678}, wired at {@code :401}) and
 * has no emptiness check. bean applied the Conway rule at decoder version 12 as well, and refused a
 * Dijkstra body the Dijkstra ledger accepts.
 */
final class Regression_zd1_dijkstra_empty_required_signers {

  private static byte[] emptySigners() {
    return bodyWith(14, hex("80"));
  }

  /** (+) At decoder version 12 an empty guards set decodes to no signer. */
  @Test
  void anEmptyGuardsSetDecodesAtDijkstra() {
    byte[] body = emptySigners();
    assertEquals(
        0,
        ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 12)
            .requiredSigners()
            .size());
    assertEquals(
        0, ConwayTx.decodeTransaction(txWithBody(body), 12).body().requiredSigners().size());
  }

  /** (−) Conway still refuses it, at every Conway major and on the Conway entry. */
  @Test
  void anEmptySetIsStillRefusedInConway() {
    byte[] body = emptySigners();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeConwayTransaction(txWithBody(body)));
    for (int major : new int[] {9, 10, 11}) {
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(txWithBody(body), major),
          "protocol major " + major);
    }
  }

  /** (+) A non-empty set is unaffected at both versions. */
  @Test
  void aNonEmptySetStillDecodes() {
    byte[] body = bodyWith(14, cat(hex("81"), bstr(filled(28, 0x61))));
    for (int major : new int[] {9, 12}) {
      assertEquals(
          1,
          ConwayTx.decodeTransaction(txWithBody(body), major).body().requiredSigners().size(),
          "protocol major " + major);
    }
  }
}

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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a <em>top-level</em> {@code transaction_body} carrying key 24 ({@code
 * required_top_level_guards}) must be rejected.
 *
 * <p>Bug: the shared {@link DijkstraTx#decodeBody(byte[])} captured key 24 regardless of level, so
 * a top-level body that carried it was silently accepted (the field was surfaced as {@code
 * requiredTopLevelGuards}). The Dijkstra ledger's level-aware body decoder restricts key 24 to a
 * {@code sub_transaction_body} only ({@code SSubTx <- sTxLevel} in {@code Dijkstra/TxBody.hs} @
 * 9edd1c664); a {@code transaction_body} (top level, {@code STopTx}) that carries key 24 hits the
 * sparse decoder's {@code invalidKey} path and is rejected ({@code Coders.hs}: an unmatched map key
 * raises a decoder error — it is <b>not</b> silently skipped). Accepting it was an
 * accept-what-the-node-rejects hazard.
 *
 * <p>The CDDL @ 9edd1c664 confirms the asymmetry: {@code transaction_body} lists keys 0-22,23,25,26
 * (no 24, line 138); only {@code sub_transaction_body} lists key 24 (line 810).
 */
final class Regression_top_level_required_top_level_guards {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void rejectsRequiredTopLevelGuardsAtTopLevel() {
    // A top-level body {0: inputs, 1: outputs, 2: fee, 24: required_top_level_guards}. Key 24 is
    // valid ONLY inside a sub_transaction_body; at the top level the Dijkstra decoder rejects it.
    byte[] credHash = filled(28, 0x24);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(24) // required_top_level_guards = { credential => plutus_data/nil }
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [1, script_hash]
            .writeUInt(1)
            .writeBytes(credHash)
            .writeNull() // plutus_data = nil
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(rawBody));
  }
}

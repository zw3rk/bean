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
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a {@code sub_transaction_body} that carries a forbidden key must be rejected by the
 * key's <em>presence</em>, not by its decoded value.
 *
 * <p>Bug: {@code SubTransaction.requireStrictSubset} checked the <em>decoded</em> fee ({@code
 * conway.fee() != 0}) and the decoded collateral ({@code != Collateral.NONE}). A sub-tx body with
 * an explicit {@code 2: 0} (fee key present, value 0) or an explicit-but-empty collateral therefore
 * slipped through — bean accepted it while the Dijkstra network rejects it. The Dijkstra body
 * decoder is level-aware ({@code Dijkstra/TxBody.hs} @ 9edd1c664): a {@code sub_transaction_body}
 * ({@code SSubTx}) has <b>no</b> field picker for keys 2 (fee), 13/16/17 (collateral) or 23 (nested
 * sub-transactions), so any of them hits the sparse decoder's {@code invalidKey} path and is
 * rejected ({@code Coders.hs}). The CDDL @ 9edd1c664 confirms it: {@code sub_transaction_body} omits
 * keys 2, 13, 16, 17, 23. Rejection must be by key presence — an explicit {@code 2: 0} is still a
 * forbidden key.
 */
final class Regression_sub_tx_forbidden_keys_by_presence {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Wrap a sub_transaction_body into a 258-tagged single-element sub_transactions ordered set. */
  private static byte[] subTxSet(byte[] subBody) {
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(subBody)
            .writeMapHeader(0) // witness set
            .writeNull() // aux
            .toByteArray();
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeEncoded(subTx).toByteArray();
  }

  @Test
  void rejectsSubTxBodyWithExplicitZeroFeeKey() {
    // sub_transaction_body {0: [], 1: [], 2: 0}. Key 2 (fee) is forbidden in a sub-tx body
    // REGARDLESS
    // of its value — an explicit 2:0 must still be rejected (by presence, not by value).
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee = 0 — FORBIDDEN key in a sub_transaction_body
            .writeUInt(0)
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> SubTransaction.decodeOrderedSet(subTxSet(subBody)));
  }

  @Test
  void rejectsSubTxBodyWithCollateralKey() {
    // sub_transaction_body carrying key 13 (collateral). Collateral keys (13/16/17) are forbidden
    // in
    // a sub-tx body — the fee for the whole hierarchy (and its collateral) is the parent's.
    byte[] collateralInput = filled(32, 0xCC);
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(13) // collateral = nonempty_set<transaction_input> — FORBIDDEN
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateralInput)
            .writeUInt(0)
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> SubTransaction.decodeOrderedSet(subTxSet(subBody)));
  }

  @Test
  void rejectsSubTxBodyWithTotalCollateralKey() {
    // sub_transaction_body carrying key 17 (total collateral) — also a forbidden collateral key.
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(17) // total collateral = coin — FORBIDDEN
            .writeUInt(1_000_000)
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> SubTransaction.decodeOrderedSet(subTxSet(subBody)));
  }
}

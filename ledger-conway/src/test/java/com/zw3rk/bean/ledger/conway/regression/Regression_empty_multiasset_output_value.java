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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import org.junit.jupiter.api.Test;

/**
 * Regression: a Conway transaction output whose value is the {@code [coin, {}]} form — a {@code
 * [coin, multiasset]} pair with an <b>empty</b> multiasset map — must decode as the bare-coin (ada)
 * value, not be rejected as malformed.
 *
 * <p>This form is on-chain: a PreProd block at <b>slot 125343500</b> carries such an output, and
 * the Haskell ledger ({@code cborg}) decodes it as ada. bean's {@link ConwayTx} output-value
 * decoder threw {@code "output value with an empty multiasset is malformed"}, so the follower could
 * not decode the block and <b>wedged</b> — retrying and reconnecting forever, never crossing the
 * slot (it blocked the van Rossem 293→294 fork soak). This is the same leniency the snapshot {@code
 * MemPackTxOut} path already applies (and the {@code conway-decode-leniency} principle: match the
 * Haskell ledger's leniency, do not assume the chain is wrong).
 */
final class Regression_empty_multiasset_output_value {

  @Test
  void emptyMultiassetOutputValueDecodesAsAda() {
    byte[] inputTxId = new byte[32];
    byte[] address = new byte[29]; // Shelley address: header + 28-byte payment credential
    address[0] = 0x61; // enterprise, key credential
    long coin = 2_000_000;

    // tx_body {0: set[input], 1: [output {0: addr, 1: [coin, {}]}], 2: fee} — value is the
    // [coin, multiasset] pair with an EMPTY multiasset map (major type 5, length 0).
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeTag(258) // set
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeArrayHeader(2) // value = [coin, multiasset]
            .writeUInt(coin)
            .writeMapHeader(0) // EMPTY multiasset — the wedging shape
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();

    Transaction tx =
        assertDoesNotThrow(() -> ConwayTx.decodeBody(body), "must not wedge the decode");
    assertEquals(1, tx.outputs().size());
    assertEquals(coin, tx.outputs().get(0).value().coin(), "decodes the coin");
    assertFalse(
        tx.outputs().get(0).value().hasMultiAsset(),
        "an empty multiasset decodes as ada, not as a multiasset value");
  }
}

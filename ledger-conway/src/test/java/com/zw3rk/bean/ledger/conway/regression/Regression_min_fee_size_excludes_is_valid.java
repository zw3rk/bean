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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the replay benchmark on real Preview blocks (baseline {@code ca3fd0bf}) caught a
 * min-fee divergence — bean computed 175533 for a transaction the network accepted at 175489, i.e.
 * bean's size was exactly 1 byte too large (Preview {@code minFeeA = 44}, so +1 byte = +44 lovelace).
 * In enforce mode this is a <em>false-reject</em> = a self-inflicted chain split.
 *
 * <p>Root cause: bean sized the transaction as {@code [body, wits, is_valid (, aux)]}, but the
 * Cardano ledger sizes it via {@code toCBORForSizeComputation} (Alonzo {@code Tx.hs}):
 *
 * <pre>{@code encodeListLen 3 <> encCBOR body <> encCBOR wits <> encodeNullStrictMaybe encCBOR aux}</pre>
 *
 * — a <b>fixed 3-element</b> {@code [body, wits, aux/null]} that <b>excludes {@code is_valid}</b> and
 * <b>always</b> carries the auxiliary slot (CBOR {@code null} when absent). For a tx <em>without</em>
 * aux the two forms coincide (the {@code is_valid} byte and the {@code null} byte are both 1 byte —
 * which is why the no-aux wallet send reconciled and the bug hid). For a tx <em>with</em> aux, bean's
 * stray {@code is_valid} byte makes it exactly 1 byte too large.
 */
final class Regression_min_fee_size_excludes_is_valid {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void minFeeSizeOfAnAuxBearingTxExcludesTheIsValidByte() {
    // A minimal valid Conway tx body {0: inputs, 1: outputs, 2: fee}.
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(64, 0x22))
            .toByteArray();
    // A stand-in auxiliary_data item (captured raw by the block-body decoder).
    byte[] aux = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(42).toByteArray();

    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(), // tx_bodies
            new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(), // tx_wits
            new CborWriter()
                .writeMapHeader(1)
                .writeUInt(0)
                .writeEncoded(aux)
                .toByteArray(), // auxiliary_data_set {0: aux}
            new CborWriter().writeArrayHeader(0).toByteArray()); // invalid_transactions

    ConwayBlockBody.BlockTransaction bt = ConwayBlockBody.decode(segments).transactions().get(0);
    assertNotNull(bt.auxBytes(), "this tx carries auxiliary data");

    // toCBORForSizeComputation with aux present: array(3) head (1) + body + wits + aux.
    // The is_valid byte must NOT be counted (the bug added it: +1 byte => +minFeeA lovelace).
    assertEquals(
        1L + body.length + wits.length + bt.auxBytes().length,
        bt.size(),
        "min-fee tx size is [body, wits, aux/null] (3 elements) — it excludes the is_valid byte");
  }
}

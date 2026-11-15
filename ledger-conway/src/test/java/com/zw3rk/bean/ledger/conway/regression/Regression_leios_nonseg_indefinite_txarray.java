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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (LF-9): a Dijkstra CIP-176 <b>non-segregated</b> {@code block_body}'s {@code
 * transactions} element — and each inner {@code transaction} — can be a CBOR
 * <b>indefinite-length</b> array ({@code 0x9F … 0xFF}), for which {@link
 * com.zw3rk.bean.cbor.CborReader#readArrayHeader()} returns {@code -1}.
 *
 * <p>The original {@link ConwayBlockBody#decodeNonSegregated(byte[])} did {@code new
 * ArrayList<>((int) txCount)} with {@code txCount == -1}, throwing {@code IllegalArgumentException:
 * Illegal Capacity: -1} (and its count-bounded loop would have skipped every transaction). This
 * wedged the live leios follow at block 28356 / slot 571184 with a reorg-sink-apply failure. The
 * empty HF-boundary block 17247 used a <b>definite</b> {@code []} (covered by {@code
 * ConwayBlockBodyNonSegregatedTest} and {@code Regression_184c}/{@code 187}); only a
 * <b>populated</b> live Dijkstra block hits the indefinite form.
 *
 * <p>The fix drives both the outer transactions loop and the inner transaction loop off {@code
 * tryReadBreak()} when the length is indefinite. This test pins that behaviour and asserts the
 * definite forms still decode unchanged (no regression). Fix committed d90de536f; deployed live.
 */
final class Regression_leios_nonseg_indefinite_txarray {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal, decodable Conway/Dijkstra transaction body (one input, one output, a fee). */
  private static byte[] txBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2) // fee
        .writeUInt(170_000)
        .toByteArray();
  }

  /** A witness set with a single vkey witness. */
  private static byte[] witnessSet() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(64, 0x22))
        .toByteArray();
  }

  /** A small, valid CBOR item standing in for auxiliary_data (stored verbatim by the decoder). */
  private static byte[] auxData() {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeMapHeader(0).toByteArray();
  }

  /** One transaction as a DEFINITE triple: [body, wits, aux/nil]. */
  private static void writeDefiniteTx(CborWriter w, byte[] body, byte[] wits) {
    w.writeArrayHeader(3).writeEncoded(body).writeEncoded(wits).writeNull();
  }

  // --- the bug: the transactions element is an INDEFINITE-length array (0x9F … 0xFF) -------------

  @Test
  void indefiniteTransactionsArrayDecodesWithoutIllegalCapacity() {
    // [nil, 0x9F <tx> <tx> 0xFF, nil, nil] — the populated live-Dijkstra shape.
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull(); // invalid_transactions = nil
    w.beginIndefiniteArray(); // transactions = 0x9F … 0xFF
    writeDefiniteTx(w, txBody(), witnessSet());
    writeDefiniteTx(w, txBody(), witnessSet());
    w.writeBreak();
    w.writeNull().writeNull(); // leios_certificate, peras_certificate

    // The old `new ArrayList<>((int) -1)` threw Illegal Capacity here.
    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());

    assertEquals(2, bb.transactions().size(), "both txs in the indefinite array are decoded");
    for (ConwayBlockBody.BlockTransaction bt : bb.transactions()) {
      assertTrue(bt.valid(), "not in invalid_transactions ⇒ valid");
      assertNull(bt.auxBytes(), "nil aux slot ⇒ no auxiliary data");
      assertEquals(170_000, bt.tx().fee(), "fee decoded from the combined body");
      assertEquals(
          1, bt.witnessSet().vkeyWitnesses().size(), "witness paired from the same triple");
    }
  }

  @Test
  void indefiniteInnerTransactionDecodes() {
    // Also cover a transaction that is ITSELF an indefinite array: 0x9F body wits aux 0xFF,
    // nested inside an indefinite transactions array.
    byte[] aux = auxData();
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull();
    w.beginIndefiniteArray(); // transactions
    w.beginIndefiniteArray() // transaction = 0x9F body wits aux 0xFF
        .writeEncoded(txBody())
        .writeEncoded(witnessSet())
        .writeEncoded(aux)
        .writeBreak();
    w.writeBreak(); // end transactions
    w.writeNull().writeNull();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());

    assertEquals(1, bb.transactions().size());
    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertTrue(bt.valid());
    assertEquals(170_000, bt.tx().fee(), "fee decoded from an indefinite inner transaction");
    assertEquals(
        1, bt.witnessSet().vkeyWitnesses().size(), "witness paired from the indefinite triple");
    assertNotNull(bt.auxBytes(), "present aux slot in an indefinite tx is retained");
    assertEquals(Arrays.toString(aux), Arrays.toString(bt.auxBytes()), "aux bytes stored verbatim");
  }

  @Test
  void invalidTransactionSetHonouredWithIndefiniteArray() {
    // invalid_transactions = [1] ⇒ the SECOND tx of an indefinite array is a phase-2 failure.
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeArrayHeader(1).writeUInt(1); // invalid_transactions = [1]
    w.beginIndefiniteArray();
    writeDefiniteTx(w, txBody(), witnessSet()); // index 0
    writeDefiniteTx(w, txBody(), witnessSet()); // index 1
    w.writeBreak();
    w.writeNull().writeNull();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());

    assertEquals(2, bb.transactions().size());
    assertTrue(bb.transactions().get(0).valid(), "index 0 not in invalid set ⇒ valid");
    assertFalse(bb.transactions().get(1).valid(), "index 1 in invalid_transactions ⇒ not valid");
  }

  // --- no regression: the DEFINITE forms (empty and single) still decode
  // --------------------------

  @Test
  void emptyDefiniteArrayStillDecodes() {
    // The real magic-164 fork-boundary block 17247: [nil, [], nil, nil].
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(0) // definite empty transactions
            .writeNull()
            .writeNull()
            .toByteArray();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(body);
    assertEquals(0, bb.transactions().size(), "an empty definite body carries no transactions");
  }

  @Test
  void singleDefiniteTransactionStillDecodes() {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull();
    w.writeArrayHeader(1); // definite one transaction
    writeDefiniteTx(w, txBody(), witnessSet());
    w.writeNull().writeNull();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());
    assertEquals(1, bb.transactions().size());
    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertTrue(bt.valid());
    assertEquals(170_000, bt.tx().fee());
  }
}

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>The silent UTxO fork.</b> {@code prototype-2026w36} moves a transaction's {@code is_valid}
 * flag out of the block body's leading {@code invalid_transactions} set and onto the end of every
 * transaction (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl:3-9,109-113}):
 *
 * <pre>
 *   -block_body = [invalid_transactions/nil, [* transaction], leios_cert/nil, peras_cert/nil]
 *   +block_body = [[* block_transaction], leios_cert/nil, peras_cert/nil]
 *   +block_transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil, bool]
 * </pre>
 *
 * <p>bean's per-transaction loop <em>structurally survived</em> the new shape: it read the trailing
 * {@code bool} as one more anonymous trailing item and threw it away, so with no {@code
 * invalid_transactions} set to consult EVERY transaction came out marked valid. A phase-2-invalid
 * transaction would then have consumed its <b>inputs</b> where the network consumed its
 * <b>collateral</b> — a divergence that never announces itself, because both sides accept the block
 * and only the UTxO sets differ from that point on.
 *
 * <p>The fix reads the arity it actually receives and asserts it: 4 body fields ⇒ w35 grammar with
 * 3-element transactions, 3 body fields ⇒ w36 grammar with 4-element transactions. Any other shape
 * — including a w35 body carrying w36 transactions, the exact mismatch that produced the bug — is a
 * loud refusal naming what was expected and what arrived.
 *
 * <p>CON3-1 extends the same rule to the indefinite-length outer framing ({@code 0x9F ... 0xFF}),
 * which upstream accepts: the item count stands in for the missing arity (4 ⇒ w35, 3 ⇒ w36), and
 * any other count is refused by name.
 */
final class Regression_w36_block_transaction_trailing_is_valid {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal decodable Conway transaction body: one input, one output, a fee. */
  private static byte[] txBody(int inputSeed) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, inputSeed))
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
  }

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

  /** w36 {@code block_transaction = [body, wits, aux/nil, bool]}. */
  private static void writeW36Transaction(CborWriter w, int seed, boolean isValid) {
    w.writeArrayHeader(4)
        .writeEncoded(txBody(seed))
        .writeEncoded(witnessSet())
        .writeNull()
        .writeBool(isValid);
  }

  /** w35 {@code transaction = [body, wits, aux/nil]}. */
  private static void writeW35Transaction(CborWriter w, int seed) {
    w.writeArrayHeader(3).writeEncoded(txBody(seed)).writeEncoded(witnessSet()).writeNull();
  }

  /** w36 {@code block_body = [[* block_transaction], leios_cert/nil, peras_cert/nil]}. */
  private static byte[] w36Body(List<Boolean> validity) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeArrayHeader(validity.size());
    for (int i = 0; i < validity.size(); i++) {
      writeW36Transaction(w, 0x30 + i, validity.get(i));
    }
    return w.writeNull().writeNull().toByteArray();
  }

  // ---------------------------------------------------------------- w36 (the respin) ----

  @Test
  void w36MarksAPhase2InvalidTransactionInvalid() {
    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w36Body(List.of(false)));
    assertEquals(1, bb.transactions().size());
    assertFalse(
        bb.transactions().get(0).valid(),
        "the trailing is_valid=false is the ONLY validity signal a w36 body carries; reading it as"
            + " valid spends inputs where the network spends collateral");
  }

  @Test
  void w36CarriesTheValidityOfEachTransactionAtItsOwnIndex() {
    ConwayBlockBody bb =
        ConwayBlockBody.decodeNonSegregated(w36Body(List.of(true, false, true, false)));
    assertEquals(4, bb.transactions().size());
    assertTrue(bb.transactions().get(0).valid());
    assertFalse(bb.transactions().get(1).valid());
    assertTrue(bb.transactions().get(2).valid());
    assertFalse(bb.transactions().get(3).valid());
  }

  @Test
  void w36PairsTheBodyAndWitnessOfEachTransaction() {
    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w36Body(List.of(true)));
    ConwayBlockBody.BlockTransaction bt = bb.transactions().get(0);
    assertEquals(170_000, bt.tx().fee());
    assertEquals(1, bt.witnessSet().vkeyWitnesses().size());
  }

  @Test
  void w36TolerentOfIndefiniteFraming() {
    CborWriter w = new CborWriter().writeArrayHeader(3);
    w.beginIndefiniteArray();
    writeW36Transaction(w, 0x40, false);
    w.writeBreak();
    byte[] body = w.writeNull().writeNull().toByteArray();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(body);
    assertEquals(1, bb.transactions().size());
    assertFalse(bb.transactions().get(0).valid(), "indefinite framing does not lose is_valid");
  }

  @Test
  void w36RefusesAThreeElementTransaction() {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeArrayHeader(1);
    writeW35Transaction(w, 0x50);
    byte[] body = w.writeNull().writeNull().toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(e.getMessage().contains("block_transaction"), e.getMessage());
    assertTrue(e.getMessage().contains("4"), e.getMessage());
    assertTrue(e.getMessage().contains("3"), e.getMessage());
  }

  // ------------------------------------------------------------- w35 (the deployed net) ----

  @Test
  void w35StillReadsValidityFromTheInvalidTransactionsSet() {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeTag(258).writeArrayHeader(1).writeUInt(1); // invalid_transactions = {1}
    w.writeArrayHeader(2);
    writeW35Transaction(w, 0x60);
    writeW35Transaction(w, 0x61);
    byte[] body = w.writeNull().writeNull().toByteArray();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(body);
    assertEquals(2, bb.transactions().size());
    assertTrue(bb.transactions().get(0).valid());
    assertFalse(bb.transactions().get(1).valid());
  }

  /**
   * The precise byte pattern that produced the silent fork: a w35-shaped body (4 fields, hence no
   * per-transaction flag is expected) whose transactions carry the w36 trailing bool. bean used to
   * read the bool as an anonymous trailing item, discard it, and mark the transaction valid because
   * {@code invalid_transactions} was {@code nil}.
   */
  @Test
  void w35RefusesAFourElementTransactionInsteadOfDiscardingItsFlag() {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(1);
    writeW36Transaction(w, 0x70, false);
    byte[] body = w.writeNull().writeNull().toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(e.getMessage().contains("transaction"), e.getMessage());
    assertTrue(e.getMessage().contains("3"), e.getMessage());
    assertTrue(e.getMessage().contains("4"), e.getMessage());
  }

  // ------------------------------------------------------------------- neither grammar ----

  @Test
  void aBodyOfAnUnknownArityIsRefusedByName() {
    byte[] body =
        new CborWriter()
            .writeArrayHeader(5)
            .writeNull()
            .writeArrayHeader(0)
            .writeNull()
            .writeNull()
            .writeNull()
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(e.getMessage().contains("block_body"), e.getMessage());
    assertTrue(e.getMessage().contains("5"), e.getMessage());
  }

  /**
   * CON3-1: an indefinite outer array ({@code 0x9F ... 0xFF}) is no longer refused — upstream's
   * {@code decodeRecordNamed} accepts it, so its arity is recovered by counting: 4 items decode as
   * w35, 3 as w36. This is the empty w35 body in indefinite framing.
   */
  @Test
  void anIndefiniteW35BodyArrayDecodesLikeTheDefiniteOne() {
    CborWriter w = new CborWriter();
    w.beginIndefiniteArray().writeNull().writeArrayHeader(0).writeNull().writeNull().writeBreak();

    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w.toByteArray());
    assertTrue(bb.transactions().isEmpty());
  }

  /**
   * CON3-1: the "refused rather than guessed at" rule survives for counts that are NEITHER grammar:
   * a 2-item indefinite outer array names the expected arities instead of silently picking one.
   */
  @Test
  void anIndefiniteBodyArrayOfAnUnknownArityIsRefusedByName() {
    CborWriter w = new CborWriter();
    w.beginIndefiniteArray().writeNull().writeNull().writeBreak();

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decodeNonSegregated(w.toByteArray()));
    assertTrue(e.getMessage().contains("block_body"), e.getMessage());
  }
}

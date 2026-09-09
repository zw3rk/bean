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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@code block_body_hash} preimage under both Leios prototype generations. The hash MECHANISM
 * is unchanged — {@code Blake2b256} over the flat {@code block_body} bytes — but its PREIMAGE
 * changes shape, so a canonicaliser that only knows the 4-field w35 body silently degrades to
 * "hash the wire bytes verbatim" on a w36 body: the definite-rewrite heal stops working, and every
 * block bean forges commits a hash of the wrong array.
 *
 * <pre>
 *   w35  block_body = [invalid_transactions/nil, [* transaction], leios_cert/nil, peras_cert/nil]
 *   w36  block_body = [[* block_transaction], leios_cert/nil, peras_cert/nil]
 * </pre>
 *
 * cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl:109-113}.
 *
 * <p>Like the decoder, the framing here is chosen by the arity actually read, never by a configured
 * generation — the two arities cannot be confused, and a body that is neither is left verbatim
 * (fail closed) so it simply fails its hash check rather than being normalised into a
 * plausible-but-wrong preimage.
 */
final class Regression_w36_nonsegregated_body_three_fields {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A w36 {@code block_transaction = [body, wits, aux/nil, bool]}, opaque to the hasher. */
  private static byte[] w36Transaction(int seed, boolean isValid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeBytes(filled(8, seed))
        .writeBytes(filled(4, seed + 1))
        .writeNull()
        .writeBool(isValid)
        .toByteArray();
  }

  /** A w36 body with an explicitly framed {@code transactions} array. */
  private static byte[] w36Body(List<byte[]> txs, boolean indefiniteTxArray) {
    CborWriter w = new CborWriter().writeArrayHeader(3);
    if (indefiniteTxArray) {
      w.beginIndefiniteArray();
      txs.forEach(w::writeEncoded);
      w.writeBreak();
    } else {
      w.writeArrayHeader(txs.size());
      txs.forEach(w::writeEncoded);
    }
    return w.writeNull().writeNull().toByteArray();
  }

  @Test
  void serialisesTheThreeFieldW36Body() {
    List<byte[]> txs = List.of(w36Transaction(0x10, true), w36Transaction(0x20, false));
    byte[] serialised =
        DijkstraNonSegregatedBody.serializeW36(txs, Optional.empty(), Optional.empty());
    assertArrayEquals(
        w36Body(txs, false),
        serialised,
        "the produce path writes [ [*block_transaction], nil, nil ] with each tx verbatim");
  }

  @Test
  void carriesTheLeiosCertificateSlotOfAW36Body() {
    byte[] cert = new CborWriter().writeArrayHeader(2).writeBytes(filled(2, 0xFF))
        .writeBytes(filled(48, 0x07)).toByteArray();
    byte[] body =
        DijkstraNonSegregatedBody.serializeW36(
            List.of(w36Transaction(0x30, true)), Optional.of(cert), Optional.empty());
    byte[] expected =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeEncoded(w36Transaction(0x30, true))
            .writeEncoded(cert)
            .writeNull()
            .toByteArray();
    assertArrayEquals(expected, body);
  }

  @Test
  void canonicalisesAW36BodyToTheDefiniteTransactionFraming() {
    List<byte[]> txs = List.of(w36Transaction(0x40, true));
    byte[] indefinite = w36Body(txs, true);
    byte[] definite = w36Body(txs, false);

    assertArrayEquals(
        definite,
        DijkstraNonSegregatedBody.canonicalize(
            DijkstraNonSegregatedBody.Framing.DEFINITE, indefinite),
        "the w36 body must be re-framed, not passed through verbatim");
    assertArrayEquals(
        definite,
        DijkstraNonSegregatedBody.canonicalize(
            DijkstraNonSegregatedBody.Framing.DEFINITE, definite),
        "canonicalisation is idempotent");
    assertArrayEquals(Blake2b.hash256(definite), DijkstraNonSegregatedBody.bodyHash(indefinite));
  }

  @Test
  void acceptsEitherFramingOfAW36BodyAgainstItsCommittedHash() {
    List<byte[]> txs = List.of(w36Transaction(0x50, false), w36Transaction(0x51, true));
    byte[] indefinite = w36Body(txs, true);
    byte[] definite = w36Body(txs, false);

    assertTrue(
        DijkstraNonSegregatedBody.bodyHashMatches(indefinite, Blake2b.hash256(indefinite)),
        "an indefinite-committed w36 body matches verbatim");
    assertTrue(
        DijkstraNonSegregatedBody.bodyHashMatches(indefinite, Blake2b.hash256(definite)),
        "a definite-committed w36 body reframed indefinite on the wire is healed");
    assertFalse(
        DijkstraNonSegregatedBody.bodyHashMatches(indefinite, filled(32, 0x99)),
        "a body carrying different transactions still matches neither framing");
  }

  @Test
  void servesTheFramingAW36HeaderCommitted() {
    List<byte[]> txs = List.of(w36Transaction(0x60, true));
    byte[] indefinite = w36Body(txs, true);
    byte[] definite = w36Body(txs, false);

    assertArrayEquals(
        indefinite,
        DijkstraNonSegregatedBody.bodyMatchingCommitment(indefinite, Blake2b.hash256(indefinite)),
        "an already-matching body is preserved verbatim");
    assertArrayEquals(
        definite,
        DijkstraNonSegregatedBody.bodyMatchingCommitment(indefinite, Blake2b.hash256(definite)),
        "a definite-committed body is healed back to the framing its header committed");
  }

  /** The deployed generation must be untouched by the new arm. */
  @Test
  void stillCanonicalisesTheFourFieldW35Body() {
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(filled(8, 0x70))
            .writeBytes(filled(4, 0x71))
            .writeNull()
            .toByteArray();
    byte[] indefinite =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .beginIndefiniteArray()
            .writeEncoded(tx)
            .writeBreak()
            .writeNull()
            .writeNull()
            .toByteArray();
    byte[] definite =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), List.of(tx), Optional.empty(), Optional.empty());

    assertArrayEquals(
        definite,
        DijkstraNonSegregatedBody.canonicalize(
            DijkstraNonSegregatedBody.Framing.DEFINITE, indefinite));
  }

  @Test
  void leavesABodyOfNeitherArityVerbatim() {
    byte[] alien =
        new CborWriter()
            .writeArrayHeader(5)
            .writeNull()
            .writeArrayHeader(0)
            .writeNull()
            .writeNull()
            .writeNull()
            .toByteArray();
    assertArrayEquals(
        alien,
        DijkstraNonSegregatedBody.canonicalize(DijkstraNonSegregatedBody.Framing.DEFINITE, alien),
        "an unrecognised shape is never normalised into a plausible-but-wrong preimage");
    assertEquals(
        false,
        DijkstraNonSegregatedBody.bodyHashMatches(alien, filled(32, 0x00)),
        "and therefore simply fails its hash check");
  }
}

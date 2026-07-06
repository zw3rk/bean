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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra (frozen-CDDL / CIP-176) <b>non-segregated</b> block body and its body hash.
 *
 * <p>This is the consensus-critical contrast with {@link SegwitBlock} (Alonzo→Conway, and the Leios
 * <em>prototype</em> 6-segment ranking block): there the {@code block_body_hash} is a
 * <em>merkle-of-segments</em> {@code Blake2b256( ‖ Blake2b256(segmentᵢ) )} over separately
 * serialized witness segments. The Dijkstra hard-fork era (upstream {@code cardano-ledger} master,
 * {@code eras/dijkstra/.../BlockBody/Internal.hs} {@code hashBlockBody = extractHash $
 * getMemoBytesHash m}) instead hashes the <b>flat CBOR bytes of the whole non-segregated body
 * array</b> {@code [invalid_transactions, [* transaction], peras_certificate]} — a single {@code
 * Blake2b256} of the serialized body, no per-segment hashing. The stale CDDL inline comment {@code
 * block_body_hash : hash32 ; merkle triple root} does NOT describe this construction (see {@code
 * lode/research/dijkstra/block-body-formats.md} and {@code lode/plan/dijkstra-hardfork.md} §6).
 *
 * <p>Golden vectors are hand-computable here: the body CBOR is built from primitive parts so the
 * exact preimage of the body hash is visible in the test, and the hash is just {@code
 * Blake2b.hash256} of those bytes.
 */
final class NonSegregatedBlockBodyTest {

  /**
   * The empty body: {@code [nil, [], nil, nil]} — no invalid-transaction list, no transactions, no
   * leios certificate, no peras certificate. CBOR is {@code 0x84 f6 80 f6 f6} (array(4), null,
   * array(0), null, null). Fully hand-checkable. #167: the 4-field body (a {@code leios_certificate
   * / nil} slot now sits before {@code peras_certificate}).
   */
  @Test
  void emptyBodyHashIsBlake2bOfTheFlatArrayBytes() {
    byte[] body = {(byte) 0x84, (byte) 0xf6, (byte) 0x80, (byte) 0xf6, (byte) 0xf6};

    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(body);

    // The decode preserves the original serialized bytes (CBOR-in-CBOR discipline: hash the
    // original, never a re-encode).
    assertArrayEquals(body, decoded.rawBody());
    // Body hash = Blake2b256 over the flat body bytes — NOT a merkle of segment hashes.
    assertArrayEquals(Blake2b.hash256(body), decoded.bodyHash());
    assertEquals(0, decoded.transactions().size());
    assertTrue(decoded.invalidTransactions().isEmpty(), "nil invalid_transactions");
    assertTrue(decoded.leiosCertificate().isEmpty(), "nil leios_certificate");
    assertTrue(decoded.perasCertificate().isEmpty(), "nil peras_certificate");
  }

  /**
   * A populated body: one (opaque) transaction, a present leios certificate and a present peras
   * certificate. The transactions are preserved as raw CBOR items (robust to the in-flux Dijkstra
   * tx-body novelties — this hash code is independent of tx-body decoding). The hash is Blake2b256
   * over the exact serialized body.
   */
  @Test
  void populatedBodyHashIsBlake2bOfTheFlatArrayBytes() {
    // Opaque "transaction" / "leios cert" / "peras cert" items — their inner shape is irrelevant to
    // the body hash, which is over the whole serialized body array.
    byte[] tx = {0x01}; // CBOR uint 1, standing in for a transaction item
    byte[] leios = {0x03}; // CBOR uint 3, standing in for a leios_certificate
    byte[] peras = {0x02}; // CBOR uint 2, standing in for a peras_certificate

    byte[] expectedBody =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull() // invalid_transactions = nil
            .writeArrayHeader(1)
            .writeEncoded(tx) // [tx]
            .writeEncoded(leios) // leios_certificate (present)
            .writeEncoded(peras) // peras_certificate (present)
            .toByteArray();

    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(expectedBody);

    assertArrayEquals(expectedBody, decoded.rawBody());
    assertArrayEquals(Blake2b.hash256(expectedBody), decoded.bodyHash());
    assertEquals(1, decoded.transactions().size());
    assertArrayEquals(tx, decoded.transactions().get(0));
    assertTrue(decoded.leiosCertificate().isPresent());
    assertArrayEquals(leios, decoded.leiosCertificate().get());
    assertTrue(decoded.perasCertificate().isPresent());
    assertArrayEquals(peras, decoded.perasCertificate().get());
  }

  /**
   * {@code assemble} is the inverse of {@code decode}: it splices the parts verbatim (no
   * re-encode), so a round-trip reproduces the original body bytes and therefore the same body
   * hash. This is the forge-path direction (a producer must commit the header's {@code
   * block_body_hash} to exactly this value). #167: a no-cert block carries {@code leios_certificate
   * : nil} and {@code peras_certificate : nil}.
   */
  @Test
  void assembleIsTheInverseOfDecodeAndProducesTheSameHash() {
    byte[] tx0 = {0x0a};
    byte[] tx1 = {0x0b};
    byte[] invalid = {(byte) 0x81, 0x00}; // [0] — one invalid-transaction index

    // A no-cert body: leios_certificate = nil AND peras_certificate = nil — bean's forged RB body
    // shape. The whole body ends with the trailing peras_certificate : nil (#167 point-3
    // assertion).
    byte[] body =
        NonSegregatedBlockBody.assemble(
            Optional.of(invalid), List.of(tx0, tx1), Optional.empty(), Optional.empty());

    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(body);
    assertArrayEquals(body, decoded.rawBody());
    assertArrayEquals(Blake2b.hash256(body), decoded.bodyHash());
    assertArrayEquals(invalid, decoded.invalidTransactions().get());
    assertArrayEquals(tx0, decoded.transactions().get(0));
    assertArrayEquals(tx1, decoded.transactions().get(1));
    assertTrue(decoded.leiosCertificate().isEmpty(), "nil leios_certificate");
    assertTrue(decoded.perasCertificate().isEmpty(), "nil peras_certificate");
    // The body is a 4-element array (0x84) ending in leios_certificate : nil, peras_certificate :
    // nil.
    assertEquals(0x84, body[0] & 0xFF, "4-field body array header");
    assertEquals((byte) 0xf6, body[body.length - 1], "trailing peras_certificate is nil");
    assertEquals((byte) 0xf6, body[body.length - 2], "leios_certificate is nil (before peras)");
  }

  /**
   * The Dijkstra body hash differs from the Conway/prototype merkle-of-segments construction for
   * the same logical content — this pins the divergence so a future change cannot silently conflate
   * them.
   */
  @Test
  void dijkstraFlatHashDiffersFromMerkleOfSegments() {
    byte[] body = {(byte) 0x84, (byte) 0xf6, (byte) 0x80, (byte) 0xf6, (byte) 0xf6};
    byte[] flat = NonSegregatedBlockBody.decode(body).bodyHash();

    // The (wrong-for-Dijkstra) merkle-of-segments hash of the same body, treated as a single
    // segment, is Blake2b256( Blake2b256(body) ) — a double hash. It must NOT equal the flat hash.
    byte[] merkleOfOneSegment = Blake2b.hash256(Blake2b.hash256(body));
    assertFalse(java.util.Arrays.equals(flat, merkleOfOneSegment));
  }

  /**
   * Negative: a body that is not a 4-element array is rejected (fail-loud, not silent). #167: the
   * former 3-element body {@code [nil, [], nil]} is now too short.
   */
  @Test
  void rejectsWrongArityBody() {
    byte[] threeElem = {(byte) 0x83, (byte) 0xf6, (byte) 0x80, (byte) 0xf6}; // [nil, [], nil]
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(threeElem));
  }

  /** Negative: a body where the transactions field is not an array is rejected. */
  @Test
  void rejectsNonArrayTransactionsField() {
    byte[] txsNotArray = {
      (byte) 0x84, (byte) 0xf6, 0x00, (byte) 0xf6, (byte) 0xf6
    }; // [nil,0,nil,nil]
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(txsNotArray));
  }
}

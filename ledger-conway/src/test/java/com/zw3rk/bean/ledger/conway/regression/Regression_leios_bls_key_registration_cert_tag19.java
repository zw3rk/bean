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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression: the <b>follow outage</b> the Dijkstra Leios voting-key registration would have
 * caused.
 *
 * <p>bean's certificate decoder read its tag with {@code readSmallTag(18)} — the deployed Conway
 * closed set. cardano-ledger <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">
 * #6048</a> adds a dedicated certificate at tag <b>19</b>:
 *
 * <pre>{@code
 * bls_key_registration_cert = (19, pool_keyhash, bls_pubkey, bls_possession_proof)
 * bls_pubkey                = bytes .size 96
 * bls_possession_proof      = bytes .size 48
 * }</pre>
 *
 * <p>Every pool on the respun magic-164 network has to submit one in its first hour, so the first
 * such transaction reaching bean threw {@code CborException("discriminant 19 exceeds the allowed
 * maximum 18")}, failed the block, and stopped bean following the chain entirely. That is the
 * failure this file pins shut.
 *
 * <p><b>Red observable</b> (bound restored to 18): {@link #tag19DecodesInsteadOfWedgingTheFollow},
 * {@link #theRegisteringPoolsColdKeyIsARequiredWitness} and every tolerance case throw {@code
 * CborException} instead of decoding.
 *
 * <p><b>Tolerance is deliberate.</b> #6048 is still an open pull request, so the field layout can
 * still move. The decoder therefore consumes the certificate's fields as raw items — which keeps
 * the reader aligned for the next certificate whatever they are — and only models the key when all
 * three match the surveyed shape. An unrecognised body is logged and skipped, never thrown: a
 * layout change must not reintroduce the outage that raising the bound was for.
 */
final class Regression_leios_bls_key_registration_cert_tag19 {

  private static final int LEIOS_CERT_TAG = 19;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A minimal Conway body {@code {0: inputs, 1: outputs, 2: fee, 4: certificates}}. */
  private static byte[] bodyWithCerts(Consumer<CborWriter> certs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(4); // certificates
    certs.accept(w);
    return w.toByteArray();
  }

  /** The canonical {@code [19, pool_keyhash, bls_pubkey, bls_possession_proof]}. */
  private static byte[] bodyWithLeiosKeyCert() {
    return bodyWithCerts(
        w ->
            w.writeArrayHeader(1)
                .writeArrayHeader(4)
                .writeUInt(LEIOS_CERT_TAG)
                .writeBytes(filled(28, 0xAA))
                .writeBytes(filled(96, 0xBB))
                .writeBytes(filled(48, 0xCC)));
  }

  /**
   * (+) The whole point: a transaction carrying a tag-19 certificate decodes, and decodes into the
   * modelled certificate with its three fields intact.
   */
  @Test
  void tag19DecodesInsteadOfWedgingTheFollow() {
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithLeiosKeyCert()));
    List<Cert> certs = tx.certificates().certs();
    assertEquals(1, certs.size());
    Cert.LeiosKeyRegister reg = assertInstanceOf(Cert.LeiosKeyRegister.class, certs.get(0));
    assertArrayEquals(filled(28, 0xAA), reg.poolId());
    assertArrayEquals(filled(96, 0xBB), reg.blsPubKey(), "bls_pubkey is bytes .size 96");
    assertArrayEquals(filled(48, 0xCC), reg.blsPop(), "bls_possession_proof is bytes .size 48");
  }

  /**
   * (+) The pool <b>cold key</b> is a required vkey witness and no script witness is collected —
   * upstream's {@code getVKeyWitnessDijkstraTxCert = Just (asWitness poolId)} with {@code
   * getScriptWitnessDijkstraTxCert = Nothing}. This is the tag-16 {@code reg_drep} witness gap in
   * mirror image: there the bug was omitting a needed script witness, here it would be admitting
   * one that upstream says cannot exist.
   */
  @Test
  void theRegisteringPoolsColdKeyIsARequiredWitness() {
    Transaction tx = ConwayTx.decodeBody(bodyWithLeiosKeyCert());
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, filled(28, 0xAA))),
        "the registering pool's cold key must be a required vkey witness");
    assertFalse(
        tx.requiredScriptWitnesses().stream().anyMatch(w -> Arrays.equals(w, filled(28, 0xAA))),
        "a Leios key registration can never be authorised by a script credential");
  }

  /** (+) Certificates after a tag-19 one still decode — the reader stays aligned past it. */
  @Test
  void aCertificateFollowingATag19OneStillDecodes() {
    byte[] body =
        bodyWithCerts(
            w -> {
              w.writeArrayHeader(2);
              w.writeArrayHeader(4)
                  .writeUInt(LEIOS_CERT_TAG)
                  .writeBytes(filled(28, 0xAA))
                  .writeBytes(filled(96, 0xBB))
                  .writeBytes(filled(48, 0xCC));
              w.writeArrayHeader(3) // pool_retirement = [4, pool_keyhash, epoch]
                  .writeUInt(4)
                  .writeBytes(filled(28, 0xDD))
                  .writeUInt(742);
            });
    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(2, tx.certificates().certs().size());
    Cert.PoolRetire retire =
        assertInstanceOf(Cert.PoolRetire.class, tx.certificates().certs().get(1));
    assertEquals(742, retire.epoch());
    assertArrayEquals(filled(28, 0xDD), retire.poolId());
  }

  /**
   * (+/-) An unrecognised tag-19 body — the shape a still-open pull request could land with — is
   * tolerated: the transaction decodes, the following certificate is still read, and no
   * half-understood key reaches ledger state. Priority is explicit: not wedging beats modelling.
   */
  @Test
  void anUnrecognisedTag19BodyIsToleratedRatherThanThrown() {
    // Five fields, and a 32-byte "pubkey" — neither the arity nor the size #6048 specifies.
    byte[] body =
        bodyWithCerts(
            w -> {
              w.writeArrayHeader(2);
              w.writeArrayHeader(5)
                  .writeUInt(LEIOS_CERT_TAG)
                  .writeBytes(filled(28, 0xAA))
                  .writeBytes(filled(32, 0xBB))
                  .writeBytes(filled(48, 0xCC))
                  .writeUInt(9);
              w.writeArrayHeader(3).writeUInt(4).writeBytes(filled(28, 0xDD)).writeUInt(742);
            });
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertEquals(
        1, tx.certificates().certs().size(), "the unmodelled cert contributes no Cert value");
    assertInstanceOf(Cert.PoolRetire.class, tx.certificates().certs().get(0));
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, filled(28, 0xAA))),
        "the cold-key witness is still required — it is the one field any variant carries");
  }

  /** (+/-) A tag-19 certificate with no fields at all still does not throw. */
  @Test
  void anEmptyTag19BodyIsTolerated() {
    byte[] body =
        bodyWithCerts(w -> w.writeArrayHeader(1).writeArrayHeader(1).writeUInt(LEIOS_CERT_TAG));
    Transaction tx = assertDoesNotThrow(() -> ConwayTx.decodeBody(body));
    assertTrue(tx.certificates().certs().isEmpty());
  }

  /**
   * (+) <b>The actual follow path.</b> Everything above drives {@code ConwayTx.decodeBody}
   * directly; a musashi block reaches that decoder through {@link
   * ConwayBlockBody#decodeNonSegregated} — the CIP-176 non-segregated body the respun network
   * forges, which is what {@code ConwayShapedBody} routes a Dijkstra block to. This is the shape
   * that actually stops the node, so it is asserted on the shape and not only on the decoder.
   */
  @Test
  void aNonSegregatedDijkstraBlockCarryingATag19CertificateStillDecodes() {
    byte[] txBody = bodyWithLeiosKeyCert();
    byte[] witnessSet = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] blockBody =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull() // invalid_transactions
            .writeArrayHeader(1)
            .writeArrayHeader(3) // [transaction_body, transaction_witness_set, auxiliary/nil]
            .writeEncoded(txBody)
            .writeEncoded(witnessSet)
            .writeNull()
            .writeNull() // leios_certificate
            .writeNull() // peras_certificate
            .toByteArray();

    ConwayBlockBody decoded =
        assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(blockBody));
    assertEquals(1, decoded.transactions().size());
    Cert.LeiosKeyRegister reg =
        assertInstanceOf(
            Cert.LeiosKeyRegister.class,
            decoded.transactions().get(0).tx().certificates().certs().get(0));
    assertArrayEquals(filled(28, 0xAA), reg.poolId());
  }

  /**
   * (-) The bound moved by exactly one. Tag 20 is still out of the closed set and still rejected,
   * so the alias guard of C-CRIT-01 is intact rather than loosened wholesale.
   */
  @Test
  void tag20IsStillRejected() {
    byte[] body =
        bodyWithCerts(
            w ->
                w.writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(20)
                    .writeBytes(filled(28, 0xAA)));
    RuntimeException e = assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body));
    assertTrue(e.getMessage().contains("20"), e.getMessage());
  }

  /**
   * (-) A pre-Conway body still rejects tag 19. That era signal is explicit and reliable — unlike
   * "is this a Conway or a Dijkstra block", which the shared decoder genuinely cannot tell (a
   * magic-164 legacy Leios ranking block is a segregated Dijkstra body).
   */
  @Test
  void tag19IsRejectedBeforeConway() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayTx.decodeBody(bodyWithLeiosKeyCert(), /* preConway= */ true));
    assertTrue(e.getMessage().contains("19"), e.getMessage());
  }
}

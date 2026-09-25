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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The encoder for the certificate our own six pools have to submit in the first hour of the respin
 * — the Dijkstra {@code bls_key_registration_cert}, tag 19 (cardano-ledger#6048).
 *
 * <p>Byte-goldened against a hand-encoded certificate rather than against the encoder's own output,
 * and round-tripped through the production <em>decoder</em>: an encoder checked only against itself
 * proves nothing, and an on-chain registration is an irreversible write.
 *
 * <p><b>Red observable:</b> changing the tag or the field order breaks {@link
 * #theCertificateIsTheHandEncodedCddlShape}; dropping a size check makes the rejection tests
 * produce a certificate that the ledger would refuse.
 */
final class LeiosKeyRegistrationCertTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** (+) The bytes are exactly {@code [19, bstr28, bstr96, bstr48]}, hand-encoded. */
  @Test
  void theCertificateIsTheHandEncodedCddlShape() {
    byte[] poolId = filled(28, 0xAA);
    byte[] pubKey = filled(96, 0xBB);
    byte[] pop = filled(48, 0xCC);

    // 0x84 = array(4); 0x13 = uint 19; 0x58 1C / 0x58 60 / 0x58 30 = byte strings of 28/96/48.
    StringBuilder golden = new StringBuilder("84").append("13");
    golden.append("581c").append(HexFormat.of().formatHex(poolId));
    golden.append("5860").append(HexFormat.of().formatHex(pubKey));
    golden.append("5830").append(HexFormat.of().formatHex(pop));

    assertEquals(
        golden.toString(),
        HexFormat.of().formatHex(new LeiosKeyRegistrationCert(poolId, pubKey, pop).encode()));
  }

  /** (+) And bean's own certificate decoder reads it back as the certificate it is. */
  @Test
  void theProductionDecoderReadsTheCertificateBack() {
    LeiosKeyRegistrationCert cert =
        new LeiosKeyRegistrationCert(filled(28, 0x11), filled(96, 0x22), filled(48, 0x33));
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(4) // certificates
            .writeArrayHeader(1);
    cert.writeTo(body);

    Transaction tx = ConwayTx.decodeBody(body.toByteArray());
    Cert.LeiosKeyRegister decoded =
        assertInstanceOf(Cert.LeiosKeyRegister.class, tx.certificates().certs().get(0));
    assertArrayEquals(cert.poolId(), decoded.poolId());
    assertArrayEquals(cert.blsPubKey(), decoded.blsPubKey());
    assertArrayEquals(cert.blsPop(), decoded.blsPop());
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, cert.requiredWitness())),
        "the witness the builder names is the witness the decoder requires");
  }

  /**
   * (-) The 96-byte CIP-0164 proof is refused by name — the trap that seats a pool and mutes it.
   */
  @Test
  void theCip0164ProofFormIsRefusedByName() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new LeiosKeyRegistrationCert(filled(28, 0xAA), filled(96, 0xBB), filled(96, 0xCC)));
    assertTrue(e.getMessage().contains("mu1||mu2"), e.getMessage());
  }

  /**
   * (-) Every field size is pinned; the ledger's {@code bytes .size} would refuse anything else.
   */
  @Test
  void everyFieldSizeIsPinned() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosKeyRegistrationCert(filled(27, 1), filled(96, 2), filled(48, 3)),
        "short pool_keyhash");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosKeyRegistrationCert(filled(28, 1), filled(95, 2), filled(48, 3)),
        "short bls_pubkey");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosKeyRegistrationCert(filled(28, 1), filled(96, 2), filled(47, 3)),
        "short bls_possession_proof");
  }

  /** (-) The record does not alias the caller's arrays in either direction. */
  @Test
  void theFieldsAreDefensivelyCopied() {
    byte[] poolId = filled(28, 0xAA);
    LeiosKeyRegistrationCert cert =
        new LeiosKeyRegistrationCert(poolId, filled(96, 0xBB), filled(48, 0xCC));
    poolId[0] = 0x00;
    assertEquals((byte) 0xAA, cert.poolId()[0], "mutating the caller's array must not change it");
    cert.poolId()[0] = 0x00;
    assertEquals((byte) 0xAA, cert.poolId()[0], "mutating the returned array must not change it");
  }
}

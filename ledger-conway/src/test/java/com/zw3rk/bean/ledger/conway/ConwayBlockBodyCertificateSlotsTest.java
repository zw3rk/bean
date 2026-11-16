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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The Leios and Peras certificate slots of a Dijkstra {@code block_body} are decoded by the
 * admission decoder {@link ConwayBlockBody#decodeNonSegregated(byte[], int)}, as the Haskell
 * decoder does (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-206}, {@code
 * DecCBOR.hs:710-734}). Before the fix both slots were skipped, so a body with no transaction and a
 * malformed certificate was adopted although the Haskell decoder refuses it.
 *
 * <p>Every input is hand-built from the rule's shape. The cases mirror the dataset's {@code
 * dijkstra/block_body} zap samples whose only defect is the certificate (a signers field above
 * 8,192 bytes, definite or indefinite; a Peras slot that is not a byte string), without copying any
 * of their bytes.
 */
final class ConwayBlockBodyCertificateSlotsTest {

  private static final int PV = 12;

  private static byte[] filled(int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) 0x5a);
    return a;
  }

  /** An indefinite-length byte string made of the given chunks. */
  private static byte[] chunked(byte[]... chunks) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x5f);
    for (byte[] c : chunks) {
      out.writeBytes(new CborWriter().writeBytes(c).toByteArray());
    }
    out.write(0xff);
    return out.toByteArray();
  }

  /** {@code [signers, signature]} as a definite 2-array, each field already encoded. */
  private static byte[] cert(byte[] signers, byte[] signature) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(signers)
        .writeEncoded(signature)
        .toByteArray();
  }

  private static byte[] bytes(int n) {
    return new CborWriter().writeBytes(filled(n)).toByteArray();
  }

  /** The compressed point at infinity of G1: {@code 0xc0} then 47 zero bytes, 48 in all. */
  private static byte[] infinity() {
    byte[] a = new byte[48];
    a[0] = (byte) 0xc0;
    return a;
  }

  /** The point at infinity as a CBOR byte string: a signature upstream decodes and admits. */
  private static byte[] point() {
    return new CborWriter().writeBytes(infinity()).toByteArray();
  }

  /** A 48-byte signature that is not a point; only a stub check tells it apart. */
  private static byte[] marker() {
    return bytes(48);
  }

  private static byte[] nil() {
    return new CborWriter().writeNull().toByteArray();
  }

  private static byte[] goodCert() {
    return cert(bytes(4), point());
  }

  /** A prototype-2026w36 body {@code [[], leios, peras]} with no transaction. */
  private static byte[] w36(byte[] leios, byte[] peras) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(0)
        .writeEncoded(leios)
        .writeEncoded(peras)
        .toByteArray();
  }

  /** A prototype-2026w35 body {@code [nil, [], leios, peras]} with no transaction. */
  private static byte[] w35(byte[] leios, byte[] peras) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(0)
        .writeEncoded(leios)
        .writeEncoded(peras)
        .toByteArray();
  }

  private static void refused(byte[] leios, byte[] peras, String why) {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decodeNonSegregated(w36(leios, peras), PV),
        "w36: " + why);
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decodeNonSegregated(w35(leios, peras), PV),
        "w35: " + why);
  }

  private static void accepted(byte[] leios, byte[] peras, String why) {
    assertEquals(
        0, ConwayBlockBody.decodeNonSegregated(w36(leios, peras), PV).transactions().size(), why);
    assertEquals(
        0, ConwayBlockBody.decodeNonSegregated(w35(leios, peras), PV).transactions().size(), why);
  }

  // ---- minus: the Haskell decoder refuses these bodies ----

  @Test
  void signersAboveTheCommitteeCeilingAreRefused() {
    refused(cert(bytes(8193), point()), nil(), "8,193 signer bytes, definite");
  }

  @Test
  void indefiniteSignersAboveTheCeilingAreRefusedByTheirChunkTotal() {
    refused(
        cert(chunked(filled(4096), filled(4097)), point()),
        nil(),
        "indefinite signers, chunks total 8,193");
  }

  @Test
  void aSignatureOfTheWrongSizeIsRefused() {
    refused(cert(bytes(4), bytes(47)), nil(), "47-byte signature");
    refused(cert(bytes(4), bytes(49)), nil(), "49-byte signature");
    refused(cert(bytes(4), bytes(0)), nil(), "empty signature");
  }

  @Test
  void aLeiosSlotThatIsNotARecordIsRefused() {
    byte[] uint = new CborWriter().writeUInt(7).toByteArray();
    byte[] text = new CborWriter().writeText("x").toByteArray();
    byte[] undefined = {(byte) 0xf7};
    byte[] half = {(byte) 0xf9, 0x3c, 0x00};
    refused(uint, nil(), "uint");
    refused(text, nil(), "text");
    refused(undefined, nil(), "undefined is not null");
    refused(half, nil(), "float");
    refused(point(), nil(), "a bare byte string");
  }

  @Test
  void aLeiosRecordOfTheWrongArityIsRefused() {
    byte[] one = new CborWriter().writeArrayHeader(1).writeEncoded(bytes(4)).toByteArray();
    byte[] three =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(bytes(4))
            .writeEncoded(point())
            .writeEncoded(bytes(1))
            .toByteArray();
    byte[] empty = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] indefiniteThree =
        new CborWriter()
            .beginIndefiniteArray()
            .writeEncoded(bytes(4))
            .writeEncoded(point())
            .writeEncoded(bytes(1))
            .writeBreak()
            .toByteArray();
    byte[] indefiniteOne =
        new CborWriter().beginIndefiniteArray().writeEncoded(bytes(4)).writeBreak().toByteArray();
    refused(one, nil(), "1 element");
    refused(three, nil(), "3 elements");
    refused(empty, nil(), "0 elements");
    refused(indefiniteThree, nil(), "indefinite, 3 elements");
    refused(indefiniteOne, nil(), "indefinite, 1 element");
  }

  @Test
  void aLeiosFieldThatIsNotAByteStringIsRefused() {
    byte[] uint = new CborWriter().writeUInt(1).toByteArray();
    refused(cert(uint, point()), nil(), "signers is a uint");
    refused(cert(bytes(4), uint), nil(), "signature is a uint");
  }

  @Test
  void aPerasSlotThatIsNotAByteStringIsRefused() {
    refused(nil(), new CborWriter().writeUInt(1).toByteArray(), "uint");
    refused(nil(), new byte[] {(byte) 0xf9, 0x3c, 0x00}, "float");
    refused(nil(), new byte[] {(byte) 0xf7}, "undefined is not null");
    refused(nil(), new CborWriter().writeTag(24).writeBytes(filled(2)).toByteArray(), "tag");
    refused(nil(), new CborWriter().writeArrayHeader(0).toByteArray(), "array");
  }

  @Test
  void aBodyThatEndsBeforeItsCertificateSlotsIsRefused() {
    byte[] truncated = new CborWriter().writeArrayHeader(3).writeArrayHeader(0).toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(truncated, PV));
  }

  // ---- the injected G1 point check (cardano-base blsUncompress, run by the decoder) ----

  private static final DijkstraCertificateSlots.SignaturePointCheck REJECTS_MARKER =
      sig -> sig[0] != (byte) 0x5a;

  @AfterEach
  void unwire() {
    DijkstraCertificateSlots.resetForTesting();
  }

  @Test
  void aSignatureTheInstalledCheckRejectsIsRefused() {
    DijkstraCertificateSlots.install(REJECTS_MARKER);
    refused(cert(bytes(4), marker()), nil(), "48 bytes that are not a G1 point");
    refused(cert(bytes(4), chunked(filled(20), filled(28))), nil(), "the same, indefinite");
  }

  @Test
  void aSignatureTheInstalledCheckAcceptsDecodes() {
    DijkstraCertificateSlots.install(REJECTS_MARKER);
    accepted(goodCert(), nil(), "a point the check accepts");
  }

  @Test
  void withNoCheckInstalledThePointIsNotVerifiedAndTheBodyIsAdmitted() {
    DijkstraCertificateSlots.resetForTesting();
    accepted(cert(bytes(4), marker()), nil(), "unwired: fail-open, size and shape only");
  }

  // ---- plus: the neighbouring valid forms still decode ----

  @Test
  void nilSlotsDecode() {
    accepted(nil(), nil(), "both nil");
  }

  @Test
  void aWellFormedCertificateDecodes() {
    accepted(goodCert(), nil(), "ordinary certificate");
    accepted(goodCert(), bytes(10), "with a Peras byte string");
    accepted(nil(), bytes(0), "an empty Peras byte string");
  }

  @Test
  void theSignersCeilingItselfAndAnEmptyBitfieldDecode() {
    accepted(cert(bytes(8192), point()), nil(), "8,192 signer bytes is the ceiling");
    accepted(cert(bytes(0), point()), nil(), "an empty signers bitfield");
  }

  @Test
  void indefiniteForms_theHaskellDecoderAcceptsAtVersion12_decode() {
    accepted(
        cert(chunked(filled(4096), filled(4096)), point()),
        nil(),
        "indefinite signers, chunks total 8,192");
    accepted(
        cert(
            bytes(4),
            chunked(Arrays.copyOfRange(infinity(), 0, 20), Arrays.copyOfRange(infinity(), 20, 48))),
        nil(),
        "indefinite 48-byte signature");
    byte[] indefiniteRecord =
        new CborWriter()
            .beginIndefiniteArray()
            .writeEncoded(bytes(4))
            .writeEncoded(point())
            .writeBreak()
            .toByteArray();
    accepted(indefiniteRecord, nil(), "indefinite 2-array");
    accepted(nil(), chunked(filled(3), filled(4)), "indefinite Peras byte string");
  }

  @Test
  void aTransactionAndAWellFormedCertificateStillDecodeTogether() {
    byte[] txBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x50))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] body =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeEncoded(txBody)
            .writeEncoded(wits)
            .writeNull()
            .writeBool(true)
            .writeEncoded(goodCert())
            .writeEncoded(bytes(2))
            .toByteArray();
    ConwayBlockBody decoded = ConwayBlockBody.decodeNonSegregated(body, PV);
    assertEquals(1, decoded.transactions().size());
    assertEquals(170_000, decoded.transactions().get(0).tx().fee());

    // Same transaction, certificate signature one byte short: the body is refused.
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeEncoded(txBody)
            .writeEncoded(wits)
            .writeNull()
            .writeBool(true)
            .writeEncoded(cert(bytes(4), bytes(47)))
            .writeNull()
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(bad, PV));
  }
}

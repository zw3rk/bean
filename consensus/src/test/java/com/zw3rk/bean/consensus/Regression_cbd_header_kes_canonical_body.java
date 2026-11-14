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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields), KES half: the three header
 * decoders of the node ({@code BlockHeader.decode*}, {@code HeaderValidator}'s structural decode,
 * {@code PraosHeader.decode}) read one header three ways and agreed neither with each other nor
 * with the Haskell decoder; the KES signature was checked over the wire slice of the body, where
 * upstream checks the canonical re-encoding of the decoded body ({@code getSignableRepresentation =
 * serialize'}, cardano-ledger {@code a8202cd7f3} {@code Praos/BlockHeader.hs:115-119}).
 *
 * <p>All four now read through {@code PraosHeaderCodec}. Inputs are built here from the rule's
 * shape, with valid cryptography from bean's test keys; none comes from the dataset.
 */
final class Regression_cbd_header_kes_canonical_body {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final long SLOT = 5000;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
  private static final byte[] COLD_SECRET = bytes(2, Ed25519.SECRET_KEY_SIZE);
  private static final Vrf.KeyPair VRF = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
  private static final byte[] NONCE = bytes(4, 32);

  private static byte[] enc(Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  private static byte[] chunked(byte[] b) {
    int cut = b.length / 2;
    return new CborWriter()
        .writeEncoded(new byte[] {0x5f})
        .writeBytes(java.util.Arrays.copyOfRange(b, 0, cut))
        .writeBytes(java.util.Arrays.copyOfRange(b, cut, b.length))
        .writeBreak()
        .toByteArray();
  }

  private static byte[] array(boolean indefinite, List<byte[]> items) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(items.size());
    }
    items.forEach(w::writeEncoded);
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static byte[] bstr(byte[] b) {
    return enc(w -> w.writeBytes(b));
  }

  private static byte[] uint(long v) {
    return enc(w -> w.writeUInt(v));
  }

  private static final BlockForge.VrfCert CERT =
      BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());

  /** The ten header_body fields of a header that verifies, with every encoding canonical. */
  private static List<byte[]> fields() {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1));
    f.add(uint(SLOT));
    f.add(enc(CborWriter::writeNull));
    f.add(bstr(Ed25519.derivePublicKey(COLD_SECRET)));
    f.add(bstr(VRF.verificationKey()));
    f.add(array(false, List.of(bstr(CERT.output()), bstr(CERT.proof()))));
    f.add(uint(4));
    f.add(bstr(bytes(0, 32)));
    f.add(
        array(
            false,
            List.of(
                bstr(opcert.hotKesVKey()),
                uint(opcert.counter()),
                uint(opcert.kesPeriod()),
                bstr(opcert.coldSignature()))));
    f.add(array(false, List.of(uint(10), uint(0))));
    return f;
  }

  private static List<byte[]> leios(List<byte[]> ten, long minor) {
    List<byte[]> f = new ArrayList<>(ten);
    f.set(9, array(false, List.of(uint(12), uint(minor))));
    f.add(enc(w -> w.writeBool(false)));
    f.add(enc(CborWriter::writeNull));
    return f;
  }

  private static List<byte[]> with(List<byte[]> base, int i, byte[] item) {
    List<byte[]> f = new ArrayList<>(base);
    f.set(i, item);
    return f;
  }

  private static byte[] body(List<byte[]> fields) {
    return array(false, fields);
  }

  /** The header: {@code body} as given, signed by the hot KES key over {@code signedBytes}. */
  private static byte[] header(byte[] body, byte[] signedBytes) {
    byte[] sig = bstr(Sum6Kes.sign(KES, 0, signedBytes));
    return array(false, List.of(body, sig));
  }

  private static boolean verifies(byte[] header) {
    return HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  private static byte[] signedOverItsBody(List<byte[]> fields) {
    byte[] body = body(fields);
    return header(body, body);
  }

  @Test
  void aProtocolMinorFromTwoToThe31DecodesInPraosHeader() {
    byte[] header = signedOverItsBody(leios(fields(), (1L << 31) + 5));
    PraosHeader h = PraosHeader.decode(header);
    assertEquals((1L << 31) + 5, Integer.toUnsignedLong(h.protocolMinor()));
    assertEquals(12, h.protocolMajor());
    assertFalse(h.leiosAnnouncement().isPresent());
  }

  // ───────────────────────────── the KES signature covers the canonical body ─────────────────────

  /** A slot written with a nine-byte head: the same value, a body that is not canonical. */
  private static List<byte[]> nonCanonical(List<byte[]> f) {
    return with(f, 1, new byte[] {0x1b, 0, 0, 0, 0, 0, 0, (byte) (SLOT >> 8), (byte) SLOT});
  }

  @Test
  void aNonCanonicalBodySignedOverTheCanonicalFormVerifies() {
    // Upstream re-encodes the decoded body, so this header (Word64 accepts any head width) verifies
    // in every Haskell node. Bean checked the wire slice and refused it, then could not follow the
    // chain (cluster header-decoder-skips-fields, row B).
    byte[] canonical = body(fields());
    byte[] wire = body(nonCanonical(fields()));
    assertFalse(java.util.Arrays.equals(canonical, wire), "the wire body is not canonical");
    assertTrue(verifies(header(wire, canonical)));
  }

  @Test
  void aNonCanonicalBodySignedOverItsWireBytesIsRefused() {
    // M5: upstream verifies the canonical re-encoding only (serialize', the body is not memoized,
    // Praos/BlockHeader.hs:115-119,141), so a signature over the non-canonical wire slice alone is
    // refused there, and here by default (-Dcardano.bean.kesCanonicalOnly=false is the escape).
    byte[] wire = body(nonCanonical(fields()));
    assertFalse(verifies(header(wire, wire)));
  }

  @Test
  void aSignatureOverNeitherFormIsRefused() {
    byte[] wire = body(nonCanonical(fields()));
    byte[] other = body(with(fields(), 6, uint(5)));
    assertFalse(verifies(header(wire, other)));
  }

  @Test
  void aChunkedStringInADijkstraBodySignedOverTheCanonicalFormVerifies() {
    // Row DD: from decoder version 12 a chunked issuer_vkey decodes, and upstream's signed bytes
    // are the re-encoding, so the canonical-signed header is valid on the Leios pin.
    List<byte[]> twelve = leios(fields(), 0);
    byte[] canonical = body(twelve);
    byte[] wire = body(with(twelve, 3, chunked(Ed25519.derivePublicKey(COLD_SECRET))));
    assertTrue(verifies(header(wire, canonical)));
  }
}

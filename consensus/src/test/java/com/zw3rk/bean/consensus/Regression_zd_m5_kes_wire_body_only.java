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
 * Regression (M5): a Praos header whose KES signature covers only a non-canonical wire body (a slot
 * with a nine-byte head) verifies here, where upstream checks the canonical re-encoding and refuses
 * it. Count-first: counted always, refused only behind {@code -Dcardano.bean.kesCanonicalOnly=true}.
 * A canonical body, or a signature over the canonical form, is never affected.
 */
final class Regression_zd_m5_kes_wire_body_only {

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
  private static final BlockForge.VrfCert CERT =
      BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());

  private static byte[] enc(Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  private static byte[] array(List<byte[]> items) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(items.size());
    items.forEach(w::writeEncoded);
    return w.toByteArray();
  }

  private static byte[] bstr(byte[] b) {
    return enc(w -> w.writeBytes(b));
  }

  private static byte[] uint(long v) {
    return enc(w -> w.writeUInt(v));
  }

  private static List<byte[]> fields() {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1));
    f.add(uint(SLOT));
    f.add(enc(CborWriter::writeNull));
    f.add(bstr(Ed25519.derivePublicKey(COLD_SECRET)));
    f.add(bstr(VRF.verificationKey()));
    f.add(array(List.of(bstr(CERT.output()), bstr(CERT.proof()))));
    f.add(uint(4));
    f.add(bstr(bytes(0, 32)));
    f.add(
        array(
            List.of(
                bstr(opcert.hotKesVKey()),
                uint(opcert.counter()),
                uint(opcert.kesPeriod()),
                bstr(opcert.coldSignature()))));
    f.add(array(List.of(uint(10), uint(0))));
    return f;
  }

  /** The slot written with a nine-byte head: same value, non-canonical body. */
  private static List<byte[]> nonCanonical() {
    List<byte[]> f = fields();
    f.set(1, new byte[] {0x1b, 0, 0, 0, 0, 0, 0, (byte) (SLOT >> 8), (byte) SLOT});
    return f;
  }

  private static byte[] header(byte[] body, byte[] signed) {
    return array(List.of(body, bstr(Sum6Kes.sign(KES, 0, signed))));
  }

  private static boolean verifies(byte[] header) {
    return HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  /** (+) Default: the wire-only header is still accepted, and it is counted. */
  @Test
  void aWireOnlySignatureIsCountedAndStillAcceptedByDefault() {
    System.clearProperty(HeaderValidator.KES_CANONICAL_ONLY_PROPERTY);
    byte[] wire = array(nonCanonical());
    long before = HeaderValidator.kesWireOnlyCount();
    assertTrue(verifies(header(wire, wire)));
    assertEquals(before + 1, HeaderValidator.kesWireOnlyCount());
  }

  /** (-) With the switch on the wire-only header is refused; canonical forms still verify. */
  @Test
  void aWireOnlySignatureIsRefusedWhenTheSwitchIsOn() {
    System.setProperty(HeaderValidator.KES_CANONICAL_ONLY_PROPERTY, "true");
    try {
      byte[] wire = array(nonCanonical());
      byte[] canonical = array(fields());
      assertFalse(verifies(header(wire, wire)));
      long before = HeaderValidator.kesWireOnlyCount();
      assertTrue(verifies(header(wire, canonical)), "signed over the canonical form");
      assertTrue(verifies(header(canonical, canonical)), "canonical body");
      assertEquals(before, HeaderValidator.kesWireOnlyCount());
    } finally {
      System.clearProperty(HeaderValidator.KES_CANONICAL_ONLY_PROPERTY);
    }
  }
}

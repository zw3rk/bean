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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayEncoders;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.NativeScript;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-13 review round 1. {@link ConwayEncoders} wrote every set and sequence as a definite array,
 * but upstream's {@code encodeSet}, {@code encodeStrictSeq} (the {@code OSet} of certificates, pool
 * owners and relays, the {@code Timelock} lists) go through {@code variableListLenEncoding}: a
 * definite array up to {@code lengthThreshold = 23} elements and an indefinite {@code 9f .. ff}
 * above (cardano-ledger {@code a8202cd7f3} {@code libs/cardano-ledger-binary/src/Cardano/Ledger/
 * Binary/Encoding/Encoder.hs:442-468}, {@code :479-491}, {@code :513-518}; {@code OSet}: {@code
 * libs/cardano-data/src/Data/OSet/Strict.hs:112-113}). A batch of 24 certificates, the commonest of
 * them, was therefore re-encoded differently from the bytes the reference wrote.
 *
 * <p>The dataset cannot see the difference (its comparison normalises indefinite to definite and no
 * sample has more than 23 elements), so the cases are hand-built and compared byte for byte.
 */
final class Regression_ndc13_sequences_above_23_are_indefinite {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] hash(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The array head of a sequence of {@code n}: definite up to 23, indefinite above. */
  private static byte[] head(int n) {
    return n <= 23 ? new byte[] {(byte) (0x80 | n)} : hex("9f");
  }

  private static byte[] tail(int n) {
    return n <= 23 ? new byte[0] : hex("ff");
  }

  private static List<Cert> certs(int n) {
    List<Cert> certs = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      certs.add(new Cert.RegStaking(Credential.keyHash(hash(i)), OptionalLong.empty()));
    }
    return certs;
  }

  private static byte[] expectedCerts(int n) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(hex("d90102"));
    out.writeBytes(head(n));
    for (int i = 1; i <= n; i++) {
      out.writeBytes(hex("8200" + "8200581c"));
      out.writeBytes(hash(i));
    }
    out.writeBytes(tail(n));
    return out.toByteArray();
  }

  private static List<NativeScript> sigs(int n) {
    List<NativeScript> scripts = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      scripts.add(new NativeScript.Signature(hash(i)));
    }
    return scripts;
  }

  private static byte[] expectedSigs(int n) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(head(n));
    for (int i = 1; i <= n; i++) {
      out.writeBytes(hex("8200581c"));
      out.writeBytes(hash(i));
    }
    out.writeBytes(tail(n));
    return out.toByteArray();
  }

  @Test
  void positiveTheCertificateSetIsDefiniteUpTo23AndIndefiniteFrom24() {
    for (int n : new int[] {0, 1, 23, 24, 25}) {
      assertArrayEquals(expectedCerts(n), ConwayEncoders.certificates(certs(n)), "n=" + n);
    }
  }

  @Test
  void positiveANativeScriptListIsDefiniteUpTo23AndIndefiniteFrom24() {
    for (int n : new int[] {23, 24}) {
      assertArrayEquals(
          cat(hex("8201"), expectedSigs(n)),
          ConwayEncoders.nativeScript(new NativeScript.All(sigs(n))),
          "All n=" + n);
      assertArrayEquals(
          cat(hex("8202"), expectedSigs(n)),
          ConwayEncoders.nativeScript(new NativeScript.Any(sigs(n))),
          "Any n=" + n);
      assertArrayEquals(
          cat(hex("830302"), expectedSigs(n)),
          ConwayEncoders.nativeScript(new NativeScript.MOf(2, sigs(n))),
          "MOf n=" + n);
    }
  }

  @Test
  void positiveABatchOf24DecodedCertificatesIsAFixedPointOfDecodeThenEncode() {
    byte[] set = expectedCerts(24);
    byte[] tx = cat(hex("84" + "a4008001800200" + "04"), set, hex("a0f5f6"));
    List<Cert> decoded = ConwayTx.decodeTransaction(tx).body().certificates().certs();
    assertEquals(24, decoded.size());
    assertArrayEquals(set, ConwayEncoders.certificates(decoded));
  }

  @Test
  void negativeADefiniteArrayOf24IsNotWhatUpstreamWrites() {
    byte[] definite = cat(hex("d90102"), hex("9818"), expectedCerts(24));
    assertFalse(Arrays.equals(definite, ConwayEncoders.certificates(certs(24))));
    // and the 23-element set is not indefinite
    assertFalse(
        Arrays.equals(
            cat(hex("d90102"), hex("9f")),
            Arrays.copyOf(ConwayEncoders.certificates(certs(23)), 4)));
    assertEquals(0x97, ConwayEncoders.certificates(certs(23))[3] & 0xff);
  }
}

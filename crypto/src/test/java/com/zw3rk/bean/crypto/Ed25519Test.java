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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Ed25519 verification against RFC 8032 test vectors. */
final class Ed25519Test {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  // RFC 8032, section 7.1, TEST 1 (empty message).
  private static final byte[] PUBLIC_KEY =
      hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
  private static final byte[] MESSAGE = new byte[0];
  private static final byte[] SIGNATURE =
      hex(
          "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33b"
              + "acc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");

  // RFC 8032, section 7.1, TEST 2 (1-byte message).
  private static final byte[] PUBLIC_KEY_2 =
      hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
  private static final byte[] MESSAGE_2 = new byte[] {0x72};
  private static final byte[] SIGNATURE_2 =
      hex(
          "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e1599"
              + "6e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00");

  // RFC 8032, section 7.1, TEST 3 (2-byte message).
  private static final byte[] PUBLIC_KEY_3 =
      hex("fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025");
  private static final byte[] MESSAGE_3 = new byte[] {(byte) 0xAF, (byte) 0x82};
  private static final byte[] SIGNATURE_3 =
      hex(
          "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f2"
              + "90ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a");

  @Test
  void verifiesValidSignature() {
    assertTrue(Ed25519.verify(PUBLIC_KEY, MESSAGE, SIGNATURE));
  }

  @Test
  void rejectsTamperedSignature() {
    byte[] tampered = SIGNATURE.clone();
    tampered[0] ^= 0x01;
    assertFalse(Ed25519.verify(PUBLIC_KEY, MESSAGE, tampered));
  }

  @Test
  void rejectsWrongMessage() {
    assertFalse(Ed25519.verify(PUBLIC_KEY, new byte[] {0x00}, SIGNATURE));
  }

  @Test
  void rejectsMalformedLengths() {
    assertFalse(Ed25519.verify(new byte[31], MESSAGE, SIGNATURE));
    assertFalse(Ed25519.verify(PUBLIC_KEY, MESSAGE, new byte[63]));
  }

  @Test
  void signVerifyRoundTrip() {
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    for (int i = 0; i < seed.length; i++) {
      seed[i] = (byte) (i + 1);
    }
    byte[] publicKey = Ed25519.derivePublicKey(seed);
    byte[] message = "cardano-bean".getBytes(StandardCharsets.US_ASCII);
    byte[] signature = Ed25519.sign(seed, message);

    assertTrue(Ed25519.verify(publicKey, message, signature));

    byte[] tamperedMessage = message.clone();
    tamperedMessage[0] ^= 0x01;
    assertFalse(Ed25519.verify(publicKey, tamperedMessage, signature));
  }

  @Test
  void rfc8032Test2() {
    assertTrue(Ed25519.verify(PUBLIC_KEY_2, MESSAGE_2, SIGNATURE_2));
  }

  @Test
  void rfc8032Test3() {
    assertTrue(Ed25519.verify(PUBLIC_KEY_3, MESSAGE_3, SIGNATURE_3));
  }

  @Test
  void verifyReturnsFalseOnNullInputs() {
    assertFalse(Ed25519.verify(null, MESSAGE, SIGNATURE));
    assertFalse(Ed25519.verify(PUBLIC_KEY, null, SIGNATURE));
    assertFalse(Ed25519.verify(PUBLIC_KEY, MESSAGE, null));
  }

  @Test
  void derivePublicKeyRejectsNull() {
    assertThrows(NullPointerException.class, () -> Ed25519.derivePublicKey(null));
  }

  @Test
  void signRejectsNullInputs() {
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    byte[] msg = new byte[1];
    assertThrows(NullPointerException.class, () -> Ed25519.sign(null, msg));
    assertThrows(NullPointerException.class, () -> Ed25519.sign(seed, null));
  }
}

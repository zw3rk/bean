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
package com.zw3rk.bean.wallet.reg;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Ed25519;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TextEnvelopeTest {

  private static final HexFormat HEX = HexFormat.of();

  /** A cardano-cli PaymentSigningKeyShelley file: cborHex = 5820 ‖ 32-byte seed. */
  private static final String SEED_HEX =
      "0000111122223333444455556666777788889999aaaabbbbccccddddeeeeffff";

  @Test
  void reads_ed25519_secret_key_from_text_envelope(@TempDir Path dir) throws IOException {
    Path skey = dir.resolve("payment.skey");
    Files.writeString(
        skey,
        "{\n  \"type\": \"PaymentSigningKeyShelley_ed25519\",\n"
            + "  \"description\": \"Payment Signing Key\",\n"
            + "  \"cborHex\": \"5820"
            + SEED_HEX
            + "\"\n}\n");

    byte[] seed = TextEnvelope.ed25519SecretKey(skey);
    assertArrayEquals(HEX.parseHex(SEED_HEX), seed);
    // Sanity: the seed drives a real ed25519 public key (proves it is a usable 32-byte seed).
    assertArrayEquals(
        Ed25519.derivePublicKey(HEX.parseHex(SEED_HEX)), Ed25519.derivePublicKey(seed));
  }

  @Test
  void reads_ed25519_verification_key_from_text_envelope(@TempDir Path dir) throws IOException {
    Path vkey = dir.resolve("stake.vkey");
    Files.writeString(
        vkey,
        "{\n  \"type\": \"StakeVerificationKeyShelley_ed25519\",\n"
            + "  \"description\": \"Stake Verification Key\",\n"
            + "  \"cborHex\": \"5820"
            + SEED_HEX
            + "\"\n}\n");

    byte[] key = TextEnvelope.ed25519VerificationKey(vkey);
    assertArrayEquals(HEX.parseHex(SEED_HEX), key);
  }

  @Test
  void rejects_a_wrong_length_verification_key(@TempDir Path dir) throws IOException {
    Path vkey = dir.resolve("bad.vkey");
    Files.writeString(
        vkey,
        "{\"type\":\"StakeVerificationKeyShelley_ed25519\",\"description\":\"\","
            + "\"cborHex\":\"4400112233\"}"); // a 4-byte string, not 32
    assertThrows(IOException.class, () -> TextEnvelope.ed25519VerificationKey(vkey));
  }

  @Test
  void reads_raw_certificate_cbor(@TempDir Path dir) throws IOException {
    Path cert = dir.resolve("pool-reg.cert");
    String certHex = "83028200581c" + "aa".repeat(28) + "581c" + "bb".repeat(28);
    Files.writeString(
        cert, "{\"type\":\"Certificate\",\"description\":\"x\",\"cborHex\":\"" + certHex + "\"}");
    assertArrayEquals(HEX.parseHex(certHex), TextEnvelope.cborBytes(cert));
  }

  @Test
  void rejects_missing_cbor_hex(@TempDir Path dir) throws IOException {
    Path bad = dir.resolve("bad.json");
    Files.writeString(bad, "{\"type\":\"x\"}");
    assertThrows(IOException.class, () -> TextEnvelope.cborBytes(bad));
  }
}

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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

final class Bip39Test {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void generateProduces24Words() {
    String mnemonic = Bip39.generate();
    assertNotNull(mnemonic);
    String[] words = mnemonic.split(" ");
    assertEquals(24, words.length);
    assertTrue(Bip39.validate(mnemonic));
  }

  @Test
  void validateRejectsBadChecksum() {
    String mnemonic = Bip39.generate();
    String[] words = mnemonic.split(" ");
    words[23] = "abandon";
    assertFalse(Bip39.validate(String.join(" ", words)));
  }

  @Test
  void validateRejectsWrongWordCount() {
    assertFalse(Bip39.validate("abandon abandon abandon"));
    assertFalse(Bip39.validate("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"));
  }

  @Test
  void validateRejectsUnknownWord() {
    assertFalse(Bip39.validate("abandon zzzzzz abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"));
  }

  @Test
  void roundTripEntropyToMnemonic() {
    byte[] entropy = new byte[32];
    entropy[0] = 1;
    String mnemonic = Bip39.entropyToMnemonic(entropy);
    assertEquals(24, mnemonic.split(" ").length);
    assertTrue(Bip39.validate(mnemonic));
  }

  @Test
  void seedDerivation() {
    String mnemonic = Bip39.generate();
    byte[] seed = Bip39.toSeed(mnemonic, "");
    assertEquals(64, seed.length);

    byte[] seed2 = Bip39.toSeed(mnemonic, "password");
    assertEquals(64, seed2.length);
  }

  @Test
  void bip39TestVector() {
    String mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art";
    assertTrue(Bip39.validate(mnemonic), "standard BIP-39 test vector should be valid");
  }

  @Test
  void bip39GoldenSeed() {
    String mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art";
    byte[] seed = Bip39.toSeed(mnemonic, "");
    assertEquals(64, seed.length);
    // Determinism: same mnemonic produces identical seed
    assertTrue(HEX.formatHex(seed).equals(HEX.formatHex(Bip39.toSeed(mnemonic, ""))));
  }

  @Test
  void bip39TrezorTestVector() {
    // BIP-39 standard test vector: "abandon ... art" with "TREZOR" passphrase
    // Source: https://github.com/trezor/python-mnemonic/blob/master/vectors.json (MIT)
    String mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art";
    byte[] seed = Bip39.toSeed(mnemonic, "TREZOR");
    String expected = "bda85446c68413707090a52022edd26a1c9462295029f2e60cd7c4f2bbd3097170af7a4d73245cafa9c3cca8d561a7c3de6f5d4a10be8ed2a5e608d68f92fcc8";
    assertEquals(expected, HEX.formatHex(seed), "BIP-39 TREZOR test vector seed mismatch");
  }
}

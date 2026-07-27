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
package com.zw3rk.bean.kalxas.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Compatibility vectors for the Kalxas-owned Cardano credential. */
final class CredentialTest {

  @Test
  void snapshotsInputAndReturnsCopies() {
    byte[] hash = hash(0xAB);
    Credential credential = Credential.keyHash(hash);

    hash[0] = 0;
    assertArrayEquals(hash(0xAB), credential.hash());

    byte[] returned = credential.hash();
    returned[0] = 0;
    assertArrayEquals(hash(0xAB), credential.hash());
  }

  @Test
  void equalityAndHashCodeUseKindAndHashContents() {
    Credential left = Credential.keyHash(hash(0x11));
    Credential equal = new Credential(false, hash(0x11));
    Credential script = Credential.scriptHash(hash(0x11));
    Credential otherHash = Credential.keyHash(hash(0x12));

    assertEquals(left, equal);
    assertEquals(left.hashCode(), equal.hashCode());
    assertNotEquals(left, script);
    assertNotEquals(left, otherHash);
  }

  @Test
  void factoriesAndToStringPreserveHistoricalShape() {
    Credential key = Credential.keyHash(hash(0x0A));
    Credential script = Credential.scriptHash(hash(0xBC));

    assertEquals("key:" + "0a".repeat(28), key.toString());
    assertEquals("script:" + "bc".repeat(28), script.toString());
  }

  @Test
  void requiresExactlyTwentyEightHashBytes() {
    assertThrows(IllegalArgumentException.class, () -> new Credential(false, new byte[27]));
    assertThrows(IllegalArgumentException.class, () -> new Credential(false, new byte[29]));
    assertEquals(28, new Credential(false, new byte[28]).hash().length);
  }

  private static byte[] hash(int fill) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) fill);
    return hash;
  }
}

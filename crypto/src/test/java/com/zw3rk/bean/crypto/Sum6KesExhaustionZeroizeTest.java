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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class Sum6KesExhaustionZeroizeTest {
  @Test
  void finalUpdateWipesTheLeafThroughRetainedReferences() {
    byte[] seed = new byte[Sum6Kes.SEED_SIZE];
    Arrays.fill(seed, (byte) 7);
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed);
    byte[] verificationKey = Sum6Kes.verificationKey(key);
    for (int period = 0; period < 63; period++) {
      key = Sum6Kes.update(key, period);
      assertNotNull(key);
    }
    byte[] message = {1, 2, 3};
    assertTrue(Sum6Kes.verify(verificationKey, 63, message, Sum6Kes.sign(key, 63, message)));
    Sum6Kes.SignKey retained = key;
    assertNull(Sum6Kes.update(key, 63));
    assertArrayEquals(
        new byte[Sum6Kes.SEED_SIZE],
        Arrays.copyOf(Sum6Kes.serialize(retained), Sum6Kes.SEED_SIZE));
    assertArrayEquals(verificationKey, Sum6Kes.verificationKey(retained));
    assertFalse(
        Sum6Kes.verify(verificationKey, 63, message, Sum6Kes.sign(retained, 63, message)),
        "a retained reference must not sign the exhausted period under the original key");
  }
}

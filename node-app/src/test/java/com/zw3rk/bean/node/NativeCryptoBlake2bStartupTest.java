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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Startup installs the libsodium Blake2b before any hashing. The install either succeeds or falls
 * back to BouncyCastle without throwing, and the digests stay byte-identical either way.
 */
class NativeCryptoBlake2bStartupTest {

  @Test
  void installSucceedsOrFallsBackWithoutThrowing() {
    assertDoesNotThrow(NativeCrypto::installLibsodiumBlake2b);
    // A second install is also safe (the backend may already be latched).
    assertDoesNotThrow(NativeCrypto::installLibsodiumBlake2b);
  }

  @Test
  void hashesMatchBouncyCastleReferenceWhicheverBackendIsActive() {
    NativeCrypto.installLibsodiumBlake2b();
    Random rnd = new Random(0xB1A4E2B);
    for (int len : new int[] {0, 1, 31, 32, 33, 127, 128, 129, 1000, 65_536}) {
      byte[] data = new byte[len];
      rnd.nextBytes(data);
      assertArrayEquals(
          Blake2b.BOUNCY_CASTLE.hash(data, 256), Blake2b.hash256(data), "hash256 len=" + len);
      assertArrayEquals(
          Blake2b.BOUNCY_CASTLE.hash(data, 224), Blake2b.hash224(data), "hash224 len=" + len);
    }
  }
}

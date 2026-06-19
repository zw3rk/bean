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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The libsodium Blake2b backend must be <b>byte-identical</b> to BouncyCastle for every output
 * length Cardano uses — a consensus invariant (it backs block/header/tx ids and key/script hashes),
 * not just a perf swap. Cross-checked over many input sizes incl. empty and multi-block.
 */
final class SodiumBlake2bTest {

  private static final Blake2b.Backend SODIUM = new SodiumBlake2b();

  @Test
  void byteIdenticalToBouncyCastleAcrossSizesAndLengths() {
    Random rnd = new Random(7);
    int[] bitsSet = {128, 224, 256, 512};
    int[] lengths = {0, 1, 31, 32, 63, 64, 127, 128, 129, 255, 1000, 4096, 100_000};
    for (int len : lengths) {
      byte[] data = new byte[len];
      rnd.nextBytes(data);
      for (int bits : bitsSet) {
        assertArrayEquals(
            Blake2b.BOUNCY_CASTLE.hash(data, bits),
            SODIUM.hash(data, bits),
            "Blake2b-" + bits + " of " + len + " bytes must match BouncyCastle");
      }
    }
  }

  @Test
  void reusesPerThreadBuffersAcrossManyCalls() {
    // exercise the growable input buffer + repeated calls (catches scratch-reuse bugs)
    Random rnd = new Random(11);
    for (int i = 0; i < 2000; i++) {
      byte[] data = new byte[rnd.nextInt(3000)];
      rnd.nextBytes(data);
      assertArrayEquals(Blake2b.BOUNCY_CASTLE.hash(data, 256), SODIUM.hash(data, 256));
    }
  }
}

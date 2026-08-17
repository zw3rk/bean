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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * LOWLVL-2 (E4): the libsodium Ed25519 / Blake2b backends allocate their native scratch <em>per
 * virtual-thread call</em> (a fresh confined {@link java.lang.foreign.Arena}, freed on return) —
 * rather than through a never-closed thread-local confined arena — so per-connection virtual-thread
 * churn cannot leak native memory. A confined arena frees its native pages only on {@code close()};
 * the previous design never closed the per-thread arena, so every dead per-connection thread leaked
 * its scratch on a churning relay or passive observer.
 *
 * <p>Two invariants are pinned. (1) <b>Byte-identical output</b>: the virtual-thread path (fresh
 * arena) produces the same verify verdict / hash bytes as the pooled platform-thread path (reused
 * scratch) — the arena-lifecycle change must not alter any result. (2) <b>Churn safety</b>:
 * spawning and dying tens of thousands of verifying/hashing virtual threads completes cleanly and
 * correctly — a confined-arena double-free / use-after-close in the new path would surface here.
 * (Precise native-RSS assertion is intentionally omitted as flaky; the leak avoidance is structural
 * — the per-call arena is freed deterministically by try-with-resources.)
 */
final class SodiumCryptoArenaChurnTest {

  private static final SodiumEd25519 ED = new SodiumEd25519();
  private static final SodiumBlake2b BLAKE = new SodiumBlake2b();

  @Test
  void virtualThreadResultsAreByteIdenticalToPlatformThreadResults() throws Exception {
    SecureRandom rng = new SecureRandom();
    int[] bitsSet = {128, 224, 256, 512};
    for (int i = 0; i < 128; i++) {
      byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
      rng.nextBytes(seed);
      byte[] vkey = Ed25519.derivePublicKey(seed);
      byte[] msg = new byte[rng.nextInt(2048)]; // 0..2047 bytes, incl. empty and multi-block
      rng.nextBytes(msg);
      byte[] sig = Ed25519.sign(seed, msg);
      byte[] tampered = sig.clone();
      tampered[0] ^= 0x01;
      int bits = bitsSet[i % bitsSet.length];

      // The JUnit worker is a platform thread — the pooled-scratch path.
      boolean platformGood = ED.verify(vkey, msg, sig);
      boolean platformBad = ED.verify(vkey, msg, tampered);
      byte[] platformHash = BLAKE.hash(msg, bits);

      // A virtual thread — the fresh-confined-arena path.
      boolean[] vGood = new boolean[1];
      boolean[] vBad = new boolean[1];
      byte[][] vHash = new byte[1][];
      Thread t =
          Thread.ofVirtual()
              .start(
                  () -> {
                    vGood[0] = ED.verify(vkey, msg, sig);
                    vBad[0] = ED.verify(vkey, msg, tampered);
                    vHash[0] = BLAKE.hash(msg, bits);
                  });
      t.join();

      assertTrue(platformGood, "honest signature verifies on the platform-thread path");
      assertFalse(platformBad, "tampered signature is rejected on the platform-thread path");
      assertEquals(platformGood, vGood[0], "verify verdict agrees across thread kinds (honest)");
      assertEquals(platformBad, vBad[0], "verify verdict agrees across thread kinds (tampered)");
      assertArrayEquals(platformHash, vHash[0], "Blake2b-" + bits + " agrees across thread kinds");
    }
  }

  @Test
  void massVirtualThreadChurnVerifiesAndHashesCorrectly() throws Exception {
    SecureRandom rng = new SecureRandom();
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    rng.nextBytes(seed);
    byte[] vkey = Ed25519.derivePublicKey(seed);
    byte[] msg = new byte[850]; // ~ average body size the hash scratch grows to
    rng.nextBytes(msg);
    byte[] sig = Ed25519.sign(seed, msg);
    byte[] expectedHash = Blake2b.BOUNCY_CASTLE.hash(msg, 256);

    int n = 20_000; // spawn+die 20k virtual threads, each allocating + freeing its own arena
    AtomicInteger ok = new AtomicInteger();
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < n; i++) {
        pool.submit(
            () -> {
              if (ED.verify(vkey, msg, sig) && Arrays.equals(expectedHash, BLAKE.hash(msg, 256))) {
                ok.incrementAndGet();
              }
            });
      }
    } // close() awaits every task before returning
    assertEquals(n, ok.get(), "every churned virtual thread verified + hashed correctly");
  }
}

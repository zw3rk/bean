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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LOWLVL-11 (E3 / CRY-1): the pluggable Ed25519 / Blake2b verification backend is a
 * consensus-critical choice — BouncyCastle (cofactored) and libsodium (cofactorless) disagree on
 * adversarial torsion signatures — so it must be installed once at startup and then <b>latched</b>:
 * once the verifier has been used, swapping it for a different implementation is rejected. A
 * package-private reset restores the default so tests stay isolated.
 */
final class BackendLatchTest {

  // RFC 8032 §7.1 TEST 1 (empty message) — verifies true under the default BouncyCastle backend.
  private static final byte[] RFC_PK =
      HexFormat.of().parseHex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
  private static final byte[] RFC_MSG = new byte[0];
  private static final byte[] RFC_SIG =
      HexFormat.of()
          .parseHex(
              "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33b"
                  + "acc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");

  // A distinct backend implementation (its own synthetic class) that rejects everything.
  private static final Ed25519.Backend REJECT_ALL_ED = (pk, msg, sig) -> false;
  private static final Blake2b.Backend ZERO_BLAKE = (data, bits) -> new byte[bits / 8];

  @AfterEach
  void reset() {
    Ed25519.resetBackendForTesting();
    Blake2b.resetBackendForTesting();
  }

  // --- Ed25519 ---------------------------------------------------------------------------------

  @Test
  void ed25519SwapAfterVerifyThrows() {
    assertTrue(Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG)); // first use latches the default verifier
    assertThrows(
        IllegalStateException.class,
        () -> Ed25519.setBackend(REJECT_ALL_ED),
        "swapping the Ed25519 verifier after first use must be rejected (CRY-1)");
  }

  @Test
  void ed25519InstallBeforeUseIsAllowedThenLatched() {
    Ed25519.setBackend(REJECT_ALL_ED); // allowed: no verification has happened yet
    assertFalse(
        Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG), "the installed reject-all backend is in effect");
    assertThrows(
        IllegalStateException.class,
        () -> Ed25519.setBackend(Ed25519.BOUNCY_CASTLE),
        "a different backend after use is rejected");
  }

  @Test
  void ed25519ReinstallingSameBackendAfterUseIsIdempotent() {
    Ed25519.setBackend(REJECT_ALL_ED);
    Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG);
    assertDoesNotThrow(
        () -> Ed25519.setBackend(REJECT_ALL_ED),
        "re-installing the identical backend is a harmless no-op");
    assertFalse(Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG), "still the reject-all backend");
  }

  @Test
  void ed25519ResetRestoresBouncyCastleDefault() {
    Ed25519.setBackend(REJECT_ALL_ED);
    Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG);
    Ed25519.resetBackendForTesting();
    assertTrue(
        Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG), "default BouncyCastle restored after reset");
  }

  @Test
  void ed25519ResetReleasesTheLatch() {
    Ed25519.setBackend(REJECT_ALL_ED);
    Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG); // latch engaged
    Ed25519.resetBackendForTesting();
    // Latch released: a fresh install (before any further verify) is allowed again.
    assertDoesNotThrow(
        () -> Ed25519.setBackend(REJECT_ALL_ED), "install is allowed again after reset");
  }

  // --- Blake2b ---------------------------------------------------------------------------------

  @Test
  void blake2bSwapAfterHashThrows() {
    Blake2b.hash256(new byte[] {1, 2, 3}); // first use latches
    assertThrows(
        IllegalStateException.class,
        () -> Blake2b.setBackend(ZERO_BLAKE),
        "swapping the Blake2b backend after first use must be rejected");
  }

  @Test
  void blake2bInstallBeforeUseIsAllowed() {
    assertDoesNotThrow(
        () -> Blake2b.setBackend(ZERO_BLAKE), "install before first hash is allowed");
  }

  // --- concurrency: the latch must engage atomically under a first-use race -------------------

  @Test
  void ed25519LatchEngagesUnderConcurrentFirstUse() throws InterruptedException {
    runConcurrentFirstUse(() -> Ed25519.verify(RFC_PK, RFC_MSG, RFC_SIG));
    assertThrows(
        IllegalStateException.class,
        () -> Ed25519.setBackend(REJECT_ALL_ED),
        "after a concurrent first-use race the latch is engaged (no thread slipped the CAS window)");
  }

  @Test
  void blake2bLatchEngagesUnderConcurrentFirstUse() throws InterruptedException {
    runConcurrentFirstUse(() -> Blake2b.hash256(new byte[] {1, 2, 3}));
    assertThrows(
        IllegalStateException.class,
        () -> Blake2b.setBackend(ZERO_BLAKE),
        "after a concurrent first-use race the latch is engaged (no thread slipped the CAS window)");
  }

  private static void runConcurrentFirstUse(Runnable firstUse) throws InterruptedException {
    int n = 16;
    var pool = java.util.concurrent.Executors.newFixedThreadPool(n);
    var start = new java.util.concurrent.CountDownLatch(1);
    var done = new java.util.concurrent.CountDownLatch(n);
    try {
      for (int i = 0; i < n; i++) {
        pool.submit(
            () -> {
              try {
                start.await();
                firstUse.run();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                done.countDown();
              }
            });
      }
      start.countDown();
      done.await();
    } finally {
      pool.shutdownNow();
    }
  }
}

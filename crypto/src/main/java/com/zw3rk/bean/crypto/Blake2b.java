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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * Blake2b hashing via a pluggable {@link Backend} (rule 10 — never hand-rolled). Cardano uses
 * Blake2b-256 ({@code HASH}: block/header/tx ids) and Blake2b-224 ({@code ADDRHASH}: key/script
 * hashes). The default backend is BouncyCastle; the app may install the libsodium-backed one
 * ({@code SodiumBlake2b}) — byte-identical and ~1.5× faster on the from-genesis replay's per-tx
 * txid hashing (lode/research/performance/genesis-sync-profile.md). Native access stays confined to
 * {@code crypto-ffi-sodium} (ADR-0008): this module stays BouncyCastle-only; the app injects.
 */
public final class Blake2b {

  private Blake2b() {}

  /**
   * A hashing backend: {@code bits} ∈ {128, 224, 256, 512}, returning a {@code bits/8}-byte digest.
   */
  public interface Backend {
    byte[] hash(byte[] data, int bits);
  }

  private static final ThreadLocal<Blake2bDigest> BLAKE2B_128 =
      ThreadLocal.withInitial(() -> new Blake2bDigest(128));
  private static final ThreadLocal<Blake2bDigest> BLAKE2B_224 =
      ThreadLocal.withInitial(() -> new Blake2bDigest(224));
  private static final ThreadLocal<Blake2bDigest> BLAKE2B_256 =
      ThreadLocal.withInitial(() -> new Blake2bDigest(256));
  private static final ThreadLocal<Blake2bDigest> BLAKE2B_512 =
      ThreadLocal.withInitial(() -> new Blake2bDigest(512));

  /** The BouncyCastle backend — the rule-10 default when no native backend is installed. */
  public static final Backend BOUNCY_CASTLE =
      (data, bits) -> {
        Blake2bDigest digest =
            switch (bits) {
              case 128 -> BLAKE2B_128.get();
              case 224 -> BLAKE2B_224.get();
              case 256 -> BLAKE2B_256.get();
              case 512 -> BLAKE2B_512.get();
              default -> new Blake2bDigest(bits);
            };
        digest.reset();
        digest.update(data, 0, data.length);
        byte[] out = new byte[bits / 8];
        digest.doFinal(out, 0);
        return out;
      };

  // Static mutable backend, deliberately (mirrors Ed25519): set once at startup, before hashing.
  private static volatile Backend backend = BOUNCY_CASTLE;

  /**
   * The currently installed hashing backend (Wave 6: lets `:plutus-uplc` install native libsodium
   * only when the default BouncyCastle backend is still in place).
   */
  public static Backend backend() {
    return backend;
  }

  /**
   * Latch (LOWLVL-11), mirroring {@link Ed25519}: set {@code true} on first hash. Blake2b backends
   * are byte-identical, so a swap is not itself a consensus hazard, but the same set-once
   * discipline is enforced for consistency — once hashing has begun, {@link #setBackend} refuses to
   * swap the backend for a different implementation. Written write-once behind a volatile read.
   */
  private static final AtomicBoolean hasherUsed = new AtomicBoolean(false);

  /**
   * Install the hashing backend (e.g. the libsodium one). Must be byte-identical to BouncyCastle.
   * Call once at startup, before any hashing. Re-installing the same implementation is an
   * idempotent no-op; swapping to a different implementation after the first hash throws {@link
   * IllegalStateException} (the backend is latched).
   */
  // synchronized (parity with Ed25519.setBackend, LOWLVL-11): closes the setBackend-vs-setBackend
  // check-then-act race; the install-before-first-use contract still governs setBackend-vs-hash.
  public static synchronized void setBackend(Backend newBackend) {
    Objects.requireNonNull(newBackend, "backend must not be null");
    Backend current = backend;
    if (hasherUsed.get() && newBackend.getClass() != current.getClass()) {
      throw new IllegalStateException(
          "Blake2b backend is latched after first use: install once at startup, before any hashing."
              + " Refusing to swap "
              + current.getClass().getName()
              + " for "
              + newBackend.getClass().getName()
              + " mid-run.");
    }
    backend = newBackend;
  }

  /**
   * Reset the backend to the {@link #BOUNCY_CASTLE} default and release the latch. Package-private:
   * for tests only; never call from production code.
   */
  static void resetBackendForTesting() {
    backend = BOUNCY_CASTLE;
    hasherUsed.set(false);
  }

  /** Blake2b-256 (32-byte) digest. */
  public static byte[] hash256(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 256);
  }

  /** Blake2b-224 (28-byte) digest. */
  public static byte[] hash224(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 224);
  }

  /** Blake2b-512 (64-byte) digest (e.g. the Mithril STM lottery eval). */
  public static byte[] hash512(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 512);
  }

  /** Blake2b-128 (16-byte) digest (e.g. the Mithril STM aggregate-signature scalars). */
  public static byte[] hash128(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 128);
  }

  /** Blake2b-160 (20-byte) digest (e.g. the CIP-14 native-asset fingerprint). */
  public static byte[] hash160(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 160);
  }

  /** Blake2b-256 over a memory segment (copies into a byte[] for the digest). */
  public static byte[] hash256(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash256(data.toArray(ValueLayout.JAVA_BYTE));
  }

  /** Blake2b-224 over a memory segment (copies into a byte[] for the digest). */
  public static byte[] hash224(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash224(data.toArray(ValueLayout.JAVA_BYTE));
  }

  private static byte[] hash(byte[] data, int bits) {
    if (!hasherUsed.get()) {
      hasherUsed.compareAndSet(false, true); // latch (LOWLVL-11); atomic write-once
    }
    return backend.hash(data, bits);
  }
}

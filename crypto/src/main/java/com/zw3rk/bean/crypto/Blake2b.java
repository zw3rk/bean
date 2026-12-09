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
import java.util.Arrays;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * Blake2b hashing via a pluggable {@link Backend} (rule 10 — never hand-rolled). Cardano uses
 * Blake2b-256 ({@code HASH}: block/header/tx ids) and Blake2b-224 ({@code ADDRHASH}: key/script
 * hashes). The default backend is BouncyCastle; a libsodium-backed one ({@code SodiumBlake2b}) is
 * used automatically when it is on the classpath and loads — byte-identical and faster on the
 * from-genesis replay's per-tx txid hashing (lode/research/performance/genesis-sync-profile.md).
 * Native access stays confined to {@code crypto-ffi-sodium} (ADR-0008): this module stays
 * BouncyCastle-only and discovers the native backend via {@link ServiceLoader}, never a compile
 * dependency; the app may still install one explicitly via {@link #setBackend}.
 */
public final class Blake2b {

  private Blake2b() {}

  /**
   * A hashing backend: {@code bits} ∈ {128, 160, 224, 256, 512}, returning a {@code bits/8}-byte
   * digest.
   */
  public interface Backend {
    byte[] hash(byte[] data, int bits);

    /**
     * Hash {@code data[offset, offset + length)} (bounds-checked). The default copies the range
     * and delegates; backends override to hash in place (BouncyCastle's {@code update} takes an
     * offset; libsodium copies only the range into its native scratch).
     */
    default byte[] hash(byte[] data, int offset, int length, int bits) {
      Objects.requireNonNull(data, "data must not be null");
      if (offset < 0 || length < 0 || offset > data.length - length) {
        throw new IndexOutOfBoundsException(
            "Blake2b range [" + offset + ", " + (offset + length) + ") over " + data.length
                + " bytes");
      }
      return hash(Arrays.copyOfRange(data, offset, offset + length), bits);
    }

    /**
     * Hash a memory segment (e.g. a zero-copy CBOR slice). The default materialises it and
     * delegates; the libsodium backend hashes native segments without copying.
     */
    default byte[] hash(MemorySegment data, int bits) {
      Objects.requireNonNull(data, "data must not be null");
      return hash(data.toArray(ValueLayout.JAVA_BYTE), bits);
    }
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
      new Backend() {
        @Override
        public byte[] hash(byte[] data, int bits) {
          return hash(data, 0, data.length, bits);
        }

        @Override
        public byte[] hash(byte[] data, int offset, int length, int bits) {
          Objects.requireNonNull(data, "data must not be null");
          if (offset < 0 || length < 0 || offset > data.length - length) {
            throw new IndexOutOfBoundsException(
                "Blake2b range [" + offset + ", " + (offset + length) + ") over " + data.length
                    + " bytes");
          }
          Blake2bDigest digest = digestFor(bits);
          digest.reset();
          digest.update(data, offset, length);
          byte[] out = new byte[bits / 8];
          digest.doFinal(out, 0);
          return out;
        }
      };

  private static Blake2bDigest digestFor(int bits) {
    return switch (bits) {
      case 128 -> BLAKE2B_128.get();
      case 224 -> BLAKE2B_224.get();
      case 256 -> BLAKE2B_256.get();
      case 512 -> BLAKE2B_512.get();
      default -> new Blake2bDigest(bits);
    };
  }

  // Static mutable backend, deliberately (mirrors Ed25519): set once at startup, before hashing.
  private static volatile Backend backend = BOUNCY_CASTLE;

  /**
   * Whether {@link #setBackend} installed the backend explicitly. A plain {@code backend !=
   * BOUNCY_CASTLE} check cannot tell an explicit install from the lazy native discovery below, and
   * an explicit install of {@link #BOUNCY_CASTLE} itself must still suppress discovery.
   */
  private static volatile boolean backendExplicit;

  /** Whether the one-shot native discovery below has run (successfully or not). */
  private static volatile boolean discovered;

  /**
   * The currently installed hashing backend (Wave 6: lets `:plutus-uplc` install native libsodium
   * only when the default BouncyCastle backend is still in place). Triggers the one-shot native
   * discovery when nothing was installed explicitly, so every entry point — including ones that
   * never call an installer — hashes with libsodium when it loads, and BouncyCastle otherwise.
   */
  public static Backend backend() {
    return effectiveBackend();
  }

  /**
   * The backend for an actual hash: the explicitly installed one, else the lazily discovered
   * native one, else {@link #BOUNCY_CASTLE}. Discovery runs at most once (success or failure is
   * cached); a provider that cannot initialise — no libsodium on the loader path — leaves the
   * BouncyCastle default in place, so the fallback is automatic.
   */
  private static Backend effectiveBackend() {
    Backend b = backend;
    if (backendExplicit || discovered) {
      return b;
    }
    return discoverNative();
  }

  /**
   * Resolve a {@link Backend} provider from the classpath (the same {@link ServiceLoader}
   * discipline as {@link Vrf}: this class's own loader, deterministic; a provider that cannot
   * initialise must not surface as a {@link java.util.ServiceConfigurationError} from an unrelated
   * call site). Lives behind the class monitor, like {@link #setBackend}, so discovery and an
   * explicit install cannot interleave.
   */
  private static synchronized Backend discoverNative() {
    if (backendExplicit || discovered) {
      return backend;
    }
    discovered = true;
    try {
      Backend found =
          ServiceLoader.load(Backend.class, Blake2b.class.getClassLoader())
              .findFirst()
              .orElse(null);
      if (found != null && found.getClass() != BOUNCY_CASTLE.getClass()) {
        backend = found;
      }
    } catch (Throwable ignored) {
      // No native provider, or it cannot initialise here (no libsodium on the loader path):
      // keep the BouncyCastle default. Best-effort by design — hashing must never fail for the
      // lack of an accelerator.
    }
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
    backendExplicit = true;
  }

  /**
   * Reset the backend to the {@link #BOUNCY_CASTLE} default and release the latch. Package-private:
   * for tests only; never call from production code.
   */
  static void resetBackendForTesting() {
    backend = BOUNCY_CASTLE;
    backendExplicit = false;
    discovered = false;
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

  /**
   * Blake2b-256 over {@code data[offset, offset + length)} — e.g. one verbatim CBOR item inside a
   * larger block buffer, hashed without copying it out first.
   */
  public static byte[] hash256(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, offset, length, 256);
  }

  /**
   * Blake2b-224 over {@code data[offset, offset + length)} — e.g. a key/script-hash preimage inside
   * a larger buffer, hashed without copying it out first.
   */
  public static byte[] hash224(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, offset, length, 224);
  }

  /**
   * Blake2b-256 over a memory segment (e.g. a zero-copy CBOR slice). The libsodium backend hashes
   * native segments without copying; the BouncyCastle default materialises the segment first.
   */
  public static byte[] hash256(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 256);
  }

  /** Blake2b-224 over a memory segment (see {@link #hash256(MemorySegment)}). */
  public static byte[] hash224(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 224);
  }

  private static byte[] hash(byte[] data, int bits) {
    latch();
    return effectiveBackend().hash(data, bits);
  }

  private static byte[] hash(byte[] data, int offset, int length, int bits) {
    latch();
    return effectiveBackend().hash(data, offset, length, bits);
  }

  private static byte[] hash(MemorySegment data, int bits) {
    latch();
    return effectiveBackend().hash(data, bits);
  }

  private static void latch() {
    if (!hasherUsed.get()) {
      hasherUsed.compareAndSet(false, true); // latch (LOWLVL-11); atomic write-once
    }
  }
}

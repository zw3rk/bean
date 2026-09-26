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

import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * The libsodium-backed {@link Blake2b.Backend} — keyless Blake2b via {@code crypto_generichash}. It
 * is byte-identical to BouncyCastle's {@code Blake2bDigest} for every output length Cardano uses
 * (128/224/256/512), and ~1.5× faster on the from-genesis replay's per-transaction txid hashing
 * (avg ~850-byte bodies; lode/research/performance/genesis-sync-profile.md). Native access is
 * confined to this module (ADR-0008); {@code crypto} stays BouncyCastle-only and the app injects
 * this backend via {@link Blake2b#setBackend}.
 */
public final class SodiumBlake2b implements Blake2b.Backend {

  // int crypto_generichash(unsigned char *out, size_t outlen,
  //                        const unsigned char *in, unsigned long long inlen,
  //                        const unsigned char *key, size_t keylen);
  private static final MethodHandle GENERICHASH;

  static {
    Linker linker = Linker.nativeLinker();
    SymbolLookup sodium = SodiumLibrary.load();
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    var i64 = ValueLayout.JAVA_LONG;
    GENERICHASH =
        linker.downcallHandle(
            sodium
                .find("crypto_generichash")
                .orElseThrow(
                    () -> new IllegalStateException("libsodium is missing crypto_generichash")),
            FunctionDescriptor.of(i32, ptr, i64, ptr, i64, ptr, i64));
  }

  public SodiumBlake2b() {}

  /**
   * Per-thread reusable native buffers for the bounded <em>platform</em>-thread pools that dominate
   * the from-genesis replay (a txid hashed per transaction across the fork/join pool; a fresh
   * {@link Arena} per call would dominate the cost — see {@code SodiumEd25519}). One arena per
   * thread, a fixed 64-byte output buffer, and an input buffer that grows on demand.
   *
   * <p>The arena is {@link Arena#ofAuto() automatic} (GC-reclaimed), <b>not</b> confined: a
   * confined per-thread scratch that is never closed leaks its native memory on every thread death
   * — a steady leak under thread churn (LOWLVL-2). An automatic arena is reclaimed once its owning
   * thread — hence its {@link ThreadLocal} {@code Scratch} — becomes unreachable. Confined to the
   * owning thread. Per-connection <em>virtual</em> threads use a fresh confined arena per call
   * instead — see {@link #hash}.
   */
  static final class Scratch {
    final Arena arena = Arena.ofAuto();
    final MemorySegment out = arena.allocate(64); // Blake2b-512 is the largest digest
    // The growable input lives in its OWN automatic arena: an automatic arena frees its segments
    // only together, so a buffer grown on the shared arena would pin every one it superseded for
    // the thread's life (C-SCRATCH). Dropping the old reference makes it reclaimable.
    MemorySegment in = Arena.ofAuto().allocate(1024);
    long inCapacity = 1024;

    MemorySegment input(int length) {
      if (length > inCapacity) {
        long cap = Math.max(length, inCapacity * 2);
        in = Arena.ofAuto().allocate(cap);
        inCapacity = cap;
      }
      return in;
    }
  }

  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

  /**
   * Platform threads (the bounded fork/join replay pool) reuse the per-thread {@link Scratch}
   * buffers; per-connection <em>virtual</em> threads allocate a fresh confined arena for the call
   * and free it on return via try-with-resources, so churning connections cannot leak native
   * scratch (LOWLVL-2). Both paths run the identical copy + downcall (see {@link #computeHash}), so
   * the digest is byte-identical.
   */
  @Override
  public byte[] hash(byte[] data, int bits) {
    int outLen = bits / 8;
    try {
      if (Thread.currentThread().isVirtual()) {
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment out = arena.allocate(64);
          MemorySegment in = arena.allocate(Math.max(1, data.length)); // valid ptr for empty input
          return computeHash(out, in, data, outLen);
        }
      }
      Scratch s = SCRATCH.get();
      return computeHash(s.out, s.input(Math.max(1, data.length)), data, outLen);
    } catch (Throwable t) {
      throw new IllegalStateException("libsodium Blake2b failed", t);
    }
  }

  /**
   * Copy {@code data} into {@code in}, run {@code crypto_generichash} into {@code out}, and return
   * the {@code outLen}-byte digest. Shared by the pooled-scratch (platform-thread) and fresh-arena
   * (virtual-thread) paths so both produce the identical digest.
   */
  private static byte[] computeHash(MemorySegment out, MemorySegment in, byte[] data, int outLen)
      throws Throwable {
    MemorySegment.copy(data, 0, in, ValueLayout.JAVA_BYTE, 0, data.length);
    int rc =
        (int)
            GENERICHASH.invoke(out, (long) outLen, in, (long) data.length, MemorySegment.NULL, 0L);
    if (rc != 0) {
      throw new IllegalStateException("crypto_generichash failed: " + rc);
    }
    byte[] result = new byte[outLen];
    MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, result, 0, outLen);
    return result;
  }
}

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
import java.util.Objects;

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
  //
  // Two downcall handles for the one symbol: the critical handle skips the native-transition
  // overhead (no safepoint poll, no handle-block setup) on every per-tx hash, and is used only
  // for inputs of at most 64 KiB (see CRITICAL_MAX_INPUT). Above that — large Plutus bytestrings
  // or mmap segments — the running thread must still reach safepoints while libsodium reads the
  // input, so the standard handle is used. On JDK 25 the critical handle accepts heap segments,
  // but inputs never rely on that: small inputs go through the native scratch copy below (one
  // heap→native copy, no per-call Arena/malloc) and native segments hash in place, so only
  // native segments reach either handle. Keyless: libsodium treats (NULL, 0) as unkeyed Blake2b,
  // exactly what Cardano hashes with.
  private static final MethodHandle GENERICHASH_STANDARD;
  private static final MethodHandle GENERICHASH_CRITICAL;

  /**
   * Inputs larger than this use the standard downcall handle: a critical section that long stalls
   * every GC safepoint for its duration, while the standard transition stays preemptible. 64 KiB
   * keeps every per-transaction hash (avg ~850 B bodies) on the fast path.
   */
  static final long CRITICAL_MAX_INPUT = 65_536;

  static {
    Linker linker = Linker.nativeLinker();
    SymbolLookup sodium = SodiumLibrary.load();
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    var i64 = ValueLayout.JAVA_LONG;
    FunctionDescriptor desc = FunctionDescriptor.of(i32, ptr, i64, ptr, i64, ptr, i64);
    var addr =
        sodium
            .find("crypto_generichash")
            .orElseThrow(
                () -> new IllegalStateException("libsodium is missing crypto_generichash"));
    // The standard handle always builds; the critical form is a fast-path bonus.
    GENERICHASH_STANDARD = linker.downcallHandle(addr, desc);
    MethodHandle critical;
    try {
      critical = linker.downcallHandle(addr, desc, Linker.Option.critical(true));
    } catch (Throwable fallback) {
      // A JVM that cannot build the critical form still hashes correctly through the standard
      // one; the benchmark (SodiumBlake2bBenchmarkTest) decides which form ships.
      critical = null;
    }
    GENERICHASH_CRITICAL = critical;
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

  @Override
  public byte[] hash(byte[] data, int bits) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 0, data.length, bits);
  }

  /**
   * Hash {@code data[offset, offset + length)} — the from-genesis txid shape (one verbatim item
   * inside a block buffer). Only the range is copied into native scratch, never the whole array.
   */
  @Override
  public byte[] hash(byte[] data, int offset, int length, int bits) {
    Objects.requireNonNull(data, "data must not be null");
    if (offset < 0 || length < 0 || offset > data.length - length) {
      throw new IndexOutOfBoundsException(
          "Blake2b range [" + offset + ", " + (offset + length) + ") over " + data.length
              + " bytes");
    }
    int outLen = bits / 8;
    try {
      if (Thread.currentThread().isVirtual()) {
        // Per-connection virtual threads allocate a fresh confined arena for the call and free it
        // on return, so churning connections cannot leak native scratch (LOWLVL-2).
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment out = arena.allocate(64);
          MemorySegment in = arena.allocate(Math.max(1, length)); // valid ptr for empty input
          MemorySegment.copy(data, offset, in, ValueLayout.JAVA_BYTE, 0, length);
          return finish(out, in.asSlice(0, length), length, outLen);
        }
      }
      // Platform threads (the bounded fork/join replay pool) reuse the per-thread Scratch
      // buffers: zero per-call Arena/malloc overhead, just the one heap→native copy.
      Scratch s = SCRATCH.get();
      MemorySegment in = s.input(Math.max(1, length));
      MemorySegment.copy(data, offset, in, ValueLayout.JAVA_BYTE, 0, length);
      return finish(s.out, in.asSlice(0, length), length, outLen);
    } catch (Throwable t) {
      throw new IllegalStateException("libsodium Blake2b failed", t);
    }
  }

  /**
   * Hash a memory segment (e.g. a zero-copy CBOR slice). A <em>native</em> segment is hashed in
   * place — no copy at all; a heap segment takes the one heap→native scratch copy (never {@code
   * toArray}, which pays the reflection overhead {@code CborSegments} documents).
   */
  @Override
  public byte[] hash(MemorySegment data, int bits) {
    Objects.requireNonNull(data, "data must not be null");
    int outLen = bits / 8;
    long len = data.byteSize();
    try {
      if (data.isNative()) {
        if (Thread.currentThread().isVirtual()) {
          try (Arena arena = Arena.ofConfined()) {
            return finish(arena.allocate(64), data, len, outLen);
          }
        }
        return finish(SCRATCH.get().out, data, len, outLen);
      }
      if (len > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("heap Blake2b input of " + len + " bytes is too large");
      }
      if (Thread.currentThread().isVirtual()) {
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment out = arena.allocate(64);
          MemorySegment in = arena.allocate(Math.max(1, (int) len)); // valid ptr for empty input
          MemorySegment.copy(data, ValueLayout.JAVA_BYTE, 0, in, ValueLayout.JAVA_BYTE, 0, len);
          return finish(out, in.asSlice(0, len), len, outLen);
        }
      }
      Scratch s = SCRATCH.get();
      MemorySegment in = s.input(Math.max(1, (int) len));
      MemorySegment.copy(data, ValueLayout.JAVA_BYTE, 0, in, ValueLayout.JAVA_BYTE, 0, len);
      return finish(s.out, in.asSlice(0, len), len, outLen);
    } catch (Throwable t) {
      throw new IllegalStateException("libsodium Blake2b failed", t);
    }
  }

  /**
   * Run {@code crypto_generichash} of {@code in} (exactly {@code inLen} bytes) into {@code out} and
   * return the {@code outLen}-byte digest. Shared by the pooled-scratch (platform-thread),
   * fresh-arena (virtual-thread), and zero-copy native-segment paths so all produce the identical
   * digest. Selects the critical handle at or below {@link #CRITICAL_MAX_INPUT} and the standard
   * handle above it, so large inputs stay preemptible at GC safepoints.
   */
  private static byte[] finish(MemorySegment out, MemorySegment in, long inLen, int outLen)
      throws Throwable {
    // Short inputs take the critical handle (no transition overhead); long inputs must stay
    // preemptible at GC safepoints while libsodium reads them, so they take the standard handle.
    MethodHandle handle =
        GENERICHASH_CRITICAL != null && inLen <= CRITICAL_MAX_INPUT
            ? GENERICHASH_CRITICAL
            : GENERICHASH_STANDARD;
    int rc = (int) handle.invoke(out, (long) outLen, in, inLen, MemorySegment.NULL, 0L);
    if (rc != 0) {
      throw new IllegalStateException("crypto_generichash failed: " + rc);
    }
    byte[] result = new byte[outLen];
    MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, result, 0, outLen);
    return result;
  }
}

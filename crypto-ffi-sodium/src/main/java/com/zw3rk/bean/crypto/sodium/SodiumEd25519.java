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

import com.zw3rk.bean.crypto.Ed25519;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * The libsodium-backed {@link Ed25519.Backend} (CRY-1): verification via {@code
 * crypto_sign_verify_detached}, exactly the routine cardano-node's {@code DSIGN Ed25519}
 * (cardano-crypto-class) uses. Installing this as the process verifier makes bean's Ed25519 accept
 * set <em>byte-identical to the network's</em> — including the adversarial edge cases where
 * BouncyCastle (cofactored, no small-order-{@code R} check) and libsodium (cofactorless, rejects
 * small-order {@code R}) disagree. For honestly-produced signatures the two always agree, so this
 * is a no-op for normal traffic.
 *
 * <p>Native access is confined to this module (ADR-0008); {@code crypto} stays BouncyCastle-only
 * and the app injects this backend via {@link Ed25519#setBackend}.
 */
public final class SodiumEd25519 implements Ed25519.Backend {

  private static final MethodHandle VERIFY_DETACHED;

  static {
    Linker linker = Linker.nativeLinker();
    // Resolve libsodium to an absolute path (CRY-1) — see SodiumLibrary: a bare leaf name fails to
    // dlopen in a hardened-runtime forked JVM on macOS even though the nix shell exports the path.
    SymbolLookup sodium = SodiumLibrary.load();
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    var i64 = ValueLayout.JAVA_LONG;
    // int crypto_sign_verify_detached(const unsigned char *sig, const unsigned char *m,
    //                                 unsigned long long mlen, const unsigned char *pk);
    VERIFY_DETACHED =
        linker.downcallHandle(
            sodium
                .find("crypto_sign_verify_detached")
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "libsodium is missing crypto_sign_verify_detached")),
            FunctionDescriptor.of(i32, ptr, ptr, i64, ptr));
  }

  public SodiumEd25519() {}

  /**
   * Per-thread reusable native buffers. Creating a confined {@link Arena} and allocating three
   * segments <em>per verify</em> dominated the call cost (≈1.2× over BouncyCastle — the native
   * speed was lost to allocation), which matters because witness verification is the from-genesis
   * replay's hot path and runs across the fork/join pool. A thread-local scratch reuses one
   * confined arena and fixed {@code sig}/{@code pk} buffers (the message buffer grows on demand)
   * for the life of the thread, so a verify is just three small copies + the downcall — restoring
   * libsodium's throughput.
   *
   * <p>The arena is confined to the owning thread (each pool thread gets its own via the {@link
   * ThreadLocal}), so no synchronization is needed and the buffers are never shared. It is never
   * closed — it lives as long as its thread, a handful of small allocations across the worker pool.
   */
  private static final class Scratch {
    final Arena arena = Arena.ofConfined();
    final MemorySegment sig = arena.allocate(Ed25519.SIGNATURE_SIZE);
    final MemorySegment pk = arena.allocate(Ed25519.PUBLIC_KEY_SIZE);
    MemorySegment msg = arena.allocate(64);
    long msgCapacity = 64;

    MemorySegment message(int length) {
      int need = Math.max(1, length); // a valid pointer even for an empty message (mlen 0)
      if (need > msgCapacity) {
        msg = arena.allocate(need);
        msgCapacity = need;
      }
      return msg;
    }
  }

  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

  /**
   * Verify with libsodium. Inputs are length-checked by {@link Ed25519#verify} before reaching here
   * (pk = 32, sig = 64). Returns {@code true} iff {@code crypto_sign_verify_detached} returns 0;
   * any native error fails closed (not verified). Uses the per-thread {@link Scratch} buffers.
   */
  @Override
  public boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    try {
      Scratch s = SCRATCH.get();
      MemorySegment.copy(signature, 0, s.sig, ValueLayout.JAVA_BYTE, 0, signature.length);
      MemorySegment.copy(publicKey, 0, s.pk, ValueLayout.JAVA_BYTE, 0, publicKey.length);
      MemorySegment msg = s.message(message.length);
      MemorySegment.copy(message, 0, msg, ValueLayout.JAVA_BYTE, 0, message.length);
      int rc = (int) VERIFY_DETACHED.invoke(s.sig, msg, (long) message.length, s.pk);
      return rc == 0;
    } catch (Throwable t) {
      return false; // a native failure means "not verified" — fail closed
    }
  }
}

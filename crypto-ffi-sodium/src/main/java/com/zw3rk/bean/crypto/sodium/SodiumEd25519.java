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
    MethodHandle init =
        linker.downcallHandle(
            sodium
                .find("sodium_init")
                .orElseThrow(() -> new IllegalStateException("libsodium is missing sodium_init")),
            FunctionDescriptor.of(i32));
    try {
      int rc = (int) init.invoke();
      if (rc < 0) {
        throw new IllegalStateException("sodium_init() failed: " + rc);
      }
    } catch (Throwable t) {
      throw new ExceptionInInitializerError(t);
    }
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
   * Per-thread reusable native buffers for the bounded <em>platform</em>-thread pools that dominate
   * the from-genesis replay (the fork/join witness-verify workers). Creating a confined {@link
   * Arena} and allocating three segments <em>per verify</em> dominated the call cost (≈1.2× over
   * BouncyCastle — the native speed was lost to allocation), so each pool thread reuses one arena
   * and fixed {@code sig}/{@code pk} buffers (the message buffer grows on demand) for the life of
   * the thread; a verify is then just three small copies + the downcall.
   *
   * <p>The arena is {@link Arena#ofAuto() automatic} (GC-reclaimed), <b>not</b> confined: a
   * confined arena frees its native memory only on {@code close()}, so a per-thread confined
   * scratch that is never closed leaks its segments on every thread death — a steady native leak
   * under thread churn (LOWLVL-2). An automatic arena is reclaimed once its owning thread — hence
   * its {@link ThreadLocal} {@code Scratch} — becomes unreachable. Confined to the owning thread,
   * so no synchronization is needed and the buffers are never shared.
   *
   * <p>Per-connection <em>virtual</em> threads (the churning relay / passive-observer path) do
   * <b>not</b> use this scratch — see {@link #verify}: they allocate a fresh confined arena per
   * call and free it deterministically, so a flood of short-lived connections cannot accumulate
   * native scratch.
   */
  static final class Scratch {
    final Arena arena = Arena.ofAuto();
    final MemorySegment sig = arena.allocate(Ed25519.SIGNATURE_SIZE);
    final MemorySegment pk = arena.allocate(Ed25519.PUBLIC_KEY_SIZE);
    // The growable message buffer lives in its OWN automatic arena: an automatic arena frees its
    // segments only together, so a buffer grown on the shared arena would pin every one it
    // superseded for the thread's life (C-SCRATCH). Dropping the old reference makes it
    // reclaimable.
    MemorySegment msg = Arena.ofAuto().allocate(64);
    long msgCapacity = 64;

    MemorySegment message(int length) {
      int need = Math.max(1, length); // a valid pointer even for an empty message (mlen 0)
      if (need > msgCapacity) {
        // T150: grow geometrically (matching SodiumBlake2b.Scratch.input) — exact-need growth
        // re-allocates on every new maximum, so a ramp of message sizes costs O(n²) copies.
        long cap = Math.max(need, msgCapacity * 2);
        msg = Arena.ofAuto().allocate(cap);
        msgCapacity = cap;
      }
      return msg;
    }
  }

  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

  /**
   * Verify with libsodium. Inputs are length-checked by {@link Ed25519#verify} before reaching here
   * (pk = 32, sig = 64). Returns {@code true} iff {@code crypto_sign_verify_detached} returns 0;
   * any native error fails closed (not verified).
   *
   * <p>Platform threads (the bounded fork/join replay pool) reuse the per-thread {@link Scratch}
   * buffers — the allocation-light hot path. Per-connection <em>virtual</em> threads instead
   * allocate a fresh confined arena for the call and free it on return via try-with-resources, so
   * churning short-lived connections cannot leak native scratch (LOWLVL-2). Both paths run the
   * identical copies + downcall (see {@link #invokeVerify}), so the result is byte-identical.
   */
  @Override
  public boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null
        || message == null
        || signature == null
        || publicKey.length != Ed25519.PUBLIC_KEY_SIZE
        || signature.length != Ed25519.SIGNATURE_SIZE) {
      return false;
    }
    try {
      if (Thread.currentThread().isVirtual()) {
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment sig = arena.allocate(Ed25519.SIGNATURE_SIZE);
          MemorySegment pk = arena.allocate(Ed25519.PUBLIC_KEY_SIZE);
          MemorySegment msg = arena.allocate(Math.max(1, message.length)); // valid ptr for mlen 0
          return invokeVerify(sig, pk, msg, publicKey, message, signature);
        }
      }
      Scratch s = SCRATCH.get();
      return invokeVerify(s.sig, s.pk, s.message(message.length), publicKey, message, signature);
    } catch (Throwable t) {
      return false; // a native failure means "not verified" — fail closed
    }
  }

  /**
   * Copy the inputs into the supplied native buffers and run the libsodium downcall. Shared by the
   * pooled-scratch (platform-thread) and fresh-arena (virtual-thread) paths so both produce the
   * identical result; {@code sig}/{@code pk}/{@code msg} must hold at least 64/32/{@code
   * message.length} bytes.
   */
  private static boolean invokeVerify(
      MemorySegment sig,
      MemorySegment pk,
      MemorySegment msg,
      byte[] publicKey,
      byte[] message,
      byte[] signature)
      throws Throwable {
    MemorySegment.copy(signature, 0, sig, ValueLayout.JAVA_BYTE, 0, signature.length);
    MemorySegment.copy(publicKey, 0, pk, ValueLayout.JAVA_BYTE, 0, publicKey.length);
    MemorySegment.copy(message, 0, msg, ValueLayout.JAVA_BYTE, 0, message.length);
    int rc = (int) VERIFY_DETACHED.invoke(sig, msg, (long) message.length, pk);
    return rc == 0;
  }
}

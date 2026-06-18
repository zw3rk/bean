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

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;

/**
 * BIP340 Schnorr signature verification via native libsecp256k1 FFM.
 *
 * <p>Calls {@code secp256k1_schnorrsig_verify} from bitcoin-core/secp256k1
 * v0.3.2, provided by the iohk-nix crypto overlay. Uses the same FFM pattern
 * as {@link com.zw3rk.bean.crypto.sodium.SodiumVrf}.
 *
 * <p>Thread-safe: each call creates its own ephemeral Arena and context.
 */
public final class SchnorrBip340Native {

    private SchnorrBip340Native() {}

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LOOKUP;

    // Method handles
    private static final MethodHandle CTX_CREATE;
    private static final MethodHandle CTX_DESTROY;
    private static final MethodHandle SCHNORR_VERIFY;

    static {
        LOOKUP = SymbolLookup.libraryLookup(
            System.getProperty("cardano.bean.libsecp256k1.path",
                "libsecp256k1"), Arena.global());
        try {
            CTX_CREATE = LINKER.downcallHandle(
                LOOKUP.find("secp256k1_context_create").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            CTX_DESTROY = LINKER.downcallHandle(
                LOOKUP.find("secp256k1_context_destroy").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            SCHNORR_VERIFY = LINKER.downcallHandle(
                LOOKUP.find("secp256k1_schnorrsig_verify").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,  // ctx
                    ValueLayout.ADDRESS,  // sig64
                    ValueLayout.ADDRESS,  // msg32
                    ValueLayout.ADDRESS)); // pubkey (x-only, 32 bytes)
        } catch (Throwable e) {
            throw new ExceptionInInitializerError(
                "failed to bind libsecp256k1 Schnorr: " + e.getMessage());
        }
    }

    /**
     * Verify a BIP340 Schnorr signature using native libsecp256k1.
     *
     * @param publicKey 32-byte x-only public key
     * @param message   32-byte message hash
     * @param signature 64-byte signature (r ‖ s)
     * @return true if valid
     */
    public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        if (publicKey == null || message == null || signature == null) return false;
        if (publicKey.length != 32 || message.length != 32 || signature.length != 64) {
            return false;
        }
        try (var arena = Arena.ofConfined()) {
            // Create context (flags=0 for verification-only, no signing)
            var ctx = (MemorySegment) CTX_CREATE.invokeExact(0);
            if (ctx.equals(MemorySegment.NULL)) return false;
            try {
                var sigSeg = arena.allocate(64);
                sigSeg.copyFrom(MemorySegment.ofArray(signature));
                var msgSeg = arena.allocate(32);
                msgSeg.copyFrom(MemorySegment.ofArray(message));
                var pkSeg = arena.allocate(32);
                pkSeg.copyFrom(MemorySegment.ofArray(publicKey));
                int result = (int) SCHNORR_VERIFY.invokeExact(ctx, sigSeg, msgSeg, pkSeg);
                return result == 1;
            } finally {
                CTX_DESTROY.invokeExact(ctx);
            }
        } catch (Throwable e) {
            return false;
        }
    }
}

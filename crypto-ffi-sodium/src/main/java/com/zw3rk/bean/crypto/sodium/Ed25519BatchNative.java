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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.List;

/**
 * Ed25519 <b>batch</b> verification via ed25519-dalek's {@code verify_batch} (a fused Pippenger
 * multi-scalar multiplication; libsodium has no equivalent), bound over FFM from the in-repo {@code
 * libed25519batch} cdylib ({@code crypto-ffi-sodium/native/ed25519-batch}).
 *
 * <p><b>Settled history only.</b> {@code verify_batch} (ed25519-dalek 2.2.0, {@code
 * batch.rs:229-240}) checks the cofactorless batch equation under random 128-bit weights, with no
 * small-order or canonical-encoding checks on keys or {@code R}. It is <b>not</b> libsodium's
 * accept set on adversarial input (C-BATCHACC): a small-order key with {@code R} = identity and
 * {@code S} = 0 is accepted deterministically (libsodium rejects the small-order key), and a
 * residual that is pure torsion is accepted with probability 1/ord. The two sets agree only on
 * input that libsodium already accepted, such as settled chain history (≥ k deep, the ImmutableDB,
 * where every signature passed the network's strict check). This binding therefore backs only the
 * from-genesis <b>replay</b> of settled history; the live node's volatile window (&lt; k from tip)
 * stays on the libsodium per-verify path ({@link SodiumEd25519}) and never uses this. See
 * lode/research/performance/ed25519-batch.md and rule 10 (we use dalek's primitive, never our own).
 *
 * <p>Rule 10 / ADR-0008: this is a native-downcall leaf, confined to {@code crypto-ffi-sodium}; it
 * marshals only raw byte buffers and knows nothing of ledger types. The library is resolved via
 * {@code -Dcardano.bean.libed25519batch.path} (else {@code System.mapLibraryName("ed25519batch")}
 * on the native library path), mirroring {@link Bls12381}.
 */
public final class Ed25519BatchNative {

  private Ed25519BatchNative() {}

  private static final int PK_LEN = 32;
  private static final int SIG_LEN = 64;

  private static final Linker LINKER = Linker.nativeLinker();
  private static final MethodHandle VERIFY;

  static {
    String lib =
        System.getProperty(
            "cardano.bean.libed25519batch.path", System.mapLibraryName("ed25519batch"));
    SymbolLookup lookup = SymbolLookup.libraryLookup(lib, Arena.global());
    // i32 ed25519_batch_verify(usize n, *u8 pks, *u8 msgs, *u8 sigs, usize msg_len)
    VERIFY =
        LINKER.downcallHandle(
            lookup
                .find("ed25519_batch_verify")
                .orElseThrow(
                    () ->
                        new IllegalStateException("libed25519batch missing ed25519_batch_verify")),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG));
  }

  /**
   * Batch-verify a list of (public key, message, signature) triples. Each public key is 32 bytes,
   * each signature 64 bytes, and every message must be the same length {@code msgLen} (for cardano
   * UTXOW the message is always the 32-byte transaction id — pass {@code msgLen = 32}).
   *
   * @return {@code true} iff every signature verifies under its key over its message. Vacuously
   *     {@code true} for an empty batch. An all-valid batch always returns {@code true}. A batch
   *     with a signature that fails dalek's equation returns {@code false} except with negligible
   *     probability, but {@code true} is not libsodium's answer on adversarial input (see the class
   *     doc: small-order and torsion inputs). Any {@code false} is re-checked per signature on the
   *     safe path; a {@code true} is not.
   * @throws IllegalArgumentException if the lists differ in size or any element has the wrong
   *     length
   */
  public static boolean verifyBatch(
      List<byte[]> pubkeys, List<byte[]> messages, List<byte[]> signatures, int msgLen) {
    int n = pubkeys.size();
    if (messages.size() != n || signatures.size() != n) {
      throw new IllegalArgumentException("pubkeys/messages/signatures size mismatch");
    }
    if (n == 0) {
      return true;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment pks = arena.allocate((long) PK_LEN * n);
      MemorySegment msgs = arena.allocate((long) msgLen * n);
      MemorySegment sigs = arena.allocate((long) SIG_LEN * n);
      for (int i = 0; i < n; i++) {
        byte[] pk = pubkeys.get(i);
        byte[] m = messages.get(i);
        byte[] s = signatures.get(i);
        if (pk.length != PK_LEN || s.length != SIG_LEN || m.length != msgLen) {
          throw new IllegalArgumentException(
              "bad element length at "
                  + i
                  + ": pk="
                  + pk.length
                  + " sig="
                  + s.length
                  + " msg="
                  + m.length);
        }
        MemorySegment.copy(pk, 0, pks, ValueLayout.JAVA_BYTE, (long) i * PK_LEN, PK_LEN);
        MemorySegment.copy(m, 0, msgs, ValueLayout.JAVA_BYTE, (long) i * msgLen, msgLen);
        MemorySegment.copy(s, 0, sigs, ValueLayout.JAVA_BYTE, (long) i * SIG_LEN, SIG_LEN);
      }
      int r = (int) VERIFY.invoke((long) n, pks, msgs, sigs, (long) msgLen);
      return r == 1;
    } catch (RuntimeException e) {
      throw e;
    } catch (Error e) {
      // AR4-10: never wrap a fatal Error (OutOfMemoryError from the (long)PK_LEN*n arena,
      // StackOverflowError, …) into an IllegalStateException — a generic catch(RuntimeException)
      // upstream would then log-and-continue where fail-fast is required. Let Errors propagate.
      throw e;
    } catch (Throwable t) {
      throw new IllegalStateException("ed25519_batch_verify downcall failed", t);
    }
  }
}

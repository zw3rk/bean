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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The ed25519-dalek batch verifier must agree with the per-signature verifier on <b>valid</b>
 * signatures (which is all the settled history it backs ever contains) and reject any batch with an
 * invalid one. We sign with BouncyCastle (the producer-side reference) and cross-check that (a)
 * each signature verifies individually via {@link Ed25519#verify} and (b) {@link
 * Ed25519BatchNative#verifyBatch} accepts the whole batch — proving dalek's cofactored batch and
 * the strict per-verify agree on honestly-produced signatures (the torsion-free case; see
 * lode/research/performance/ed25519-batch.md).
 *
 * <p>Gated on the {@code libed25519batch} cdylib being built ({@code make ed25519-batch-lib}); when
 * it is not present the suite is skipped rather than failing the JVM-only build.
 */
final class Ed25519BatchNativeTest {

  private static final int MSG_LEN = 32; // cardano UTXOW message = the 32-byte txid

  @BeforeAll
  static void requireNativeLib() {
    String p = System.getProperty("cardano.bean.libed25519batch.path");
    assumeTrue(
        p != null && Files.isRegularFile(Path.of(p)),
        "libed25519batch not built (run: make ed25519-batch-lib) — skipping batch verify tests");
  }

  /** Deterministically build {@code n} valid (pubkey, 32-byte message, signature) triples. */
  private static void makeBatch(
      int n, long seed, List<byte[]> pks, List<byte[]> msgs, List<byte[]> sigs) {
    Random rnd = new Random(seed);
    for (int i = 0; i < n; i++) {
      byte[] secret = new byte[32];
      rnd.nextBytes(secret);
      byte[] msg = new byte[MSG_LEN];
      rnd.nextBytes(msg);
      byte[] pk = Ed25519.derivePublicKey(secret);
      byte[] sig = Ed25519.sign(secret, msg);
      // Sanity: each must verify on its own through the per-signature path (the strict oracle).
      assertTrue(Ed25519.verify(pk, msg, sig), "BC per-verify must accept the freshly signed msg");
      pks.add(pk);
      msgs.add(msg);
      sigs.add(sig);
    }
  }

  @Test
  void acceptsAWholeBatchOfValidSignatures() {
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> msgs = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    makeBatch(200, 1, pks, msgs, sigs);
    assertTrue(Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN));
  }

  @Test
  void rejectsABatchWithOneCorruptedSignature() {
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> msgs = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    makeBatch(64, 2, pks, msgs, sigs);
    // Flip a bit in the middle signature — the batch must now fail.
    sigs.get(32)[10] ^= 0x01;
    assertFalse(
        Ed25519.verify(pks.get(32), msgs.get(32), sigs.get(32)), "corruption breaks per-verify");
    assertFalse(
        Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN), "and the batch rejects it");
  }

  @Test
  void rejectsABatchWithAWrongMessage() {
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> msgs = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    makeBatch(50, 3, pks, msgs, sigs);
    msgs.get(7)[0] ^= 0x80; // a signature over a different message must not verify
    assertFalse(Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN));
  }

  @Test
  void emptyBatchIsVacuouslyValid() {
    assertTrue(Ed25519BatchNative.verifyBatch(List.of(), List.of(), List.of(), MSG_LEN));
  }

  @Test
  void mismatchedListSizesThrow() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Ed25519BatchNative.verifyBatch(List.of(new byte[32]), List.of(), List.of(), MSG_LEN));
  }
}

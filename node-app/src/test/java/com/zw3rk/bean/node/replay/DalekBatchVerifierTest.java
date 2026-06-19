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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Witnessing;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@link DalekBatchVerifier} must return <b>exactly</b> the per-signature (libsodium-authoritative)
 * answer: the dalek batch is only an accelerator. In particular a batch that dalek <em>rejects</em>
 * must be re-checked per signature — so a chunk with one bad signature rejects, but the verifier
 * never reports a <em>valid</em> chunk as invalid. We assert equivalence with {@link
 * Witnessing#allVkeyWitnessesValid} over valid and corruption-injected batches (the corrupted ones
 * drive the batch-failure → per-verify fallback path). Gated on the {@code libed25519batch} cdylib.
 */
final class DalekBatchVerifierTest {

  private static final int MSG_LEN = 32;
  private static Optional<MultiEraReplay.BatchVerifier> dalek;

  @BeforeAll
  static void requireNativeLib() {
    String p = System.getProperty("cardano.bean.libed25519batch.path");
    assumeTrue(
        p != null && Files.isRegularFile(Path.of(p)),
        "libed25519batch not built (run: make ed25519-batch-lib) — skipping dalek verifier tests");
    dalek = DalekBatchVerifier.create();
    assumeTrue(dalek.isPresent(), "dalek batch verifier could not load");
  }

  /** A batch of {@code n} valid signatures plus the same data as a flat verification list. */
  private static List<Witnessing.VkeyVerification> validVerifications(int n, long seed) {
    Random rnd = new Random(seed);
    List<Witnessing.VkeyVerification> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] secret = new byte[32];
      rnd.nextBytes(secret);
      byte[] msg = new byte[MSG_LEN];
      rnd.nextBytes(msg);
      out.add(
          new Witnessing.VkeyVerification(
              Ed25519.derivePublicKey(secret), msg, Ed25519.sign(secret, msg)));
    }
    return out;
  }

  private static boolean perVerify(List<Witnessing.VkeyVerification> v) {
    return v.stream().allMatch(w -> Ed25519.verify(w.vkey(), w.message(), w.signature()));
  }

  @Test
  void acceptsValidBatchesSpanningMultipleChunks() {
    // > CHUNK (512) so the parallel multi-chunk path is exercised.
    List<Witnessing.VkeyVerification> v = validVerifications(1500, 1);
    assertTrue(dalek.get().allValid(v));
    assertEquals(perVerify(v), dalek.get().allValid(v));
  }

  @Test
  void rejectsAndMatchesPerVerifyWhenOneSignatureIsCorrupt() {
    List<Witnessing.VkeyVerification> v = new ArrayList<>(validVerifications(700, 2));
    // Corrupt one signature in a later chunk: dalek's batch for that chunk fails, the fallback
    // re-verifies per signature, and the result must be the per-verify answer (false).
    Witnessing.VkeyVerification bad = v.get(600);
    byte[] sig = bad.signature().clone();
    sig[5] ^= 0x01;
    v.set(600, new Witnessing.VkeyVerification(bad.vkey(), bad.message(), sig));
    assertFalse(perVerify(v));
    assertEquals(
        perVerify(v), dalek.get().allValid(v), "verifier must match the authoritative per-verify");
  }

  @Test
  void emptyIsValid() {
    assertTrue(dalek.get().allValid(List.of()));
  }
}

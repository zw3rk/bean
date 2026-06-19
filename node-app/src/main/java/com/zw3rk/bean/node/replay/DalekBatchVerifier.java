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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.sodium.Ed25519BatchNative;
import com.zw3rk.bean.ledger.conway.Witnessing;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * A {@link MultiEraReplay.BatchVerifier} backed by ed25519-dalek's {@code verify_batch} ({@link
 * Ed25519BatchNative}) — the from-genesis replay's <b>settled-history</b> witness fast path. It
 * partitions the flattened verifications into fixed-size chunks and verifies them across cores;
 * each chunk is one fused multi-scalar multiplication, which is where dalek beats per-signature
 * verify (~5× measured; lode/research/performance/ed25519-batch.md).
 *
 * <p><b>Settled history only</b> — the cofactored batch equation matches the strict per-verify only
 * on torsion-free input, which settled history (the ImmutableDB) is by definition. The composition
 * root injects this only into a replay over settled chunks; the live node keeps the per-verify
 * path.
 *
 * <p><b>Fail-safe semantics.</b> A chunk with any malformed element (wrong key/sig length — never
 * present in real settled history) cannot go through the fixed-stride native call, so it falls back
 * to the per-signature {@link Ed25519#verify} for that chunk, giving exactly the per-verify answer.
 */
public final class DalekBatchVerifier {

  private static final int MSG_LEN = 32; // cardano UTXOW message = the 32-byte txid
  private static final int PK_LEN = 32;
  private static final int SIG_LEN = 64;

  // Big enough to amortise dalek's fused MSM setup, small enough to spread evenly across cores.
  private static final int CHUNK = 512;

  private DalekBatchVerifier() {}

  /**
   * Build the dalek-backed verifier, or {@link Optional#empty()} if the native {@code
   * libed25519batch} cannot be loaded (the caller then keeps the safe per-verify path).
   */
  public static Optional<MultiEraReplay.BatchVerifier> create() {
    try {
      // Touch the binding (triggers the native library load) so we fail fast, here, not mid-replay.
      Ed25519BatchNative.verifyBatch(List.of(), List.of(), List.of(), MSG_LEN);
      return Optional.of(DalekBatchVerifier::verifyAll);
    } catch (Throwable t) {
      return Optional.empty();
    }
  }

  private static boolean verifyAll(List<Witnessing.VkeyVerification> v) {
    int n = v.size();
    if (n == 0) {
      return true;
    }
    int chunks = (n + CHUNK - 1) / CHUNK;
    return IntStream.range(0, chunks)
        .parallel()
        .allMatch(
            c -> {
              int from = c * CHUNK;
              int to = Math.min(from + CHUNK, n);
              return verifyChunk(v, from, to);
            });
  }

  private static boolean verifyChunk(List<Witnessing.VkeyVerification> v, int from, int to) {
    int len = to - from;
    List<byte[]> pks = new ArrayList<>(len);
    List<byte[]> msgs = new ArrayList<>(len);
    List<byte[]> sigs = new ArrayList<>(len);
    boolean wellFormed = true;
    for (int i = from; i < to; i++) {
      Witnessing.VkeyVerification w = v.get(i);
      if (w.vkey().length != PK_LEN
          || w.signature().length != SIG_LEN
          || w.message().length != MSG_LEN) {
        wellFormed = false;
        break;
      }
      pks.add(w.vkey());
      msgs.add(w.message());
      sigs.add(w.signature());
    }
    if (!wellFormed) {
      // Malformed element: take the per-signature answer for the whole chunk (fail-safe; never hit
      // on real settled history, where every witness is a 32-byte key + 64-byte sig over a txid).
      for (int i = from; i < to; i++) {
        Witnessing.VkeyVerification w = v.get(i);
        if (!Ed25519.verify(w.vkey(), w.message(), w.signature())) {
          return false;
        }
      }
      return true;
    }
    return Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN);
  }
}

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
 * Ed25519BatchNative}) for the replay and bulk-sync witness pass. It partitions the flattened
 * verifications into fixed-size chunks and verifies them across cores.
 *
 * <p><b>libsodium decides every accept (C-BATCHACC).</b> dalek's {@code verify_batch} runs no
 * small-order or canonical-encoding checks, so it accepts signatures libsodium (and so
 * cardano-node) rejects: a small-order key with {@code R} = identity and {@code S} = 0 passes it
 * deterministically. A chunk the batch accepts is therefore re-checked signature by signature with
 * the libsodium-backed {@link Ed25519#verify}, and only that verdict counts. This makes the result
 * exactly libsodium's on any input, including the blocks {@code FromGenesisSyncMain} (peer
 * BlockFetch up to the tip) and {@code TurboChunkSyncMain} ({@code --mirror}) feed it before this
 * node has validated them. The price is the batch speed-up: a valid chunk costs a batch call plus a
 * full per-signature pass.
 *
 * <p><b>A batch reject fails fast.</b> For a signature libsodium accepts, its term in dalek's
 * weighted sum is exactly the identity, so a batch reject proves the chunk holds a signature
 * libsodium rejects, and the chunk is rejected without a per-signature pass. A chunk with a
 * malformed element goes straight to the per-signature pass.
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
      return perVerifyChunk(v, from, to); // libsodium decides a malformed element
    }
    // Fail fast: a batch reject is conclusive. For a signature libsodium accepts, R is the
    // canonical encoding of [S]B - [k]A, so its term in dalek's weighted sum is exactly the
    // identity; a non-identity sum therefore proves at least one libsodium reject.
    if (!Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN)) {
      return false;
    }
    // C-BATCHACC: a batch ACCEPT is not conclusive. dalek runs no small-order or
    // canonical-encoding checks, so it accepts signatures libsodium rejects. Re-check every one.
    return perVerifyChunk(v, from, to);
  }

  /** The authoritative per-signature path (libsodium-backed {@link Ed25519#verify}) for a chunk. */
  private static boolean perVerifyChunk(List<Witnessing.VkeyVerification> v, int from, int to) {
    for (int i = from; i < to; i++) {
      Witnessing.VkeyVerification w = v.get(i);
      if (!Ed25519.verify(w.vkey(), w.message(), w.signature())) {
        return false;
      }
    }
    return true;
  }
}

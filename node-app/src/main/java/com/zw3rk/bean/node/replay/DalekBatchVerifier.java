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
 * <p><b>Settled history only</b> — dalek's batch matches the strict per-verify only on input that
 * libsodium already accepted, which settled history (the ImmutableDB) is by definition. The
 * composition root injects this only into replay and bulk-sync paths; the live node keeps the
 * per-verify path. This scope is also what makes the batch→per-verify fallback below safe: the
 * input is the finite, non-adversarial ImmutableDB (a poisoned "999 valid + 1 non-canonical" block
 * can't have settled — cardano-node/libsodium rejects non-canonical S before settlement), so the
 * fallback's worst case is merely libsodium speed, not the DoS "poisoned batch" explosion that a
 * naive fallback on <em>live</em> input would invite. Extending batch to the volatile path would
 * instead need a binary-search split or a ZIP-215 engine — see
 * lode/research/performance/ed25519-batch.md §2.1.
 *
 * <p><b>A batch accept is NOT re-checked (C-BATCHACC).</b> A chunk that dalek's batch
 * <em>rejects</em> — or one with a malformed element — is re-checked per signature with the
 * libsodium-backed {@link Ed25519#verify}, cardano-node's exact accept set, so a batch reject never
 * flips a valid chunk. A chunk dalek <em>accepts</em> is taken as is, and dalek accepts signatures
 * libsodium rejects: {@code verify_batch} does no small-order or canonical-encoding checks, so a
 * small-order key with {@code R} = identity and {@code S} = 0 passes this verifier
 * deterministically while {@link Ed25519#verify} rejects it (observed 2026-09-26 against the
 * in-repo {@code libed25519batch}, ed25519-dalek 2.2.0). The result is libsodium's only when every
 * input signature was already accepted by libsodium — settled history. Nothing in this class
 * enforces that scope: {@code FromGenesisSyncMain} (peer BlockFetch up to the tip) and {@code
 * TurboChunkSyncMain} ({@code --mirror}) feed it blocks this node has not yet validated.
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
    // Fast path: a well-formed chunk that dalek's batch accepts is done, WITHOUT a libsodium
    // re-check. That is libsodium's answer only if every signature here was already accepted by
    // libsodium (settled history); on other input dalek accepts signatures libsodium rejects
    // (C-BATCHACC, see the class doc).
    if (wellFormed && Ed25519BatchNative.verifyBatch(pks, msgs, sigs, MSG_LEN)) {
      return true;
    }
    // Otherwise — a malformed element, OR dalek rejected the batch — defer to the per-signature
    // path, which is the libsodium (cofactorless, cardano-node-correct) accept set and therefore
    // AUTHORITATIVE for the reject direction: a batch reject never flips a valid chunk. (The
    // accept direction is not re-checked; see the fast path above.) The re-check absorbs (a) a
    // genuinely invalid signature, (b) dalek's negligible random-scalar false-reject, and (c) any
    // signature dalek rejects but libsodium accepts. Only a real libsodium rejection is a witness
    // violation.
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

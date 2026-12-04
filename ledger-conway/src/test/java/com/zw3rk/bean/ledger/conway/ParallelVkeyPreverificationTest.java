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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The block-level parallel VKey witness pre-verification ({@link
 * Witnessing#allVkeyWitnessesValid}): batches at or above {@link
 * Witnessing#PARALLEL_WITNESS_THRESHOLD} total witnesses verify across the dedicated bounded pool,
 * smaller batches run serially with no pool dispatch — and both spellings accept exactly the valid
 * batches and reject exactly the invalid ones, so the downstream per-tx loop (which skips its
 * serial re-verify only after a {@code true} batch, and otherwise reports the exact first error)
 * is behaviour-identical either way.
 */
final class ParallelVkeyPreverificationTest {

  private static final byte[] SEED = filled(32, 0x42);

  @AfterEach
  void clearVerifyObserver() {
    Witnessing.setVerifyObserverForTest(null);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] txIdOf(int i) {
    return Blake2b.hash256(new byte[] {(byte) (i >>> 24), (byte) (i >>> 16), (byte) (i >>> 8),
        (byte) i});
  }

  private static Witnessing.TxWitnesses signedTx(int i, int witnesses) {
    byte[] txId = txIdOf(i);
    List<WitnessSet.VkeyWitness> vkeys = new ArrayList<>(witnesses);
    for (int w = 0; w < witnesses; w++) {
      byte[] seed = filled(32, 0x42 + ((i + w) & 0x0F));
      vkeys.add(new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(seed),
          Ed25519.sign(seed, txId)));
    }
    Transaction tx = new Transaction(txId, List.of(), List.of(), 0);
    return new Witnessing.TxWitnesses(tx, new WitnessSet(vkeys));
  }

  private static List<Witnessing.TxWitnesses> validBatch(int txs, int witnessesPerTx) {
    List<Witnessing.TxWitnesses> batch = new ArrayList<>(txs);
    for (int i = 0; i < txs; i++) {
      batch.add(signedTx(i, witnessesPerTx));
    }
    return batch;
  }

  /** AND of the per-tx rule — the sequential oracle the batch must agree with. */
  private static boolean sequentialVerdict(List<Witnessing.TxWitnesses> batch) {
    for (Witnessing.TxWitnesses tw : batch) {
      if (!Witnessing.vkeyWitnessesValid(tw.tx().txId(), tw.witnessSet())) {
        return false;
      }
    }
    return true;
  }

  @Test
  void emptyBatchIsVacuouslyValid() {
    assertTrue(Witnessing.allVkeyWitnessesValid(List.of()));
    assertTrue(
        Witnessing.allVkeyWitnessesValid(validBatch(3, 0)),
        "transactions without witnesses verify vacuously");
  }

  @Test
  void smallValidBatchAcceptsIdenticallyToSequential() {
    // 6 witnesses: below the parallel threshold, so this exercises the serial fast path.
    List<Witnessing.TxWitnesses> batch = validBatch(3, 2);
    assertTrue(sequentialVerdict(batch));
    assertTrue(Witnessing.allVkeyWitnessesValid(batch));
  }

  @Test
  void thresholdBoundaryAcceptsOnBothSides() {
    // Exactly at the threshold (parallel) and one below it (serial) must agree.
    assertTrue(Witnessing.allVkeyWitnessesValid(
        validBatch(Witnessing.PARALLEL_WITNESS_THRESHOLD, 1)));
    assertTrue(Witnessing.allVkeyWitnessesValid(
        validBatch(Witnessing.PARALLEL_WITNESS_THRESHOLD - 1, 1)));
  }

  @Test
  void fullBlockScaleValidBatchAccepts() {
    // 250 transactions, one witness each: the trace-bench full-block shape.
    List<Witnessing.TxWitnesses> batch = validBatch(250, 1);
    assertTrue(sequentialVerdict(batch));
    assertTrue(Witnessing.allVkeyWitnessesValid(batch));
  }

  @Test
  void multiWitnessFullBlockScaleBatchAccepts() {
    List<Witnessing.TxWitnesses> batch = validBatch(64, 4);
    assertTrue(sequentialVerdict(batch));
    assertTrue(Witnessing.allVkeyWitnessesValid(batch));
  }

  @Test
  void invalidWitnessRejectedBelowAndAboveThreshold() {
    for (int txs : new int[] {3, 16}) {
      List<Witnessing.TxWitnesses> batch = validBatch(txs, 2);
      // Corrupt one signature in the middle of the batch.
      Witnessing.TxWitnesses victim = batch.get(1);
      byte[] badSig = victim.witnessSet().vkeyWitnesses().get(0).signature().clone();
      badSig[0] ^= 0x01;
      List<WitnessSet.VkeyWitness> corrupted = new ArrayList<>(
          victim.witnessSet().vkeyWitnesses());
      corrupted.set(0, new WitnessSet.VkeyWitness(
          victim.witnessSet().vkeyWitnesses().get(0).vkey(), badSig));
      batch.set(1, new Witnessing.TxWitnesses(victim.tx(), new WitnessSet(corrupted)));

      assertFalse(sequentialVerdict(batch));
      assertFalse(Witnessing.allVkeyWitnessesValid(batch),
          "batch of " + txs + " txs must reject the corrupted witness");
    }
  }

  @Test
  void firstErrorAttributionIsPreserved() {
    // The batch only returns a boolean; the deterministic first error still comes from the
    // per-tx loop. Pin that the per-tx loop names exactly the corrupted transaction (and only
    // it), so a false batch degrades to the identical serial error, never a different one.
    List<Witnessing.TxWitnesses> batch = validBatch(16, 2);
    int badTx = 11;
    Witnessing.TxWitnesses victim = batch.get(badTx);
    byte[] badSig = victim.witnessSet().vkeyWitnesses().get(1).signature().clone();
    badSig[63] ^= 0xFF;
    List<WitnessSet.VkeyWitness> corrupted = new ArrayList<>(victim.witnessSet().vkeyWitnesses());
    byte[] badVkey = victim.witnessSet().vkeyWitnesses().get(1).vkey();
    corrupted.set(1, new WitnessSet.VkeyWitness(badVkey, badSig));
    batch.set(badTx, new Witnessing.TxWitnesses(victim.tx(), new WitnessSet(corrupted)));

    assertFalse(Witnessing.allVkeyWitnessesValid(batch));
    for (int i = 0; i < batch.size(); i++) {
      Witnessing.TxWitnesses tw = batch.get(i);
      if (i == badTx) {
        assertFalse(Witnessing.vkeyWitnessesValid(tw.tx().txId(), tw.witnessSet()));
        List<byte[]> bad = Witnessing.invalidVkeys(tw.tx().txId(), tw.witnessSet());
        assertEquals(1, bad.size(), "exactly one witness is invalid");
        assertArrayEquals(badVkey, bad.get(0),
            "the corrupted transaction must name exactly its bad vkey");
      } else {
        assertTrue(Witnessing.vkeyWitnessesValid(tw.tx().txId(), tw.witnessSet()),
            "transaction " + i + " is valid and must stay valid");
      }
    }
  }

  @Test
  void batchNeverDuplicatesTheSerialVerify() {
    // The batch verifies through Ed25519 directly (both the serial fast path and the pool
    // path), never through the per-tx verifyEd25519 that the downstream loop uses — so a
    // pre-verified block pays each signature exactly once. The seam counts per-tx verifies.
    AtomicInteger serialVerifies = new AtomicInteger();
    Witnessing.setVerifyObserverForTest(serialVerifies::incrementAndGet);
    try {
      List<Witnessing.TxWitnesses> small = validBatch(3, 2);
      assertTrue(Witnessing.allVkeyWitnessesValid(small));
      assertEquals(0, serialVerifies.get(), "serial-path batch must not use the per-tx verify");

      List<Witnessing.TxWitnesses> large = validBatch(16, 2);
      assertTrue(Witnessing.allVkeyWitnessesValid(large));
      assertEquals(0, serialVerifies.get(), "pool-path batch must not use the per-tx verify");

      assertTrue(Witnessing.vkeyWitnessesValid(
          small.get(0).tx().txId(), small.get(0).witnessSet()));
      assertEquals(2, serialVerifies.get(), "one per-tx verify per witness");
    } finally {
      Witnessing.setVerifyObserverForTest(null);
    }
  }

  @Test
  void concurrentBatchesShareTheBoundedPool() throws Exception {
    // The pool is process-wide and bounded: concurrent full-block batches must all complete
    // with the right verdict and never deadlock or cross-contaminate.
    List<Witnessing.TxWitnesses> batch = validBatch(64, 4);
    int threads = 8;
    List<Thread> workers = new ArrayList<>(threads);
    List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
    for (int t = 0; t < threads; t++) {
      Thread worker = new Thread(() -> {
        try {
          for (int i = 0; i < 5; i++) {
            if (!Witnessing.allVkeyWitnessesValid(batch)) {
              throw new AssertionError("valid batch rejected under concurrency");
            }
          }
        } catch (Throwable e) {
          failures.add(e);
        }
      });
      workers.add(worker);
      worker.start();
    }
    for (Thread worker : workers) {
      worker.join(60_000);
    }
    assertTrue(failures.isEmpty(), "concurrent batches failed: " + failures);
  }
}

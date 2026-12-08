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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.WitnessVerificationCache;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream B — parallel EB validation and mempool witness cache hits.
 *
 * <p>Pins that {@link LeiosEbValidatingGate#validateForVote} with the parallel witness
 * pre-verify produces <b>100% identical verdicts</b> to the sequential path (same decision, same
 * reason, same detail) on valid, invalid-signature, double-spend and chained parent→child EBs;
 * that the shared {@link WitnessVerificationCache} turns a second validation of the same EB into
 * cache hits ({@code cacheHits > 0}) while a tampered witness on the same tx id still fails;
 * that the {@code -Dcardano.bean.leios.validate.parallel=false} kill-switch falls back cleanly;
 * and prints a sequential-vs-parallel timing comparison on a 500-tx synthetic EB.
 *
 * <p>The wire builders mirror {@link LeiosEbValidatingGateTest} (single-key enterprise spends),
 * so the validation semantics are exactly the ledger layer's.
 */
final class LeiosEbParallelValidateTest {

  private static final byte[] SEED_A = filled(32, 0x42);
  private static final byte[] SEED_B = filled(32, 0x43);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long EB_SLOT = 81_117;

  private String savedParallel;
  private String savedThreshold;
  private WitnessVerificationCache savedCache;

  @BeforeEach
  void isolate() {
    savedParallel = System.getProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY);
    savedThreshold = System.getProperty(LeiosEbValidatingGate.PARALLEL_THRESHOLD_PROPERTY);
    savedCache = WitnessVerificationCache.installed();
    WitnessVerificationCache.install(new WitnessVerificationCache());
  }

  @AfterEach
  void restore() {
    restoreProp(LeiosEbValidatingGate.PARALLEL_PROPERTY, savedParallel);
    restoreProp(LeiosEbValidatingGate.PARALLEL_THRESHOLD_PROPERTY, savedThreshold);
    WitnessVerificationCache.install(savedCache);
  }

  private static void restoreProp(String key, String saved) {
    if (saved == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, saved);
    }
  }

  /** Force the parallel fan-out even on tiny test EBs. */
  private static void forceParallel() {
    System.setProperty(LeiosEbValidatingGate.PARALLEL_THRESHOLD_PROPERTY, "1");
    System.clearProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY);
  }

  /** Force the sequential fallback (the kill-switch). */
  private static void forceSequential() {
    System.setProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY, "false");
  }

  // ---- parallel vs sequential: identical verdicts ---------------------------

  @Test
  void parallelMatchesSequentialOnValidEb(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    List<byte[]> inputs = inputIds(4, 0xA0);
    List<byte[]> closure = new ArrayList<>();
    for (byte[] in : inputs) {
      closure.add(spend(SEED_A, vkey, in, 0, addr, 1_000_000, 170_000));
    }
    EbFoldingBlockSink.Verdict parallel;
    EbFoldingBlockSink.Verdict sequential;
    try (LsmUtxoStore store = settledWithMany(dir, inputs, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      forceParallel();
      parallel = gate.validateForVote(EB_SLOT, filled(32, 0x01), closure);
      gate.consumeVoteCacheHits();
      forceSequential();
      sequential = gate.validateForVote(EB_SLOT, filled(32, 0x01), closure);
    }
    assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, parallel.decision());
    assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, sequential.decision());
    assertSameVerdict(sequential, parallel);
  }

  @Test
  void parallelMatchesSequentialOnInvalidSignatureEb(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    List<byte[]> inputs = inputIds(3, 0xA1);
    List<byte[]> closure = new ArrayList<>();
    closure.add(spend(SEED_A, vkey, inputs.get(0), 0, addr, 1_000_000, 170_000));
    // Same body shape, but signed by another key: the witness does not verify over the tx id.
    closure.add(spendTampered(inputs.get(1), addr));
    closure.add(spend(SEED_A, vkey, inputs.get(2), 0, addr, 1_000_000, 170_000));
    EbFoldingBlockSink.Verdict parallel;
    EbFoldingBlockSink.Verdict sequential;
    try (LsmUtxoStore store = settledWithMany(dir, inputs, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      forceParallel();
      parallel = gate.validateForVote(EB_SLOT, filled(32, 0x02), closure);
      forceSequential();
      sequential = gate.validateForVote(EB_SLOT, filled(32, 0x02), closure);
    }
    assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, parallel.decision());
    assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, sequential.decision());
    assertSameVerdict(sequential, parallel);
    assertTrue(
        parallel.reason().contains("invalid vkey witness"),
        "the tampered entry fails witnessing: " + parallel.reason());
  }

  @Test
  void parallelMatchesSequentialOnDoubleSpendEb(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] shared = filled(32, 0xD0);
    List<byte[]> closure =
        List.of(
            spend(SEED_A, vkey, shared, 0, addr, 1_000_000, 170_000),
            spend(SEED_A, vkey, shared, 0, addr, 900_000, 100_000));
    EbFoldingBlockSink.Verdict parallel;
    EbFoldingBlockSink.Verdict sequential;
    try (LsmUtxoStore store = settledWithMany(dir, List.of(shared), addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      forceParallel();
      parallel = gate.validateForVote(EB_SLOT, filled(32, 0x03), closure);
      forceSequential();
      sequential = gate.validateForVote(EB_SLOT, filled(32, 0x03), closure);
    }
    assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, parallel.decision());
    assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, sequential.decision());
    assertSameVerdict(sequential, parallel);
    assertTrue(
        parallel.detail().contains("entry=1/2"),
        "the refusal names the second entry in order: " + parallel.detail());
  }

  @Test
  void parallelMatchesSequentialOnChainedEb(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xC0);
    byte[] parentBody = conwayShapedBody(seedInput, 0, addr, 1_000_000, 170_000);
    byte[] parent =
        standaloneTx(parentBody, vkeyWitnessSet(vkey, Blake2b.hash256(parentBody), SEED_A));
    // The child spends the parent's freshly-created output: order-dependent UTxO sequencing.
    byte[] parentId = Blake2b.hash256(parentBody);
    byte[] childBody = conwayShapedBody(parentId, 0, addr, 900_000, 100_000);
    byte[] child =
        standaloneTx(childBody, vkeyWitnessSet(vkey, Blake2b.hash256(childBody), SEED_A));
    List<byte[]> closure = List.of(parent, child);
    EbFoldingBlockSink.Verdict parallel;
    EbFoldingBlockSink.Verdict sequential;
    try (LsmUtxoStore store = settledWithMany(dir, List.of(seedInput), addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      forceParallel();
      parallel = gate.validateForVote(EB_SLOT, filled(32, 0x04), closure);
      forceSequential();
      sequential = gate.validateForVote(EB_SLOT, filled(32, 0x04), closure);
    }
    assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, parallel.decision());
    assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, sequential.decision());
    assertSameVerdict(sequential, parallel);
  }

  private static void assertSameVerdict(
      EbFoldingBlockSink.Verdict expected, EbFoldingBlockSink.Verdict actual) {
    assertEquals(expected.decision(), actual.decision(), "same decision");
    assertEquals(expected.reason(), actual.reason(), "same reason");
    assertEquals(expected.detail(), actual.detail(), "same detail");
  }

  // ---- witness cache: hits skip crypto, tampering still fails --------------

  @Test
  void witnessCacheHitsSkipCryptoAndTamperingStillFails(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    List<byte[]> inputs = inputIds(4, 0xA2);
    List<byte[]> closure = new ArrayList<>();
    for (byte[] in : inputs) {
      closure.add(spend(SEED_A, vkey, in, 0, addr, 1_000_000, 170_000));
    }
    try (LsmUtxoStore store = settledWithMany(dir, inputs, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      forceSequential(); // cache behaviour is independent of the pool fan-out

      WitnessVerificationCache cache = WitnessVerificationCache.installed();
      long lookupsBefore = cache.lookupCount();
      EbFoldingBlockSink.Verdict first = gate.validateForVote(EB_SLOT, filled(32, 0x05), closure);
      long firstHits = gate.consumeVoteCacheHits();
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, first.decision());
      assertEquals(0, firstHits, "cold cache: nothing to hit yet");
      assertTrue(cache.lookupCount() > lookupsBefore, "the pre-verify consulted the cache");

      EbFoldingBlockSink.Verdict second = gate.validateForVote(EB_SLOT, filled(32, 0x05), closure);
      long secondHits = gate.consumeVoteCacheHits();
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, second.decision());
      assertSameVerdict(first, second);
      assertEquals(
          closure.size(),
          secondHits,
          "every witness was already verified: no Ed25519 re-runs, cacheHits > 0");

      // The same tx id with a tampered witness is a different triple: it misses and fails.
      List<byte[]> tampered = new ArrayList<>(closure);
      tampered.set(2, spendTampered(inputs.get(2), addr));
      EbFoldingBlockSink.Verdict refused =
          gate.validateForVote(EB_SLOT, filled(32, 0x06), tampered);
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, refused.decision());
      assertTrue(
          refused.reason().contains("invalid vkey witness"),
          "tampering the witness fails even though the tx id is cached: " + refused.reason());
    }
  }

  // ---- kill-switch ----------------------------------------------------------

  @Test
  void killSwitchFallsBackCleanly(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    List<byte[]> inputs = inputIds(3, 0xA3);
    List<byte[]> closure = new ArrayList<>();
    for (byte[] in : inputs) {
      closure.add(spend(SEED_A, vkey, in, 0, addr, 1_000_000, 170_000));
    }
    List<byte[]> bad =
        List.of(spend(SEED_A, vkey, inputs.get(0), 0, addr, 1_000_000, 170_000),
            spendTampered(inputs.get(1), addr));
    try (LsmUtxoStore store = settledWithMany(dir, inputs, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
      // Even with a threshold that would fan out, the switch forces the sequential pre-verify.
      System.setProperty(LeiosEbValidatingGate.PARALLEL_THRESHOLD_PROPERTY, "1");
      System.setProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY, "false");
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validateForVote(EB_SLOT, filled(32, 0x07), closure).decision());
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          gate.validateForVote(EB_SLOT, filled(32, 0x08), bad).decision(),
          "the sequential fallback still rejects a bad witness");
    }
  }

  // ---- timing comparison ----------------------------------------------------

  @Test
  void timingComparisonOn500TxEb(@TempDir Path dir) throws Exception {
    int txs = 500;
    byte[] vkey = Ed25519.derivePublicKey(SEED_A);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    List<byte[]> inputs = inputIds(txs, 0xB0);
    List<byte[]> closure = new ArrayList<>(txs);
    for (byte[] in : inputs) {
      closure.add(spend(SEED_A, vkey, in, 0, addr, 1_000_000, 170_000));
    }
    System.setProperty(LeiosEbValidatingGate.PARALLEL_THRESHOLD_PROPERTY, "1");
    long sequentialMs;
    long parallelColdMs;
    long parallelWarmMs;
    long warmHits;
    try (LsmUtxoStore store = settledWithMany(dir, inputs, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      Runnable freshCache = () -> WitnessVerificationCache.install(new WitnessVerificationCache());
      Runnable keepCache = () -> {};
      System.setProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY, "false");
      sequentialMs =
          timed(
              gate,
              () -> gate.validateForVote(EB_SLOT, filled(32, 0x10), closure),
              "sequential",
              freshCache);
      gate.consumeVoteCacheHits();

      System.clearProperty(LeiosEbValidatingGate.PARALLEL_PROPERTY);
      parallelColdMs =
          timed(
              gate,
              () -> gate.validateForVote(EB_SLOT, filled(32, 0x10), closure),
              "parallel-cold",
              freshCache);
      long coldHits = gate.consumeVoteCacheHits();
      assertEquals(0, coldHits);

      parallelWarmMs =
          timed(
              gate,
              () -> gate.validateForVote(EB_SLOT, filled(32, 0x10), closure),
              "parallel-warm",
              keepCache);
      warmHits = gate.consumeVoteCacheHits();
    }
    System.out.println(
        "[eb-parallel-validate] 500-tx EB: sequential="
            + sequentialMs
            + "ms parallel-cold="
            + parallelColdMs
            + "ms parallel-warm="
            + parallelWarmMs
            + "ms warmCacheHits="
            + warmHits);
    assertEquals(txs, warmHits, "the warm run answers every witness from the cache");
  }

  private static long timed(
      LeiosEbValidatingGate gate, ValidateRun run, String label, Runnable beforeTimed) {
    // One warm-up so class loading / JIT does not dominate the comparison; the warm-up's hits
    // are drained, then the caller's cache reset runs (a cold run installs a fresh cache after
    // the warm-up populated the old one).
    run.run();
    gate.consumeVoteCacheHits();
    beforeTimed.run();
    long start = System.nanoTime();
    EbFoldingBlockSink.Verdict v = run.run();
    long ms = (System.nanoTime() - start) / 1_000_000L;
    assertEquals(
        EbFoldingBlockSink.Verdict.Decision.FOLD, v.decision(), label + ": the EB must validate");
    System.out.println("[eb-parallel-validate] " + label + "=" + ms + "ms");
    return ms;
  }

  private interface ValidateRun {
    EbFoldingBlockSink.Verdict run();
  }

  // ---- wire builders (mirroring LeiosEbValidatingGateTest) -------------------

  private static byte[] spend(
      byte[] seed, byte[] vkey, byte[] inputTxId, long index, byte[] outAddr, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, index, outAddr, coin, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody), seed));
  }

  /** A tx whose witness carries a validly-encoded but non-verifying signature. */
  private static byte[] spendTampered(byte[] inputTxId, byte[] outAddr) {
    byte[] rawBody = conwayShapedBody(inputTxId, 0, outAddr, 1_000_000, 170_000);
    byte[] vkeyB = Ed25519.derivePublicKey(SEED_B);
    return standaloneTx(rawBody, vkeyWitnessSet(vkeyB, Blake2b.hash256(rawBody), SEED_A));
  }

  private static List<byte[]> inputIds(int n, int tag) {
    List<byte[]> ids = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      byte[] id = filled(32, tag);
      id[28] = (byte) (i >>> 24);
      id[29] = (byte) (i >>> 16);
      id[30] = (byte) (i >>> 8);
      id[31] = (byte) i;
      ids.add(id);
    }
    return ids;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId, byte[] seed) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(seed, bodyId))
        .toByteArray();
  }

  private static LsmUtxoStore settledWithMany(
      Path dir, List<byte[]> inputIds, byte[] address, long coin) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    for (byte[] id : inputIds) {
      s.put(id, 0, txOut(address, coin), 5);
    }
    s.flush(5);
    return s;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

}

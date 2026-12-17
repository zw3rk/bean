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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.Collection;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * The cryptographic core of the Conway UTXOW rule:
 *
 * <ul>
 *   <li><b>validity</b> — every vkey witness must be a valid Ed25519 signature, by its vkey, over
 *       the transaction id (the Blake2b-256 of the tx body);
 *   <li><b>completeness</b> — every required signer (the key-hash payment credentials of the spent
 *       inputs plus the explicit required_signers) must have a corresponding vkey witness present,
 *       i.e. some witnessed vkey whose Blake2b-224 hash equals the required key-hash.
 * </ul>
 *
 * Witnesses required by scripts (script-locked inputs), withdrawals and certificates are handled by
 * their own rules and are not part of this set yet.
 */
public final class Witnessing {

  private static final HexFormat HEX = HexFormat.of(); // reused on the witness-validation path

  /**
   * Exact {@code (vkey, txId, sig)} byte triple that passed Ed25519 verification prior to taking
   * the mempool monitor (W3-S300-1.3).
   */
  private static final class VerifiedTriple {
    private final byte[] vkey;
    private final byte[] txId;
    private final byte[] signature;
    private final int hash;

    VerifiedTriple(byte[] vkey, byte[] txId, byte[] signature) {
      this.vkey = vkey;
      this.txId = txId;
      this.signature = signature;
      int h = Arrays.hashCode(vkey);
      h = 31 * h + Arrays.hashCode(txId);
      this.hash = 31 * h + Arrays.hashCode(signature);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof VerifiedTriple that
          && Arrays.equals(vkey, that.vkey)
          && Arrays.equals(txId, that.txId)
          && Arrays.equals(signature, that.signature);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * Scoped memo of exact {@code (vkey, txId, sig)} byte triples verified before taking the mempool
   * monitor. Inside the monitor, only exact matches in this memo skip Ed25519 verification; every
   * non-matching or unverified witness is verified for real.
   *
   * <p>Public so the vote-time EB pre-verify ({@link #preverifyBatch}) can hand the sequential
   * UTxO fold the triples it already verified, exactly like the mempool hands its admission
   * decision the triples its pre-decode verified.
   */
  public static final class Preverified {
    private final Set<VerifiedTriple> verified;

    Preverified(Set<VerifiedTriple> verified) {
      this.verified = verified;
    }

    /** An empty memo: nothing is pre-verified. */
    public static Preverified empty() {
      return new Preverified(Set.of());
    }

    /** The union of several memos — every triple any of them verified. */
    public static Preverified union(Collection<Preverified> memos) {
      Set<VerifiedTriple> all = new HashSet<>();
      for (Preverified memo : memos) {
        if (memo != null) {
          all.addAll(memo.verified);
        }
      }
      return new Preverified(all);
    }

    boolean isVerified(byte[] vkey, byte[] txId, byte[] signature) {
      return verified.contains(new VerifiedTriple(vkey, txId, signature));
    }
  }

  private static final ThreadLocal<Preverified> CURRENT_PREVERIFIED = new ThreadLocal<>();

  /** Package-private test seam invoked whenever {@link Ed25519#verify} actually runs. */
  private static volatile Runnable verifyObserverForTest;

  private Witnessing() {}

  static void setVerifyObserverForTest(Runnable observer) {
    verifyObserverForTest = observer;
  }

  static Preverified currentPreverifiedForTest() {
    return CURRENT_PREVERIFIED.get();
  }

  private static boolean verifyEd25519(byte[] vkey, byte[] txId, byte[] signature) {
    Runnable obs = verifyObserverForTest;
    if (obs != null) {
      obs.run();
    }
    boolean ok = Ed25519.verify(vkey, txId, signature);
    if (ok) {
      // Publish the verdict process-wide: a triple that verified is a pure mathematical fact,
      // so the vote-time EB pre-verify (or any later admission) may skip re-running it. Records
      // only passes — a failure is simply absent, and the path that saw it reports it as usual.
      WitnessVerificationCache.installed().noteVerified(vkey, txId, signature);
    }
    return ok;
  }

  static boolean bootstrapSignatureValid(WitnessSet.BootstrapWitness.Valid witness, byte[] txId) {
    if (witness.vkey().length != 32 || witness.signature().length != 64) {
      return false;
    }
    Preverified pre = CURRENT_PREVERIFIED.get();
    if (pre != null && pre.isVerified(witness.vkey(), txId, witness.signature())) {
      return true;
    }
    return verifyEd25519(witness.vkey(), txId, witness.signature());
  }

  static Preverified preverify(byte[] txId, WitnessSet witnessSet, int maxWitnesses) {
    return preverify(txId, witnessSet, maxWitnesses, false);
  }

  static Preverified preverify(
      byte[] txId, WitnessSet witnessSet, int maxWitnesses, boolean bootstrapWitnessEnforce) {
    List<WitnessSet.VkeyWitness> witnesses = witnessSet.vkeyWitnesses();
    int vkeyLimit = Math.min(witnesses.size(), maxWitnesses);
    List<WitnessSet.BootstrapWitness> bootWitnesses =
        bootstrapWitnessEnforce ? witnessSet.bootstrapWitnesses() : List.of();
    int bootLimit = Math.min(bootWitnesses.size(), maxWitnesses);
    if (vkeyLimit == 0 && bootLimit == 0) {
      return new Preverified(Set.of());
    }
    Set<VerifiedTriple> verified = new HashSet<>((vkeyLimit + bootLimit) * 2);
    for (int i = 0; i < vkeyLimit; i++) {
      WitnessSet.VkeyWitness witness = witnesses.get(i);
      if (verifyEd25519(witness.vkey(), txId, witness.signature())) {
        verified.add(new VerifiedTriple(witness.vkey(), txId, witness.signature()));
      }
    }
    if (bootLimit > 0) {
      for (int i = 0; i < bootLimit; i++) {
        if (bootWitnesses.get(i) instanceof WitnessSet.BootstrapWitness.Valid valid
            && valid.vkey().length == 32
            && valid.signature().length == 64
            && verifyEd25519(valid.vkey(), txId, valid.signature())) {
          verified.add(new VerifiedTriple(valid.vkey(), txId, valid.signature()));
        }
      }
    }
    return new Preverified(verified);
  }

  /**
   * Run {@code action} with {@code preverified} installed as the current thread's skip-memo: any
   * exact triple it contains skips Ed25519 verification in {@link #vkeyWitnessesValid}, {@link
   * #invalidVkeys} and {@link #bootstrapSignatureValid}. The vote-time EB fold uses this to skip
   * the crypto its parallel pre-verify already ran; the completeness and state-dependent checks
   * still run, so skipping is purely a performance hint and never changes a verdict.
   */
  public static <T> T withPreverified(Preverified preverified, Supplier<T> action) {
    if (preverified == null) {
      return action.get();
    }
    Preverified previous = CURRENT_PREVERIFIED.get();
    CURRENT_PREVERIFIED.set(preverified);
    try {
      return action.get();
    } finally {
      if (previous == null) {
        CURRENT_PREVERIFIED.remove();
      } else {
        CURRENT_PREVERIFIED.set(previous);
      }
    }
  }

  /** The result of one vote-time witness pre-verify batch. */
  public record BatchPreverify(Preverified preverified, long cacheHits, int pairs) {}

  /**
   * Verify one transaction's vkey and bootstrap witnesses against the shared {@link
   * WitnessVerificationCache}, consulting it before reaching for Ed25519.
   *
   * <p>Only exact triples the cache remembers skip verification; every other witness is verified
   * for real (which also records the pass for the next caller). An invalid witness is simply
   * absent from the returned memo, so the sequential fold that consumes the memo re-verifies it
   * and reports the exact same {@code InvalidWitnessesUTXOW} failure, at the same closure index,
   * as a run without pre-verification. Bootstrap witnesses below the well-formed shape (32-byte
   * vkey, 64-byte signature) are left for the sequential path, which owns their malformed-shape
   * errors.
   *
   * @param cacheHits incremented once per triple the cache answered (no crypto ran for it)
   */
  public static Preverified preverifyCached(TxWitnesses pair, LongAdder cacheHits) {
    WitnessVerificationCache cache = WitnessVerificationCache.installed();
    byte[] txId = pair.tx().txId();
    Set<VerifiedTriple> verified = new HashSet<>();
    for (WitnessSet.VkeyWitness witness : pair.witnessSet().vkeyWitnesses()) {
      if (cache.isVerified(witness.vkey(), txId, witness.signature())) {
        cacheHits.increment();
        verified.add(new VerifiedTriple(witness.vkey(), txId, witness.signature()));
      } else if (verifyEd25519(witness.vkey(), txId, witness.signature())) {
        verified.add(new VerifiedTriple(witness.vkey(), txId, witness.signature()));
      }
    }
    for (WitnessSet.BootstrapWitness witness : pair.witnessSet().bootstrapWitnesses()) {
      if (!(witness instanceof WitnessSet.BootstrapWitness.Valid valid)
          || valid.vkey().length != 32
          || valid.signature().length != 64) {
        continue; // malformed: the sequential path reports it, exactly as before
      }
      if (cache.isVerified(valid.vkey(), txId, valid.signature())) {
        cacheHits.increment();
        verified.add(new VerifiedTriple(valid.vkey(), txId, valid.signature()));
      } else if (verifyEd25519(valid.vkey(), txId, valid.signature())) {
        verified.add(new VerifiedTriple(valid.vkey(), txId, valid.signature()));
      }
    }
    return new Preverified(verified);
  }

  /**
   * Verify every witness of every pair in {@code batch} ahead of the sequential UTxO fold —
   * either across {@link #VKEY_POOL} ({@code parallel}) or on this thread — and return the memo
   * the fold consumes via {@link #withPreverified} plus the number of triples the shared cache
   * answered.
   *
   * <p>Witness verification is pure (a signature over the txId, no ledger state), so running it
   * as one pass ahead of the sequential fold is sound; the fold's own checks (completeness,
   * inputs-exist, conservation, validity intervals) still run per transaction, in order, so the
   * first failure reported is exactly the sequential run's. An empty batch returns an empty memo.
   */
  public static BatchPreverify preverifyBatch(List<TxWitnesses> batch, boolean parallel) {
    if (batch.isEmpty()) {
      return new BatchPreverify(Preverified.empty(), 0, 0);
    }
    LongAdder cacheHits = new LongAdder();
    List<Preverified> memos;
    if (parallel) {
      // The terminal op runs on a VKEY_POOL worker, so the stream forks its splits back to that
      // same pool instead of the common pool (as in #allVkeyWitnessesValid).
      memos =
          VKEY_POOL.submit(
                  () ->
                      batch.parallelStream()
                          .map(pair -> preverifyCached(pair, cacheHits))
                          .toList())
              .join();
    } else {
      List<Preverified> serial = new ArrayList<>(batch.size());
      for (TxWitnesses pair : batch) {
        serial.add(preverifyCached(pair, cacheHits));
      }
      memos = serial;
    }
    return new BatchPreverify(Preverified.union(memos), cacheHits.sum(), batch.size());
  }

  /**
   * True iff every vkey witness in {@code witnessSet} is a valid Ed25519 signature, by its vkey,
   * over {@code tx}'s id. An empty witness set is vacuously valid (there are no invalid witnesses).
   */
  public static boolean vkeyWitnessesValid(Transaction tx, WitnessSet witnessSet) {
    return vkeyWitnessesValid(tx.txId(), witnessSet);
  }

  /**
   * True iff every vkey witness is a valid Ed25519 signature, by its vkey, over {@code txId}. This
   * is the <b>era-independent</b> UTXOW witness rule: from Shelley through Conway a vkey witness
   * signs the transaction id (= {@code Blake2b256} of the transaction body), so the same check
   * validates every segwit era's witnesses given only the tx id and the decoded witness set — no
   * need to fully decode the (era-varying) body. Confirmed against real mainnet: 151,477
   * transactions across Shelley/Allegra/Mary/Alonzo/Babbage/Conway, zero invalid witnesses ({@code
   * MultiEraWitnessIT}).
   */
  public static boolean vkeyWitnessesValid(byte[] txId, WitnessSet witnessSet) {
    Preverified pre = CURRENT_PREVERIFIED.get();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (pre != null && pre.isVerified(witness.vkey(), txId, witness.signature())) {
        continue;
      }
      if (!verifyEd25519(witness.vkey(), txId, witness.signature())) {
        return false;
      }
    }
    return true;
  }

  /**
   * The verification keys whose Ed25519 signatures over {@code txId} do <b>not</b> verify — the
   * offending witnesses of an {@code InvalidWitnessesUTXOW} failure. Empty when every witness is
   * valid. Keeps the (crypto) verification confined to this helper so {@link LedgerValidator} can
   * surface the structured {@link ConwayApplyTxErr.InvalidWitnesses} reject reason (#102).
   */
  public static List<byte[]> invalidVkeys(byte[] txId, WitnessSet witnessSet) {
    return invalidVkeys(txId, witnessSet, false);
  }

  /**
   * Single-pass classical Ed25519 verification that optionally also refuses CIP-0206 PQ witness
   * objects in the same traversal (preserving the single-pass witness-read guarantee while keeping
   * the classical gate's {@code PQ_NOT_ENABLED} refusal).
   */
  static List<byte[]> invalidVkeys(byte[] txId, WitnessSet witnessSet, boolean rejectPq) {
    Preverified pre = CURRENT_PREVERIFIED.get();
    List<byte[]> bad = new ArrayList<>();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (rejectPq) {
        PqWitnessValidator.rejectIfPqObject(witness);
      }
      if (pre != null && pre.isVerified(witness.vkey(), txId, witness.signature())) {
        continue;
      }
      if (!verifyEd25519(witness.vkey(), txId, witness.signature())) {
        bad.add(witness.vkey());
      }
    }
    return bad;
  }

  /** A transaction paired with its witness set — the unit of {@link #allVkeyWitnessesValid}. */
  public record TxWitnesses(Transaction tx, WitnessSet witnessSet) {}

  /**
   * One independent vkey verification: a 32-byte {@code vkey}, the {@code message} it signs (the
   * 32-byte transaction id), and its 64-byte {@code signature}. The atomic unit of a batch — see
   * {@link #flattenVkeyVerifications}.
   */
  public record VkeyVerification(byte[] vkey, byte[] message, byte[] signature) {}

  /**
   * Flatten a batch of transactions+witness sets to its independent (vkey, message=txId, signature)
   * verifications. Each witness is paired with <em>its own</em> transaction's id, so the flattening
   * preserves per-tx signing semantics exactly. This is the input both the parallel per-verify path
   * ({@link #allVkeyWitnessesValid}) and an external batch verifier consume.
   */
  public static List<VkeyVerification> flattenVkeyVerifications(List<TxWitnesses> batch) {
    int count = 0;
    for (TxWitnesses tw : batch) {
      count += tw.witnessSet().vkeyWitnesses().size();
    }
    if (count == 0) {
      return List.of();
    }
    List<VkeyVerification> tasks = new ArrayList<>(count);
    for (TxWitnesses tw : batch) {
      List<WitnessSet.VkeyWitness> witnesses = tw.witnessSet().vkeyWitnesses();
      if (witnesses.isEmpty()) {
        continue;
      }
      byte[] txId = tw.tx().txId();
      for (WitnessSet.VkeyWitness witness : witnesses) {
        tasks.add(new VkeyVerification(witness.vkey(), txId, witness.signature()));
      }
    }
    return tasks;
  }

  /**
   * Total vkey-witness count at or above which {@link #allVkeyWitnessesValid} verifies in parallel
   * on {@link #VKEY_POOL}. Below it the batch runs serially: dispatching a handful of verifies (or
   * none — an empty block) to a pool costs more than the verifies themselves, and the
   * empty/small-block adoption path must stay at its ~1 ms budget.
   */
  public static final int PARALLEL_WITNESS_THRESHOLD = 8;

  /**
   * The dedicated, bounded pool the parallel witness batch runs on: one daemon worker per available
   * processor. Deliberately <b>not</b> the common pool — block validation is latency-critical (it
   * gates every full-block adoption), and an unrelated common-pool user (a stuck or saturated
   * parallel stream elsewhere on the node) must never starve or delay it. Workers start lazily on
   * first use and are daemon, so an idle node carries no threads and a used pool never blocks JVM
   * exit.
   */
  private static final ForkJoinPool VKEY_POOL;

  static {
    AtomicInteger workerNumber = new AtomicInteger();
    VKEY_POOL =
        new ForkJoinPool(
            Math.max(1, Runtime.getRuntime().availableProcessors()),
            pool -> {
              ForkJoinWorkerThread thread =
                  ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
              thread.setDaemon(true);
              thread.setName("bean-vkey-verify-" + workerNumber.incrementAndGet());
              return thread;
            },
            null,
            false);
  }

  /**
   * Verify every vkey witness across <em>all</em> of {@code batch} at once, in parallel. Returns
   * the same result as ANDing {@link #vkeyWitnessesValid} over each pair — vacuously {@code true}
   * for an empty batch — but the independent Ed25519 verifications (which number in the hundreds to
   * thousands across a whole block's transactions) run across cores instead of one at a time.
   *
   * <p>Witness verification is <b>pure</b> (a signature over the txid, no ledger state), so this is
   * safe to run as a single pass <em>ahead of</em> the sequential UTxO application — the
   * block-level complement to the per-tx {@link #vkeyWitnessesValid}. Parallelism is
   * <b>fork/join</b> data-parallelism (the dedicated {@link #VKEY_POOL}, <b>not</b> the common pool
   * and <b>not</b> virtual threads: each verify is CPU-bound, so virtual threads — which exist to
   * cheaply park on blocking I/O — would multiplex onto the same carrier set and give no
   * speed-up. Measured ~4× at a busy block (1024 witnesses); see {@code WitnessVerifyBench} and
   * {@code lode/research/performance/chain-sync-and-block-adoption.md} §6 T2.4. The stream
   * short-circuits on the first invalid witness.
   *
   * <p>Batches below {@link #PARALLEL_WITNESS_THRESHOLD} total witnesses run serially with no pool
   * dispatch and no flattened task list — the identical verdict (the same {@link Ed25519#verify}
   * over the same {@code (vkey, txId, signature)} triples, ANDed in the same order) at dispatch
   * cost of zero. An invalid batch still returns {@code false} here; the per-tx loop downstream
   * re-verifies serially and reports the exact first error deterministically, so behaviour is
   * unchanged.
   */
  public static boolean allVkeyWitnessesValid(List<TxWitnesses> batch) {
    int total = 0;
    for (TxWitnesses tw : batch) {
      total += tw.witnessSet().vkeyWitnesses().size();
    }
    if (total == 0) {
      return true;
    }
    if (total < PARALLEL_WITNESS_THRESHOLD) {
      for (TxWitnesses tw : batch) {
        byte[] txId = tw.tx().txId();
        for (WitnessSet.VkeyWitness witness : tw.witnessSet().vkeyWitnesses()) {
          if (!Ed25519.verify(witness.vkey(), txId, witness.signature())) {
            return false;
          }
        }
      }
      return true;
    }
    List<VkeyVerification> tasks = flattenVkeyVerifications(batch);
    // The terminal op runs on a VKEY_POOL worker, so the stream forks its splits back to that
    // same pool instead of the common pool.
    return VKEY_POOL.submit(
            () ->
                tasks.parallelStream()
                    .allMatch(v -> Ed25519.verify(v.vkey(), v.message(), v.signature())))
        .join();
  }

  /** The hex-encoded Blake2b-224 hashes of the vkeys present as witnesses (the signers). */
  public static Set<String> presentKeyHashHexes(WitnessSet witnessSet) {
    HexFormat hex = HEX;
    Set<String> present = new HashSet<>();
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      present.add(hex.formatHex(Blake2b.hash224(witness.vkey())));
    }
    return present;
  }

  /**
   * All required key-hashes absent from {@code presentKeyHashHexes}, as formatted hex strings.
   * Returns an empty list when all required signers are present.
   */
  public static List<String> missingKeyHashHexes(
      Set<String> presentKeyHashHexes, List<byte[]> requiredKeyHashes) {
    HexFormat hex = HEX;
    List<String> missing = new ArrayList<>();
    for (byte[] required : requiredKeyHashes) {
      String h = hex.formatHex(required);
      if (!presentKeyHashHexes.contains(h)) {
        missing.add(h);
      }
    }
    return missing;
  }

  /**
   * The Blake2b-224 hashes of the vkeys present as witnesses (the signers), as binary content keys
   * — the same set as {@link #presentKeyHashHexes} without hex-encoding each hash.
   */
  public static Set<BytesKey> presentKeyHashes(WitnessSet witnessSet) {
    List<WitnessSet.VkeyWitness> vkeys = witnessSet.vkeyWitnesses();
    Set<BytesKey> present = HashSet.newHashSet(vkeys.size());
    for (WitnessSet.VkeyWitness witness : vkeys) {
      present.add(BytesKey.of(Blake2b.hash224(witness.vkey())));
    }
    return present;
  }

  /**
   * All required key-hashes absent from {@code presentKeyHashes}, as defensive clones in encounter
   * order — the same verdicts as {@link #missingKeyHashHexes} without the hex round-trip. Returns
   * an empty list when all required signers are present.
   */
  public static List<byte[]> missingKeyHashes(
      Set<BytesKey> presentKeyHashes, List<byte[]> requiredKeyHashes) {
    List<byte[]> missing = new ArrayList<>();
    for (byte[] required : requiredKeyHashes) {
      if (!presentKeyHashes.contains(BytesKey.of(required))) {
        missing.add(required.clone());
      }
    }
    return missing;
  }

  /**
   * {@code tx.requiredKeyWitnesses()} less the owners of every pool-registration certificate whose
   * owners need not sign ({@code ownersRequired} answers {@code false}: Dijkstra's {@code
   * poolOwnersWitnessRequired}). The decode adds each certificate's owners to that list once, a
   * certificate at a time and in wire order, so removing one occurrence per exempt owner takes back
   * exactly what the certificate added and leaves the same key needed for another reason (a
   * withdrawal, a delegation, another pool's owner) in place.
   */
  public static List<byte[]> keyWitnessesWithoutExemptOwners(
      Transaction tx, java.util.function.Predicate<Cert.PoolRegister> ownersRequired) {
    List<byte[]> declared = tx.requiredKeyWitnesses();
    List<byte[]> kept = null;
    for (Cert cert : tx.certificates().certs()) {
      if (cert instanceof Cert.PoolRegister registration
          && !registration.owners().isEmpty()
          && !ownersRequired.test(registration)) {
        kept = kept == null ? new ArrayList<>(declared) : kept;
        for (byte[] owner : registration.owners()) {
          for (int i = 0; i < kept.size(); i++) {
            if (Arrays.equals(kept.get(i), owner)) {
              kept.remove(i);
              break;
            }
          }
        }
      }
    }
    return kept == null ? declared : kept;
  }
}

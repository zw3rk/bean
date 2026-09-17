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

import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.node.NativeCrypto;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Witness-verification A/B for genesis-replay lever #21: the safe per-signature path ({@link
 * Witnessing#allVkeyWitnessesValid} over the libsodium backend) vs the ed25519-dalek batch ({@link
 * DalekBatchVerifier}), measured on a real witness-dense window so the fused-MSM win is visible
 * (the full from-genesis run is dominated by the Alonzo/Babbage witness load). Both must accept the
 * same settled history; this only times them. Usage:
 *
 * <pre>
 * gradle :node-app:witnessBench -PwitnessArgs="&lt;immutable-dir&gt; &lt;startChunk&gt; &lt;nChunks&gt; &lt;passes&gt;"
 * </pre>
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by its own {@code main()} only. Its output is
 * a throughput measurement — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class WitnessBench {

  private static final System.Logger LOG = System.getLogger(WitnessBench.class.getName());

  private WitnessBench() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: WitnessBench <immutable-dir> <startChunk> [nChunks=10] [passes=5]");
      System.exit(2);
      return;
    }
    Path dir = Path.of(args[0]);
    int startChunk = Integer.parseInt(args[1]);
    int nChunks = args.length > 2 ? Integer.parseInt(args[2]) : 10;
    int passes = args.length > 3 ? Integer.parseInt(args[3]) : 5;

    NativeCrypto.installLibsodiumEd25519(); // the per-verify path's fast (and node-correct) backend

    // Decode the window once into the flat witness batch; both paths verify the same list.
    List<Witnessing.VkeyVerification> all = new ArrayList<>();
    List<Witnessing.TxWitnesses> batch = new ArrayList<>();
    for (int c = startChunk; c < startChunk + nChunks; c++) {
      Path p = dir.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(p)) {
        break;
      }
      batch.addAll(MultiEraReplay.witnessBatch(MemorySegment.ofArray(Files.readAllBytes(p))));
    }
    all.addAll(Witnessing.flattenVkeyVerifications(batch));
    System.out.printf(
        "[witness-bench] %d txs, %d vkey verifications from chunks %05d..%n",
        batch.size(), all.size(), startChunk);
    if (all.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO, "  (no witnesses in this window — pick a segwit-era chunk range)");
      return;
    }

    Optional<MultiEraReplay.BatchVerifier> dalek = DalekBatchVerifier.create();
    if (dalek.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO, "  ed25519-dalek batch lib unavailable (run: make ed25519-batch-lib)");
    }

    // Correctness: both must accept the (valid, settled) batch identically.
    boolean perVerifyOk = Witnessing.allVkeyWitnessesValid(batch);
    boolean dalekOk = dalek.map(bv -> bv.allValid(all)).orElse(perVerifyOk);
    System.out.printf("  accept: per-verify=%b dalek=%b%n", perVerifyOk, dalekOk);

    double perVerify = bench(() -> Witnessing.allVkeyWitnessesValid(batch), passes);
    System.out.printf(
        "  per-verify (libsodium)  %.3fs  %,.0f verify/s%n", perVerify, all.size() / perVerify);
    if (dalek.isPresent()) {
      MultiEraReplay.BatchVerifier bv = dalek.get();
      double d = bench(() -> bv.allValid(all), passes);
      System.out.printf(
          "  dalek batch             %.3fs  %,.0f verify/s  (%.2fx)%n",
          d, all.size() / d, perVerify / d);
    }
  }

  /** Best-of-N wall time (seconds) of {@code task}, with a couple of warm-up passes. */
  private static double bench(java.util.function.BooleanSupplier task, int passes) {
    for (int w = 0; w < 2; w++) {
      sink |= task.getAsBoolean();
    }
    long best = Long.MAX_VALUE;
    for (int i = 0; i < passes; i++) {
      long t0 = System.nanoTime();
      sink |= task.getAsBoolean();
      best = Math.min(best, System.nanoTime() - t0);
    }
    return best / 1e9;
  }

  private static volatile boolean sink;
}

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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * <b>Mempool scalability sweep</b> — the residual profile after the A/B/C/D adopt-throughput fixes
 * (lode/plan/leios-adopt-throughput-under-load.md). Those cut per-<em>block</em> adopt cost; this
 * bench measures the per-<em>op</em> mempool cost that they did NOT address, across the sizes the
 * sustained-flood RCA reached (10k → 100k; the live wedge peaked at 90 325 tx). See
 * lode/research/performance/mempool-scalability-profiling.md.
 *
 * <p>Every benchmark here is <b>size-drift-free</b>: it leaves the held set unchanged, so JMH can
 * run many invocations against a stable N-sized mempool. The ingest hot path ({@code admit}), the
 * {@code pruneConfirmed} drain, and the deep-rollback {@code reAdmitDrainedAbove} all mutate the
 * held set, so they are measured by the exact-N single-shot driver {@link MempoolScalabilityMain}
 * instead (which also captures per-op allocation and can be wrapped in JFR).
 *
 * <p>Fixture (off-heap, per ADR-0010): a real {@link com.zw3rk.bean.storage.LsmUtxoStore}
 * standing in for the certified/settled UTxO the live fold publishes, resolved through the same
 * decode-on-demand liveView path the node uses — so each held tx's per-input resolution pays the
 * memtable → bloom → mmap'd-run cost, the prime suspect. {@code maxBytes} is set well above {@code
 * N × txSize} so the byte cap never bounds the held set (the RCA's 90k/20 MiB never neared its 128
 * MiB byte cap): the axis under study is tx COUNT.
 *
 * <p>Run (allocation shape included):
 *
 * <pre>
 *   nix develop -c gradle :benchmark:jmh \
 *     -PjmhArgs="MempoolScalability -f 1 -wi 2 -i 3 -prof gc -rf json -rff mempool-scale.json"
 * </pre>
 *
 * A 250k production fixture is intentionally deferred until snapshot publication no longer makes
 * fixture fill O(N²). {@link MempoolScalabilityMain} still measures the exact publication primitive
 * through 250k. Keep warmup/measurement iteration counts low (-wi 2 -i 3); the central estimate and
 * size-shape are what matter, not tight CI bars.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 2, time = 2)
@Measurement(iterations = 3, time = 2)
@Fork(
    value = 1,
    jvmArgsAppend = {"-Xmx6g", "-Dcardano.bean.mempool.trace=false"})
@State(Scope.Benchmark)
public class MempoolScalabilityBench {

  /** The production-fixture sweep through the RCA's observed 90,325-transaction range. */
  @Param({"10000", "50000", "100000"})
  public int size;

  private MempoolBenchFixture.Fixture fx;
  private Mempool mempool;
  private Map<Transaction.Input, UtxoEntry> base;

  /**
   * A block that confirms transactions this node never held — the common relay case (empty drain).
   */
  private List<byte[]> foreignConfirmed;

  @Setup(Level.Trial)
  public void setup() throws IOException {
    // maxBytes far above N × ~180 B so the byte cap never evicts — isolate tx-count scaling.
    long maxBytes = (long) size * 1024L + (64L << 20);
    fx = MempoolBenchFixture.build(size, 0, maxBytes);
    mempool = fx.mempool;
    base = fx.base;
    // 8 ids the mempool does not hold: pruneConfirmed drops nothing (drift-free) but still pays its
    // unconditional O(mempool) revalidate — RCA §1.1 #2 (revalidate runs even on a no-drain block).
    foreignConfirmed =
        List.of(
            MempoolBenchFixture.inputTxId(size + 1),
            MempoolBenchFixture.inputTxId(size + 2),
            MempoolBenchFixture.inputTxId(size + 3),
            MempoolBenchFixture.inputTxId(size + 4),
            MempoolBenchFixture.inputTxId(size + 5),
            MempoolBenchFixture.inputTxId(size + 6),
            MempoolBenchFixture.inputTxId(size + 7),
            MempoolBenchFixture.inputTxId(size + 8));
  }

  @TearDown(Level.Trial)
  public void tearDown() throws IOException {
    if (fx != null) {
      fx.close();
    }
  }

  /**
   * The live adopt fast path — {@code Mempool.revalidate()} → {@code revalidateIncremental}: one
   * fresh {@code OverlayUtxoMap} over the off-heap base + a single arrival-order scan re-checking
   * input availability (an LSM lookup per input) and the validity interval, replaying each
   * survivor's delta. No Ed25519 re-verification. Held set unchanged (all inputs still resolve) →
   * drift-free.
   */
  @Benchmark
  public int incrementalRevalidate() {
    mempool.revalidate();
    return mempool.size();
  }

  /**
   * The full rebuild — {@code Mempool.revalidate(base)}: clear + re-run the WHOLE Conway phase-1
   * suite (Ed25519 witness verify, value conservation, UTXO/UTXOW) on every held tx. Runs on a
   * pparams change (governance enactment), not per adopted block; the worst-case per-op cost. Held
   * set unchanged → drift-free.
   */
  @Benchmark
  public int fullRevalidate() {
    mempool.revalidate(base);
    return mempool.size();
  }

  /**
   * Fix B's block-adoption prune — {@code Mempool.pruneConfirmed(ids, slot)} — with an EMPTY drain
   * (the confirmed ids are foreign, so nothing is removed). Isolates pruneConfirmed's embedded,
   * unconditional {@code O(mempool)} incremental revalidate from the O(drainedCount) removal
   * bookkeeping. Held set unchanged → drift-free. Equal to {@link #incrementalRevalidate} plus the
   * slot advance + the (no-op) id loop; the tiny delta quantifies the drain-bookkeeping overhead.
   */
  @Benchmark
  public int pruneConfirmedNoDrain() {
    mempool.pruneConfirmed(foreignConfirmed, MempoolBenchFixture.SLOT);
    return mempool.size();
  }
}

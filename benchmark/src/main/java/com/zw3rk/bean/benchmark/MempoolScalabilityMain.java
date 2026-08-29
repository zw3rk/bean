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
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>Mempool scalability driver</b> — the exact-N, single-shot companion to {@link
 * MempoolScalabilityBench}. It measures operations that mutate the held set (and therefore cannot
 * be run as drift-free JMH averages) together with the revalidation operations, reporting both wall
 * time and thread allocation. Optionally it records JFR.
 *
 * <p>The full fixture deliberately uses the production {@link Mempool#admit(byte[])} path and a
 * real off-heap LSM base. That exposes an important property of the current implementation: every
 * successful admit calls {@code refreshForgeSnapshot()}, which copies all held transactions.
 * Filling a fixture by N production admits is therefore O(N²). Full-operation fixtures default to
 * 10k, 50k, and 100k; the exact {@code List.copyOf(accepted.values())} publication primitive is
 * isolated through 250k without spending hours constructing a synthetic fixture.
 *
 * <p>Rows are flushed to stdout and {@code --out} immediately. A killed long run therefore keeps
 * all completed measurements instead of losing the table at process exit.
 *
 * <p>Run:
 *
 * <pre>
 * nix develop -c gradle :benchmark:mempoolScalabilityProfile \
 *   -PmempoolSizes=10000,50000,100000 \
 *   -PmempoolCopySizes=10000,50000,100000,250000 \
 *   -PmempoolOut=build/mempool-scale.tsv \
 *   -PmempoolJfr=build/mempool-scale.jfr
 * </pre>
 */
public final class MempoolScalabilityMain {

  private static final long HUGE_BYTES = 8L << 30;
  private static final int WARMUP = 8;
  private static volatile Object copySink;

  private final com.sun.management.ThreadMXBean threadMx =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
  private Path out;

  private MempoolScalabilityMain() {}

  public static void main(String[] args) throws Exception {
    int[] sizes = {10_000, 50_000, 100_000};
    int[] copySizes = {10_000, 50_000, 100_000, 250_000};
    int spare = 4_096;
    int revalReps = 8;
    int fullReps = 2;
    int drained = 1_024;
    Path out = null;
    Path jfr = null;
    for (String a : args) {
      if (a.startsWith("--sizes=")) {
        sizes = parseSizes(a.substring(8));
      } else if (a.startsWith("--copy-sizes=")) {
        copySizes = parseSizes(a.substring(13));
      } else if (a.startsWith("--spare=")) {
        spare = Integer.parseInt(a.substring(8).trim());
      } else if (a.startsWith("--reval-reps=")) {
        revalReps = Integer.parseInt(a.substring(13).trim());
      } else if (a.startsWith("--full-reps=")) {
        fullReps = Integer.parseInt(a.substring(12).trim());
      } else if (a.startsWith("--drained=")) {
        drained = Integer.parseInt(a.substring(10).trim());
      } else if (a.startsWith("--out=")) {
        out = Path.of(a.substring(6).trim());
      } else if (a.startsWith("--jfr=")) {
        jfr = Path.of(a.substring(6).trim());
      } else {
        throw new IllegalArgumentException("unknown arg: " + a);
      }
    }

    MempoolScalabilityMain m = new MempoolScalabilityMain();
    m.out = out;
    m.prepareOutput();

    jdk.jfr.Recording recording = null;
    try {
      if (jfr != null) {
        Path parent = jfr.toAbsolutePath().getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        recording = new jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"));
        recording.setDestination(jfr);
        recording.start();
        System.err.println("# JFR recording -> " + jfr);
      }

      m.emit("op\tsize\tns_per_op\tbytes_per_op\treps");

      // Run the cheap isolated primitive first so even an interrupted full-fixture sweep records
      // the complete 10k -> 250k snapshot-publication curve.
      for (int size : copySizes) {
        m.emit(m.forgeSnapshotCopy(size));
      }

      int capCount = WARMUP + 200;
      int fitsCount = WARMUP + 1_024;
      int requiredSpare = 2 * capCount + fitsCount; // legacy at-cap + I6 at-cap + fits
      if (spare < requiredSpare) {
        throw new IllegalArgumentException(
            "--spare=" + spare + " is below the required " + requiredSpare);
      }

      for (int size : sizes) {
        System.err.println("# building size=" + size + " once ...");
        long fixtureStart = System.nanoTime();
        try (MempoolBenchFixture.Fixture fx = MempoolBenchFixture.build(size, spare, HUGE_BYTES)) {
          long fixtureNs = System.nanoTime() - fixtureStart;
          m.emit(row("fixture-fill-admit", size, fx.fillNanos, -1, size));
          m.emit(row("fixture-build-wall", size, fixtureNs, -1, 1));

          // Size-preserving operations first. admit-fits is last because it grows the held set.
          m.emit(m.revalidateIncremental(fx, revalReps));
          m.emit(m.revalidateFull(fx, fullReps));
          m.emit(m.pruneNoDrain(fx, revalReps));
          m.emit(m.readmitDrained(fx, Math.min(drained, size)));
          m.emit(m.admitAtCap(fx, 0, capCount));
          m.emit(m.admitAtCapShedOldest(fx, capCount, capCount));
          fx.mempool.setMaxTxCount(0);
          m.emit(m.admitFits(fx, 2 * capCount, fitsCount));
        }
      }
    } finally {
      if (recording != null) {
        recording.stop();
        recording.close();
        System.err.println("# JFR written: " + jfr);
      }
    }
  }

  /**
   * Isolate the exact T22 publication primitive: {@code List.copyOf(LinkedHashMap.values())}.
   * Values are opaque non-null references; construction is outside the measured region and a
   * volatile sink prevents dead-code elimination.
   */
  private String forgeSnapshotCopy(int size) {
    Map<Integer, Object> accepted = new LinkedHashMap<>(capacity(size));
    for (int i = 0; i < size; i++) {
      accepted.put(i, new Object());
    }
    int reps = size >= 100_000 ? 200 : 1_000;
    for (int i = 0; i < 20; i++) {
      copySink = List.copyOf(accepted.values());
    }
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = 0; i < reps; i++) {
      copySink = List.copyOf(accepted.values());
    }
    return row("forge-snapshot-copy", size, System.nanoTime() - t0, alloc() - a0, reps);
  }

  /** Ingest hot path with byte room; grows N by {@code count - WARMUP}. */
  private String admitFits(MempoolBenchFixture.Fixture fx, int spareOffset, int count) {
    int reps = count - WARMUP;
    byte[][] txs = prebuild(fx, spareOffset, count);
    for (int i = 0; i < WARMUP; i++) {
      require(fx.mempool.admit(txs[i]) instanceof Mempool.Accepted, "admit-fits warmup");
    }
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = WARMUP; i < count; i++) {
      require(fx.mempool.admit(txs[i]) instanceof Mempool.Accepted, "admit-fits");
    }
    return row("admit-fits", fx.loaded, System.nanoTime() - t0, alloc() - a0, reps);
  }

  /** Tx-count cap engaged: each admit sheds one oldest non-local and stays at N. */
  private String admitAtCap(MempoolBenchFixture.Fixture fx, int spareOffset, int count) {
    Mempool mp = fx.mempool;
    int size = mp.size();
    int reps = count - WARMUP;
    mp.setMaxTxCount(size);
    byte[][] txs = prebuild(fx, spareOffset, count);
    for (int i = 0; i < WARMUP; i++) {
      require(mp.admit(txs[i]) instanceof Mempool.Accepted, "admit-cap warmup");
    }
    require(mp.size() == size, "cap did not pin size: " + mp.size());
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = WARMUP; i < count; i++) {
      require(mp.admit(txs[i]) instanceof Mempool.Accepted, "admit-cap");
    }
    long ns = System.nanoTime() - t0;
    long bytes = alloc() - a0;
    require(mp.size() == size, "cap drifted: " + mp.size());
    return row("admit-at-cap", fx.loaded, ns, bytes, reps);
  }

  /**
   * Tx-count cap engaged with the I6 incremental shed armed ({@code
   * -Dcardano.bean.mempool.atCapShedOldest}): each admit evicts the single oldest via the
   * watched-input closure undo instead of the O(pool) scratch replay, and stays at N.
   */
  private String admitAtCapShedOldest(MempoolBenchFixture.Fixture fx, int spareOffset, int count) {
    Mempool mp = fx.mempool;
    int size = mp.size();
    int reps = count - WARMUP;
    mp.setMaxTxCount(size);
    mp.setAtCapShedOldest(true);
    try {
      byte[][] txs = prebuild(fx, spareOffset, count);
      for (int i = 0; i < WARMUP; i++) {
        require(mp.admit(txs[i]) instanceof Mempool.Accepted, "admit-cap-shed-oldest warmup");
      }
      require(mp.size() == size, "cap did not pin size: " + mp.size());
      long a0 = alloc();
      long t0 = System.nanoTime();
      for (int i = WARMUP; i < count; i++) {
        require(mp.admit(txs[i]) instanceof Mempool.Accepted, "admit-cap-shed-oldest");
      }
      long ns = System.nanoTime() - t0;
      long bytes = alloc() - a0;
      require(mp.size() == size, "cap drifted: " + mp.size());
      return row("admit-at-cap-shed-oldest", fx.loaded, ns, bytes, reps);
    } finally {
      mp.setAtCapShedOldest(false);
    }
  }

  private static byte[][] prebuild(MempoolBenchFixture.Fixture fx, int spareOffset, int count) {
    byte[][] txs = new byte[count][];
    for (int i = 0; i < count; i++) {
      txs[i] = fx.spareTx(spareOffset + i);
    }
    return txs;
  }

  /** Adopt fast path: overlay rebuild plus one arrival-order scan. */
  private String revalidateIncremental(MempoolBenchFixture.Fixture fx, int reps) {
    Mempool mp = fx.mempool;
    for (int i = 0; i < 2; i++) {
      mp.revalidate();
    }
    require(mp.size() == fx.loaded, "incremental revalidate dropped txs: " + mp.size());
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = 0; i < reps; i++) {
      mp.revalidate();
    }
    return row("revalidate-incremental", fx.loaded, System.nanoTime() - t0, alloc() - a0, reps);
  }

  /** Pparams-change worst case: clear and rerun full Conway phase-1 for all held txs. */
  private String revalidateFull(MempoolBenchFixture.Fixture fx, int reps) {
    Mempool mp = fx.mempool;
    mp.revalidate(fx.base);
    require(mp.size() == fx.loaded, "full revalidate dropped txs: " + mp.size());
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = 0; i < reps; i++) {
      mp.revalidate(fx.base);
    }
    return row("revalidate-full", fx.loaded, System.nanoTime() - t0, alloc() - a0, reps);
  }

  /** Block-adoption prune for a block that confirms no held transactions. */
  private String pruneNoDrain(MempoolBenchFixture.Fixture fx, int reps) {
    Mempool mp = fx.mempool;
    int size = fx.loaded;
    List<byte[]> foreign =
        List.of(
            MempoolBenchFixture.inputTxId(size + 1),
            MempoolBenchFixture.inputTxId(size + 2),
            MempoolBenchFixture.inputTxId(size + 3),
            MempoolBenchFixture.inputTxId(size + 4));
    for (int i = 0; i < 2; i++) {
      mp.pruneConfirmed(foreign, MempoolBenchFixture.SLOT);
    }
    require(mp.size() == size, "no-drain prune removed txs: " + mp.size());
    long a0 = alloc();
    long t0 = System.nanoTime();
    for (int i = 0; i < reps; i++) {
      mp.pruneConfirmed(foreign, MempoolBenchFixture.SLOT);
    }
    return row("prune-no-drain", size, System.nanoTime() - t0, alloc() - a0, reps);
  }

  /** Drain D newest held txs, then measure the one operation that re-admits all D. */
  private String readmitDrained(MempoolBenchFixture.Fixture fx, int drainCount) {
    Mempool mp = fx.mempool;
    List<byte[]> heldIds = new ArrayList<>(drainCount);
    List<Mempool.Tx> snap = mp.snapshot();
    for (int i = snap.size() - drainCount; i < snap.size(); i++) {
      heldIds.add(snap.get(i).transaction().txId());
    }
    mp.remove(heldIds, 200);
    require(mp.size() == fx.loaded - drainCount, "drain setup wrong size: " + mp.size());

    long a0 = alloc();
    long t0 = System.nanoTime();
    int readmitted = mp.reAdmitDrainedAbove(199);
    long ns = System.nanoTime() - t0;
    long bytes = alloc() - a0;
    require(readmitted == drainCount, "re-admitted " + readmitted + " != " + drainCount);
    return row("readmit-drained", fx.loaded, ns, bytes, drainCount);
  }

  private void prepareOutput() throws Exception {
    if (out == null) {
      return;
    }
    Path parent = out.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.deleteIfExists(out);
  }

  private void emit(String row) throws Exception {
    System.out.println(row);
    System.out.flush();
    if (out != null) {
      Files.writeString(
          out, row + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
  }

  private long alloc() {
    return threadMx.getThreadAllocatedBytes(Thread.currentThread().threadId());
  }

  private static int[] parseSizes(String csv) {
    String[] parts = csv.split(",");
    int[] parsed = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      parsed[i] = Integer.parseInt(parts[i].trim());
      if (parsed[i] <= 0) {
        throw new IllegalArgumentException("size must be positive: " + parsed[i]);
      }
    }
    return parsed;
  }

  private static int capacity(int size) {
    return (int) Math.min(Integer.MAX_VALUE - 8L, (long) Math.ceil(size / 0.75d) + 1L);
  }

  private static String row(String op, int size, long totalNs, long totalBytes, int reps) {
    long nsPerOp = totalNs / Math.max(1, reps);
    long bytesPerOp = totalBytes < 0 ? -1 : totalBytes / Math.max(1, reps);
    return op + "\t" + size + "\t" + nsPerOp + "\t" + bytesPerOp + "\t" + reps;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }
}

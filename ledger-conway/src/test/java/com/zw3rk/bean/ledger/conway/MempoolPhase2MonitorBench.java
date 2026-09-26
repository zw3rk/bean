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

import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.input;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.plutusTx;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.scriptLocked;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.transferTx;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.v3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * M-GOD2 measurement harness (rule 8: measure before and after). Not a gate: it prints numbers and
 * asserts nothing about them. Run with {@code BEAN_BENCH=1}:
 *
 * <pre>{@code
 * BEAN_BENCH=1 nix develop -c gradle --no-daemon --rerun-tasks :ledger-conway:test \
 *   --tests '*MempoolPhase2MonitorBench' -i | grep BENCH
 * }</pre>
 *
 * <ol>
 *   <li><b>admit</b> — wall time of one Plutus admission for a budget-exhausting script at the
 *       mainnet {@code maxTxExUnits} (16.5M mem, 10G steps). Before M-GOD2 the mempool monitor is
 *       held for all of it.
 *   <li><b>prune-stall</b> — the latency of the adopt path's {@code pruneConfirmed}, started while
 *       another thread's admission is inside the CEK.
 *   <li><b>hot path</b> — ns per admission of script-free transfers and of a trivially passing
 *       Plutus spend, sequential, after warm-up.
 * </ol>
 */
@EnabledIfEnvironmentVariable(named = "BEAN_BENCH", matches = "1")
final class MempoolPhase2MonitorBench {

  private static final long MAINNET_MEM = 16_500_000L;
  private static final long MAINNET_STEPS = 10_000_000_000L;
  private static final int REPS = 20;

  @Test
  void measure() throws Exception {
    heavy("omega", Phase2AdmitFixture.OMEGA);
    heavy("sha-loop", Phase2AdmitFixture.SHA_LOOP);
    for (int round = 0; round < 3; round++) {
      hotPathTransfers(20_000);
      hotPathPassingPlutus(4_000);
    }
  }

  private static void heavy(String name, String program) throws Exception {
    WitnessSet.PlutusScript script = v3(program);
    Transaction.Input in = input(0x51, 0);
    Transaction.Input collateral = input(0xCC, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, scriptLocked(script, 5_000_000L));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    byte[] tx = plutusTx(in, collateral, 5_000_000L, script, MAINNET_MEM, MAINNET_STEPS);

    for (int i = 0; i < 5; i++) {
      mempool.admit(tx); // warm-up; rejected (budget exhausted), so nothing is held
    }
    long[] admit = new long[REPS];
    for (int i = 0; i < REPS; i++) {
      long t0 = System.nanoTime();
      Mempool.Result r = mempool.admit(tx);
      admit[i] = System.nanoTime() - t0;
      if (!(r instanceof Mempool.Rejected)) {
        throw new AssertionError("expected budget exhaustion, got " + r);
      }
    }
    report(name + " admit", admit);

    long[] stall = new long[REPS];
    for (int i = 0; i < REPS; i++) {
      Thread admitter = new Thread(() -> mempool.admit(tx), "bench-admitter");
      admitter.start();
      boolean seen = false;
      while (!seen && admitter.isAlive()) {
        seen = inCek(admitter);
      }
      if (!seen) {
        i--; // the stack probe missed this admission's CEK; take the sample again
        continue;
      }
      long t0 = System.nanoTime();
      mempool.pruneConfirmed(List.of(), 1L);
      stall[i] = System.nanoTime() - t0;
      admitter.join();
    }
    report(name + " prune-stall", stall);

    // Flood: FLOODERS threads re-submit the heavy tx back to back (the Plutus-flood shape) while
    // this thread times the adopt path's prune.
    java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.atomic.AtomicLong admits = new java.util.concurrent.atomic.AtomicLong();
    List<Thread> flooders = new ArrayList<>();
    for (int f = 0; f < FLOODERS; f++) {
      Thread t =
          new Thread(
              () -> {
                while (!stop.get()) {
                  mempool.admit(tx);
                  admits.incrementAndGet();
                }
              },
              "bench-flooder-" + f);
      t.start();
      flooders.add(t);
    }
    Thread.sleep(200); // let the flood reach steady state (measurement only, not a race proof)
    long[] floodStall = new long[FLOOD_PRUNES];
    long a0 = admits.get();
    long w0 = System.nanoTime();
    for (int i = 0; i < FLOOD_PRUNES; i++) {
      long t0 = System.nanoTime();
      mempool.pruneConfirmed(List.of(), 1L);
      floodStall[i] = System.nanoTime() - t0;
      Thread.sleep(5);
    }
    double seconds = (System.nanoTime() - w0) / 1e9;
    long admitted = admits.get() - a0;
    stop.set(true);
    for (Thread t : flooders) {
      t.join();
    }
    report(name + " flood(" + FLOODERS + ") prune-stall", floodStall);
    System.out.printf(
        Locale.ROOT, "BENCH %s flood(%d) admits/s: %.0f%n", name, FLOODERS, admitted / seconds);
  }

  private static final int FLOODERS = 4;
  private static final int FLOOD_PRUNES = 100;

  private static void hotPathTransfers(int n) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    List<byte[]> txs = new ArrayList<>(2 * n);
    for (int i = 0; i < 2 * n; i++) {
      Transaction.Input in = new Transaction.Input(idOf(i), 0);
      utxo.put(in, UtxoEntry.ofCoin(2_000_000L));
      txs.add(transferTx(in, 2_000_000L));
    }
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    for (int i = 0; i < n; i++) {
      mempool.admit(txs.get(i)); // warm-up half
    }
    long t0 = System.nanoTime();
    for (int i = n; i < 2 * n; i++) {
      mempool.admit(txs.get(i));
    }
    long per = (System.nanoTime() - t0) / n;
    System.out.printf(
        Locale.ROOT,
        "BENCH transfer admit: %d ns/admit over %d (held %d)%n",
        per,
        n,
        mempool.size());
  }

  private static void hotPathPassingPlutus(int n) {
    WitnessSet.PlutusScript script = v3(Phase2AdmitFixture.PASS);
    Transaction.Input collateral = input(0xCC, 1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    List<byte[]> txs = new ArrayList<>(2 * n);
    for (int i = 0; i < 2 * n; i++) {
      Transaction.Input in = new Transaction.Input(idOf(1_000_000 + i), 0);
      utxo.put(in, scriptLocked(script, 2_000_000L));
      txs.add(plutusTx(in, collateral, 2_000_000L, script, 1_000_000L, 1_000_000L));
    }
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);
    for (int i = 0; i < n; i++) {
      mempool.admit(txs.get(i));
    }
    long t0 = System.nanoTime();
    for (int i = n; i < 2 * n; i++) {
      mempool.admit(txs.get(i));
    }
    long per = (System.nanoTime() - t0) / n;
    System.out.printf(
        Locale.ROOT,
        "BENCH passing-plutus admit: %d ns/admit over %d (held %d)%n",
        per,
        n,
        mempool.size());
  }

  /** Whether {@code t} is currently executing inside the CEK machine. */
  static boolean inCek(Thread t) {
    for (StackTraceElement e : t.getStackTrace()) {
      if (e.getClassName().startsWith("com.zw3rk.bean.plutus.")) {
        return true;
      }
    }
    return false;
  }

  private static byte[] idOf(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) 0x7E;
    id[28] = (byte) (i >>> 24);
    id[29] = (byte) (i >>> 16);
    id[30] = (byte) (i >>> 8);
    id[31] = (byte) i;
    return id;
  }

  private static void report(String what, long[] nanos) {
    long[] s = nanos.clone();
    Arrays.sort(s);
    System.out.printf(
        Locale.ROOT,
        "BENCH %s: p50=%.2f ms max=%.2f ms (n=%d)%n",
        what,
        s[s.length / 2] / 1e6,
        s[s.length - 1] / 1e6,
        s.length);
  }
}

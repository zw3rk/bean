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
 * PRUNE-NESTED-REBUILD measurement. After a pparams change the adopt path's {@code pruneConfirmed}
 * reaches the full Plutus rebuild through {@code setProtocolParams}, which withholds the forge
 * until that rebuild commits. This bench times that withhold (arm to release) and how long a
 * mempool read blocks once the call is inside the evaluator. Not a gate: it prints numbers and
 * asserts nothing about them.
 *
 * <pre>{@code
 * BEAN_BENCH=1 nix develop -c gradle --no-daemon --rerun-tasks :ledger-conway:test \
 *   --tests '*MempoolPruneConfirmedMonitorBench' -i
 * }</pre>
 */
@EnabledIfEnvironmentVariable(named = "BEAN_BENCH", matches = "1")
final class MempoolPruneConfirmedMonitorBench {

  private static final long MAINNET_MEM = 16_500_000L;
  private static final long MAINNET_STEPS = 10_000_000_000L;
  private static final int REPS = 7;

  /** Counts {@code n} down to 0, then returns unit: CPU work that passes. */
  private static String countdown(int n) {
    String loop =
        "(lam self (lam n (force [[[(force (builtin ifThenElse)) [[(builtin lessThanEqualsInteger)"
            + " n] (con integer 0)]] (delay (con unit ()))] (delay [[self self] [[(builtin"
            + " subtractInteger) n] (con integer 1)]])])))";
    return "(program 1.0.0 (lam ctx [(lam l [[l l] (con integer " + n + ")]) " + loop + "]))";
  }

  @Test
  void measure() throws Exception {
    int iterations = Integer.getInteger("bench.countdown", 5_000);
    WitnessSet.PlutusScript script = v3(countdown(iterations));
    for (int held : new int[] {1, 10, 40}) {
      pruneAfterPparamsChange(script, iterations, held);
    }
  }

  private static void pruneAfterPparamsChange(
      WitnessSet.PlutusScript script, int iterations, int held) throws Exception {
    long[] window = new long[REPS];
    long[] stall = new long[REPS];
    for (int i = 0; i < REPS; i++) {
      Fixture f = fixture(script, held, 0x300 + i * held);
      long[] w = new long[1];
      // setProtocolParams arms the withhold and releases it when its rebuild commits. That call
      // is how long a producer forges empty after a pparams change.
      Thread updater =
          new Thread(
              () -> {
                long t0 = System.nanoTime();
                f.mempool.setProtocolParams(new ProtocolParams(0, 0));
                w[0] = System.nanoTime() - t0;
              },
              "bench-withhold");
      updater.start();
      stall[i] = readWhileInEvaluator(f.mempool, updater);
      updater.join();
      window[i] = w[0];
      if (f.mempool.forgeRebuildPending()) {
        throw new AssertionError("fixture: the withhold did not release");
      }
      if (f.mempool.size() != held) {
        throw new AssertionError("fixture: rebuild dropped held txs: " + f.mempool.size());
      }
    }
    report("withhold countdown=" + iterations + " held=" + held + " window", window);
    report("withhold countdown=" + iterations + " held=" + held + " read-stall", stall);
  }

  /** Time {@code currentSlot} once {@code worker} is inside the evaluator; -1 if it never is. */
  private static long readWhileInEvaluator(Mempool mempool, Thread worker) {
    while (worker.isAlive()) {
      if (Phase2AdmitFixture.inEvaluator(worker)) {
        long t0 = System.nanoTime();
        mempool.currentSlot();
        return System.nanoTime() - t0;
      }
    }
    return -1;
  }

  private record Fixture(Mempool mempool) {}

  private static Fixture fixture(WitnessSet.PlutusScript script, int held, int salt) {
    Transaction.Input collateral = input(0xCC, 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    List<byte[]> txs = new ArrayList<>(held);
    for (int i = 0; i < held; i++) {
      Transaction.Input in = new Transaction.Input(idOf(salt + i), 0);
      utxo.put(in, scriptLocked(script, 2_000_000L));
      txs.add(plutusTx(in, collateral, 2_000_000L, script, MAINNET_MEM, MAINNET_STEPS));
    }
    Mempool mempool = new Mempool(utxo, Phase2AdmitFixture.FREE, -1, 1L << 26);
    mempool.setPhase2Enforce(true);
    for (byte[] tx : txs) {
      Mempool.Result r = mempool.admit(tx);
      if (!(r instanceof Mempool.Accepted)) {
        throw new AssertionError("fixture: the countdown tx must pass and be held: " + r);
      }
    }
    return new Fixture(mempool);
  }

  private static byte[] idOf(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) 0x5E;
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

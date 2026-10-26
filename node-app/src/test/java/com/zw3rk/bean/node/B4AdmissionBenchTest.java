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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B4 step 2: the local A/B behind the default-on decision. NOT a regression: it only runs when the
 * environment variable {@code B4_BENCH} is set, and writes its table to {@code B4_BENCH_OUT} (or
 * stdout). Variants are interleaved round by round (A B C A B C ...) so drift hits all alike; the
 * first {@code WARM} rounds are discarded; each round admits the same signed corpus into a fresh
 * armed mempool, one thread, so the pool size is the same in every round.
 *
 * <p>Per variant it reports the admission wall time per tx (mean of the round means, with the min
 * and max round mean; p50 and p99 of the pooled per-tx times) and, for a shadow, the shadow's own
 * accounting of the admission-thread cost ({@code enqueue_nanos / offered}), which does not depend
 * on the noise of the surrounding admission (an Ed25519 verification dominates each admit).
 */
final class B4AdmissionBenchTest {

  private static final int TXS = Integer.getInteger("b4.txs", 20_000);
  private static final int ROUNDS = Integer.getInteger("b4.rounds", 24);
  private static final int WARM = 6;
  private static final int POOL = Integer.getInteger("b4.pool", 500);

  private record Corpus(Map<Transaction.Input, UtxoEntry> utxo, List<byte[]> txs) {}

  private static Corpus corpus(int n) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>(n * 2);
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      Transaction.Input in =
          new Transaction.Input(
              com.zw3rk.bean.crypto.Blake2b.hash256(
                  java.nio.ByteBuffer.allocate(4).putInt(i).array()),
              0);
      utxo.put(
          in,
          new UtxoEntry(
              5_000_000,
              com.zw3rk.bean.ledger.conway.Credential.keyHash(B4Rig.KEY_HASH),
              com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));
      txs.add(B4Rig.pay(in, 200_000, 1_000_000 + i % 1000, 3_800_000 - i % 1000));
    }
    return new Corpus(utxo, txs);
  }

  /** A named way to attach (or not) the shadow to a fresh mempool. */
  private interface Variant {
    String name();

    /** Attach to a fresh mempool, reusing {@code existing} (one shadow per round). */
    MempoolParamShadow attach(Mempool mempool, MempoolParamShadow existing) throws Exception;
  }

  private static Variant variant(String name, MempoolParamShadow.Evaluator ev) {
    return new Variant() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public MempoolParamShadow attach(Mempool mempool, MempoolParamShadow existing)
          throws Exception {
        if (ev == null) {
          return null;
        }
        MempoolParamShadow s =
            existing != null
                ? existing
                : new MempoolParamShadow(
                    B4Rig.b1State(),
                    slot -> slot / 21_600,
                    ev,
                    name,
                    1,
                    MempoolParamShadow.QUEUE_CAP);
        mempool.setParamShadow(s);
        return s;
      }
    };
  }

  static List<Variant> variants() {
    List<Variant> vs = new ArrayList<>();
    vs.add(variant("off", null));
    vs.add(variant("off2", null)); // A/A control: the same as off, to show the noise floor
    vs.add(variant("noop", MempoolParamShadow.Evaluator.NOOP));
    vs.add(
        variant(
            "full",
            new MempoolParamShadow.Evaluator() {
              private final com.zw3rk.bean.ledger.conway.ParamRuleProbe probe =
                  new com.zw3rk.bean.ledger.conway.ParamRuleProbe(0);

              @Override
              public com.zw3rk.bean.ledger.conway.ParamRuleOutcome evaluate(
                  com.zw3rk.bean.ledger.conway.ParamShadow.Sample sample,
                  com.zw3rk.bean.ledger.conway.ProtocolParams b1) {
                return probe.evaluate(sample, b1);
              }
            }));
    return vs;
  }

  @Test
  void bench() throws Exception {
    assumeTrue(System.getenv("B4_BENCH") != null, "set B4_BENCH=1 to run the local A/B");
    Corpus c = corpus(TXS);
    List<Variant> vs = variants();
    int n = vs.size();
    double[][] roundMean = new double[n][ROUNDS]; // variant x round, nanoseconds per tx
    long[][] pooled = new long[n][(ROUNDS - WARM) * TXS];
    double[][] shadowSide = new double[n][3];
    for (int round = 0; round < ROUNDS; round++) {
      // Rotate the order each round so no variant always runs first or last.
      for (int k = 0; k < n; k++) {
        int vi = (k + round) % n;
        Variant v = vs.get(vi);
        System.gc();
        MempoolParamShadow shadow = null;
        long[] per = new long[TXS];
        long total = 0;
        Mempool mempool = null;
        for (int i = 0; i < TXS; i++) {
          if (i % POOL == 0) {
            // A fresh pool every POOL txs: admission republishes the forge snapshot, which is
            // O(held txs), so a pool that grows to TXS would measure that, not the shadow.
            mempool = B4Rig.armed(new HashMap<>(c.utxo()), 1L << 30);
            shadow = v.attach(mempool, shadow);
          }
          byte[] tx = c.txs().get(i);
          long t0 = System.nanoTime();
          mempool.admit(tx, true);
          per[i] = System.nanoTime() - t0;
          total += per[i];
        }
        if (shadow != null) {
          shadow.drainForTesting();
        }
        roundMean[vi][round] = total / (double) TXS;
        if (round >= WARM) {
          System.arraycopy(per, 0, pooled[vi], (round - WARM) * TXS, TXS);
          if (shadow != null) {
            Map<String, Long> m = shadow.countsForTesting();
            shadowSide[vi][0] += shadow.enqueueNanosForTesting();
            shadowSide[vi][1] += m.get("offered");
            shadowSide[vi][2] += shadow.evalNanosForTesting();
            if (m.get("dropped") != 0) {
              System.out.println("DROPPED " + m.get("dropped") + " in " + v.name());
            }
          }
        }
        if (shadow != null) {
          shadow.close();
        }
      }
    }
    StringBuilder out = new StringBuilder();
    out.append(
        String.format(
            "B4 local A/B: %d txs/round in pools of %d, %d rounds (%d warm discarded), one"
                + " admission thread, variant order rotated each round, GC before each run%n",
            TXS, POOL, ROUNDS, WARM));
    out.append(
        String.format(
            "%-6s %9s %9s %9s %9s %9s %9s %9s %12s %12s %12s%n",
            "var",
            "p50 us",
            "p90 us",
            "p99 us",
            "med-rnd",
            "min-rnd",
            "max-rnd",
            "mean us",
            "d-med us",
            "d-min us",
            "d-max us"));
    out.append(
        "       (d-* = per-round mean minus the 'off' mean of the SAME round: median, min, max)\n");
    for (int vi = 0; vi < n; vi++) {
      long[] all = pooled[vi].clone();
      Arrays.sort(all);
      double[] rm = Arrays.copyOfRange(roundMean[vi], WARM, ROUNDS);
      double[] diff = new double[ROUNDS - WARM];
      for (int r = WARM; r < ROUNDS; r++) {
        diff[r - WARM] = roundMean[vi][r] - roundMean[0][r];
      }
      double[] sorted = rm.clone();
      Arrays.sort(sorted);
      double[] sd = diff.clone();
      Arrays.sort(sd);
      out.append(
          String.format(
              "%-6s %9.1f %9.1f %9.1f %9.1f %9.1f %9.1f %9.1f %12.2f %12.2f %12.2f%n",
              vs.get(vi).name(),
              all[all.length / 2] / 1000.0,
              all[(int) (all.length * 0.90)] / 1000.0,
              all[(int) (all.length * 0.99)] / 1000.0,
              sorted[sorted.length / 2] / 1000,
              sorted[0] / 1000,
              sorted[sorted.length - 1] / 1000,
              Arrays.stream(rm).average().orElse(0) / 1000,
              sd[sd.length / 2] / 1000,
              sd[0] / 1000,
              sd[sd.length - 1] / 1000));
    }
    out.append(String.format("%nshadow's own accounting (all measured rounds):%n"));
    for (int vi = 0; vi < n; vi++) {
      double[] sh = shadowSide[vi];
      if (sh[1] > 0) {
        out.append(
            String.format(
                "%-6s admission-thread ns per offered tx: %.0f   worker ns per tx: %.0f   offered:"
                    + " %.0f%n",
                vs.get(vi).name(), sh[0] / sh[1], sh[2] / sh[1], sh[1]));
      }
    }
    String path = System.getenv("B4_BENCH_OUT");
    if (path != null) {
      Files.writeString(Path.of(path), out.toString());
    }
    System.out.println(out);
  }
}

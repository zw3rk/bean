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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ParamShadow;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * B4 (count only): attaching the parameter shadow must not change a single admission verdict or the
 * mempool's state. The same corpus (valid, invalid, below-min-ada, double spend, missing input,
 * unbalanced, malformed, a resubmission and a Plutus transaction) is admitted with the shadow off,
 * on with the no-op evaluator, and on with the full probe; every verdict, the held ids in order and
 * the byte size must be identical. Also: a failing or saturated observer cannot change a verdict.
 */
final class Regression_b4_mempool_param_shadow_verdicts {

  private final List<MempoolParamShadow> toClose = new ArrayList<>();

  @AfterEach
  void close() {
    toClose.forEach(MempoolParamShadow::close);
    toClose.clear();
    MempoolParamShadow.resetForTesting();
  }

  /** One admission corpus, in order. The funding UTxO is the same for every variant. */
  private record Corpus(
      Map<Transaction.Input, UtxoEntry> utxo, List<String> names, List<byte[]> txs) {}

  private static Corpus corpus() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    List<String> names = new ArrayList<>();
    List<byte[]> txs = new ArrayList<>();
    Transaction.Input f0 = B4Rig.fund(utxo, 0, 5_000_000);
    Transaction.Input f1 = B4Rig.fund(utxo, 1, 5_000_000);
    Transaction.Input f2 = B4Rig.fund(utxo, 2, 5_000_000);
    Transaction.Input f3 = B4Rig.fund(utxo, 3, 5_000_000);
    Transaction.Input coll = B4Rig.fund(utxo, 4, 6_000_000);
    Transaction.Input script = B4Rig.fundScript(utxo, 0, 5_000_000);
    Transaction.Input missing = new Transaction.Input(B4Rig.filled(32, 0x77), 3);

    byte[] valid = B4Rig.pay(f0, 200_000, 4_800_000);
    names.add("valid");
    txs.add(valid);
    names.add("double-spend-of-valid");
    txs.add(B4Rig.pay(f0, 250_000, 4_750_000));
    names.add("below-min-ada");
    txs.add(B4Rig.pay(f1, 200_000, 500_000, 4_300_000));
    names.add("fee-too-small");
    txs.add(B4Rig.pay(f2, 1, 4_999_999));
    names.add("missing-input");
    txs.add(B4Rig.pay(missing, 200_000, 4_800_000));
    names.add("unbalanced");
    txs.add(B4Rig.pay(f3, 200_000, 1_000_000));
    names.add("malformed");
    txs.add(new byte[] {(byte) 0x84, 0x01, 0x02});
    names.add("resubmission-of-valid");
    txs.add(valid);
    names.add("plutus");
    txs.add(B4Rig.plutusSpend(script, 5_000_000, coll, 700_000, 1_000_000, 1_000_000, null, 12));
    return new Corpus(utxo, names, txs);
  }

  /** Verdicts and the state they leave. */
  private record Outcome(
      List<String> verdicts,
      List<String> heldIds,
      long bytes,
      int size,
      List<String> workingView,
      List<String> forgeIds) {}

  /**
   * The resolved {@code working} entry of every corpus input and of every output index 0..3 of
   * every corpus transaction: a seam that spent or put anything in the working overlay shows here.
   */
  @SuppressWarnings("unchecked")
  private static List<String> workingView(Mempool mempool, Corpus c) throws Exception {
    java.lang.reflect.Field f = Mempool.class.getDeclaredField("working");
    f.setAccessible(true);
    Map<Transaction.Input, UtxoEntry> working = (Map<Transaction.Input, UtxoEntry>) f.get(mempool);
    List<Transaction.Input> keys = new ArrayList<>(c.utxo().keySet());
    for (byte[] cbor : c.txs()) {
      try {
        Transaction t = Mempool.Tx.decode(cbor, 12).transaction();
        for (int i = 0; i < 4; i++) {
          keys.add(new Transaction.Input(t.txId(), i));
        }
      } catch (RuntimeException malformed) {
        // the malformed corpus entry has no id
      }
    }
    List<String> view = new ArrayList<>();
    for (Transaction.Input in : keys) {
      UtxoEntry e = working.get(in);
      view.add(
          HexFormat.of().formatHex(in.txId())
              + "#"
              + in.index()
              + "="
              + (e == null ? "absent" : e.coin() + "/" + e.paymentCredential()));
    }
    java.util.Collections.sort(view);
    return view;
  }

  private Outcome run(Corpus c, MempoolParamShadow shadow, ParamShadow raw, boolean local)
      throws Exception {
    Mempool mempool = B4Rig.armed(new HashMap<>(c.utxo()), 1 << 22);
    if (shadow != null) {
      mempool.setParamShadow(shadow);
    } else if (raw != null) {
      mempool.setParamShadow(raw);
    }
    List<String> verdicts = new ArrayList<>();
    for (byte[] tx : c.txs()) {
      verdicts.add(B4Rig.describe(mempool.admit(tx, local)));
    }
    if (shadow != null) {
      shadow.drainForTesting();
    }
    List<String> held = new ArrayList<>();
    for (byte[] id : mempool.txIds()) {
      held.add(HexFormat.of().formatHex(id));
    }
    List<String> forge = new ArrayList<>();
    for (Mempool.Tx t : mempool.forgeSnapshot()) {
      forge.add(HexFormat.of().formatHex(t.transaction().txId()));
    }
    return new Outcome(
        verdicts, held, mempool.byteSize(), mempool.size(), workingView(mempool, c), forge);
  }

  private MempoolParamShadow shadow(MempoolParamShadow.Evaluator ev, String name, int cap)
      throws Exception {
    MempoolParamShadow s =
        new MempoolParamShadow(B4Rig.b1State(), slot -> slot / 21_600, ev, name, 1, cap);
    toClose.add(s);
    return s;
  }

  @Test
  void theNoOpShadowChangesNoVerdictAndNoState() throws Exception {
    Corpus c = corpus();
    Outcome off = run(c, null, null, true);
    assertEquals(c.txs().size(), off.verdicts().size());
    // The corpus is meaningful: the valid ones are admitted, the invalid ones are not.
    assertTrue(off.verdicts().get(0).startsWith("ACCEPTED"), off.verdicts().get(0));
    assertTrue(off.verdicts().get(2).startsWith("ACCEPTED"), "below-min-ada: G admits it");
    assertTrue(off.verdicts().get(3).startsWith("REJECTED"), off.verdicts().get(3));
    assertTrue(off.verdicts().get(4).startsWith("REJECTED"), off.verdicts().get(4));
    assertTrue(off.verdicts().get(5).startsWith("REJECTED"), off.verdicts().get(5));

    assertTrue(
        off.workingView().stream().anyMatch(l -> l.contains("=4800000/")),
        "the working view holds the admitted tx's output: " + off.workingView());
    assertTrue(off.workingView().stream().anyMatch(l -> l.endsWith("=absent")), "and spent inputs");
    MempoolParamShadow noop = shadow(MempoolParamShadow.Evaluator.NOOP, "noop", 4096);
    Outcome on = run(c, noop, null, true);
    assertEquals(off, on, "verdicts and state with the no-op shadow");
    // Verdicts that reach validate produce exactly one sample; malformed and the duplicate fast
    // path produce none.
    Map<String, Long> counts = noop.countsForTesting();
    assertEquals(0L, counts.get("dropped"));
    assertEquals(0L, counts.get("errors"));
    long reachedValidate = c.txs().size() - 2; // malformed, resubmission
    assertEquals(reachedValidate, counts.get("offered"), counts.toString());
  }

  @Test
  void theFullProbeShadowChangesNoVerdictAndNoStateAndCountsTheDifferences() throws Exception {
    Corpus c = corpus();
    Outcome off = run(c, null, null, true);
    com.zw3rk.bean.ledger.conway.ParamRuleProbe probe =
        new com.zw3rk.bean.ledger.conway.ParamRuleProbe(0);
    MempoolParamShadow full = shadow(probe::evaluate, "full", 4096);
    Outcome on = run(c, full, null, true);
    assertEquals(off, on, "verdicts and state with the full probe");
    Map<String, Long> counts = full.countsForTesting();
    assertEquals(0L, counts.get("dropped"), counts.toString());
    assertEquals(0L, counts.get("errors"), counts.toString());
    // The below-min-ada transaction is admitted today and fails min-UTxO under B1; nothing else
    // in the corpus is a difference (the valid ones pass, the invalid ones are rejected by rules
    // that fail under G and B1 alike).
    assertEquals(1L, counts.get("would_reject_min_utxo"), counts.toString());
  }

  /**
   * The offered Plutus transaction yields ONE sample although admission decides it in two passes.
   */
  @Test
  void aPlutusTransactionIsOneSample() throws Exception {
    Corpus c = corpus();
    Mempool mempool = B4Rig.armed(new HashMap<>(c.utxo()), 1 << 22);
    List<ParamShadow.Sample> seen = new ArrayList<>();
    mempool.setParamShadow(seen::add);
    String v = B4Rig.describe(mempool.admit(c.txs().get(c.names().indexOf("plutus")), true));
    assertEquals(1, seen.size(), "one sample for the decided verdict (" + v + ")");
    assertEquals(v.startsWith("ACCEPTED"), seen.get(0).admitted());
    assertTrue(seen.get(0).localOrigin());
    assertEquals(
        2,
        seen.get(0).resolved().size(),
        "a redeemer-bearing tx carries its spend and collateral entries, captured before the"
            + " verdict");
  }

  @Test
  void aThrowingObserverCannotChangeAVerdict() throws Exception {
    Corpus c = corpus();
    Outcome off = run(c, null, null, false);
    Outcome throwing =
        run(
            c,
            null,
            s -> {
              throw new IllegalStateException("observer failure");
            },
            false);
    assertEquals(off, throwing);
  }

  @Test
  void aSaturatedQueueDropsAndCountsButChangesNoVerdict() throws Exception {
    Corpus c = corpus();
    Outcome off = run(c, null, null, true);
    CountDownLatch release = new CountDownLatch(1);
    MempoolParamShadow stuck =
        shadow(
            (sample, b1) -> {
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return com.zw3rk.bean.ledger.conway.ParamRuleOutcome.clean();
            },
            "stuck",
            2);
    Mempool mempool = B4Rig.armed(new HashMap<>(c.utxo()), 1 << 22);
    mempool.setParamShadow(stuck);
    List<String> verdicts = new ArrayList<>();
    for (byte[] tx : c.txs()) {
      verdicts.add(B4Rig.describe(mempool.admit(tx, true)));
    }
    assertEquals(off.verdicts(), verdicts, "a full queue never changes a verdict");
    assertTrue(stuck.countsForTesting().get("dropped") > 0, stuck.countsForTesting().toString());
    release.countDown();
    stuck.drainForTesting();
  }

  @Test
  void noSampleWithoutFullValidationOrForACapacityRejection() throws Exception {
    // Relaxed mempool: no validator, no sample.
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    List<ParamShadow.Sample> seen = new ArrayList<>();
    relaxed.setParamShadow(seen::add);
    Corpus c = corpus();
    relaxed.admit(c.txs().get(0), true);
    assertTrue(seen.isEmpty(), "relaxed mode produces no sample");

    // A byte budget smaller than the transaction: rejected before validate.
    Mempool tiny = B4Rig.armed(new HashMap<>(c.utxo()), 64);
    tiny.setParamShadow(seen::add);
    assertInstanceOf(Mempool.Rejected.class, tiny.admit(c.txs().get(0), true));
    assertTrue(seen.isEmpty(), "a capacity rejection produces no sample");
  }
}

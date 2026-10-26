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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ParamRuleProbe;
import com.zw3rk.bean.ledger.conway.ParamShadow;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * B4 (count only), on the live magic-164 genesis files: each case admits a transaction into the
 * from-genesis mempool (G: the parameters the live node runs on) and asserts BOTH what the mempool
 * decided and what the shadow counted under B1's enacted parameters. For the cases that count a
 * rule, the same transaction is then offered to a mempool that runs on B1 and must be REJECTED: the
 * count is a prediction of the flip, and this checks it.
 */
final class Regression_b4_mempool_param_count {

  private final List<MempoolParamShadow> toClose = new ArrayList<>();
  private GenesisParamState state;
  private ProtocolParams b1;

  @AfterEach
  void close() {
    toClose.forEach(MempoolParamShadow::close);
    toClose.clear();
    MempoolParamShadow.resetForTesting();
  }

  private ProtocolParams b1() throws Exception {
    if (b1 == null) {
      state = B4Rig.b1State();
      b1 = SnapshotLoader.protocolParamsFromArray(state.enactedArrayFor(0));
    }
    return b1;
  }

  private MempoolParamShadow shadow(MempoolParamShadow.Evaluator ev) throws Exception {
    b1();
    MempoolParamShadow s =
        new MempoolParamShadow(state, slot -> slot / 21_600, ev, "probe", 1, 4096);
    toClose.add(s);
    return s;
  }

  private static MempoolParamShadow.Evaluator probe() {
    ParamRuleProbe p = new ParamRuleProbe(0);
    return p::evaluate;
  }

  private record Admitted(Mempool.Result result, Map<String, Long> counts, MempoolParamShadow s) {}

  /** Admit {@code txs} in order into a G mempool with the probe shadow; the last result is kept. */
  private Admitted admit(Map<Transaction.Input, UtxoEntry> utxo, boolean local, byte[]... txs)
      throws Exception {
    MempoolParamShadow s = shadow(probe());
    Mempool mempool = B4Rig.armed(new HashMap<>(utxo), 1 << 22);
    mempool.setParamShadow(s);
    Mempool.Result last = null;
    for (byte[] tx : txs) {
      last = mempool.admit(tx, local);
    }
    s.drainForTesting();
    return new Admitted(last, s.countsForTesting(), s);
  }

  /** The same transaction on a mempool that runs on B1. */
  private Mempool.Result onB1(Map<Transaction.Input, UtxoEntry> utxo, byte[] tx) throws Exception {
    Mempool mempool = B4Rig.armed(new HashMap<>(utxo), 1 << 22);
    mempool.setProtocolParams(b1());
    return mempool.admit(tx, true);
  }

  /** The counts that say a rule failed: every would_* key. */
  private static Map<String, Long> wouldCounts(Map<String, Long> counts) {
    Map<String, Long> out = new TreeMap<>();
    counts.forEach(
        (k, v) -> {
          if (k.startsWith("would_")) {
            out.put(k, v);
          }
        });
    return out;
  }

  private static void assertOnly(Map<String, Long> counts, String... rules) {
    Map<String, Long> expected = new TreeMap<>();
    for (String r : rules) {
      expected.put("would_reject_" + r, 1L);
    }
    if (rules.length > 0) {
      expected.put("would_reject_txs_local", 1L);
      expected.put("would_reject_txs_relayed", 0L);
    }
    Map<String, Long> actual = wouldCounts(counts);
    if (rules.length == 0) {
      actual.remove("would_reject_txs_local");
      actual.remove("would_reject_txs_relayed");
      assertEquals(Map.of(), actual, counts.toString());
      return;
    }
    actual.putIfAbsent("would_reject_txs_relayed", 0L);
    assertEquals(expected, actual, counts.toString());
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    return new HashMap<>();
  }

  // ------------------------------------------------------------------ T1 and T8, T9

  @Test
  void anOutputBelowMinAdaIsAdmittedTodayAndCounted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    byte[] tx = B4Rig.pay(f, 200_000, 500_000, 4_300_000);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G admits it: coinsPerUtxoByte is 0");
    assertOnly(a.counts(), "min_utxo");
    assertEquals(1L, a.counts().get("judged_local"));
    // The prediction: a mempool on B1 refuses exactly this transaction.
    Mempool.Rejected refused = assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
    assertTrue(refused.reason().contains("min-UTxO"), refused.reason());
    // The metric text says what is counted and carries the series.
    String text = a.s().prometheus();
    assertTrue(
        text.contains(
            "bean_mempool_param_shadow_would_reject_total{rule=\"min_utxo\",origin=\"local\"} 1"),
        text);
    assertTrue(text.contains("# HELP bean_mempool_param_shadow_would_reject_total Distinct txs"));
  }

  @Test
  void aRelayedTransactionIsCountedUnderTheRelayedOrigin() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    Admitted a = admit(u, false, B4Rig.pay(f, 200_000, 500_000, 4_300_000));
    assertEquals(1L, a.counts().get("would_reject_txs_relayed"));
    assertEquals(0L, a.counts().get("would_reject_txs_local"));
    assertEquals(1L, a.counts().get("judged_relayed"));
  }

  @Test
  void aValidTransactionIsJudgedAndNotCounted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    byte[] tx = B4Rig.pay(f, 200_000, 4_800_000);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result());
    assertOnly(a.counts());
    assertEquals(1L, a.counts().get("judged_local"));
    assertInstanceOf(Mempool.Accepted.class, onB1(u, tx), "and a B1 mempool admits it too");
  }

  @Test
  void aFeeBelowTheSizeFeeIsRejectedAndIsNotADifference() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    Admitted a = admit(u, true, B4Rig.pay(f, 1, 4_999_999));
    assertInstanceOf(Mempool.Rejected.class, a.result());
    assertOnly(a.counts()); // the size fee is a control: it fails under G and B1 alike
  }

  // ------------------------------------------------------------------ T2: the script fee

  @Test
  void aPlutusFeeThatCoversTheSizeFeeButNotTheScriptFeeIsCounted() throws Exception {
    ProtocolParams b = b1();
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 5_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    long mem = 5_000_000;
    long steps = 2_000_000_000L;
    byte[] sizing =
        B4Rig.plutusSpend(spent, 5_000_000, coll, 700_000, mem, steps, b.costModels(), 12);
    long size = B4Rig.minFeeSize(sizing);
    BigInteger sizeFee = b.minFeeExact(size, 0, BigInteger.ZERO, BigInteger.ZERO);
    BigInteger full = b.minFeeExact(size, 0, BigInteger.valueOf(mem), BigInteger.valueOf(steps));
    assertTrue(full.compareTo(sizeFee) > 0, "the script fee is positive under B1");

    long feeSizeOnly = sizeFee.longValueExact() + 1;
    byte[] short1 =
        B4Rig.plutusSpend(spent, 5_000_000, coll, feeSizeOnly, mem, steps, b.costModels(), 12);
    Admitted a = admit(u, true, short1);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G prices scripts at 0: " + a.result());
    assertOnly(a.counts(), "min_fee_script");
    Mempool.Rejected refused = assertInstanceOf(Mempool.Rejected.class, onB1(u, short1));
    assertTrue(refused.reason().contains("min-fee"), refused.reason());

    long feeFull = full.longValueExact() + 1_000;
    byte[] ok = B4Rig.plutusSpend(spent, 5_000_000, coll, feeFull, mem, steps, b.costModels(), 12);
    Admitted b2 = admit(u, true, ok);
    assertInstanceOf(Mempool.Accepted.class, b2.result());
    assertOnly(b2.counts());
  }

  // ------------------------------------------------------------------ T3: the reference-script
  // tier

  @Test
  void aTransactionBelowTheReferenceScriptTierIsCounted() throws Exception {
    ProtocolParams b = b1();
    int refBytes = 10_000;
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = new Transaction.Input(B4Rig.filled(32, 0x31), 0);
    u.put(
        f,
        new UtxoEntry(5_000_000, Credential.keyHash(B4Rig.KEY_HASH), MultiAsset.EMPTY, refBytes));
    byte[] sizing = B4Rig.pay(f, 400_000, 4_600_000);
    long size = B4Rig.minFeeSize(sizing);
    long sizeFee = b.minFeeExact(size, 0, BigInteger.ZERO, BigInteger.ZERO).longValueExact();
    BigInteger full = b.minFeeExact(size, refBytes, BigInteger.ZERO, BigInteger.ZERO);
    assertTrue(full.longValueExact() > sizeFee + 1_000, "the tier is positive: " + full);

    byte[] under = B4Rig.pay(f, sizeFee + 1_000, 5_000_000 - sizeFee - 1_000);
    Admitted a = admit(u, true, under);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G has no tier: " + a.result());
    assertOnly(a.counts(), "min_fee_refscript");
    assertInstanceOf(Mempool.Rejected.class, onB1(u, under));

    long fee = full.longValueExact() + 1_000;
    byte[] enough = B4Rig.pay(f, fee, 5_000_000 - fee);
    Admitted b2 = admit(u, true, enough);
    assertInstanceOf(Mempool.Accepted.class, b2.result());
    assertOnly(b2.counts());
  }

  // ------------------------------------------------------------------ T4: ExUnits per tx

  @Test
  void aTransactionAboveMaxTxExUnitsIsCounted() throws Exception {
    ProtocolParams b = b1();
    assertEquals(16_500_000L, b.maxTxExUnitsMem(), "the live maxTxExUnits");
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    byte[] tx =
        B4Rig.plutusSpend(
            spent, 10_000_000, coll, 3_000_000, 20_000_000, 1_000_000, b.costModels(), 12);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G skips the unset cap: " + a.result());
    assertOnly(a.counts(), "ex_units_tx");
    Mempool.Rejected refused = assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
    assertTrue(refused.reason().contains("maxTxExUnits"), refused.reason());
  }

  // ------------------------------------------------------------------ collateral

  @Test
  void collateralBelowThePercentageIsCounted() throws Exception {
    ProtocolParams b = b1();
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 5_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 500_000); // 150% of a 400k fee is 600k
    byte[] tx =
        B4Rig.plutusSpend(
            spent, 5_000_000, coll, 400_000, 1_000_000, 1_000_000, b.costModels(), 12);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G has percentage 0: " + a.result());
    assertOnly(a.counts(), "collateral_percent");
    assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
  }

  @Test
  void moreCollateralInputsThanTheMaximumAreCounted() throws Exception {
    ProtocolParams b = b1();
    assertEquals(3L, b.maxCollateralInputs());
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 5_000_000);
    Transaction.Input[] coll = {
      B4Rig.fund(u, 1, 1_000_000),
      B4Rig.fund(u, 2, 1_000_000),
      B4Rig.fund(u, 3, 1_000_000),
      B4Rig.fund(u, 4, 1_000_000)
    };
    byte[] tx =
        B4Rig.plutusSpend(
            spent, 5_000_000, coll, 400_000, 1_000_000, 1_000_000, b.costModels(), 12);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G skips an unset maximum: " + a.result());
    assertOnly(a.counts(), "collateral_inputs");
    assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
  }

  // ------------------------------------------------------------------ T7: script integrity

  @Test
  void aWrongScriptDataHashIsCountedOnlyOnceCostModelsAreReal() throws Exception {
    ProtocolParams b = b1();
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 5_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    byte[] wrong =
        B4Rig.plutusSpend(spent, 5_000_000, coll, 700_000, 1_000_000, 1_000_000, null, 12);
    Admitted a = admit(u, true, wrong);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G has no cost models: " + a.result());
    assertOnly(a.counts(), "script_integrity");
    assertInstanceOf(Mempool.Rejected.class, onB1(u, wrong));

    byte[] right =
        B4Rig.plutusSpend(
            spent, 5_000_000, coll, 700_000, 1_000_000, 1_000_000, b.costModels(), 12);
    Admitted ok = admit(u, true, right);
    assertInstanceOf(Mempool.Accepted.class, ok.result());
    assertOnly(ok.counts());
  }

  // ------------------------------------------------------------------ deposits

  @Test
  void aProposalWithAnIncorrectDepositIsCounted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    byte[] tx = B4Rig.payWithProposal(f, 200_000, 1, 4_799_999);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G has govActionDeposit 0: " + a.result());
    Map<String, Long> w = wouldCounts(a.counts());
    assertEquals(1L, w.get("would_reject_gov_proposal_deposit"), a.counts().toString());
    assertEquals(1L, w.get("would_reject_txs_local"));
    // The probe repeats one comparison of requireGovernanceProposals; a B1 mempool must agree.
    Mempool.Rejected refused = assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
    assertTrue(refused.reason().contains("proposal deposit"), refused.reason());
  }

  @Test
  void aDRepRegistrationWithAnIncorrectDepositIsCounted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    byte[] tx = B4Rig.payWithDRepRegistration(f, 200_000, 1, 4_799_999);
    Admitted a = admit(u, true, tx);
    assertInstanceOf(Mempool.Accepted.class, a.result(), "G has drepDeposit 0: " + a.result());
    Map<String, Long> w = wouldCounts(a.counts());
    assertEquals(1L, w.get("would_reject_drep_deposit"), a.counts().toString());
    assertInstanceOf(Mempool.Rejected.class, onB1(u, tx));
  }

  // ------------------------------------------------------------------ the shadow itself

  /** Replacing B1 by G in the harness must bring every difference to zero: the counts are B1's. */
  @Test
  void judgingUnderGInsteadOfB1CountsNothing() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    ParamRuleProbe p = new ParamRuleProbe(0);
    MempoolParamShadow s = shadow((sample, ignoredB1) -> p.evaluate(sample, sample.real()));
    Mempool mempool = B4Rig.armed(new HashMap<>(u), 1 << 22);
    mempool.setParamShadow(s);
    mempool.admit(B4Rig.pay(f, 200_000, 500_000, 4_300_000), true);
    s.drainForTesting();
    assertOnly(s.countsForTesting());
    assertEquals(1L, s.countsForTesting().get("judged_local"));
  }

  @Test
  void aResubmittedTxidIsCountedOnce() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    byte[] tx = B4Rig.pay(f, 200_000, 500_000, 4_300_000);
    List<ParamShadow.Sample> seen = new ArrayList<>();
    Mempool mempool = B4Rig.armed(new HashMap<>(u), 1 << 22);
    mempool.setParamShadow(seen::add);
    mempool.admit(tx, true);
    assertEquals(1, seen.size());
    MempoolParamShadow s = shadow(probe());
    s.offer(seen.get(0));
    s.offer(seen.get(0)); // the same id again, as after an eviction and a resubmission
    s.drainForTesting();
    assertEquals(1L, s.countsForTesting().get("would_reject_txs_local"));
    assertEquals(1L, s.countsForTesting().get("skipped_duplicate"));
  }

  @Test
  void cleanEpochsCountsEpochsWithTrafficAndResetsOnAWouldReject() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = utxo();
    List<ParamShadow.Sample> samples = new ArrayList<>();
    Mempool mempool = B4Rig.armed(new HashMap<>(u), 1 << 22);
    List<byte[]> txs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      Transaction.Input f = B4Rig.fund(u, i, 5_000_000);
      txs.add(
          i == 4
              ? B4Rig.pay(f, 200_000, 500_000, 4_300_000) // would reject
              : B4Rig.pay(f, 200_000, 4_800_000));
    }
    mempool = B4Rig.armed(new HashMap<>(u), 1 << 22);
    mempool.setParamShadow(samples::add);
    for (byte[] tx : txs) {
      mempool.admit(tx, true);
    }
    assertEquals(6, samples.size());
    MempoolParamShadow s = shadow(probe());
    long epochLen = 21_600;
    // epoch 0, 1, 2 clean; epoch 3 holds the would-reject; epochs 4 and 5 clean again.
    long[] epochOfSample = {0, 1, 2, 3, 3, 4};
    // sample 4 (index 4) is the would-reject; put it in epoch 3 with sample 3
    for (int i = 0; i < 6; i++) {
      ParamShadow.Sample o = samples.get(i);
      s.offer(
          new ParamShadow.Sample(
              o.tx(),
              o.real(),
              epochOfSample[i] * epochLen + 5,
              o.major(),
              o.networkId(),
              o.admitted(),
              o.rejectReason(),
              o.localOrigin(),
              o.refScriptsBytes(),
              o.resolved(),
              o.captureNanos()));
    }
    s.drainForTesting();
    // Closed by the arrival of the next epoch: 0,1,2 clean (3), epoch 3 dirty (0), then epoch 4 is
    // still open, so the gauge reads 0.
    assertEquals(0L, s.countsForTesting().get("clean_epochs"));
    // One more sample in epoch 5 closes epoch 4 (clean).
    Transaction.Input extra = B4Rig.fund(u, 9, 5_000_000);
    Mempool m2 = B4Rig.armed(new HashMap<>(u), 1 << 22);
    List<ParamShadow.Sample> more = new ArrayList<>();
    m2.setParamShadow(more::add);
    m2.admit(B4Rig.pay(extra, 200_000, 4_800_000), true);
    ParamShadow.Sample o = more.get(0);
    s.offer(
        new ParamShadow.Sample(
            o.tx(),
            o.real(),
            5 * epochLen + 5,
            o.major(),
            o.networkId(),
            o.admitted(),
            o.rejectReason(),
            o.localOrigin(),
            o.refScriptsBytes(),
            o.resolved(),
            0));
    s.drainForTesting();
    assertEquals(1L, s.countsForTesting().get("clean_epochs"), s.countsForTesting().toString());
    assertFalse(s.prometheus().isEmpty());
  }
}

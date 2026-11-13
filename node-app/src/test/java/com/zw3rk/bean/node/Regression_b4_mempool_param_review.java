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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ParamRule;
import com.zw3rk.bean.ledger.conway.ParamRuleOutcome;
import com.zw3rk.bean.ledger.conway.ParamRuleProbe;
import com.zw3rk.bean.ledger.conway.ParamShadow;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B4 review round: the verdict-keyed dedupe, the probe artefact, the unjudged branches and the
 * worker lifecycle.
 */
final class Regression_b4_mempool_param_review {

  @TempDir Path dir;
  private final List<MempoolParamShadow> toClose = new ArrayList<>();

  @AfterEach
  void close() {
    toClose.forEach(MempoolParamShadow::close);
    toClose.clear();
    MempoolParamShadow.resetForTesting();
  }

  private MempoolParamShadow shadow(
      GenesisParamState state, MempoolParamShadow.Evaluator ev, int sample) {
    MempoolParamShadow s =
        new MempoolParamShadow(state, slot -> slot / 21_600, ev, "test", sample, 4096);
    toClose.add(s);
    return s;
  }

  /** The sample the mempool offers for the below-min-ada payment (admitted by G). */
  private static ParamShadow.Sample belowMinAda() throws Exception {
    return belowMinAda(0);
  }

  private static ParamShadow.Sample belowMinAda(int n) throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input f = B4Rig.fund(u, n, 5_000_000);
    Mempool m = B4Rig.armed(u, 1 << 22);
    List<ParamShadow.Sample> seen = new ArrayList<>();
    m.setParamShadow(seen::add);
    m.admit(B4Rig.pay(f, 200_000, 500_000, 4_300_000), true);
    return seen.get(0);
  }

  private static ParamShadow.Sample with(
      ParamShadow.Sample o, boolean admitted, String reason, long refBytes) {
    return new ParamShadow.Sample(
        o.tx(),
        o.real(),
        o.slot(),
        o.major(),
        o.networkId(),
        admitted,
        reason,
        o.localOrigin(),
        refBytes,
        o.resolved(),
        o.captureNanos());
  }

  private static ParamRuleOutcome outcome(java.util.Set<ParamRule> g, java.util.Set<ParamRule> b1) {
    Map<ParamRule, String> gd = new EnumMap<>(ParamRule.class);
    Map<ParamRule, String> bd = new EnumMap<>(ParamRule.class);
    g.forEach(r -> gd.put(r, "g-says-" + r.label()));
    b1.forEach(r -> bd.put(r, "b1-says-" + r.label()));
    return new ParamRuleOutcome(g, b1, bd, gd, null);
  }

  private static java.util.Set<ParamRule> rules(ParamRule... r) {
    return r.length == 0 ? EnumSet.noneOf(ParamRule.class) : EnumSet.copyOf(List.of(r));
  }

  /** A child rejected before its parent landed and admitted after it: two verdicts, both judged. */
  @Test
  void rejectedThenAdmittedIsJudgedTwiceAndCountedOncePerVerdict() throws Exception {
    ParamShadow.Sample admitted = belowMinAda();
    MempoolParamShadow s = shadow(B4Rig.b1State(), probeEvaluator(), 1);
    s.offer(with(admitted, false, "BadInputsUTxO", admitted.refScriptsBytes()));
    s.offer(admitted);
    s.offer(admitted); // the same verdict again: a duplicate
    s.drainForTesting();
    Map<String, Long> c = s.countsForTesting();
    assertEquals(2L, c.get("judged_local"), c.toString());
    assertEquals(1L, c.get("would_reject_txs_local"), "the admitted verdict is counted: " + c);
    assertEquals(1L, c.get("would_reject_min_utxo"), c.toString());
    assertEquals(1L, c.get("skipped_duplicate"), c.toString());
  }

  private static MempoolParamShadow.Evaluator probeEvaluator() {
    ParamRuleProbe p = new ParamRuleProbe(0);
    return p::evaluate;
  }

  /** A rule failing under G too, on an admitted tx, is the probe's artefact, not a difference. */
  @Test
  void aRuleFailingUnderGAsWellIsAProbeArtefactAndNotAWouldReject() throws Exception {
    ParamShadow.Sample admitted = belowMinAda();
    MempoolParamShadow s =
        shadow(
            B4Rig.b1State(),
            (sample, b1) ->
                outcome(
                    rules(ParamRule.DREP_DEPOSIT, ParamRule.DEPOSIT_CONSERVATION),
                    rules(
                        ParamRule.DREP_DEPOSIT,
                        ParamRule.DEPOSIT_CONSERVATION,
                        ParamRule.MIN_UTXO)),
            1);
    s.offer(admitted);
    s.drainForTesting();
    Map<String, Long> c = s.countsForTesting();
    assertEquals(1L, c.get("would_reject_min_utxo"), "the real difference is counted: " + c);
    assertFalse(c.containsKey("would_reject_drep_deposit"), c.toString());
    assertFalse(c.containsKey("would_reject_deposit_conservation"), c.toString());
    assertEquals(1L, c.get("probe_disagrees_drep_deposit"), c.toString());
    assertEquals(1L, c.get("probe_disagrees_deposit_conservation"), c.toString());
    // The sample is judged, not skipped: it is not counted a second time as a skip.
    assertEquals(1L, c.get("judged_local"), c.toString());
    assertFalse(c.containsKey("skipped_probe_disagrees"), c.toString());

    // Only the artefact: no would-reject at all, and the epoch stays clean.
    MempoolParamShadow only =
        shadow(
            B4Rig.b1State(),
            (sample, b1) -> outcome(rules(ParamRule.DREP_DEPOSIT), rules(ParamRule.DREP_DEPOSIT)),
            1);
    only.offer(admitted);
    only.drainForTesting();
    Map<String, Long> o = only.countsForTesting();
    assertEquals(0L, o.get("would_reject_txs_local"), o.toString());
    assertFalse(o.containsKey("would_reject_drep_deposit"), o.toString());
    assertEquals(1L, o.get("probe_disagrees_drep_deposit"), o.toString());
  }

  /** B4 nit: close() clears the queue (and an offer after close is not queued). */
  @Test
  void closeClearsTheQueue() throws Exception {
    java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    MempoolParamShadow s =
        shadow(
            B4Rig.b1State(),
            (sample, b1) -> {
              started.countDown();
              try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return ParamRuleOutcome.clean();
            },
            1);
    s.offer(belowMinAda(0));
    assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS), "worker is judging");
    s.offer(belowMinAda(1));
    s.offer(belowMinAda(2));
    assertEquals(2L, s.countsForTesting().get("queue_depth"), "two samples are waiting");
    s.close();
    assertEquals(0L, s.countsForTesting().get("queue_depth"), "close() cleared the queue");
    s.offer(belowMinAda(3));
    assertEquals(0L, s.countsForTesting().get("queue_depth"), "a closed shadow queues nothing");
    release.countDown();
    assertFalse(s.workerAliveForTesting(), "the worker stopped");
  }

  @Test
  void aRejectedTxFailingOnlyUnderGIsAWouldAdmit() throws Exception {
    ParamShadow.Sample admitted = belowMinAda();
    MempoolParamShadow s =
        shadow(B4Rig.b1State(), (sample, b1) -> outcome(rules(ParamRule.MIN_FEE_SIZE), rules()), 1);
    s.offer(with(admitted, false, "FeeTooSmall", admitted.refScriptsBytes()));
    s.drainForTesting();
    Map<String, Long> c = s.countsForTesting();
    assertEquals(1L, c.get("would_admit_min_fee_size"), c.toString());
    assertEquals(0L, c.get("would_reject_txs_local"), c.toString());
  }

  @Test
  void anUnmeasuredSampleAndAMissingB1EpochAreSkippedNotJudged() throws Exception {
    ParamShadow.Sample admitted = belowMinAda();
    MempoolParamShadow s = shadow(B4Rig.b1State(), probeEvaluator(), 1);
    s.offer(with(admitted, true, null, -1L)); // refScriptsBytes < 0
    s.drainForTesting();
    Map<String, Long> c = s.countsForTesting();
    assertEquals(1L, c.get("skipped_unmeasured"), c.toString());
    assertEquals(0L, c.get("judged_local"), c.toString());

    MempoolParamShadow noB1 = shadow(null, probeEvaluator(), 1);
    noB1.offer(admitted);
    noB1.drainForTesting();
    Map<String, Long> n = noB1.countsForTesting();
    assertEquals(1L, n.get("skipped_no_b1_epoch"), n.toString());
    assertEquals(0L, n.get("judged_local"), n.toString());
  }

  /** The viewDiffers counter counts distinct epochs, not cache refills. */
  @Test
  void viewDiffersCountsEpochsNotRefills() throws Exception {
    GenesisParamState st = B4Rig.b1State();
    // A deferred key (minFeeA, key 0) enacted entering epoch 0 makes the served and enacted views
    // differ from then on.
    st.enact(
        0,
        List.of(
            new com.zw3rk.bean.cbor.CborWriter()
                .writeMapHeader(1)
                .writeUInt(0)
                .writeUInt(77)
                .toByteArray()));
    MempoolParamShadow s = shadow(st, MempoolParamShadow.Evaluator.NOOP, 1);
    for (int i = 0; i < 3; i++) {
      s.offer(belowMinAda(i)); // a new txid each time, so each is judged and the cache refills
      s.drainForTesting();
      st.enact(0, st.baseEntries().isEmpty() ? List.of() : enactedAgain(i)); // bumps generation
    }
    String text = s.prometheus();
    assertTrue(
        text.contains("bean_mempool_param_shadow_view_differs_epochs_total 1"),
        "one epoch differed, however often the cache refilled: " + text);
  }

  private static List<byte[]> enactedAgain(int i) {
    return List.of(
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeUInt(78L + i)
            .toByteArray());
  }

  /** A second attach stops the first worker; resetForTesting stops the last one. */
  @Test
  void aSecondAttachStopsTheFirstWorker() throws Exception {
    for (String f : List.of("shelley", "alonzo", "conway", "dijkstra")) {
      Files.writeString(dir.resolve(f + "-genesis.json"), B4Rig.text(f + "-genesis.json"));
    }
    var shelley = B4Rig.shelley();
    GenesisParamShadow b1 =
        GenesisParamShadow.create(
            dir.resolve("shelley-genesis.json"),
            shelley,
            new GenesisParamShadow.Sources(
                null,
                null,
                null,
                null,
                () -> 12,
                com.zw3rk.bean.ledger.conway.ConwayProtocolParams.pparams(),
                LeiosPrototype.W42,
                shelley.slotLengthMillis(),
                shelley.pparamScalars().get("maxBlockBodySize")));
    assertTrue(b1.built());
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    MempoolParamShadow first = MempoolParamShadow.attach(b1, mempool, B4Rig.g(), 0, 21_600);
    MempoolParamShadow second = MempoolParamShadow.attach(b1, mempool, B4Rig.g(), 0, 21_600);
    assertFalse(first.workerAliveForTesting(), "the first worker is stopped by the re-attach");
    MempoolParamShadow.resetForTesting();
    assertFalse(second.workerAliveForTesting(), "resetForTesting stops the last worker");
    // Not armed: the previous one is stopped as well, and the answer is null.
    MempoolParamShadow third = MempoolParamShadow.attach(b1, mempool, B4Rig.g(), 0, 21_600);
    assertNull(MempoolParamShadow.attach(null, mempool, B4Rig.g(), 0, 21_600));
    assertFalse(third.workerAliveForTesting());
  }
}

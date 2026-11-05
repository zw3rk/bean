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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Review of baac49e05, on the live magic-164 genesis files. H1: a from-genesis ranking block takes
 * no script-bearing transaction unless {@code -Dcardano.bean.fromgenesis.rbPlutus=true}, while the
 * mempool keeps judging Plutus under the network's parameters; bean's phase-2 verdicts are counted
 * against what the network then carries. Low (2)/(3): the follower records only what the mempool
 * took, and a parameter set that does not decode is counted and loud, and the shadow still runs.
 */
final class Regression_h1_rb_plutus_gate_and_phase2_differential {

  @AfterEach
  void clean() {
    MempoolParamShadow.resetForTesting();
    GenesisParamShadow.resetForTesting();
  }

  private record Rig(
      Map<Transaction.Input, UtxoEntry> utxo,
      Mempool mempool,
      GenesisParamState state,
      FromGenesisParamFollower follower) {}

  private static Rig rig(Map<Transaction.Input, UtxoEntry> utxo) throws Exception {
    Mempool mempool = B4Rig.armed(utxo, 1 << 22);
    GenesisParamState state = B4Rig.b1State();
    return new Rig(utxo, mempool, state, FromGenesisParamFollower.armForTesting(state, mempool));
  }

  private static byte[] update(int key, byte[] value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeEncoded(value).toByteArray();
  }

  /** A valid always-succeeds V3 spend paying the full fee under the mempool's parameters. */
  private static byte[] goodPlutus(
      ProtocolParams p, Transaction.Input spent, Transaction.Input coll, long mem, long steps) {
    byte[] sizing =
        B4Rig.plutusSpend(spent, 10_000_000, coll, 900_000, mem, steps, p.costModels(), 12);
    long fee =
        p.minFeeExact(
                    B4Rig.minFeeSize(sizing), 0, BigInteger.valueOf(mem), BigInteger.valueOf(steps))
                .longValueExact()
            + 10_000;
    return B4Rig.plutusSpend(spent, 10_000_000, coll, fee, mem, steps, p.costModels(), 12);
  }

  // ------------------------------------------------------------------ H1: the RB gate

  @Test
  void theRankingBlockBudgetIsZeroUnlessTheFlagAllowsIt() {
    BlockPacker.Limits network = new BlockPacker.Limits(90_112, 72_000_000, 20_000_000_000L);
    BlockPacker.Limits off = ProducerWiring.fromGenesisRbLimits(network, true, false);
    assertEquals(90_112, off.maxBlockBodySize(), "the body cap stays the network's");
    assertEquals(0L, off.maxBlockExUnitsMem());
    assertEquals(0L, off.maxBlockExUnitsSteps());
    assertSame(network, ProducerWiring.fromGenesisRbLimits(network, true, true), "flag on");
    assertSame(network, ProducerWiring.fromGenesisRbLimits(network, false, false), "snapshot path");
    assertFalse(ProducerWiring.fromGenesisRbPlutusAllowed(), "default OFF");
    assertTrue(ProducerWiring.fromGenesisRbPlutusLine(false).contains("kept OUT"));
  }

  @Test
  void aPlutusTxIsAdmittedButPackedIntoNoRankingBlockUntilTheFlagIsOn() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    Transaction.Input plain = B4Rig.fund(u, 2, 5_000_000);
    Rig r = rig(u);
    ProtocolParams p = r.mempool().publishedProtocolParams();
    assertInstanceOf(
        Mempool.Accepted.class,
        r.mempool().admit(goodPlutus(p, spent, coll, 1_000_000, 500_000_000L), true),
        "admission judges Plutus under the network's parameters");
    assertInstanceOf(
        Mempool.Accepted.class, r.mempool().admit(B4Rig.pay(plain, 300_000, 4_700_000), true));
    Supplier<ProtocolParams> source =
        ProducerWiring.fromGenesisForgeParams(Optional.of(B4Rig.shelley()), r.mempool());

    BlockPacker.Limits off =
        ProducerWiring.forgePackingLimits(null, source, false, new AtomicBoolean()).get();
    var packedOff = ProducerWiring.packMempoolSnapshotForForge(r.mempool().forgeSnapshot(), off);
    assertEquals(1, packedOff.selected().size(), "only the plain payment goes into the RB");
    assertTrue(packedOff.selected().get(0).witnessSet().redeemers().isEmpty());

    BlockPacker.Limits on =
        ProducerWiring.forgePackingLimits(null, source, true, new AtomicBoolean()).get();
    assertEquals(p.maxBlockExUnitsMem(), on.maxBlockExUnitsMem());
    var packedOn = ProducerWiring.packMempoolSnapshotForForge(r.mempool().forgeSnapshot(), on);
    assertEquals(2, packedOn.selected().size(), "with the flag the RB takes both");

    // The body cap still follows an enactment with the flag off.
    r.follower().onEnacted(2, List.of(update(2, B4Rig.uint(131_072))));
    BlockPacker.Limits enacted =
        ProducerWiring.forgePackingLimits(null, source, false, new AtomicBoolean()).get();
    assertEquals(131_072, enacted.maxBlockBodySize());
    assertEquals(0L, enacted.maxBlockExUnitsMem());
  }

  // ------------------------------------------------------------------ H1: the differential

  @Test
  void beansPhase2VerdictsAreCountedAgainstWhatTheNetworkCarries() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input s1 = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input s2 = B4Rig.fundScript(u, 1, 10_000_000);
    Transaction.Input s3 = B4Rig.fundScript(u, 2, 10_000_000);
    Transaction.Input s4 = B4Rig.fundScript(u, 3, 10_000_000);
    Transaction.Input c1 = B4Rig.fund(u, 4, 6_000_000);
    Transaction.Input c2 = B4Rig.fund(u, 5, 6_000_000);
    Transaction.Input c3 = B4Rig.fund(u, 6, 6_000_000);
    Transaction.Input c4 = B4Rig.fund(u, 7, 6_000_000);
    Rig r = rig(u);
    GenesisParamShadow b1 =
        new GenesisParamShadow(
            r.state(),
            null,
            new GenesisParamShadow.Sources(
                null, null, null, null, () -> 12, null, null, 1000, 90_112));
    MempoolParamShadow shadow = MempoolParamShadow.attach(b1, r.mempool(), B4Rig.g(), 0, 21_600);
    assertTrue(shadow != null, "attached");
    ProtocolParams p = r.mempool().publishedProtocolParams();

    byte[] agrees = goodPlutus(p, s1, c1, 1_000_000, 500_000_000L);
    byte[] dangerous = goodPlutus(p, s2, c2, 1_000_000, 500_000_000L);
    byte[] viaClosure = goodPlutus(p, s3, c3, 1_000_000, 500_000_000L);
    byte[] fails = goodPlutus(p, s4, c4, 1, 1); // a budget the script cannot run in
    for (byte[] tx : List.of(agrees, dangerous, viaClosure)) {
      assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(tx, false));
    }
    Mempool.Rejected refused =
        assertInstanceOf(Mempool.Rejected.class, r.mempool().admit(fails, false));
    assertTrue(refused.reason().startsWith("phase-2"), refused.reason());
    Phase2InclusionDifferential d = shadow.phase2();
    assertEquals(3, d.judged(Phase2InclusionDifferential.Verdict.VALID));
    assertEquals(1, d.judged(Phase2InclusionDifferential.Verdict.SCRIPT_FAILED));

    byte[] unseen = goodPlutus(p, B4Rig.fundScript(u, 8, 10_000_000), c1, 1_000_000, 1_000_000);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                blockTx(agrees, true),
                blockTx(dangerous, false),
                blockTx(fails, true),
                blockTx(unseen, true)));
    MempoolParamShadow.observeIncluded(
        50L, body, List.of(Mempool.Tx.decode(viaClosure, 12).transaction().txId()));

    assertEquals(2, d.outcome(Phase2InclusionDifferential.Outcome.AGREE), "body + closure");
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.DANGEROUS));
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.SAFE_DIRECTION));
    assertEquals(1, d.unseen());
    String m = shadow.prometheus();
    assertTrue(m.contains("bean_phase2_differential_total{outcome=\"dangerous\"} 1"), m);
    assertTrue(m.contains("bean_phase2_differential_unseen_total 1"), m);
    // A block that carries them again (a re-adoption) is not a second verdict.
    MempoolParamShadow.observeIncluded(60L, body, List.of());
    assertEquals(2, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    assertEquals(3, d.recarried(), "agrees, dangerous and fails were resolved before");
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
  }

  /**
   * Re-review Medium: the bad case (bean admits, the network refuses) mostly shows as a tx that is
   * never carried, because a Dijkstra mempool tx cannot declare is_valid=false. A script tx bean
   * admitted that leaves its mempool with no adopted block carrying it is counted and sampled; one
   * still held is not.
   */
  @Test
  void aScriptTxThatLeavesTheMempoolUncarriedIsCounted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input s1 = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input s2 = B4Rig.fundScript(u, 1, 10_000_000);
    Transaction.Input c1 = B4Rig.fund(u, 4, 6_000_000);
    Transaction.Input c2 = B4Rig.fund(u, 5, 6_000_000);
    Rig r = rig(u);
    GenesisParamShadow b1 =
        new GenesisParamShadow(
            r.state(),
            null,
            new GenesisParamShadow.Sources(
                null, null, null, null, () -> 12, null, null, 1000, 90_112));
    MempoolParamShadow shadow = MempoolParamShadow.attach(b1, r.mempool(), B4Rig.g(), 0, 21_600);
    ProtocolParams p = r.mempool().publishedProtocolParams();
    byte[] leaves = goodPlutus(p, s1, c1, 1_000_000, 500_000_000L);
    byte[] stays = goodPlutus(p, s2, c2, 1_000_000, 500_000_000L);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(leaves, false));
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(stays, false));
    byte[] leftId = Mempool.Tx.decode(leaves, 12).transaction().txId();
    r.mempool().remove(List.of(leftId)); // gone from bean's mempool, carried by no block

    MempoolParamShadow.observeIncluded(70L, new ConwayBlockBody(List.of()), List.of());
    Phase2InclusionDifferential d = shadow.phase2();
    // Departure is provisional: counted only once the horizon passes without a carry.
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(1, d.pendingDeparted());
    long late = 70L + Phase2InclusionDifferential.DEFAULT_HORIZON_SLOTS;
    MempoolParamShadow.observeIncluded(late, new ConwayBlockBody(List.of()), List.of());
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertTrue(
        shadow
            .prometheus()
            .contains("bean_phase2_differential_total{outcome=\"admitted_never_carried\"} 1"));
    // The next block does not count it again, and the still-held one is not counted at all.
    MempoolParamShadow.observeIncluded(late + 1, new ConwayBlockBody(List.of()), List.of());
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    // Carried later after all (it was confirmed elsewhere): recognised, not "unseen".
    MempoolParamShadow.observeIncluded(
        late + 2, new ConwayBlockBody(List.of(blockTx(leaves, true))), List.of());
    assertEquals(0, d.unseen());
    assertEquals(1, d.recarried());
  }

  /** The configured Haskell oracle crosses bean's verdict with the node's; off by default. */
  @Test
  void theSubmitOracleCrossesBeansVerdictWithTheNodes() throws Exception {
    assertNull(Phase2SubmitOracle.fromProperties(), "off without its two properties");
    java.util.List<byte[]> submitted = new java.util.ArrayList<>();
    java.util.Iterator<Phase2SubmitOracle.Result> answers =
        List.of(
                new Phase2SubmitOracle.Result(true, null),
                new Phase2SubmitOracle.Result(false, new byte[] {(byte) 0x82, 0x01, 0x02}),
                new Phase2SubmitOracle.Result(true, null))
            .iterator();
    Phase2SubmitOracle oracle =
        new Phase2SubmitOracle(
            genTx -> {
              submitted.add(genTx);
              return answers.next();
            });
    try {
      Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
      byte[] tx = B4Rig.pay(B4Rig.fund(u, 0, 5_000_000), 300_000, 4_700_000);
      byte[] id = Mempool.Tx.decode(tx, 12).transaction().txId();
      oracle.handle(
          Phase2SubmitOracle.jobForTesting(id, Phase2InclusionDifferential.Verdict.VALID, tx));
      oracle.handle(
          Phase2SubmitOracle.jobForTesting(id, Phase2InclusionDifferential.Verdict.VALID, tx));
      oracle.handle(
          Phase2SubmitOracle.jobForTesting(
              id, Phase2InclusionDifferential.Verdict.SCRIPT_FAILED, tx));
      assertEquals(1, oracle.cross(Phase2SubmitOracle.Cross.AGREE_VALID));
      assertEquals(1, oracle.cross(Phase2SubmitOracle.Cross.BEAN_ADMITS_NODE_REFUSES));
      assertEquals(1, oracle.cross(Phase2SubmitOracle.Cross.BEAN_REFUSES_NODE_ADMITS));
      assertEquals(3, submitted.size());
      assertEquals((byte) 0x82, submitted.get(0)[0], "an era-wrapped GenTx: [eraIndex, #6.24(tx)]");
      Phase2SubmitOracle failing =
          new Phase2SubmitOracle(
              genTx -> {
                throw new java.io.IOException("no socket");
              });
      try {
        failing.handle(
            Phase2SubmitOracle.jobForTesting(id, Phase2InclusionDifferential.Verdict.VALID, tx));
        assertEquals(1, failing.failures());
      } finally {
        failing.close();
      }
    } finally {
      oracle.close();
    }
  }

  @Test
  void aPhase1RefusalIsNotAPhase2Verdict() {
    assertNull(Phase2InclusionDifferential.classify(false, "min-fee: too small"));
    assertNull(Phase2InclusionDifferential.classify(false, null));
    assertEquals(
        Phase2InclusionDifferential.Verdict.EVALUATION_ERROR,
        Phase2InclusionDifferential.classify(false, "phase-2 evaluation error: x"));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(byte[] standalone, boolean valid) {
    Mempool.Tx tx = Mempool.Tx.decode(standalone, 12);
    return new ConwayBlockBody.BlockTransaction(
        tx.transaction(), tx.rawBody(), tx.witnessSet(), tx.rawWitnessSet(), null, valid);
  }

  // ------------------------------------------------------------------ Low (2), (3)

  @Test
  void aMempoolNotUnderFullValidationRecordsNothing() throws Exception {
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    FromGenesisParamFollower f = FromGenesisParamFollower.armForTesting(B4Rig.b1State(), relaxed);
    assertNull(f.current(), "not handed over");
    assertEquals(0, f.changes());
    assertEquals(1, f.notApplied());
  }

  @Test
  void anUndecodableSetIsCountedTheMempoolKeepsItsSetAndTheShadowStillRuns() throws Exception {
    Rig r = rig(new HashMap<>());
    ProtocolParams before = r.mempool().publishedProtocolParams();
    byte[] bad = update(3, new CborWriter().writeText("not a size").toByteArray());
    assertThrows(RuntimeException.class, () -> r.follower().onEnacted(2, List.of(bad)));
    assertEquals(1, r.follower().decodeFailures());
    assertSame(before, r.mempool().publishedProtocolParams(), "the mempool kept its set");
    assertTrue(
        r.follower().prometheus().contains("bean_fromgenesis_pparams_decode_failures_total 1"));

    // The shadow runs when the sink before it throws.
    GenesisParamState own = B4Rig.b1State();
    GenesisParamShadow shadow =
        new GenesisParamShadow(
            own,
            null,
            new GenesisParamShadow.Sources(
                null, null, null, null, () -> 12, null, null, 1000, 90_112));
    var sink =
        LedgerStage.withShadow(
            (epoch, updates) -> {
              throw new IllegalStateException("a schedule failed");
            },
            shadow);
    assertThrows(
        IllegalStateException.class, () -> sink.accept(4L, List.of(update(3, B4Rig.uint(9_999)))));
    assertTrue(own.changeEpochs().contains(4L), "the shadow folded the boundary anyway");
  }
}

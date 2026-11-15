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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The RATIFY-enact shadow ("count, then flip", owner 2026-11-02). The boot fixture is {@code
 * Regression_ws76_served_major_follows_ratify}'s: a snapshot-shaped boot through {@link
 * GovernanceBoot#buildRatifyMonitor}, every voting threshold zero, the first monitored boundary
 * {@link #E} taking the snapshot's own outcome and the pulser frozen there deciding {@link
 * #E}{@code + 1}.
 */
final class RatifyEnactShadowTest {

  private static final String FLAG = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final int MAJOR = 10;
  private static final long OLD_DEPOSIT = 200;
  private static final long NEW_DEPOSIT = 100;

  private String previousFlag;
  private String previousKill;

  @BeforeEach
  void clearFlags() {
    previousFlag = System.getProperty(FLAG);
    previousKill = System.getProperty(RatifyEnactShadow.PROPERTY);
    System.setProperty(FLAG, "false"); // C5-PP: ON by default; the shadow's own case is =false
    System.clearProperty(RatifyEnactShadow.PROPERTY);
    RatifyEnactShadow.resetForTesting();
  }

  @AfterEach
  void restoreFlags() {
    restore(FLAG, previousFlag);
    restore(RatifyEnactShadow.PROPERTY, previousKill);
    RatifyEnactShadow.resetForTesting();
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  // ---- 1. the shadow is the real enactment ----------------------------------------------------

  /**
   * (+) Differential. With the flag the served array after the boundary IS the shadow's array, and
   * the shadow sees no flip change. Without the flag the shadow's array is byte-for-byte the array
   * the flag would have served, while the served array keeps the old deposit; the flip change is
   * exactly that one position.
   */
  @Test
  void theShadowIsTheEnactmentTheFlagWouldApply(@TempDir Path dir) throws IOException {
    System.setProperty(FLAG, "true");
    Boot on = boot(dir.resolve("on"), seeded(depositChange()), inputs(UNBOUNDED), null, true);
    on.monitor().applyBlock(point(E + 1), new byte[0]);
    System.setProperty(FLAG, "false");
    Boot off = boot(dir.resolve("off"), seeded(depositChange()), inputs(UNBOUNDED), null, true);
    off.monitor().applyBlock(point(E + 1), new byte[0]);

    byte[] enacted = on.served().protocolParametersCbor();
    assertEquals(NEW_DEPOSIT, SnapshotLoader.protocolParamsFromArray(enacted).govActionDeposit());
    assertArrayEquals(enacted, on.shadow().openBoundaryForTesting().pparams(), "flag on: shadow");
    assertEquals(List.of(), on.shadow().openFlipChangesForTesting(), "flag on: nothing to flip");

    assertArrayEquals(enacted, off.shadow().openBoundaryForTesting().pparams(), "flag off: shadow");
    assertEquals(List.of(27), off.shadow().openFlipChangesForTesting(), "govActionDeposit only");
    assertEquals(
        OLD_DEPOSIT,
        SnapshotLoader.protocolParamsFromArray(off.served().protocolParametersCbor())
            .govActionDeposit(),
        "flag off: the served array keeps the deferred parameter");
  }

  /**
   * (−) No consumer reads the shadow: with it, without it, and with a tap that throws everywhere,
   * the served array, the validator's and the mempool's parameters and the monitor's next decision
   * are the same.
   */
  @Test
  void noConsumerReadsTheShadow(@TempDir Path dir) throws IOException {
    Boot with = boot(dir.resolve("with"), seeded(depositChange()), inputs(UNBOUNDED), null, true);
    Boot without =
        boot(dir.resolve("without"), seeded(depositChange()), inputs(UNBOUNDED), null, false);
    Boot hostile =
        boot(dir.resolve("hostile"), seeded(depositChange()), inputs(UNBOUNDED), null, false);
    hostile.monitor().setShadowTap(new ThrowingTap());
    hostile
        .monitor()
        .setShadowServed(
            () -> {
              throw new IllegalStateException("served supplier throws");
            });
    for (Boot b : List.of(with, without, hostile)) {
      b.monitor().applyBlock(point(E + 1), fakeBlock());
      b.monitor().applyBlock(new LedgerPoint(slot(E + 1) + 1, new byte[32]), fakeBlock());
    }
    for (Boot b : List.of(with, hostile)) {
      assertArrayEquals(
          without.served().protocolParametersCbor(), b.served().protocolParametersCbor());
      assertEquals(
          without.blocks().rulesForSlot(slot(E + 1)).major(),
          b.blocks().rulesForSlot(slot(E + 1)).major());
      assertEquals(
          without.blocks().protocolParamsForEpoch(E + 1),
          b.blocks().protocolParamsForEpoch(E + 1),
          "validator");
      assertEquals(without.mempool().protocolMajor(), b.mempool().protocolMajor(), "mempool");
      assertArrayEquals(
          without.monitor().decidedPParamsForEpoch(E + 2).orElseThrow(),
          b.monitor().decidedPParamsForEpoch(E + 2).orElseThrow(),
          "the monitor's next decision");
    }
    assertNotNull(with.shadow().openBoundaryForTesting(), "the shadow did record");
  }

  // ---- 2. known enactments on the fixture chain -----------------------------------------------

  /**
   * (+) A ParameterChange and a TreasuryWithdrawals enacted at the same boundary: the shadow row
   * names both ids, the treasury net of the withdrawal, the new deposit in its Koios column, and
   * the hash of the array the flag would serve.
   */
  @Test
  void anEnactedParameterChangeAndTreasuryWithdrawalReachTheRow(@TempDir Path dir)
      throws IOException {
    GovActionId change = id(7);
    GovActionId withdrawal = id(8);
    GovState gov =
        GovState.seeded(
            Map.of(
                change,
                procedure(depositChange()),
                withdrawal,
                procedure(
                    new GovAction.TreasuryWithdrawals(
                        List.of(rewardAccount()), List.of(1_000L), 1_000L, Optional.empty()))),
            Map.of());
    Path csv = dir.resolve("shadow.csv");
    Boot b = boot(dir.resolve("boot"), gov, inputs(1_000_000L), null, true, csv);
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    RatifyMonitor.ShadowBoundary rec = b.shadow().openBoundaryForTesting();
    assertEquals(Set.of(change, withdrawal), Set.copyOf(rec.enacted()));
    assertEquals(999_000L, rec.treasury(), "the freeze's treasury after the withdrawal");
    b.shadow().closeOpenEpochForTesting();

    Map<String, String> row = lastRow(csv);
    assertEquals(Long.toString(E + 1), row.get("epoch"));
    assertEquals("999000", row.get("treasury"));
    assertEquals(Long.toString(NEW_DEPOSIT), row.get("gov_action_deposit"));
    assertEquals("govActionDeposit", row.get("flip_changes"));
    assertEquals("none", row.get("flip_offline_only"), "govActionDeposit is observable in-node");
    assertTrue(row.get("enacted_ids").contains(java.util.HexFormat.of().formatHex(change.txId())));
    assertTrue(
        row.get("enacted_ids").contains(java.util.HexFormat.of().formatHex(withdrawal.txId())));
    assertEquals(
        java.util.HexFormat.of()
            .formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(rec.pparams())),
        row.get("pparams_blake2b256"));
    assertEquals(
        java.util.HexFormat.of().formatHex(rec.pparams()), row.get("pparams_cbor"), "full array");
    assertEquals(Integer.toString(MAJOR), row.get("protocol_major"));
    assertEquals("0/1", row.get("monetary_expand_rate"), "a rational as n/d");
    assertEquals("unobserved", row.get("verdict"), "no block evidence in this fixture");
  }

  /**
   * (+) An UpdateCommittee: the committee hash of the row after the boundary differs from the
   * boundary before, its member count and root follow the enacted action.
   */
  @Test
  void anEnactedCommitteeChangeChangesTheCommitteeHash(@TempDir Path dir) throws IOException {
    Credential a = new Credential(false, filled(28, 0xA1));
    Credential c = new Credential(false, filled(28, 0xA2));
    FullNodeMain.LiveCommittee committee =
        new FullNodeMain.LiveCommittee(Map.of(a, 100L), Ratio.ZERO, true);
    GovActionId update = id(9);
    GovState gov =
        GovState.seeded(
            Map.of(
                update,
                procedure(
                    new GovAction.UpdateCommittee(
                        Optional.empty(),
                        List.of(),
                        List.of(new Governance.CommitteeMember(c, E)),
                        new Governance.UnitInterval(BigInteger.ZERO, BigInteger.ONE)))),
            Map.of());
    Path csv = dir.resolve("shadow.csv");
    Boot b = boot(dir.resolve("boot"), gov, inputs(UNBOUNDED), committee, true, csv);
    String before =
        RatifyEnactShadow.committeeHash(b.shadow().openBoundaryForTesting().committee());
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    RatifyMonitor.ShadowBoundary rec = b.shadow().openBoundaryForTesting();
    assertEquals(List.of(update), rec.enacted());
    assertEquals(2, rec.committee().members().size());
    assertNotEquals(before, RatifyEnactShadow.committeeHash(rec.committee()));
    b.shadow().closeOpenEpochForTesting();
    List<Map<String, String>> rows = rows(csv);
    assertEquals(2, rows.size(), "one row per closed epoch: E, then E + 1");
    assertEquals(before, rows.get(0).get("committee_blake2b256"));
    assertEquals("2", rows.get(1).get("committee_members"));
    assertEquals(
        java.util.HexFormat.of().formatHex(update.txId()) + "#0",
        rows.get(1).get("root_committee"));
  }

  // ---- 3. chain evidence and disagreement detection -------------------------------------------

  /** (+/−) script_data_hash: reproduced, a wrong cost model with a correct control, neither. */
  @Test
  void aWrongCostModelIsADisagreementWhenTheControlReproducesTheHash() {
    CostModels right = models(1000);
    CostModels wrong = models(1001);
    CostModels other = models(1002);
    ConwayBlockBody.BlockTransaction tx = plutusTx(right, 2_000_000);

    RatifyShadowEvidence.Tally agree = judge(tx, params(right, 0, 0), params(right, 0, 0));
    assertEquals(1, agree.siMatch);

    RatifyShadowEvidence.Tally disagree = judge(tx, params(wrong, 0, 0), params(right, 0, 0));
    assertEquals(1, disagree.siMismatch, "injected divergence");
    assertEquals(0, disagree.siMatch);

    RatifyShadowEvidence.Tally unresolved = judge(tx, params(wrong, 0, 0), params(other, 0, 0));
    assertEquals(1, unresolved.siUnresolved, "neither reproduces it: no disagreement claimed");
    assertEquals(0, unresolved.siMismatch);
  }

  /** (+/−) Deposits: a proposal and a stake registration declare the network's deposits. */
  @Test
  void aWrongDepositIsADisagreement() {
    ConwayBlockBody.BlockTransaction tx = govTx(2_000_000L, 500L, OLD_DEPOSIT);
    RatifyShadowEvidence.Tally agree = judge(tx, deposits(500L, OLD_DEPOSIT), null);
    assertEquals(2, agree.depAgree);
    assertEquals(0, agree.depDisagree);
    RatifyShadowEvidence.Tally disagree = judge(tx, deposits(500L, NEW_DEPOSIT), null);
    assertEquals(1, disagree.depDisagree, "govActionDeposit injected");
    assertEquals(1, disagree.depAgree, "keyDeposit still agrees");
  }

  /** (+/−) Bounds: a fee floor above the fee paid is a violation, unless the control shares it. */
  @Test
  void aFeeFloorAboveTheFeePaidIsAViolation() {
    ConwayBlockBody.BlockTransaction tx = govTx(1_000L, 500L, OLD_DEPOSIT);
    assertEquals(1, judge(tx, fees(0, 100), fees(0, 0)).boundsOk);
    RatifyShadowEvidence.Tally violation = judge(tx, fees(0, 1_001), fees(0, 0));
    assertEquals(1, violation.boundsViolation);
    RatifyShadowEvidence.Tally artefact = judge(tx, fees(0, 1_001), fees(0, 2_000));
    assertEquals(1, artefact.boundsControl, "the served pparams fail it too: a probe artefact");
    assertEquals(0, artefact.boundsViolation);
  }

  /**
   * (+/−) The epoch verdicts and the strict clean streak: three consecutive agreeing epochs count
   * 3; an unobserved epoch, a disagreement, a gap in the epochs and a skipped boundary each reset
   * it.
   */
  @Test
  void theCleanStreakCountsOnlyConsecutiveAgreeingEpochs() {
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, null, false, true);
    ConwayBlockBody.BlockTransaction good = plutusTx(models(1000), 2_000_000);
    byte[] pp = pparams(MAJOR, OLD_DEPOSIT, models(1000));
    byte[] wrong = pparams(MAJOR, OLD_DEPOSIT, models(1001));
    for (long e = E; e < E + 3; e++) {
      shadow.boundary(boundary(e, pp, pp));
      assertTrue(shadow.judgeForTesting(slot(e), List.of(good)));
    }
    shadow.boundary(boundary(E + 3, pp, pp)); // closes E + 2
    assertEquals(3, shadow.cleanEpochsForTesting());
    // E + 3: no transactions: unobserved, which resets a strict streak.
    shadow.boundary(boundary(E + 4, wrong, pp));
    assertEquals(RatifyEnactShadow.Verdict.UNOBSERVED, shadow.lastVerdictForTesting());
    assertEquals(0, shadow.cleanEpochsForTesting());
    // E + 4: the shadow's cost model is wrong, the served one right.
    assertTrue(shadow.judgeForTesting(slot(E + 4), List.of(good)));
    shadow.boundary(boundary(E + 5, pp, pp));
    assertEquals(RatifyEnactShadow.Verdict.DISAGREE, shadow.lastVerdictForTesting());
    assertEquals(0, shadow.cleanEpochsForTesting());
    assertTrue(shadow.judgeForTesting(slot(E + 5), List.of(good)));
    shadow.boundary(boundary(E + 7, pp, pp)); // closes E + 5; E + 6 never opens
    assertEquals(1, shadow.cleanEpochsForTesting());
    assertTrue(shadow.judgeForTesting(slot(E + 7), List.of(good)));
    shadow.boundary(boundary(E + 8, pp, pp)); // closes E + 7 after a gap: the streak restarts
    assertEquals(1, shadow.cleanEpochsForTesting(), "E + 6 is missing: not consecutive");
    shadow.skipped(E + 9, slot(E + 9));
    assertEquals(0, shadow.cleanEpochsForTesting(), "a skipped tally resets");
    assertTrue(shadow.prometheus().contains("bean_ratify_enact_shadow_clean_epochs 0"));
    assertTrue(
        shadow
            .prometheus()
            .contains("bean_ratify_enact_shadow_epochs_total{verdict=\"disagree\"} 1"));
  }

  /**
   * (+/−) M3b: an epoch AGREES only when every changed key the evidence can confirm exactly was
   * confirmed. The flip changes govActionDeposit: a stake registration alone (keyDeposit) leaves it
   * unobserved; a proposal declaring the new deposit makes it agree.
   */
  @Test
  void anAgreeingEpochMustConfirmEveryChangedDeposit() {
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, null, false, true);
    byte[] shadowArray = pparams(MAJOR, NEW_DEPOSIT, CostModels.EMPTY);
    byte[] served = pparams(MAJOR, OLD_DEPOSIT, CostModels.EMPTY);
    shadow.boundary(boundary(E, shadowArray, served));
    assertEquals(List.of(27), shadow.openFlipChangesForTesting());
    assertTrue(shadow.judgeForTesting(slot(E), List.of(regTx(2_000_000L, 0L))));
    shadow.boundary(boundary(E + 1, shadowArray, served));
    assertEquals(RatifyEnactShadow.Verdict.UNOBSERVED, shadow.lastVerdictForTesting());
    assertEquals("govActionDeposit", shadow.lastUncoveredForTesting());
    assertTrue(shadow.judgeForTesting(slot(E + 1), List.of(govTx(2_000_000L, 0L, NEW_DEPOSIT))));
    shadow.boundary(boundary(E + 2, shadowArray, served));
    assertEquals(RatifyEnactShadow.Verdict.AGREE, shadow.lastVerdictForTesting());
    assertEquals("", shadow.lastUncoveredForTesting());
  }

  /**
   * (+/−) M3b per language: the flip changes the V1 and the V2 cost model; a V2 transaction alone
   * confirms V2 and leaves V1 uncovered.
   */
  @Test
  void anAgreeingEpochMustConfirmEveryChangedCostModelLanguage() {
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, null, false, true);
    long[] v1 = new long[166];
    Arrays.fill(v1, 3L);
    long[] v1Served = v1.clone();
    v1Served[0] = 4L;
    CostModels shadowModels =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                v1,
                CostModels.PLUTUS_V2,
                models(1000).forLanguage(1).orElseThrow()));
    CostModels servedModels =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                v1Served,
                CostModels.PLUTUS_V2,
                models(999).forLanguage(1).orElseThrow()));
    shadow.boundary(
        boundary(
            E,
            pparams(MAJOR, OLD_DEPOSIT, shadowModels),
            pparams(MAJOR, OLD_DEPOSIT, servedModels)));
    assertTrue(shadow.judgeForTesting(slot(E), List.of(plutusTx(models(1000), 2_000_000))));
    shadow.boundary(boundary(E + 1, pparams(MAJOR, OLD_DEPOSIT, shadowModels), null));
    assertEquals(RatifyEnactShadow.Verdict.UNOBSERVED, shadow.lastVerdictForTesting());
    assertEquals("costModels:V1", shadow.lastUncoveredForTesting());
  }

  /** (−) M3a: a datum-only transaction binds no cost model and is no cost-model evidence. */
  @Test
  void aDatumOnlyTransactionIsNoCostModelEvidence() {
    ConwayBlockBody.BlockTransaction tx = datumTx(models(1000));
    RatifyShadowEvidence.Tally t =
        judge(tx, params(models(1000), 0, 0), params(models(1000), 0, 0));
    assertEquals(0, t.siMatch);
    assertEquals(0, t.siMismatch);
    assertEquals(0, t.siUnresolved);
  }

  /** (−) L3: without a served array a failed bound proves nothing: unresolved, not a violation. */
  @Test
  void withoutAServedArrayAFailedBoundIsUnresolved() {
    ConwayBlockBody.BlockTransaction tx = govTx(1_000L, 500L, OLD_DEPOSIT);
    RatifyShadowEvidence.Tally t = judge(tx, fees(0, 1_001), null);
    assertEquals(1, t.boundsUnresolved);
    assertEquals(0, t.boundsViolation);
    assertEquals(
        RatifyEnactShadow.Verdict.UNRESOLVED,
        RatifyEnactShadow.epochVerdict(
            RatifyEnactShadow.Verdict.UNOBSERVED,
            RatifyEnactShadow.Verdict.AGREE,
            RatifyEnactShadow.Verdict.UNRESOLVED,
            RatifyEnactShadow.Verdict.UNOBSERVED,
            0,
            0,
            true));
  }

  /**
   * (+/−) M2: blocks dropped in E + 1 are charged to E + 1, not E. The worker is held while E's one
   * block, E + 1's boundary and 300 blocks of E + 1 queue; 256 fit. E stays clean, E + 1 is
   * unresolved and resets the streak.
   */
  @Test
  void dropsAreChargedToTheEpochWhoseBlocksWereDropped(@TempDir Path dir) throws Exception {
    Path csv = dir.resolve("shadow.csv");
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, csv, false, false);
    try {
      byte[] pp = pparams(MAJOR, OLD_DEPOSIT, models(1000));
      ConwayBlockBody.BlockTransaction good = plutusTx(models(1000), 2_000_000);
      java.util.concurrent.CountDownLatch gate = shadow.pauseForTesting();
      shadow.boundary(boundary(E, pp, pp));
      shadow.blockTransactionsForTesting(slot(E), List.of(good));
      shadow.boundary(boundary(E + 1, pp, pp));
      for (int i = 0; i < 300; i++) {
        shadow.blockTransactionsForTesting(slot(E + 1) + 1, List.of(good));
      }
      long drops = shadow.droppedForTesting();
      assertEquals(300 - (RatifyEnactShadow.QUEUE_CAP - 1), drops);
      shadow.boundary(boundary(E + 2, pp, pp));
      gate.countDown();
      assertTrue(shadow.awaitIdleForTesting(30_000));
      List<Map<String, String>> rows = rows(csv);
      assertEquals(2, rows.size());
      assertEquals("agree", rows.get(0).get("verdict"), "E: none of its blocks dropped");
      assertEquals("0", rows.get(0).get("dropped"));
      assertEquals("unresolved", rows.get(1).get("verdict"), "E + 1: its blocks dropped");
      assertEquals(Long.toString(drops), rows.get(1).get("dropped"));
      assertEquals(0, shadow.cleanEpochsForTesting());
    } finally {
      shadow.close();
    }
  }

  /**
   * (+/−) L1: a non-VM Error on a block disables the shadow (metric disabled 1) and the follow loop
   * carries on; a VirtualMachineError still propagates.
   */
  @Test
  void anErrorDisablesTheShadowAndTheFollowLoopContinues(@TempDir Path dir) throws Exception {
    Boot b = boot(dir, seeded(depositChange()), inputs(UNBOUNDED), null, true);
    b.shadow()
        .onBlockForTesting(
            () -> {
              throw new AssertionError("boom");
            });
    b.monitor().applyBlock(new LedgerPoint(slot(E) + 1, new byte[32]), fakeBlock());
    assertTrue(b.shadow().disabledForTesting());
    assertTrue(b.shadow().prometheus().contains("bean_ratify_enact_shadow_disabled 1"));
    b.monitor().applyBlock(point(E + 1), fakeBlock()); // the next boundary is still monitored
    assertEquals(java.util.OptionalLong.of(E + 1), b.monitor().observedTipEpoch());

    RatifyEnactShadow worker = new RatifyEnactShadow(EPOCHS::epochOf, null, false, false);
    try {
      worker.onBlockForTesting(
          () -> {
            throw new LinkageError("broken class");
          });
      worker.boundary(boundary(E, pparams(MAJOR, OLD_DEPOSIT, models(1000)), null));
      worker.block(new LedgerPoint(slot(E) + 1, new byte[32]), fakeBlock());
      assertTrue(worker.awaitIdleForTesting(10_000));
      assertFalse(worker.workerAliveForTesting(), "the worker stopped");
      assertTrue(worker.disabledForTesting());
      worker.block(new LedgerPoint(slot(E) + 2, new byte[32]), fakeBlock()); // a no-op now
    } finally {
      worker.close();
    }

    RatifyEnactShadow vm = new RatifyEnactShadow(EPOCHS::epochOf, null, false, true);
    vm.onBlockForTesting(
        () -> {
          throw new InternalError("vm");
        });
    vm.boundary(boundary(E, pparams(MAJOR, OLD_DEPOSIT, models(1000)), null));
    org.junit.jupiter.api.Assertions.assertThrows(
        InternalError.class,
        () -> vm.block(new LedgerPoint(slot(E) + 1, new byte[32]), fakeBlock()));
    assertFalse(vm.disabledForTesting());
  }

  /**
   * (+) L4: an epoch closed twice (rollback, re-cross) keeps one CSV row; a foreign file is moved.
   */
  @Test
  void theCsvKeepsOneRowPerEpoch(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("shadow.csv");
    Files.writeString(csv, "some,other,format\n1,2,3\n");
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, csv, false, true);
    byte[] pp = pparams(MAJOR, OLD_DEPOSIT, CostModels.EMPTY);
    shadow.boundary(boundary(E, pp, pp));
    shadow.boundary(boundary(E + 1, pp, pp)); // closes E
    shadow.rolledBack(E - 1);
    shadow.boundary(boundary(E, pp, pp));
    shadow.boundary(boundary(E + 1, pp, pp)); // closes E again
    shadow.boundary(boundary(E + 2, pp, pp)); // closes E + 1
    List<Map<String, String>> rows = rows(csv);
    assertEquals(
        List.of(Long.toString(E), Long.toString(E + 1)),
        rows.stream().map(r -> r.get("epoch")).toList());
    assertTrue(Files.readString(dir.resolve("shadow.csv.1")).startsWith("some,other,format"));
  }

  /**
   * (+) M1 and L4 on the vendored Haskell {@code GetCurrentPParams} result (magic-164 epoch 33, its
   * cost-model lists indefinite-length): every cost-model column is filled with what bean's own
   * decoder reads; the same values in definite encoding are no flip change, only an encoding note;
   * end to end through {@code scripts/ratify-shadow-check.py} with Koios responses built from that
   * independent decode the epoch AGREES, and one changed coefficient DISAGREES.
   */
  @Test
  void theHaskellNodesIndefiniteCostModelsReachTheCsvAndTheCheck(@TempDir Path dir)
      throws Exception {
    byte[] haskell = fixture("/genesis/live-d68984be/haskell-pparams-epoch33.cbor");
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(haskell);
    List<String> cols = RatifyShadowPParams.columns(haskell);
    for (int lang = 0; lang < 3; lang++) {
      String col = cols.get(RatifyShadowPParams.COLUMNS.indexOf("cost_model_plutusv" + (lang + 1)));
      long[] model = decoded.costModels().forLanguage(lang).orElseThrow();
      assertEquals(
          String.join(" ", Arrays.stream(model).mapToObj(Long::toString).toList()),
          col,
          "PlutusV" + (lang + 1));
    }
    byte[] definite = RatifyShadowPParams.canonical(haskell);
    assertFalse(Arrays.equals(haskell, definite), "fixture: the re-encoding differs in bytes");
    assertEquals(List.of(), RatifyShadowPParams.differingPositions(haskell, definite));
    assertTrue(RatifyShadowPParams.encodingOnlyPositions(haskell, definite).contains(15));

    Path csv = dir.resolve("shadow.csv");
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, csv, false, true);
    shadow.boundary(boundary(33, haskell, definite));
    shadow.closeOpenEpochForTesting();
    Map<String, String> row = lastRow(csv);
    assertEquals("none", row.get("flip_changes"));
    assertEquals("costModels", row.get("flip_encoding_only"));

    Path script = Path.of("..", "scripts", "ratify-shadow-check.py").toAbsolutePath().normalize();
    org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(script), "script at " + script);
    Path koios = Files.createDirectories(dir.resolve("koios"));
    Files.writeString(koios.resolve("proposal_list.json"), "[]");
    Files.writeString(koios.resolve("epoch_params-33.json"), koiosParams(decoded, -1));
    assertEquals(0, runCheck(script, csv, koios), "AGREE");
    Files.writeString(koios.resolve("epoch_params-33.json"), koiosParams(decoded, 1));
    assertEquals(1, runCheck(script, csv, koios), "one V2 coefficient changed: DISAGREE");
  }

  /** Koios epoch_params from bean's decoder; {@code perturb >= 0} changes that V2 coefficient. */
  private static String koiosParams(ProtocolParams p, int perturb) {
    StringBuilder models = new StringBuilder();
    String[] names = {"PlutusV1", "PlutusV2", "PlutusV3"};
    for (int lang = 0; lang < 3; lang++) {
      long[] m = p.costModels().forLanguage(lang).orElseThrow().clone();
      if (lang == 1 && perturb >= 0) {
        m[perturb] += 1;
      }
      models
          .append(models.length() == 0 ? "" : ",")
          .append('"')
          .append(names[lang])
          .append("\":")
          .append(Arrays.toString(m).replace(" ", ""));
    }
    return "[{\"min_fee_a\":"
        + p.minFeeA()
        + ",\"min_fee_b\":"
        + p.minFeeB()
        + ",\"max_tx_size\":"
        + p.maxTxSize()
        + ",\"key_deposit\":"
        + p.keyDeposit()
        + ",\"pool_deposit\":"
        + p.poolDeposit()
        + ",\"gov_action_deposit\":"
        + p.govActionDeposit()
        + ",\"drep_deposit\":"
        + p.drepDeposit()
        + ",\"cost_models\":{"
        + models
        + "}}]";
  }

  private static int runCheck(Path script, Path csv, Path koios) throws Exception {
    Process proc =
        new ProcessBuilder(
                "python3",
                "-I",
                script.toString(),
                "--csv",
                csv.toString(),
                "--network",
                "mainnet",
                "--koios-dir",
                koios.toString())
            .redirectErrorStream(true)
            .start();
    String out =
        new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    int code = proc.waitFor();
    System.out.println("ratify-shadow-check: exit " + code + "\n" + out);
    return code;
  }

  /** (−) A block of another epoch than the open record is not judged against it. */
  @Test
  void aBlockOfAnotherEpochIsNotJudged() {
    RatifyEnactShadow shadow = new RatifyEnactShadow(EPOCHS::epochOf, null, false, true);
    byte[] pp = pparams(MAJOR, OLD_DEPOSIT, models(1000));
    shadow.boundary(boundary(E, pp, pp));
    assertFalse(shadow.judgeForTesting(slot(E + 1), List.of(plutusTx(models(1000), 2_000_000))));
    shadow.rolledBack(E - 1);
    assertNull(shadow.openBoundaryForTesting(), "a rollback below the open epoch drops it");
  }

  // ---- 4. a real mainnet block through the worker ---------------------------------------------

  /**
   * (−) Mainnet block 12760446 (slot 173840672, epoch 600: 29 transactions, 11 with Plutus
   * redeemers), through the block tap and the worker, 50 times. This repository vendors no mainnet
   * cost models, so the shadow and the control both carry made-up models: neither reproduces a
   * Plutus hash, and the shadow must call that UNRESOLVED, never a disagreement. The run also
   * measures the follow thread's tap and the worker's judgement per block (printed).
   */
  @Test
  void aRealMainnetBlockIsJudgedAndNeverDisagreesWithoutAControl() throws Exception {
    byte[] raw = fixture("/mithril/ctx-real-data/mainnet-block-12760446-phase2-invalid.cbor");
    var view = com.zw3rk.bean.network.protocols.blockfetch.BlockView.decode(raw);
    long blockSlot = view.header().slot();
    EpochSchedule mainnet = EpochSchedule.forNetwork("mainnet");
    long epoch = mainnet.epochOf(blockSlot);
    List<ConwayBlockBody.BlockTransaction> txs =
        ConwayBlockBody.decode(view.bodySegments()).transactions();
    long plutus = txs.stream().filter(t -> !t.witnessSet().redeemers().isEmpty()).count();
    assertEquals(600, epoch);
    assertEquals(11, plutus);

    Map<Integer, long[]> made = new HashMap<>();
    for (int lang = CostModels.PLUTUS_V1; lang <= CostModels.PLUTUS_V3; lang++) {
      long[] v = new long[lang == CostModels.PLUTUS_V3 ? 297 : 175];
      Arrays.fill(v, 1L + lang);
      made.put(lang, v);
    }
    byte[] shadowArray = pparams(MAJOR, OLD_DEPOSIT, new CostModels(made));
    made.put(CostModels.PLUTUS_V1, new long[175]);
    byte[] controlArray = pparams(MAJOR, OLD_DEPOSIT, new CostModels(made));

    RatifyEnactShadow shadow = new RatifyEnactShadow(mainnet::epochOf, null, false, false);
    try {
      shadow.boundary(boundary(epoch, shadowArray, controlArray, blockSlot));
      LedgerPoint at = new LedgerPoint(blockSlot, new byte[32]);
      int reps = 50;
      for (int i = 0; i < reps; i++) {
        shadow.block(at, raw);
      }
      assertTrue(shadow.awaitIdleForTesting(60_000));
      RatifyShadowEvidence.Tally t = shadow.openTallyForTesting();
      assertEquals(reps, t.blocks);
      assertEquals(29L * reps, t.txs);
      assertEquals(0, t.siMismatch, "no control reproduces a hash: no disagreement claimed");
      assertEquals(plutus * reps, t.siUnresolved);
      assertEquals(0, shadow.droppedForTesting());
      String metrics = shadow.prometheus();
      System.out.println(
          "RATIFY-ENACT-SHADOW cost, mainnet block 12760446 (29 txs, 11 Plutus): tap_ns/block="
              + nanos(metrics, "bean_ratify_enact_shadow_tap_nanos_total") / reps
              + " worker_ns/block="
              + nanos(metrics, "bean_ratify_enact_shadow_worker_block_nanos_total") / reps
              + " boundary_tap_ns="
              + nanos(metrics, "bean_ratify_enact_shadow_boundary_tap_nanos_total")
              + " boundary_worker_ns="
              + nanos(metrics, "bean_ratify_enact_shadow_worker_boundary_nanos_total"));
      shadow.boundary(
          boundary(epoch + 1, shadowArray, controlArray, mainnet.firstSlotOf(epoch + 1)));
      assertTrue(shadow.awaitIdleForTesting(60_000));
      assertEquals(RatifyEnactShadow.Verdict.UNRESOLVED, shadow.lastVerdictForTesting());
      assertEquals(0, shadow.cleanEpochsForTesting());
    } finally {
      shadow.close();
    }
  }

  /** (−) The kill switch: no shadow, no tap, nothing logged as armed. */
  @Test
  void theKillSwitchArmsNothing(@TempDir Path dir) throws IOException {
    System.setProperty(RatifyEnactShadow.PROPERTY, "false");
    Boot b = boot(dir, seeded(depositChange()), inputs(UNBOUNDED), null, false);
    assertNull(RatifyEnactShadow.attach(b.monitor(), null, EPOCHS::epochOf, dir));
  }

  // ---- fixture -------------------------------------------------------------------------------

  private static final long UNBOUNDED = GovernanceEnactment.UNBOUNDED_TREASURY;

  private record Boot(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      Mempool mempool,
      RatifyMonitor monitor,
      RatifyEnactShadow shadow) {}

  private static Boot boot(
      Path dir,
      GovState gov,
      LongFunction<Inputs> inputs,
      FullNodeMain.LiveCommittee committee,
      boolean withShadow)
      throws IOException {
    return boot(dir, gov, inputs, committee, withShadow, null);
  }

  private static Boot boot(
      Path dir,
      GovState gov,
      LongFunction<Inputs> inputs,
      FullNodeMain.LiveCommittee committee,
      boolean withShadow,
      Path csv)
      throws IOException {
    Files.createDirectories(dir);
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(state), null);
    served.enact(pparams(MAJOR, OLD_DEPOSIT, CostModels.EMPTY));
    ProtocolParams params =
        SnapshotLoader.protocolParamsFromArray(pparams(MAJOR, OLD_DEPOSIT, CostModels.EMPTY));
    BlockValidator blocks = new BlockValidator(new HashMap<>(), params, 0, true);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    Mempool mempool = new Mempool(new HashMap<>(), params, 0, 1 << 20);
    mempool.setProtocolMajor(MAJOR);
    GovernanceTracker governance = new GovernanceTracker(gov, VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            served::protocolParametersCbor,
            inputs,
            pp -> {},
            "snapshot",
            (g, o) -> {
              if (committee != null) {
                committee.adopt(g, o);
              }
            },
            committee,
            0L);
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), served, blocks, mempool);
    RatifyEnactShadow shadow = null;
    if (withShadow) {
      shadow = new RatifyEnactShadow(EPOCHS::epochOf, csv, Boolean.getBoolean(FLAG), true);
      monitor.setShadowServed(served::protocolParametersCbor);
      monitor.setShadowTap(shadow);
    }
    monitor.seedSnapshotOutcome(
        E,
        new RatifyLoop.Outcome(
            pparams(MAJOR, OLD_DEPOSIT, CostModels.EMPTY), GovRelation.ROOT, List.of(), List.of()));
    monitor.applyBlock(point(E), new byte[0]);
    return new Boot(served, blocks, mempool, monitor, shadow);
  }

  /** A tap that throws from every method. */
  private static final class ThrowingTap implements RatifyMonitor.ShadowTap {
    @Override
    public void boundary(RatifyMonitor.ShadowBoundary boundary) {
      throw new IllegalStateException("boundary");
    }

    @Override
    public void skipped(long epoch, long slot) {
      throw new IllegalStateException("skipped");
    }

    @Override
    public void rolledBack(long epoch) {
      throw new IllegalStateException("rolledBack");
    }

    @Override
    public void block(LedgerPoint point, byte[] rawBlock) {
      throw new IllegalStateException("block");
    }
  }

  private static RatifyMonitor.ShadowBoundary boundary(long epoch, byte[] pp, byte[] served) {
    return boundary(epoch, pp, served, slot(epoch));
  }

  private static RatifyMonitor.ShadowBoundary boundary(
      long epoch, byte[] pp, byte[] served, long atSlot) {
    return new RatifyMonitor.ShadowBoundary(
        epoch, atSlot, pp, List.of(), List.of(), GovRelation.ROOT, null, null, UNBOUNDED, served);
  }

  private static GovState seeded(GovAction action) {
    return GovState.seeded(Map.of(id(7), procedure(action)), Map.of());
  }

  private static LongFunction<Inputs> inputs(long treasury) {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            treasury);
  }

  private static GovAction depositChange() {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(NEW_DEPOSIT).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId id(int b) {
    byte[] tx = new byte[32];
    tx[0] = (byte) b;
    return new GovActionId(tx, 0);
  }

  private static byte[] rewardAccount() {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) 0xe0;
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
  }

  /** Not a block: the tap must tolerate it. */
  private static byte[] fakeBlock() {
    return new byte[] {(byte) 0x82, 0x00, 0x00};
  }

  private static CostModels models(long first) {
    long[] v2 = new long[175];
    Arrays.fill(v2, 7L);
    v2[0] = first;
    return new CostModels(Map.of(CostModels.PLUTUS_V2, v2));
  }

  private static ProtocolParams params(CostModels models, long minFeeA, long minFeeB) {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        0,
        0,
        0,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        0,
        models,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0);
  }

  private static ProtocolParams deposits(long keyDeposit, long govActionDeposit) {
    return new ProtocolParams(
        0,
        0,
        keyDeposit,
        0,
        0,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        govActionDeposit,
        CostModels.EMPTY,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0);
  }

  private static ProtocolParams fees(long minFeeA, long minFeeB) {
    return params(CostModels.EMPTY, minFeeA, minFeeB);
  }

  private static RatifyShadowEvidence.Tally judge(
      ConwayBlockBody.BlockTransaction tx, ProtocolParams shadow, ProtocolParams control) {
    RatifyShadowEvidence.Tally t = new RatifyShadowEvidence.Tally();
    RatifyShadowEvidence.judge(List.of(tx), shadow, MAJOR, control, MAJOR, t);
    return t;
  }

  /** One spend input, no outputs, a PlutusV2 redeemer, its script_data_hash under {@code m}. */
  private static ConwayBlockBody.BlockTransaction plutusTx(CostModels m, long fee) {
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(42)
            .writeArrayHeader(2)
            .writeUInt(1_000)
            .writeUInt(2_000)
            .toByteArray();
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(wits, Set.of(WitnessSet.PlutusScript.Language.V2), m, MAJOR)
            .orElseThrow();
    CborWriter body = new CborWriter().writeMapHeader(4);
    input(body);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(fee);
    body.writeUInt(11).writeBytes(sdh);
    return single(body.toByteArray(), wits);
  }

  /** A datum in the witness set, no redeemer, its script_data_hash (empty language views). */
  private static ConwayBlockBody.BlockTransaction datumTx(CostModels m) {
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeUInt(42)
            .toByteArray();
    byte[] sdh = ScriptIntegrity.scriptDataHash(wits, Set.of(), m, MAJOR).orElseThrow();
    CborWriter body = new CborWriter().writeMapHeader(4);
    input(body);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(2_000_000L);
    body.writeUInt(11).writeBytes(sdh);
    return single(body.toByteArray(), wits);
  }

  /** A stake registration (tag 7) alone, declaring {@code keyDeposit}. */
  private static ConwayBlockBody.BlockTransaction regTx(long fee, long keyDeposit) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    input(body);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(fee);
    body.writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0x22))
        .writeUInt(keyDeposit);
    return single(body.toByteArray(), new CborWriter().writeMapHeader(0).toByteArray());
  }

  /** A stake registration (tag 7) and an info-action proposal, with the deposits given. */
  private static ConwayBlockBody.BlockTransaction govTx(
      long fee, long keyDeposit, long proposalDeposit) {
    CborWriter body = new CborWriter().writeMapHeader(5);
    input(body);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(fee);
    body.writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0x22))
        .writeUInt(keyDeposit);
    body.writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(proposalDeposit)
        .writeBytes(rewardAccount())
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("https://example.invalid/a")
        .writeBytes(filled(32, 0x33));
    return single(body.toByteArray(), new CborWriter().writeMapHeader(0).toByteArray());
  }

  private static void input(CborWriter body) {
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x44))
        .writeUInt(0);
  }

  private static ConwayBlockBody.BlockTransaction single(byte[] body, byte[] wits) {
    byte[] bodies = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    byte[] witnesses = new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    List<ConwayBlockBody.BlockTransaction> txs =
        ConwayBlockBody.decode(List.of(bodies, witnesses, aux, invalid)).transactions();
    assertEquals(1, txs.size());
    assertTrue(txs.get(0).decoded(), "fixture tx decodes");
    return txs.get(0);
  }

  private static long nanos(String metrics, String name) {
    for (String line : metrics.split("\n")) {
      if (line.startsWith(name + " ")) {
        return Long.parseLong(line.substring(name.length() + 1).trim());
      }
    }
    return -1;
  }

  private static byte[] fixture(String path) throws IOException {
    try (var in = RatifyEnactShadowTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static List<Map<String, String>> rows(Path csv) throws IOException {
    List<String> lines = Files.readAllLines(csv);
    String[] header = lines.get(0).split(",", -1);
    List<Map<String, String>> out = new java.util.ArrayList<>();
    for (String line : lines.subList(1, lines.size())) {
      String[] cells = line.split(",", -1);
      assertEquals(header.length, cells.length, "one cell per column");
      Map<String, String> row = new java.util.LinkedHashMap<>();
      for (int i = 0; i < header.length; i++) {
        row.put(header[i], cells[i]);
      }
      out.add(row);
    }
    return out;
  }

  private static Map<String, String> lastRow(Path csv) throws IOException {
    List<Map<String, String>> all = rows(csv);
    return all.get(all.size() - 1);
  }

  /** Conway PParams, 31 fields, every voting threshold zero; {@code models} at position 15. */
  static byte[] pparams(int major, long deposit, CostModels models) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i <= 8; i++) {
      w.writeUInt(0); // 0..8 minFeeA .. nOpt
    }
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeEncoded(models.encodeCbor()); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize
    w.writeUInt(0); // 20 collateralPercentage
    w.writeUInt(0); // 21 maxCollateralInputs
    zeroThresholds(w, 5); // 22 poolVotingThresholds
    zeroThresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(0); // 26 govActionLifetime
    w.writeUInt(deposit); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    zeroRational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C5-PP (supervisor, 2026-11-14, live data): the darwin-2 PREPROD producer logged 28 "multi-peer
 * branch ledger divergence" lines, all {@code tx execution units (17465877 mem, 5557924974 steps)
 * exceed maxTxExUnits (16500000 mem, 10000000000 steps, ExUnitsTooBigUTxO)} (tx 163bbdc1…, block
 * 372c6e6a… at slot 138835238; block 8a65571b… at slot 138901227). Preprod enacted {@code
 * maxTxExUnits.mem} 16.5M to 17.5M (and {@code maxBlockExUnits.mem} 72M to 77.5M) at epoch 305
 * (Koios {@code epoch_params}); the whole network accepted those blocks. With C5's ENFORCE default
 * the gate would have refused them and bean would have forked off preprod.
 *
 * <p>Root cause: on a snapshot boot the block validator's parameters are the snapshot's {@code
 * curPParams} (SnapshotBoot.buildSnapshotValidators) plus the one-shot enactment at {@code
 * bootstrapEpoch + 1}. Every later boundary's enacted {@code ParameterChange} reached the
 * validator, the mempool and the served pparams only with {@code -Dcardano.bean.ratify.enact=true},
 * and that flag was off by default (GovernanceBoot.buildRatifyMonitor). Upstream the parameters
 * every rule reads are the ledger state's {@code curPParams}, replaced at each EPOCH by the enacted
 * {@code nextEpochPParams}. The flag is now on by default; {@code =false} remains the escape hatch,
 * and under it (or after any boundary the monitor could not tally) a divergence judged under
 * parameters that may not be the chain's is unjudged, never a verdict.
 *
 * <p>Fixture: the {@code Regression_ws76_served_major_follows_ratify} shape through the real {@link
 * GovernanceBoot#buildRatifyMonitor}. The first monitored boundary {@link #E} takes the snapshot's
 * own outcome; the pulser frozen on entering {@link #E} enacts the preprod epoch-305 change at
 * {@link #E}{@code + 1}. A block is judged with {@link BlockValidator#judgeBranchFromLiveTip}, the
 * call the multi-peer gate's forward path makes (MultiPeerBranchLedgerGate.validateNow).
 */
final class Regression_c5pp_enacted_tx_ex_units_follow_the_chain {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final int MAJOR = 10;

  private static final long OLD_TX_MEM = 16_500_000L;
  private static final long NEW_TX_MEM = 17_500_000L;
  private static final long TX_STEPS = 10_000_000_000L;
  private static final long OLD_BLOCK_MEM = 72_000_000L;
  private static final long NEW_BLOCK_MEM = 77_500_000L;
  private static final long BLOCK_STEPS = 20_000_000_000L;

  /** The live preprod transaction 163bbdc1…: 17,465,877 mem, 5,557,924,974 steps. */
  private static final long PREPROD_MEM = 17_465_877L;

  private static final long PREPROD_STEPS = 5_557_924_974L;

  private String previous;

  @BeforeEach
  void unsetTheFlag() {
    previous = System.getProperty(PROPERTY);
    System.clearProperty(PROPERTY);
  }

  @AfterEach
  void restoreTheFlag() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    } else {
      System.clearProperty(PROPERTY);
    }
  }

  // ---- the shipped default ------------------------------------------------------------------

  /**
   * (−) The preprod case. Before the fix the validator kept the snapshot's 16.5M after the enacting
   * boundary and reported ExUnitsTooBigUTxO for the 17,465,877-mem transaction; the gate under
   * ENFORCE refuses on that. After the fix it judges under the enacted 17.5M.
   */
  @Test
  void theEnactedRaiseIsWhatTheValidatorJudgesUnder(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 1), new byte[0]); // cross the enacting boundary

    assertEquals(NEW_TX_MEM, b.blocks().rulesForSlot(slot(E + 1) + 10).params().maxTxExUnitsMem());
    BlockValidator.BranchJudgement j = judge(b.blocks(), slot(E + 1) + 10, PREPROD_MEM);
    assertEquals(List.of(), j.phase1(), "the network accepted this transaction");
    assertNull(j.unjudgeable());
    // The siblings the same sink feeds: the mempool (admission, forge re-check) and N2C.
    assertEquals(NEW_TX_MEM, b.mempool().publishedProtocolParams().maxTxExUnitsMem(), "mempool");
    ProtocolParams served =
        SnapshotLoader.protocolParamsFromArray(b.served().protocolParametersCbor());
    assertEquals(NEW_TX_MEM, served.maxTxExUnitsMem(), "served pparams (GetCurrentPParams)");
    assertEquals(NEW_BLOCK_MEM, served.maxBlockExUnitsMem(), "maxBlockExUnits follows too");
    assertEquals(
        NEW_BLOCK_MEM,
        b.blocks().rulesForSlot(slot(E + 1) + 10).params().maxBlockExUnitsMem(),
        "the validator's maxBlockExUnits");
  }

  /**
   * (−) The first block of the enacting epoch is judged BEFORE the tip crosses into it, as upstream
   * ticks the ledger across the boundary first: under the decided 17.5M, not the tip's 16.5M.
   */
  @Test
  void theCrossingBlockIsJudgedUnderTheDecidedLimit(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);

    BlockValidator.BranchJudgement crossing = judge(b.blocks(), slot(E + 1), PREPROD_MEM);
    assertEquals(List.of(), crossing.phase1());
    assertNull(crossing.unjudgeable());
  }

  /** (+) A transaction above the CURRENT (enacted) limit is still refused. */
  @Test
  void aTransactionAboveTheEnactedLimitIsStillRefused(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 1), new byte[0]);

    BlockValidator.BranchJudgement j = judge(b.blocks(), slot(E + 1) + 10, NEW_TX_MEM + 1);
    assertNull(j.unjudgeable());
    assertTrue(
        j.phase1().stream()
            .anyMatch(d -> d.contains("ExUnitsTooBigUTxO") && d.contains(NEW_TX_MEM + " mem")),
        "refused against the enacted 17.5M: " + j.phase1());
  }

  /** (+) Before the enacting boundary the old limit is the chain's, and it binds. */
  @Test
  void beforeTheBoundaryTheOldLimitStillBinds(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);

    BlockValidator.BranchJudgement j = judge(b.blocks(), slot(E) + 10, PREPROD_MEM);
    assertNull(j.unjudgeable());
    assertTrue(
        j.phase1().stream()
            .anyMatch(d -> d.contains("ExUnitsTooBigUTxO") && d.contains(OLD_TX_MEM + " mem")),
        "epoch E is still under 16.5M: " + j.phase1());
  }

  /**
   * (−/+) A rollback across the enacting boundary puts the old limit back for the earlier epoch,
   * everywhere the sink wrote it, and re-crossing applies the new one again.
   */
  @Test
  void aRollbackAcrossTheBoundaryRestoresTheOldLimitAndReCrossingRaisesItAgain(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    assertEquals(NEW_TX_MEM, b.mempool().publishedProtocolParams().maxTxExUnitsMem());

    b.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));

    assertEquals(OLD_TX_MEM, b.mempool().publishedProtocolParams().maxTxExUnitsMem(), "mempool");
    assertEquals(
        OLD_TX_MEM,
        SnapshotLoader.protocolParamsFromArray(b.served().protocolParametersCbor())
            .maxTxExUnitsMem(),
        "served");
    BlockValidator.BranchJudgement inE = judge(b.blocks(), slot(E) + 10, PREPROD_MEM);
    assertTrue(
        inE.phase1().stream().anyMatch(d -> d.contains("ExUnitsTooBigUTxO")),
        "epoch E re-judged after the rollback is under 16.5M again: " + inE.phase1());

    b.monitor().applyBlock(point(E + 1), new byte[0]); // the replacement branch re-crosses
    BlockValidator.BranchJudgement again = judge(b.blocks(), slot(E + 1) + 10, PREPROD_MEM);
    assertEquals(List.of(), again.phase1());
    assertEquals(NEW_TX_MEM, b.mempool().publishedProtocolParams().maxTxExUnitsMem());
  }

  // ---- when the parameters cannot be known ---------------------------------------------------

  /**
   * (−) The escape hatch {@code =false} keeps the snapshot's parameters (the old behaviour). The
   * monitor still sees the enacted change, so the validator knows its 16.5M may not be the chain's:
   * the divergence is unjudged (the gate holds), not a verdict that the block is invalid.
   */
  @Test
  void withTheEscapeHatchADivergenceUnderStaleParametersIsUnjudged(@TempDir Path dir)
      throws IOException {
    System.setProperty(PROPERTY, "false");
    Boot b = boot(dir, true);
    // The crossing block, judged before the tip enters E + 1: the monitor decided 17.5M for it.
    BlockValidator.BranchJudgement crossing = judge(b.blocks(), slot(E + 1), PREPROD_MEM);
    assertNotNull(crossing.unjudgeable(), "not a verdict: " + crossing.phase1());
    assertEquals(List.of(), crossing.phase1());
    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertEquals(OLD_TX_MEM, b.blocks().rulesForSlot(slot(E + 1) + 10).params().maxTxExUnitsMem());
    BlockValidator.BranchJudgement j = judge(b.blocks(), slot(E + 1) + 10, PREPROD_MEM);
    assertNotNull(j.unjudgeable(), "not a verdict: " + j.phase1());
    assertEquals(List.of(), j.phase1());
    assertTrue(j.unjudgeable().contains("ExUnitsTooBigUTxO"), j.unjudgeable());

    // (+) A block that is clean under the held parameters is still judged and passes.
    BlockValidator.BranchJudgement clean = judge(b.blocks(), slot(E + 1) + 20, 1_000_000L);
    assertNull(clean.unjudgeable());
    assertEquals(List.of(), clean.phase1());
    // (+) An epoch whose parameters are known (E) is still refused normally.
    BlockValidator.BranchJudgement inE = judge(b.blocks(), slot(E) + 10, PREPROD_MEM);
    assertNull(inE.unjudgeable());
    assertTrue(inE.phase1().stream().anyMatch(d -> d.contains("ExUnitsTooBigUTxO")));
  }

  /**
   * (−) A boundary the monitor could not tally (here: no block in E + 1, so no pulser was frozen
   * for the boundary into E + 2) enacted nothing bean knows of, so from that epoch on a divergence
   * is unjudged; a rollback below it forgets that, and the re-crossing decides again.
   */
  @Test
  void afterASkippedBoundaryADivergenceIsUnjudgedUntilRolledBack(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 2), new byte[0]); // E + 1 had no block: E + 2 is skipped
    String why = b.blocks().protocolParamsUncertainty(E + 2);
    assertNotNull(why);
    assertTrue(why.contains("could not tally"), why);
    assertNull(b.blocks().protocolParamsUncertainty(E), "epoch E was tallied");

    BlockValidator.BranchJudgement j = judge(b.blocks(), slot(E + 2) + 10, PREPROD_MEM);
    assertNotNull(j.unjudgeable(), "not a verdict: " + j.phase1());
    assertEquals(List.of(), j.phase1());
    // (+) A clean block of the same epoch is still judged and passes.
    BlockValidator.BranchJudgement clean = judge(b.blocks(), slot(E + 2) + 20, 1_000_000L);
    assertNull(clean.unjudgeable());
    assertEquals(List.of(), clean.phase1());

    b.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));
    String after = b.blocks().protocolParamsUncertainty(E + 2);
    assertTrue(
        after == null || !after.contains("could not tally"), "the re-crossing decides again");
  }

  /** (−) A per-epoch fork (the anchored judge's validator) carries the same uncertainty. */
  @Test
  void anAnchoredForkInsideAnUncertainEpochIsUnjudged(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 2), new byte[0]);
    BlockValidator fork =
        b.blocks().forkForEpoch(E + 2, baseView(), null, null, null).orElseThrow();
    BlockValidator.BranchJudgement j = judge(fork, slot(E + 2) + 10, PREPROD_MEM);
    assertNotNull(j.unjudgeable(), "not a verdict: " + j.phase1());
    assertEquals(List.of(), j.phase1());
    // (+) A fork of a tallied epoch still refuses.
    BlockValidator tallied = b.blocks().forkForEpoch(E, baseView(), null, null, null).orElseThrow();
    BlockValidator.BranchJudgement inE = judge(tallied, slot(E) + 10, PREPROD_MEM);
    assertNull(inE.unjudgeable());
    assertTrue(inE.phase1().stream().anyMatch(d -> d.contains("ExUnitsTooBigUTxO")));
  }

  // ---- round 2 (review of f11efccf3, B2): the linear path, abandoned enactments, restarts ------

  /**
   * (−) The linear follow path ({@code check}, NodeFollower.adoptDecodedBlock) holds, never refuses
   * as invalid, a block whose divergence was found under parameters that may not be the chain's.
   * Before round 2 it threw {@code cause=PHASE1_BASELINE ... ExUnitsTooBigUTxO} after a skipped
   * boundary. (+) Where the parameters are known it still refuses, and a clean block passes.
   */
  @Test
  void theLinearCheckHoldsAfterASkippedBoundaryAndStillRefusesWhereKnown(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true);
    ValidationException inE =
        assertThrows(
            ValidationException.class, () -> b.blocks().check(slot(E) + 10, body(PREPROD_MEM)));
    assertTrue(
        inE.getMessage().contains("cause=" + BlockValidator.PHASE1_BASELINE_CAUSE)
            && inE.getMessage().contains("ExUnitsTooBigUTxO"),
        inE.getMessage());

    b.monitor().applyBlock(point(E + 2), new byte[0]); // E + 1 had no block: E + 2 is skipped
    ValidationException held =
        assertThrows(
            ValidationException.class, () -> b.blocks().check(slot(E + 2) + 10, body(PREPROD_MEM)));
    assertTrue(
        held.getMessage().contains("cause=" + BlockValidator.PARAMS_UNKNOWN_CAUSE)
            && held.getMessage().contains("HELD, not a verdict")
            && held.getMessage().contains("could not tally")
            && held.getMessage().contains("ExUnitsTooBigUTxO"),
        held.getMessage());
    assertEquals(Optional.of(BlockValidator.PARAMS_UNKNOWN_CAUSE), b.blocks().lastRejectionCause());
    assertTrue(b.blocks().protocolParamsUncertaintyMetrics().contains("held_total 1"));

    assertTrue(b.blocks().check(slot(E + 2) + 20, body(1_000_000L)), "a clean block passes");
  }

  /**
   * (−) An enactment the monitor gave up delivering after its retries (ABANDONED) leaves the
   * parameters unknown from that epoch: a divergence there is held on both paths.
   */
  @Test
  void anAbandonedEnactmentLeavesTheParametersUnknown() {
    byte[] snapshotParams = pparams(OLD_TX_MEM, OLD_BLOCK_MEM);
    BlockValidator v =
        new BlockValidator(
            baseView(), SnapshotLoader.protocolParamsFromArray(snapshotParams), 0, true);
    v.setEpochOfSlot(EPOCHS::epochOf);
    GovState gov = GovState.seeded(Map.of(proposalId(), procedure(exUnitsRaise())), Map.of());
    RatifyMonitor m =
        RatifyMonitor.pointAware(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            () -> gov,
            () -> VoteDelegationState.EMPTY,
            c -> 0L,
            Map::of,
            () -> snapshotParams,
            bestEffortInputs(),
            (epoch, pp) -> {
              throw new IllegalStateException("the consumer is down");
            });
    m.setEnactAbandonedSink(epoch -> GovernanceBoot.markAbandonedEnactment(v, epoch));
    m.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(snapshotParams, GovRelation.ROOT, List.of(), List.of()));
    m.applyBlock(point(E), new byte[0]);
    for (int i = 1; i <= 12; i++) {
      m.applyBlock(new LedgerPoint(slot(E + 1) + i, new byte[32]), new byte[0]);
    }
    String why = v.protocolParamsUncertainty(E + 1);
    assertNotNull(why, "abandoned: unknown");
    assertTrue(why.contains("abandoned"), why);
    BlockValidator.BranchJudgement j = judge(v, slot(E + 1) + 30, PREPROD_MEM);
    assertNotNull(j.unjudgeable(), "not a verdict: " + j.phase1());
  }

  /**
   * (−) A restart keeps the marks: a validator re-armed on the same db directory reads them back,
   * so a skipped boundary is still unknown after the restart (a TRUST resume would install the
   * freeze's array and nothing would re-derive the skip). A rollback below the mark removes it on
   * disk too.
   */
  @Test
  void aRestartAfterASkipKeepsTheMark(@TempDir Path dir) throws IOException {
    Path store = dir.resolve(StorageStage.PPARAMS_UNKNOWN_FILE);
    Boot b = boot(dir, true);
    b.blocks().persistProtocolParamsUncertainty(store);
    b.monitor().applyBlock(point(E + 2), new byte[0]); // skipped
    assertTrue(Files.readString(store).startsWith((E + 2) + "\t"), Files.readString(store));

    BlockValidator restarted =
        new BlockValidator(
            baseView(),
            SnapshotLoader.protocolParamsFromArray(pparams(OLD_TX_MEM, OLD_BLOCK_MEM)),
            0,
            true);
    restarted.setEpochOfSlot(EPOCHS::epochOf);
    assertNull(restarted.protocolParamsUncertainty(E + 2), "fixture: nothing in memory yet");
    restarted.persistProtocolParamsUncertainty(store);
    String why = restarted.protocolParamsUncertainty(E + 2);
    assertNotNull(why);
    assertTrue(why.contains("could not tally"), why);
    assertNotNull(judge(restarted, slot(E + 2) + 10, PREPROD_MEM).unjudgeable());
    ValidationException held =
        assertThrows(
            ValidationException.class, () -> restarted.check(slot(E + 2) + 10, body(PREPROD_MEM)));
    assertTrue(held.getMessage().contains("cause=" + BlockValidator.PARAMS_UNKNOWN_CAUSE));

    restarted.forgetProtocolParamsUncertaintyAfter(E);
    assertEquals("", Files.readString(store), "the rollback is persisted too");
  }

  // ---- round 3 (review of 18b908a91): suspect RATIFY inputs, no monitor, db-bound marks ------

  /**
   * (−) N1, DRep FALLBACK: the boundary into E + 1 tables a ParameterChange and is tallied with no
   * DRep expiry tracked (recorded under-ratifying on mainnet 645). Its decision may be confidently
   * wrong: the crossing block (before the tip enters E + 1) and the epoch after it are held, not
   * refused. (+) With tracked activity the same boundary is not suspect and refuses normally.
   */
  @Test
  void aFallbackDRepTallyOverAParameterChangeLeavesTheEpochUnknown(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true, sound(), DRepActivity.UNTRACKED);
    assertSuspectBoundary(b, "FALLBACK");
  }

  /** (−) N1, an empty SPO stake distribution: every SPO threshold fails, so held. */
  @Test
  void anEmptySpoDistributionOverAParameterChangeLeavesTheEpochUnknown(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true, inputs(List.of(), List.of()), DRepActivity.EMPTY, false);
    assertSuspectBoundary(b, "SPO stake distribution is empty");
  }

  /** (−) N1, a committee none of whose members has a hot key: no committee vote can pass. */
  @Test
  void aCommitteeWithoutHotKeysOverAParameterChangeLeavesTheEpochUnknown(@TempDir Path dir)
      throws IOException {
    java.util.function.LongFunction<Inputs> noHotKeys =
        inputs(
            ((Inputs) sound().apply(0)).spoStakes(),
            List.of(new GovernanceEnactment.CommitteeMember(Optional.empty(), true)));
    Boot b = boot(dir, true, noHotKeys, DRepActivity.EMPTY);
    assertSuspectBoundary(b, "no committee member has a hot key");
  }

  /** (+) N1: sound inputs are not suspect; the refusal at E + 1 stands. */
  @Test
  void soundInputsAreNotSuspect(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);
    assertNull(b.monitor().suspectTally(E + 1));
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    assertNull(b.blocks().protocolParamsUncertainty(E + 1));
    assertNull(judge(b.blocks(), slot(E + 1) + 10, NEW_TX_MEM + 1).unjudgeable());
  }

  private static void assertSuspectBoundary(Boot b, String reason) {
    String ahead = b.monitor().suspectTally(E + 1);
    assertNotNull(ahead, "suspect");
    assertTrue(ahead.contains(reason), ahead);
    BlockValidator.BranchJudgement crossing = judge(b.blocks(), slot(E + 1), NEW_TX_MEM + 1);
    assertNotNull(crossing.unjudgeable(), "crossing block held: " + crossing.phase1());
    b.monitor().applyBlock(point(E + 1), new byte[0]);
    String marked = b.blocks().protocolParamsUncertainty(E + 1);
    assertNotNull(marked, "marked when the tip enters E + 1");
    assertTrue(marked.contains(reason), marked);
    assertNotNull(judge(b.blocks(), slot(E + 1) + 10, NEW_TX_MEM + 1).unjudgeable());
    // (+) the epoch before is untouched and still refuses
    assertNull(judge(b.blocks(), slot(E) + 10, PREPROD_MEM).unjudgeable());
  }

  /** (−) A boot with a block validator but no RATIFY monitor follows nothing: marked. */
  @Test
  void aBootWithoutARatifyMonitorIsMarked() {
    BlockValidator snapshotBoot =
        new BlockValidator(
            baseView(),
            SnapshotLoader.protocolParamsFromArray(pparams(OLD_TX_MEM, OLD_BLOCK_MEM)),
            0,
            true);
    snapshotBoot.setEpochOfSlot(EPOCHS::epochOf);
    GovernanceBoot.markNoRatifyMonitor(snapshotBoot, BOOTSTRAP);
    assertNull(snapshotBoot.protocolParamsUncertainty(BOOTSTRAP), "the snapshot's own epoch");
    assertTrue(snapshotBoot.protocolParamsUncertainty(E).contains("no RATIFY monitor"));

    BlockValidator fromGenesis =
        new BlockValidator(
            baseView(),
            SnapshotLoader.protocolParamsFromArray(pparams(OLD_TX_MEM, OLD_BLOCK_MEM)),
            0,
            true);
    fromGenesis.setEpochOfSlot(EPOCHS::epochOf);
    GovernanceBoot.markNoRatifyMonitor(fromGenesis, null);
    assertTrue(fromGenesis.protocolParamsUncertainty(0).contains("no RATIFY monitor"));
  }

  /** N2: the hold message names the escape and says deleting the marks file does not adopt. */
  @Test
  void theHoldMessageNamesTheOperatorsEscape(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, true);
    b.monitor().applyBlock(point(E + 2), new byte[0]); // skipped
    ValidationException held =
        assertThrows(
            ValidationException.class,
            () -> b.blocks().check(slot(E + 2) + 10, body(PREPROD_MEM)));
    assertTrue(held.getMessage().contains(BlockValidator.GENERAL_KILL_SWITCH), held.getMessage());
    assertTrue(held.getMessage().contains("-Dcardano.bean.multipeer.ledgerGate=monitor"));
    assertTrue(held.getMessage().contains("does NOT adopt it"));
    assertTrue(held.getMessage().contains("rollback below its epoch"));
  }

  /**
   * (−) N4: a marks file written for another db is ignored and moved aside; (+) one written for
   * this db is restored, and a boot that re-folds forgets the marks its fold re-derives.
   */
  @Test
  void theMarksFileIsBoundToItsDbAndRederivedMarksAreForgotten(@TempDir Path dir)
      throws IOException {
    Path store = dir.resolve(StorageStage.PPARAMS_UNKNOWN_FILE);
    String thisDb = StorageStage.pparamsUnknownIdentity(1L, null, point(BOOTSTRAP));
    String otherDb = StorageStage.pparamsUnknownIdentity(1L, null, point(BOOTSTRAP + 1));
    BlockValidator writer = fresh();
    writer.persistProtocolParamsUncertainty(store, otherDb);
    writer.markProtocolParamsUncertain(E + 2, "a skip in another db");

    BlockValidator reader = fresh();
    reader.persistProtocolParamsUncertainty(store, thisDb);
    assertNull(reader.protocolParamsUncertainty(E + 2), "another db's mark is not this one's");
    assertTrue(Files.exists(dir.resolve(StorageStage.PPARAMS_UNKNOWN_FILE + ".stale")));
    assertFalse(Files.exists(store), "moved aside");

    BlockValidator ours = fresh();
    ours.persistProtocolParamsUncertainty(store, thisDb);
    ours.markProtocolParamsUncertain(E + 2, "a skip in this db");
    assertTrue(Files.readString(store).startsWith("#db " + thisDb + "\n"));
    BlockValidator restarted = fresh();
    restarted.persistProtocolParamsUncertainty(store, thisDb);
    assertNotNull(restarted.protocolParamsUncertainty(E + 2), "this db's mark is restored");

    // A TRUST replay from a settled point in epoch E re-derives E + 1 onwards.
    StorageStage.forgetRederivedPparamsMarks(restarted, slot(E) + 5, null, EPOCHS, true);
    assertNull(restarted.protocolParamsUncertainty(E + 2), "re-derived by the replay");
    // A TRUST replay from a settled point after the mark keeps it.
    BlockValidator later = fresh();
    later.persistProtocolParamsUncertainty(store, thisDb);
    later.markProtocolParamsUncertain(E + 2, "a skip in this db");
    StorageStage.forgetRederivedPparamsMarks(later, slot(E + 3) + 5, null, EPOCHS, true);
    assertNotNull(later.protocolParamsUncertainty(E + 2), "below the replay: kept");
    // A re-fold from genesis re-derives everything (a store that holds block 0).
    StorageStage.forgetRederivedPparamsMarks(later, null, null, EPOCHS, true);
    assertNull(later.protocolParamsUncertainty(E + 2));
  }

  /** A line that does not parse is skipped; the rest of the file loads (N3). */
  @Test
  void anUnreadableLineIsSkippedAndTheRestLoads(@TempDir Path dir) throws IOException {
    Path store = dir.resolve(StorageStage.PPARAMS_UNKNOWN_FILE);
    Files.writeString(store, "#db x\nnot-a-number\tbroken\n" + (E + 2) + "\tkept\n");
    BlockValidator v = fresh();
    v.persistProtocolParamsUncertainty(store, "x");
    assertNotNull(v.protocolParamsUncertainty(E + 2));
  }

  private static BlockValidator fresh() {
    BlockValidator v =
        new BlockValidator(
            baseView(),
            SnapshotLoader.protocolParamsFromArray(pparams(OLD_TX_MEM, OLD_BLOCK_MEM)),
            0,
            true);
    v.setEpochOfSlot(EPOCHS::epochOf);
    return v;
  }

  // ---- round 4 (review of bd1b7ee8b): F2 and the listed test gaps ---------------------------

  /**
   * (−) F2: a suspect-input detector that throws must not turn the tallied boundary into a skip
   * (which would discard the enactment): the raise is still enacted everywhere, and the epoch is
   * marked unknown because its inputs could not be checked.
   */
  @Test
  void aThrowingDetectorDoesNotCancelTheEnactmentAndMarksTheEpoch(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true);
    b.monitor()
        .setSuspectDetectorForTesting(
            epoch -> {
              throw new IllegalStateException("detector down");
            });
    b.monitor().applyBlock(point(E + 1), new byte[0]);

    assertEquals(NEW_TX_MEM, b.mempool().publishedProtocolParams().maxTxExUnitsMem(), "mempool");
    assertEquals(
        NEW_TX_MEM,
        SnapshotLoader.protocolParamsFromArray(b.served().protocolParametersCbor())
            .maxTxExUnitsMem(),
        "served: the enactment was not discarded");
    String why = b.blocks().protocolParamsUncertainty(E + 1);
    assertNotNull(why);
    assertTrue(why.contains("could not be checked"), why);
  }

  /** (−) A boundary that tables only a hard fork is at stake too: FALLBACK there is suspect. */
  @Test
  void aHardForkOnlyBoundaryWithAFallbackTallyIsSuspect(@TempDir Path dir) throws IOException {
    GovAction hardFork =
        new GovAction.HardForkInitiation(
            Optional.empty(), new com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion(11, 0));
    Boot b = boot(dir, true, sound(), DRepActivity.UNTRACKED, true, hardFork);
    String why = b.monitor().suspectTally(E + 1);
    assertNotNull(why);
    assertTrue(why.contains("FALLBACK"), why);
  }

  /** (+) A boundary tabling no parameter change or hard fork is never suspect, even FALLBACK. */
  @Test
  void aBoundaryWithNothingAtStakeIsNotSuspect(@TempDir Path dir) throws IOException {
    Boot b =
        boot(
            dir,
            true,
            inputs(List.of(), List.of()),
            DRepActivity.UNTRACKED,
            false,
            new GovAction.InfoAction());
    assertNull(b.monitor().suspectTally(E + 1));
  }

  /** (+) A committee where some members hold hot keys is not suspect (a legitimate state). */
  @Test
  void aCommitteeWithSomeHotKeysIsNotSuspect(@TempDir Path dir) throws IOException {
    java.util.function.LongFunction<Inputs> someHotKeys =
        inputs(
            sound().apply(0).spoStakes(),
            List.of(
                new GovernanceEnactment.CommitteeMember(Optional.empty(), true),
                new GovernanceEnactment.CommitteeMember(
                    Optional.of(Credential.keyHash(filled(28, 0x61))), true)));
    Boot b = boot(dir, true, someHotKeys, DRepActivity.EMPTY);
    assertNull(b.monitor().suspectTally(E + 1));
  }

  /**
   * N4 gap: on a fresh fold from a snapshot the boot forgets the marks after the snapshot's epoch
   * (the fold re-derives those boundaries) and keeps the earlier ones.
   */
  @Test
  void aFreshFoldFromTheSnapshotForgetsOnlyTheMarksAfterItsEpoch(@TempDir Path dir)
      throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    byte[] snapshot = Files.readAllBytes(state);
    long snapshotEpoch = SnapshotLoader.loadEpoch(snapshot);

    BlockValidator after = fresh();
    after.markProtocolParamsUncertain(snapshotEpoch + 2, "a skip after the snapshot");
    StorageStage.forgetRederivedPparamsMarks(after, null, snapshot, EPOCHS, false);
    assertNull(after.protocolParamsUncertainty(snapshotEpoch + 2), "re-derived by the fold");

    BlockValidator atOrBefore = fresh();
    atOrBefore.markProtocolParamsUncertain(snapshotEpoch, "no monitor on an earlier boot");
    StorageStage.forgetRederivedPparamsMarks(atOrBefore, null, snapshot, EPOCHS, false);
    assertNotNull(atOrBefore.protocolParamsUncertainty(snapshotEpoch), "not re-derived: kept");
  }

  /**
   * (−) review-4 G2: a partial σ (the σ-fold census is not clean, so the SPO and DRep stake the
   * tally reads may be wrong) over a ParameterChange boundary is suspect: crossing block held,
   * epoch marked once entered.
   */
  @Test
  void aPartialSigmaOverAParameterChangeLeavesTheEpochUnknown(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, true);
    b.monitor().setSigmaReadiness(() -> false);
    assertSuspectBoundary(b, "σ stake state is partial");
  }

  // ---- fixture -------------------------------------------------------------------------------

  private record Boot(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      Mempool mempool,
      GovernanceTracker governance,
      RatifyMonitor monitor) {}

  private static Boot boot(Path dir, boolean seedSnapshotOutcome) throws IOException {
    return boot(dir, seedSnapshotOutcome, sound(), DRepActivity.EMPTY, true);
  }

  private static Boot boot(
      Path dir,
      boolean seedSnapshotOutcome,
      java.util.function.LongFunction<Inputs> inputs,
      DRepActivity drepActivity)
      throws IOException {
    return boot(dir, seedSnapshotOutcome, inputs, drepActivity, true);
  }

  /**
   * @param inputs the RATIFY inputs each freeze takes ({@link #sound()}: one staked SPO, no
   *     committee)
   * @param drepActivity the governance state's DRep activity ({@link DRepActivity#EMPTY} is
   *     tracked; {@link DRepActivity#UNTRACKED} makes the tally a FALLBACK)
   * @param spoStake whether the ledger tracker holds a pool distribution (the SPO electorate is
   *     live, LiveRatifyInputs; none is an empty SPO stake distribution)
   */
  private static Boot boot(
      Path dir,
      boolean seedSnapshotOutcome,
      java.util.function.LongFunction<Inputs> inputs,
      DRepActivity drepActivity,
      boolean spoStake)
      throws IOException {
    return boot(dir, seedSnapshotOutcome, inputs, drepActivity, spoStake, exUnitsRaise());
  }

  private static Boot boot(
      Path dir,
      boolean seedSnapshotOutcome,
      java.util.function.LongFunction<Inputs> inputs,
      DRepActivity drepActivity,
      boolean spoStake,
      GovAction tabled)
      throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(state), null);
    byte[] snapshotParams = pparams(OLD_TX_MEM, OLD_BLOCK_MEM);
    served.enact(snapshotParams); // the snapshot's curPParams: preprod before epoch 305
    ProtocolParams params = SnapshotLoader.protocolParamsFromArray(snapshotParams);
    BlockValidator blocks = new BlockValidator(baseView(), params, 0, true);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    Mempool mempool = new Mempool(new HashMap<>(), params, 0, 1 << 20);
    mempool.setProtocolMajor(MAJOR);
    GovernanceTracker governance =
        new GovernanceTracker(
            GovState.seeded(Map.of(proposalId(), procedure(tabled)), Map.of())
                .withDRepActivity(drepActivity),
            VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            served::protocolParametersCbor, // the snapshot arm reads the served pparams
            inputs,
            pp -> {
              /* the snapshot arm discards the candidate */
            },
            "snapshot",
            (g, o) -> {
              /* nothing else consumes the outcome in this fixture */
            });
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, trackerWithOnePool(BOOTSTRAP, spoStake), served, blocks, mempool);
    if (seedSnapshotOutcome) {
      // As the snapshot arm does: the first boundary takes the snapshot's own outcome (nothing
      // enacted); the pulser frozen on entering E decides the raise for E + 1.
      monitor.seedSnapshotOutcome(
          E, new RatifyLoop.Outcome(snapshotParams, GovRelation.ROOT, List.of(), List.of()));
    }
    monitor.applyBlock(point(E), new byte[0]); // the tip enters E
    return new Boot(served, blocks, mempool, governance, monitor);
  }

  private static BlockValidator.BranchJudgement judge(BlockValidator v, long slot, long mem) {
    return v.judgeBranchFromLiveTip(
        List.of(new BlockValidator.BranchBlock(slot, new byte[32], body(mem))));
  }

  private static ConwayBlockBody body(long mem) {
    return new ConwayBlockBody(List.of(plutusSpendTx(mem, PREPROD_STEPS)));
  }

  /** Preprod epoch 305: maxTxExUnits.mem 16.5M to 17.5M, maxBlockExUnits.mem 72M to 77.5M. */
  private static GovAction exUnitsRaise() {
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(20).writeArrayHeader(2).writeUInt(NEW_TX_MEM).writeUInt(TX_STEPS);
    w.writeUInt(21).writeArrayHeader(2).writeUInt(NEW_BLOCK_MEM).writeUInt(BLOCK_STEPS);
    return new GovAction.ParameterChange(Optional.empty(), w.toByteArray(), Optional.empty());
  }

  /**
   * C5-PP N1: a ledger tracker in {@code epoch} whose stake snapshots seat one pool, so the RATIFY
   * monitor's live SPO electorate (FullNodeMain.spoVotingPoolStakes) is not empty; {@code false}
   * gives the empty tracker. Package-visible: the from-genesis regression shares it.
   */
  static LedgerStateTracker trackerWithOnePool(long epoch, boolean spoStake) {
    if (!spoStake) {
      return new LedgerStateTracker();
    }
    com.zw3rk.bean.ledger.conway.LedgerState s = new com.zw3rk.bean.ledger.conway.LedgerState();
    byte[] pool = filled(28, 0x51);
    String poolHex = HexFormat.of().formatHex(pool);
    Credential delegator = Credential.keyHash(filled(28, 0x52));
    com.zw3rk.bean.ledger.conway.StakeSnapshot snapshot =
        new com.zw3rk.bean.ledger.conway.StakeSnapshot(
            Map.of(delegator, 1_000_000_000L),
            Map.of(delegator, pool),
            Map.of(poolHex, filled(32, 0x53)),
            Map.of(
                poolHex,
                new com.zw3rk.bean.ledger.conway.PoolParameters(
                    1_000L,
                    340L,
                    Ratio.of(1, 50),
                    Credential.keyHash(filled(28, 0x54)),
                    List.of())));
    s.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    return new LedgerStateTracker(s);
  }

  /**
   * C5-PP N1: inputs the monitor can trust: one staked SPO (an empty SPO distribution is a
   * suspect tally) and no committee (members without hot keys would be).
   */
  private static java.util.function.LongFunction<Inputs> sound() {
    return inputs(
        List.of(
            new GovernanceEnactment.SpoStake(
                Credential.keyHash(filled(28, 0x51)),
                1_000_000L,
                com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote.ABSTAIN)),
        List.of());
  }

  private static java.util.function.LongFunction<Inputs> inputs(
      List<GovernanceEnactment.SpoStake> spos, List<GovernanceEnactment.CommitteeMember> members) {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            spos,
            1_000_000L,
            new CommitteeState(members, Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            // healthy: committeeGate auto-rejects an unhealthy, non-bootstrap committee.
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
  }

  // A Plutus V3 spend, its redeemer declaring the given budget (Regression_z_blockexu's shape).

  private static final WitnessSet.PlutusScript VALIDATOR_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static final byte[] SEED = filled(32, 0x42);
  private static final Transaction.Input INPUT = new Transaction.Input(filled(32, 0x0A), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x0C), 0);

  private static Map<Transaction.Input, UtxoEntry> baseView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    Credential scriptCred = Credential.scriptHash(VALIDATOR_V3.scriptHash());
    Credential keyCred = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(INPUT, new UtxoEntry(5_000_000L, scriptCred, MultiAsset.EMPTY));
    view.put(COLLATERAL, new UtxoEntry(5_000_000L, keyCred, MultiAsset.EMPTY));
    return view;
  }

  private static ConwayBlockBody.BlockTransaction plutusSpendTx(long mem, long steps) {
    byte[] txId = Blake2b.hash256(new byte[] {(byte) (mem & 0x7f), 1});
    Transaction tx =
        new Transaction(
            txId,
            List.of(INPUT),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V3),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, steps)));
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
  }

  private static byte[] keyAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * Conway PParams, 31 fields, every voting threshold zero (the ws76 fixture's array), the preprod
   * size, collateral and execution-unit caps, and zero fees and deposits.
   */
  private static byte[] pparams(long maxTxMem, long maxBlockMem) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0 minFeeA
    w.writeUInt(0); // 1 minFeeB
    w.writeUInt(90_112); // 2 maxBlockBodySize (preprod)
    w.writeUInt(16_384); // 3 maxTxSize (preprod)
    w.writeUInt(1_100); // 4 maxBlockHeaderSize (preprod)
    for (int i = 5; i <= 8; i++) {
      w.writeUInt(0); // 5..8 keyDeposit .. nOpt
    }
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(MAJOR).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(maxTxMem).writeUInt(TX_STEPS); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(maxBlockMem).writeUInt(BLOCK_STEPS); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize (preprod)
    w.writeUInt(150); // 20 collateralPercentage (preprod)
    w.writeUInt(3); // 21 maxCollateralInputs (preprod)
    zeroThresholds(w, 5); // 22 poolVotingThresholds
    zeroThresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(0); // 26 govActionLifetime
    w.writeUInt(0); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    zeroRational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i <= n - 1; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}

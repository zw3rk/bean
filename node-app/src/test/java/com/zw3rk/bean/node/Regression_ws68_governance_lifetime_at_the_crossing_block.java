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

import static com.zw3rk.bean.node.Ws58ChainFixtures.DEPOSIT;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTED_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.EPOCH;
import static com.zw3rk.bean.node.Ws58ChainFixtures.GENESIS_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.INFO;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_REMOVED_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.RETURN_CRED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS68 (WS59 item 1, WS58 §2 residual). Upstream applies a block to the TICKED state: TICK runs
 * first, and BBODY takes {@code pp} from the ticked state (cardano-ledger {@code a8202cd7f3},
 * {@code Shelley/Rules/Chain.hs:343,348,371-372}; {@code Shelley/API/Validation.hs:139,213-224}).
 * The EPOCH rule inside that tick installs {@code nextEpochPParams} ({@code
 * Conway/Rules/Epoch.hs:327}, {@code Dijkstra/Rules/Epoch.hs:187}), and GOV gives a new proposal
 * {@code gasExpiresAfter = curEpoch + pp.govActionLifetime} ({@code Conway/Rules/Gov.hs:416-417,
 * 562-563}). So a proposal tabled in the very block that crosses into epoch E expires after {@code
 * E + lifetime(E)}.
 *
 * <p>The follow composite folds governance BEFORE σ and the RATIFY monitor ({@code
 * NodeBootstrap.composeFollowSink}); the monitor, which governance reads its lifetime from, only
 * adopted the enacted lifetime in its own {@code applyBlock}, LAST. Governance therefore gave a
 * proposal in the crossing block the previous epoch's lifetime, while σ (ticked before its own body
 * fold, WS58) gave it the new one: the two then removed it, and returned its deposit, at different
 * boundaries.
 *
 * <p>The node is the production from-genesis wiring ({@link Ws58ChainFixtures#boot}): P1 enacts
 * {@code govActionLifetime = 3} entering epoch 2. Here PX is tabled IN the block that crosses into
 * epoch 2 ({@link Ws58ChainFixtures#ENACTING_BLOCK}), not in the later block the WS58 test uses.
 */
final class Regression_ws68_governance_lifetime_at_the_crossing_block {

  /** Ws58ChainFixtures' bodies with PX moved into the crossing block. */
  private static byte[][][] crossingBodies() {
    byte[][][] b = Ws58ChainFixtures.bodies();
    b[ENACTING_BLOCK] = new byte[][] {INFO};
    b[PX_BLOCK] = new byte[][] {};
    return b;
  }

  private static void apply(BlockSink sink, byte[][][] bodies, int i) {
    sink.applyBlock(Ws58ChainFixtures.point(i), Ws58ChainFixtures.block(bodies[i]));
  }

  /** (+) Red before the fix: governance gave PX {@code 2 + 100}. */
  @Test
  void aProposalTabledInTheCrossingBlockGetsTheEnactedLifetime(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerState sigma = node.sigma().ledgerState();
    byte[][][] bodies = crossingBodies();
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }
    assertEquals(GENESIS_LIFETIME, sigma.govActionLifetime(), "fixture: before the enactment");

    apply(node.sink(), bodies, ENACTING_BLOCK);
    assertEquals(
        2 + ENACTED_LIFETIME,
        sigma.proposalDeposits().get(PX).expiresAfter(),
        "fixture: σ ticks before it folds the crossing block's body (WS58)");
    assertEquals(
        2 + ENACTED_LIFETIME,
        gov.govState().proposalMeta(PX).orElseThrow().expiresAfter(),
        "governance must fold the crossing block under the lifetime its boundary put in force");

    // The consequence: governance (RATIFY's expiry) and σ (the deposit) now act at one boundary.
    for (int i = ENACTING_BLOCK + 1; i < PX_REMOVED_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }
    assertTrue(gov.govState().tabledProposals().containsKey(PX), "PX still tabled in epoch 6");
    assertTrue(sigma.proposalDeposits().containsKey(PX), "and its deposit still held");
    long before = sigma.rewardBalanceOf(RETURN_CRED);
    apply(node.sink(), bodies, PX_REMOVED_BLOCK);
    assertFalse(gov.govState().tabledProposals().containsKey(PX), "RATIFY removed PX entering 7");
    assertFalse(sigma.proposalDeposits().containsKey(PX), "σ returned PX's deposit at the same");
    assertEquals(before + DEPOSIT, sigma.rewardBalanceOf(RETURN_CRED), "to the return account");
    assertTrue(node.sigma().sigmaFoldCensus().clean(), "σ is not quarantined");
  }

  /** (−) The last block before the crossing still folds under the old lifetime. */
  @Test
  void aProposalTabledBeforeTheCrossingKeepsTheOldLifetime(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    byte[][][] bodies = Ws58ChainFixtures.bodies();
    bodies[ENACTING_BLOCK - 1] = new byte[][] {INFO}; // epoch 1
    bodies[PX_BLOCK] = new byte[][] {};
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }
    assertEquals(GENESIS_LIFETIME, node.monitor().currentGovActionLifetime(), "not yet enacted");
    assertEquals(
        1 + GENESIS_LIFETIME,
        gov.govState().proposalMeta(PX).orElseThrow().expiresAfter(),
        "a proposal of epoch 1 expires after the lifetime in force in epoch 1");
    assertEquals(
        1 + GENESIS_LIFETIME,
        node.sigma().ledgerState().proposalDeposits().get(PX).expiresAfter(),
        "σ agrees");

    apply(node.sink(), bodies, ENACTING_BLOCK);
    assertEquals(ENACTED_LIFETIME, node.monitor().currentGovActionLifetime(), "enacted entering 2");
    assertEquals(
        1 + GENESIS_LIFETIME,
        gov.govState().proposalMeta(PX).orElseThrow().expiresAfter(),
        "an already-tabled proposal keeps its expiry");
  }

  /**
   * A rollback across the crossing block puts the old lifetime back (the boundary undo records the
   * lifetime from before the boundary, not the one already adopted for governance's fold), and a
   * new branch then matches a node that never saw the rolled-back one.
   */
  @Test
  void aRollbackAcrossTheCrossingBlockRestoresTheOldLifetime(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node rolled = Ws58ChainFixtures.boot(dir.resolve("rolled"));
    Ws56GenesisChainFixtures.Node clean = Ws58ChainFixtures.boot(dir.resolve("clean"));
    byte[][][] bodies = crossingBodies();
    for (int i = 0; i <= ENACTING_BLOCK; i++) {
      apply(rolled.sink(), bodies, i);
    }
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      apply(clean.sink(), bodies, i);
    }
    LedgerPoint at = Ws58ChainFixtures.point(ENACTING_BLOCK - 1);
    rolled.sink().rollbackTo(at);
    assertEquals(GENESIS_LIFETIME, rolled.monitor().currentGovActionLifetime(), "rolled back");
    assertEquals(state(clean, at), state(rolled, at), "right after the rollback");

    // The new branch tables PX in epoch 1, then crosses into 2 with an empty block.
    LedgerPoint branch = new LedgerPoint(EPOCH + 50, Ws39SettledFixtures.hashFor(200));
    byte[] branchBlock = Ws58ChainFixtures.block(new byte[][] {INFO});
    for (Ws56GenesisChainFixtures.Node n : List.of(rolled, clean)) {
      n.sink().applyBlock(branch, branchBlock);
    }
    assertEquals(state(clean, branch), state(rolled, branch), "PX, folded on the new branch");
    assertEquals(
        1 + GENESIS_LIFETIME,
        rolled
            .wiring()
            .governanceTracker()
            .govState()
            .proposalMeta(PX)
            .orElseThrow()
            .expiresAfter(),
        "PX is tabled under the lifetime in force in epoch 1");

    LedgerPoint crossing = new LedgerPoint(2 * EPOCH + 50, Ws39SettledFixtures.hashFor(201));
    byte[] crossingBlock = Ws58ChainFixtures.block(new byte[][] {});
    for (Ws56GenesisChainFixtures.Node n : List.of(rolled, clean)) {
      n.sink().applyBlock(crossing, crossingBlock);
    }
    assertEquals(ENACTED_LIFETIME, rolled.monitor().currentGovActionLifetime(), "re-crossed");
    assertEquals(state(clean, crossing), state(rolled, crossing), "after the re-crossing");
  }

  /**
   * A dispatch that took the pre-block capture and then failed before the monitor's own {@code
   * applyBlock} (a later sink threw: {@code CompositeBlockSink} rewinds {@code
   * PreFoldGovernanceSink}, which rolls back only governance) leaves no boundary undo behind. The
   * follower's rollback to the parent must still put the old lifetime back.
   */
  @Test
  void aCaptureWhoseBlockNeverCompletedIsUndoneByTheRollback(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    byte[][][] bodies = crossingBodies();
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }
    // The first step of the crossing block's dispatch (PreFoldGovernanceSink), and nothing after.
    node.monitor().captureGovernanceBeforeCrossingBlock(Ws58ChainFixtures.point(ENACTING_BLOCK));
    LedgerPoint parent = Ws58ChainFixtures.point(ENACTING_BLOCK - 1);
    node.sink().rollbackTo(parent);
    assertEquals(
        GENESIS_LIFETIME,
        node.monitor().currentGovActionLifetime(),
        "the rollback to epoch 1 restores the lifetime in force there");

    // The block then applies whole, as on any retry.
    apply(node.sink(), bodies, ENACTING_BLOCK);
    assertEquals(
        2 + ENACTED_LIFETIME,
        node.wiring().governanceTracker().govState().proposalMeta(PX).orElseThrow().expiresAfter(),
        "PX, tabled in the crossing block");
    node.sink().rollbackTo(parent);
    assertEquals(GENESIS_LIFETIME, node.monitor().currentGovActionLifetime(), "and back again");
  }

  /**
   * WS56's invariant: a warm restart (the from-genesis rebuild folds the stored blocks through
   * {@code FromGenesisCertStateReplay.stateFold}, which also runs {@code PreFoldGovernanceSink})
   * reaches the state the cold follow reaches, at the crossing block and after every later block.
   */
  @Test
  void aWarmRebuildThroughTheCrossingBlockEqualsTheColdFold(@TempDir Path dir) {
    byte[][][] bodies = crossingBodies();
    int stored = ENACTING_BLOCK + 1;
    Ws56GenesisChainFixtures.Node cold = Ws58ChainFixtures.boot(dir.resolve("cold"));
    for (int i = 0; i < stored; i++) {
      apply(cold.sink(), bodies, i);
    }
    try (ChainDb prefix =
        Ws39SettledFixtures.chain(
            dir.resolve("prefix"),
            Arrays.copyOf(Ws58ChainFixtures.SLOTS, stored),
            Arrays.copyOf(bodies, stored))) {
      Ws56GenesisChainFixtures.Node warm = bootOver(prefix, dir.resolve("warm"));
      LedgerPoint at = Ws58ChainFixtures.point(stored - 1);
      assertEquals(state(cold, at), state(warm, at), "the warm rebuild through the crossing block");
      assertEquals(
          2 + ENACTED_LIFETIME,
          warm.wiring()
              .governanceTracker()
              .govState()
              .proposalMeta(PX)
              .orElseThrow()
              .expiresAfter(),
          "the warm rebuild gives PX the enacted lifetime too");
      for (int i = stored; i < Ws58ChainFixtures.SLOTS.length; i++) {
        apply(cold.sink(), bodies, i);
        apply(warm.sink(), bodies, i);
        LedgerPoint p = Ws58ChainFixtures.point(i);
        assertEquals(state(cold, p), state(warm, p), "block " + i + " after the restart");
      }
    }
  }

  // ---- the snapshot-outcome source, and a tally that throws -------------------------------------

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1; // the snapshot's first boundary

  /**
   * A snapshot boot answers its first boundary from the snapshot's decoded {@code RatifyState}
   * ({@code seedSnapshotOutcome}); that answer, too, is in force before governance folds the
   * crossing block, and {@code applyBlock} then keeps it.
   */
  @Test
  void theSnapshotOutcomesLifetimeIsInForceBeforeTheCrossingBlockFolds() {
    RatifyMonitor monitor = snapshotMonitor(new AtomicBoolean(false));
    monitor.captureGovernanceBeforeCrossingBlock(point(E));
    assertEquals(
        ENACTED_LIFETIME,
        monitor.currentGovActionLifetime(),
        "the pre-block capture runs before governance's fold of the crossing block");
    monitor.applyBlock(point(E), new byte[0]);
    assertEquals(0, monitor.skippedEnactments(), "fixture: the boundary tallied");
    assertEquals(ENACTED_LIFETIME, monitor.currentGovActionLifetime(), "and applyBlock keeps it");
  }

  /**
   * When the boundary's own tally throws ({@code candidateForEpoch} reads live stake that the
   * prediction does not), the monitor enacts nothing and σ's identical ask applies nothing, so the
   * lifetime adopted ahead of the block goes back to the one before the boundary.
   */
  @Test
  void aTallyThatThrowsPutsTheLifetimeFromBeforeTheBoundaryBack() {
    RatifyMonitor monitor = snapshotMonitor(new AtomicBoolean(true));
    monitor.captureGovernanceBeforeCrossingBlock(point(E));
    assertEquals(
        ENACTED_LIFETIME, monitor.currentGovActionLifetime(), "adopted ahead of the block");
    monitor.applyBlock(point(E), new byte[0]);
    assertEquals(1, monitor.skippedEnactments(), "fixture: the tally threw");
    assertEquals(GENESIS_LIFETIME, monitor.currentGovActionLifetime(), "nothing was enacted");
  }

  /**
   * Seeded with lifetime {@link Ws58ChainFixtures#GENESIS_LIFETIME}; the snapshot's outcome for
   * {@link #E} puts {@link Ws58ChainFixtures#ENACTED_LIFETIME} in force. {@code poolStakeThrows}
   * makes the live pool-stake read (which only {@code candidateForEpoch}'s capture takes) throw.
   */
  private static RatifyMonitor snapshotMonitor(AtomicBoolean poolStakeThrows) {
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            cred -> 0L,
            () -> {
              if (poolStakeThrows.get()) {
                throw new IllegalStateException("fixture: pool stake unavailable");
              }
              return Map.of();
            },
            () -> pparams(GENESIS_LIFETIME),
            epoch ->
                new Inputs(
                    new DRepStakeDistribution(Map.of()),
                    cred -> false,
                    List.of(),
                    0L,
                    new CommitteeState(List.of(), Ratio.ZERO, false, true),
                    id -> 1_000_000L,
                    GovernanceEnactment.UNBOUNDED_TREASURY),
            (epoch, pp) -> {},
            (point, outcome) -> {});
    monitor.seedGovActionLifetime(GENESIS_LIFETIME);
    monitor.seedSnapshotOutcome(
        E,
        new RatifyLoop.Outcome(pparams(ENACTED_LIFETIME), GovRelation.ROOT, List.of(), List.of()));
    return monitor;
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength(),
        new byte[32]);
  }

  /** A Conway pparams array (protocol version 10.0) whose index 26 is {@code lifetime}. */
  private static byte[] pparams(long lifetime) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i <= 8; i++) {
      w.writeUInt(0); // 0-8: minFeeA .. nOpt
    }
    zeroRationals(w, 3); // 9-11: a0, rho, tau
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0).writeUInt(0).writeMapHeader(0); // 13 minPoolCost, 14 coinsPerUTxOByte, 15
    w.writeArrayHeader(2); // 16 prices
    zeroRationals(w, 2);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0).writeUInt(0).writeUInt(0); // 19-21
    w.writeArrayHeader(5); // 22 poolVotingThresholds
    zeroRationals(w, 5);
    w.writeArrayHeader(10); // 23 dRepVotingThresholds
    zeroRationals(w, 10);
    w.writeUInt(0).writeUInt(0); // 24 committeeMinSize, 25 committeeMaxTermLength
    w.writeUInt(lifetime); // 26 govActionLifetime
    w.writeUInt(0).writeUInt(0).writeUInt(0); // 27-29
    zeroRationals(w, 1); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroRationals(CborWriter w, int n) {
    for (int i = 0; i < n; i++) {
      w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
    }
  }

  /** As {@link Ws56GenesisChainFixtures#state}, without the append-only delivery list. */
  private static Map<String, String> state(Ws56GenesisChainFixtures.Node n, LedgerPoint at) {
    Map<String, String> s = new LinkedHashMap<>(Ws56GenesisChainFixtures.state(n, at));
    s.remove("enacted updates");
    s.put("monitor lifetime", Long.toString(n.monitor().currentGovActionLifetime()));
    return s;
  }

  /** {@link Ws58ChainFixtures#boot}, warm: the from-genesis rebuild folds {@code stored} first. */
  private static Ws56GenesisChainFixtures.Node bootOver(ChainDb stored, Path dir) {
    LedgerStateTracker sigma = Ws58ChainFixtures.sigma();
    CollateralFeeStore fees = CollateralFeeStore.inMemory();
    sigma.setCollateralFeeSource(CollateralFeeSource.of(fees));
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null,
            null,
            "preview",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> sigma.ledgerState().pots().map(Pots::treasury).orElse(0L),
            Optional.of(Ws58ChainFixtures.conwayGenesis()),
            Optional.of(Ws56GenesisChainFixtures.shelleyGenesis()));
    GovernanceTracker gov = wiring.governanceTracker();
    List<String> updates = new ArrayList<>();
    BiConsumer<Long, List<byte[]>> updatesSink =
        (epoch, list) ->
            updates.add(
                epoch
                    + ":"
                    + String.join("|", list.stream().map(HexFormat.of()::formatHex).toList()));
    FullNodeMain.seedFromGenesisDRepMajor(
        gov, sigma, Optional.of(Ws56GenesisChainFixtures.shelleyGenesis()));
    RatifyMonitor monitor =
        LedgerStage.rebuildFromGenesis(
            stored,
            sigma,
            wiring,
            null,
            null,
            updatesSink,
            null,
            NodeConfig.LeiosWire.NONE,
            NetworkTarget.resolve("preview"),
            List.of(),
            fees,
            null,
            0,
            dir.resolve("scratch"));
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            gov,
            null,
            null,
            sigma,
            null,
            monitor,
            null,
            null);
    return new Ws56GenesisChainFixtures.Node(sigma, wiring, monitor, sink, updates);
  }
}

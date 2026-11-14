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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * N21. The protocol parameters are a field of the ledger state, and they change in one place: EPOCH
 * installs the next epoch's array on entry to the epoch (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:327}, {@code cgsCurPParamsL .~
 * nextEpochPParams govState0}), and NEWEPOCH runs EPOCH only for a slot of the next epoch ({@code
 * Conway/Rules/NewEpoch.hs:161-175}, reached from the tick to the block's slot, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:175-178}). A block is therefore
 * checked against the array of the epoch its slot is in: the body-size bound and the protocol major
 * of {@code chainChecks} ({@code eras/shelley/impl/src/Cardano/Ledger/Chain.hs:71-80}) read that
 * state's parameters. A rollback to a point before the boundary restores the state from before it,
 * the parent epoch's array included. cardano-ledger-conway-1.22.1.0 has the same rule ({@code
 * Epoch.hs:330}, {@code NewEpoch.hs:165-179}, {@code Tick.hs:176-179}, {@code Chain.hs:68-75}).
 *
 * <p>Bean's one-shot {@link GovernanceEnactor} writes the boundary's array into consumers that sit
 * outside the block-sink journals: the served pparams (which the forge reads the protocol major it
 * stamps and its block-packing limits from), the mempool and the block validator's live parameters.
 * Its {@code rollbackTo} only re-armed the trigger, so after a rollback to before the boundary
 * those consumers kept the child epoch's array while the tip stood in the parent epoch. The RATIFY
 * monitor's own undo did not help: it runs after the enactor in the follow composite, so the array
 * it remembered for the boundary was the one the enactor had just written.
 *
 * <p>The node here is wired as a snapshot boot wires it ({@code GovernanceBoot.oneShotEnactSink},
 * {@code GovernanceBoot.buildRatifyMonitor}, {@code NodeBootstrap.composeFollowSink}); the
 * snapshot's {@code RatifyState} enacts a hard fork 10 → 11 and doubles the block limits.
 */
final class Regression_n21_one_shot_rollback_restores_the_parent_epoch_pparams {

  private static final String PROPERTY = "cardano.bean.ratify.enact";

  /** epochOf(slot) = slot / 100. */
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** The snapshot's epoch; the one-shot's boundary is the entry to {@link #CHILD_EPOCH}. */
  private static final long PARENT_EPOCH = 4;

  private static final long CHILD_EPOCH = PARENT_EPOCH + 1;

  private static final int PARENT_MAJOR = 10;
  private static final int CHILD_MAJOR = 11;
  private static final long PARENT_BODY_SIZE = ConwayProtocolParams.MAX_BLOCK_BODY_SIZE;
  private static final long CHILD_BODY_SIZE = 2 * PARENT_BODY_SIZE;

  /** The array in force during the parent epoch (protocol major 10). */
  private static final byte[] PARENT_PP = ConwayProtocolParams.pparams();

  /** What the snapshot's RatifyState puts in force on entry to the child epoch. */
  private static final byte[] CHILD_PP = childPParams();

  private static final LedgerPoint PARENT_TIP = point(450, 1); // the last block of the parent epoch
  private static final LedgerPoint CROSSING = point(500, 2); // the first block of the child epoch
  private static final LedgerPoint CHILD_SECOND = point(510, 3);
  private static final LedgerPoint CROSSING_AGAIN = point(505, 4); // the other branch's first block

  private String previous;

  @BeforeEach
  void unsetTheFlag() {
    previous = System.getProperty(PROPERTY);
    // C5-PP: ON by default since 2026-11-14; these cases pin the =false escape hatch.
    System.setProperty(PROPERTY, "false");
  }

  @AfterEach
  void restoreTheFlag() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    } else {
      System.clearProperty(PROPERTY);
    }
  }

  /**
   * (−) A rollback to before the boundary: the tip is in the parent epoch again, so everything a
   * block of that epoch is admitted, packed, stamped and judged with is the parent's array.
   */
  @Test
  void aRollbackToBeforeTheBoundaryPutsTheParentEpochArrayBackInForce(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    assertTheChildArrayIsInForce(n, "fixture: the boundary enacted the child epoch's array");

    n.sink().rollbackTo(PARENT_TIP);

    assertTheParentArrayIsInForce(n);
    BlockValidator.Rules parentBlock = n.blocks().rulesForSlot(PARENT_TIP.slot() + 1);
    assertAll(
        () ->
            assertEquals(
                PARENT_BODY_SIZE,
                parentBlock.params().maxBlockBodySize(),
                "a block of the parent epoch is judged under the parent's parameters"),
        () ->
            assertEquals(
                PARENT_MAJOR,
                parentBlock.major(),
                "a block of the parent epoch is judged under the parent's major"));
  }

  /**
   * (−) The same with {@code -Dcardano.bean.ratify.enact}: the recurring monitor then writes the
   * whole array too, and its undo of that boundary must not put the child's array back. (Which
   * array the block validator then answers for the first block of the re-crossed boundary is the
   * recurring path's own rollback rule, WS59 item 3, and is not asserted here.)
   */
  @Test
  void aRollbackToBeforeTheBoundaryPutsTheParentArrayBackWithRecurringEnactmentOn(@TempDir Path dir)
      throws IOException {
    System.setProperty(PROPERTY, "true");
    Node n = boot(dir);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    assertTheChildArrayIsInForce(n, "fixture: the boundary enacted the child epoch's array");

    n.sink().rollbackTo(PARENT_TIP);

    assertTheParentArrayIsInForce(n);
  }

  /**
   * (−) The RATIFY monitor's half. The array its boundary undo re-delivers is the one from before
   * the block: an earlier sink of the same block (the one-shot enactor) has already written the
   * boundary's array by the time the monitor sees the block.
   */
  @Test
  void theMonitorsBoundaryUndoReDeliversTheArrayFromBeforeTheBlock() {
    byte[][] served = {PARENT_PP};
    List<byte[]> restored = new ArrayList<>();
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            EPOCHS,
            PARENT_EPOCH,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            c -> 0L,
            Map::of,
            () -> served[0],
            bestEffortInputs(),
            (epoch, pp) -> {
              /* monitor-only: nothing is applied forward */
            });
    monitor.seedSnapshotOutcome(
        CHILD_EPOCH, new RatifyLoop.Outcome(CHILD_PP, GovRelation.ROOT, List.of(), List.of()));
    monitor.trackConsensusParams((epoch, pp) -> restored.add(pp));

    // The follow composite, for the crossing block: the pre-block capture, then the one-shot
    // enactor's write, then this monitor.
    monitor.captureGovernanceBeforeCrossingBlock(CROSSING);
    served[0] = CHILD_PP;
    monitor.applyBlock(CROSSING, new byte[0]);
    monitor.rollbackTo(PARENT_TIP);

    assertEquals(1, restored.size(), "one boundary was undone");
    assertArrayEquals(
        PARENT_PP,
        restored.get(0),
        "the array in force before the boundary block, not the one an earlier sink wrote");
  }

  /** (+) A rollback that stays inside the child epoch leaves the child's array in force. */
  @Test
  void aRollbackInsideTheChildEpochKeepsTheChildArray(@TempDir Path dir) throws IOException {
    Node n = boot(dir);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    n.sink().applyBlock(CHILD_SECOND, emptyBlock());

    n.sink().rollbackTo(CROSSING);

    assertTheChildArrayIsInForce(n, "the boundary block is still applied");
  }

  /**
   * (+) After the rollback the boundary is still ahead: its first block is judged under the child
   * epoch's array before it is applied (upstream ticks across the boundary first), and applying it
   * enacts the child's array again.
   */
  @Test
  void reCrossingTheBoundaryJudgesAndEnactsTheChildArrayAgain(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    n.sink().rollbackTo(PARENT_TIP);

    BlockValidator.Rules crossing = n.blocks().rulesForSlot(CROSSING_AGAIN.slot());
    assertAll(
        () ->
            assertEquals(
                CHILD_BODY_SIZE,
                crossing.params().maxBlockBodySize(),
                "the crossing block is judged under the child epoch's parameters"),
        () ->
            assertEquals(
                CHILD_MAJOR,
                crossing.major(),
                "the crossing block is judged under the child epoch's major"));

    n.sink().applyBlock(CROSSING_AGAIN, emptyBlock());

    assertTheChildArrayIsInForce(n, "the re-crossed boundary enacts again");
  }

  // ---- the enactor alone ------------------------------------------------------------------------

  /**
   * (−) A fan-out that stopped part-way left some consumers on the child epoch's array. A rollback
   * to before the boundary puts the parent's back in those too: the array is the one from before
   * the first delivery, not what the served pparams read by then.
   */
  @Test
  void aPartialFanOutIsPutBackToo() {
    RecordingSink sink = new RecordingSink();
    sink.failures = 1; // the first delivery reaches one consumer, then a later one throws
    GovernanceEnactor enactor = enactorOver(sink, CHILD_PP);

    enactor.applyBlock(CROSSING, new byte[0]);
    assertArrayEquals(CHILD_PP, sink.served, "fixture: one consumer took the outcome");

    enactor.rollbackTo(PARENT_TIP);

    assertEquals(1, sink.restored.size(), "the consumers were handed the previous array");
    assertArrayEquals(PARENT_PP, sink.restored.get(0), "the parent epoch's array");
    assertArrayEquals(PARENT_PP, sink.served, "the served pparams");
  }

  /**
   * (+) The array is put back once per crossing: a second rollback finds nothing to put back, and
   * the boundary crossed again is enacted again and can be rolled back again.
   */
  @Test
  void eachCrossingIsPutBackOnce() {
    RecordingSink sink = new RecordingSink();
    GovernanceEnactor enactor = enactorOver(sink, CHILD_PP);

    enactor.applyBlock(CROSSING, new byte[0]);
    enactor.rollbackTo(PARENT_TIP);
    enactor.rollbackTo(point(440, 9)); // deeper, still before the boundary
    assertEquals(1, sink.restored.size(), "nothing is put back twice");

    enactor.applyBlock(CROSSING_AGAIN, new byte[0]);
    assertArrayEquals(CHILD_PP, sink.served, "the re-crossed boundary enacts again");
    enactor.rollbackTo(PARENT_TIP);

    assertEquals(2, sink.restored.size(), "the second crossing is put back too");
    assertArrayEquals(PARENT_PP, sink.served, "the served pparams");
  }

  /**
   * (−) A consumer that throws while taking the array back does not lose it: the rollback fails
   * loudly, and the next one hands the same array over again.
   */
  @Test
  void aFailedRestoreIsLoudAndHandedOverAgain() {
    RecordingSink sink = new RecordingSink();
    GovernanceEnactor enactor = enactorOver(sink, CHILD_PP);
    enactor.applyBlock(CROSSING, new byte[0]);
    sink.restoreFailures = 1;

    assertThrows(IllegalStateException.class, () -> enactor.rollbackTo(PARENT_TIP));
    assertArrayEquals(CHILD_PP, sink.served, "fixture: the failed restore changed nothing");

    enactor.rollbackTo(PARENT_TIP);

    assertEquals(1, sink.restored.size(), "the array was handed over again");
    assertArrayEquals(PARENT_PP, sink.served, "the served pparams");
  }

  /** (+) A boundary that enacted nothing handed nothing out, so nothing is put back. */
  @Test
  void aBoundaryThatEnactedNothingPutsNothingBack() {
    RecordingSink sink = new RecordingSink();
    GovernanceEnactor enactor = enactorOver(sink, PARENT_PP); // the snapshot decided no change

    enactor.applyBlock(CROSSING, new byte[0]);
    enactor.rollbackTo(PARENT_TIP);

    assertEquals(0, sink.enacted, "fixture: nothing was enacted");
    assertEquals(0, sink.restored.size(), "nothing is put back");
  }

  /**
   * (+) A TRUST resume past the boundary: the boundary is behind the checkpoint, and what the
   * consumers hold when the first replayed block fires the enactor is not the parent epoch's array
   * (WS46, WS49). Nothing is put back from then on.
   */
  @Test
  void aResumePastTheBoundaryPutsNothingBack() {
    RecordingSink sink = new RecordingSink();
    GovernanceEnactor enactor = enactorOver(sink, CHILD_PP);
    RecordingSink restoredConsumers = new RecordingSink();
    assertTrue(
        enactor.resumeAt(CHILD_SECOND, restoredConsumers),
        "fixture: the checkpoint holds the boundary");

    enactor.applyBlock(point(520, 5), new byte[0]); // the first replayed block
    enactor.rollbackTo(PARENT_TIP);

    assertEquals(1, restoredConsumers.enacted, "fixture: the narrowed consumers took the outcome");
    assertEquals(0, sink.restored.size(), "the original consumers are handed nothing");
    assertEquals(0, restoredConsumers.restored.size(), "nor the snapshot-restored ones");
  }

  /**
   * Stands in for the one-shot's consumers. {@code served} is one that takes the array before a
   * later one fails ({@code failures} deliveries throw after it was written); {@code
   * restoreFailures} restores throw before anything is put back.
   */
  private static final class RecordingSink implements GovernanceEnactor.ReversibleSink {
    byte[] served = PARENT_PP;
    int enacted;
    int failures;
    int restoreFailures;
    final List<byte[]> restored = new ArrayList<>();

    @Override
    public void accept(Long epoch, byte[] pp) {
      enacted++;
      served = pp;
      if (failures > 0) {
        failures--;
        throw new IllegalStateException("a later consumer failed");
      }
    }

    @Override
    public void restore(byte[] parentPParams) {
      if (restoreFailures > 0) {
        restoreFailures--;
        throw new IllegalStateException("a consumer failed to take the array back");
      }
      restored.add(parentPParams);
      served = parentPParams;
    }
  }

  /** A one-shot enactor over {@code sink} whose snapshot RatifyState puts {@code decided} in. */
  private static GovernanceEnactor enactorOver(RecordingSink sink, byte[] decided) {
    GovernanceEnactor enactor =
        GovernanceEnactor.pointAware(
            EPOCHS,
            PARENT_EPOCH,
            emptySeed(),
            Map.of(),
            0,
            () -> GovState.EMPTY,
            () -> sink.served,
            () -> 0L,
            sink);
    enactor.adoptSnapshotRatifyState(
        new DecodedRatifyState(decided, 0L, GovRelation.ROOT, List.of(), List.of(), false));
    return enactor;
  }

  // ---- what is in force ------------------------------------------------------------------------

  private static void assertTheParentArrayIsInForce(Node n) {
    BlockPacker.Limits parent =
        BlockPacker.Limits.from(SnapshotLoader.protocolParamsFromArray(PARENT_PP));
    assertAll(
        () ->
            assertArrayEquals(
                PARENT_PP,
                n.served().protocolParametersCbor(),
                "the served pparams (N2C GetCurrentPParams)"),
        () -> assertEquals(PARENT_MAJOR, forgeMajor(n), "the protocol major the forge stamps"),
        () -> assertEquals(parent, packingLimits(n), "the forge's block-packing limits"),
        () -> assertEquals(PARENT_MAJOR, n.mempool().protocolMajor(), "mempool admission: major"),
        () ->
            assertEquals(
                PARENT_BODY_SIZE,
                admissionParams(n).maxBlockBodySize(),
                "mempool admission: parameters"),
        () ->
            assertEquals(
                PARENT_BODY_SIZE,
                n.blocks().maxBlockBodySize(),
                "the block validator's live parameters"),
        () ->
            assertEquals(
                PARENT_MAJOR,
                n.blocks().enactedProtocolMajorOrDefault(),
                "the block validator's live major"));
  }

  private static void assertTheChildArrayIsInForce(Node n, String why) {
    BlockPacker.Limits child =
        BlockPacker.Limits.from(SnapshotLoader.protocolParamsFromArray(CHILD_PP));
    assertAll(
        why,
        () -> assertArrayEquals(CHILD_PP, n.served().protocolParametersCbor(), "served pparams"),
        () -> assertEquals(CHILD_MAJOR, forgeMajor(n), "forge major"),
        () -> assertEquals(child, packingLimits(n), "block-packing limits"),
        () -> assertEquals(CHILD_MAJOR, n.mempool().protocolMajor(), "mempool major"),
        () ->
            assertEquals(
                CHILD_BODY_SIZE, admissionParams(n).maxBlockBodySize(), "mempool parameters"),
        () -> assertEquals(CHILD_BODY_SIZE, n.blocks().maxBlockBodySize(), "validator, live"));
  }

  /** The major {@code ProducerWiring} stamps a forged header with: read from the served pparams. */
  private static int forgeMajor(Node n) {
    return ProducerWiring.forgeProtocolMajorSupplier(
            -1, n.served()::protocolParametersCbor, 0, new AtomicBoolean())
        .getAsInt();
  }

  /** The limits {@code ProducerWiring} packs a forged body under: read from the served pparams. */
  private static BlockPacker.Limits packingLimits(Node n) {
    return ProducerWiring.blockPackingLimits(
        n.served()::protocolParametersCbor, new AtomicBoolean());
  }

  /** The parameters the mempool admits and re-checks a forge subset under. */
  private static ProtocolParams admissionParams(Node n) {
    Mempool.ForgeValidationState view = n.mempool().forgeValidationState();
    assertNotNull(view, "fixture: the mempool publishes its validation view");
    return view.pparams();
  }

  // ---- the node, wired as a snapshot boot wires it ---------------------------------------------

  private record Node(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      Mempool mempool,
      GovernanceTracker governance,
      GovernanceEnactor enactor,
      RatifyMonitor monitor,
      BlockSink sink) {}

  private static Node boot(Path dir) throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(state), null);
    served.enact(PARENT_PP);
    ProtocolParams parent = SnapshotLoader.protocolParamsFromArray(PARENT_PP);
    BlockValidator blocks = new BlockValidator(new HashMap<>(), parent, 0, true);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    Mempool mempool = new Mempool(new HashMap<>(), parent, 0, 1 << 20);
    mempool.setProtocolMajor(PARENT_MAJOR);
    GovernanceTracker governance = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);

    // GovernanceBoot.buildGovernance: the one-shot enactor over every consumer of its outcome,
    // adopting the snapshot's forced RatifyState; the boundary it decides is scheduled ahead.
    DecodedRatifyState ratify =
        new DecodedRatifyState(CHILD_PP, 0L, GovRelation.ROOT, List.of(), List.of(), false);
    GovernanceEnactor enactor =
        GovernanceEnactor.pointAware(
            EPOCHS,
            PARENT_EPOCH,
            emptySeed(),
            Map.of(),
            0,
            governance::govState,
            served::protocolParametersCbor,
            () -> 0L,
            GovernanceBoot.oneShotEnactSink(
                blocks,
                mempool,
                (epoch, pp) -> {
                  /* no reward-parameter consumer in this fixture */
                },
                served::enact,
                governance));
    enactor.adoptSnapshotRatifyState(ratify);
    governance.seedSnapshotRatify(ratify);
    blocks.scheduleProtocolParams(
        CHILD_EPOCH, SnapshotLoader.protocolParamsFromArray(CHILD_PP), CHILD_MAJOR);

    // GovernanceBoot.buildRatifyMonitor, from the snapshot arm's seed: it reads the served pparams
    // and discards the candidate.
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            PARENT_EPOCH,
            GovRelation.ROOT,
            served::protocolParametersCbor,
            bestEffortInputs(),
            pp -> {
              /* the snapshot arm discards the candidate */
            },
            "snapshot",
            (g, o) -> {
              /* nothing else consumes the outcome in this fixture */
            });
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), served, blocks, mempool);

    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            governance,
            null,
            enactor,
            null,
            null,
            monitor,
            null,
            null);
    return new Node(served, blocks, mempool, governance, enactor, monitor, sink);
  }

  // ---- fixture ---------------------------------------------------------------------------------

  /** The parent array with a hard fork to 11 and both block limits doubled. */
  private static byte[] childPParams() {
    ProtocolParams parent = SnapshotLoader.protocolParamsFromArray(ConwayProtocolParams.pparams());
    byte[] update =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(2) // maxBlockBodySize
            .writeUInt(2 * ConwayProtocolParams.MAX_BLOCK_BODY_SIZE)
            .writeUInt(21) // maxBlockExUnits
            .writeArrayHeader(2)
            .writeUInt(2 * parent.maxBlockExUnitsMem())
            .writeUInt(2 * parent.maxBlockExUnitsSteps())
            .toByteArray();
    return Enact.applyHardFork(
        Enact.applyParameterChange(ConwayProtocolParams.pparams(), update),
        new ProtocolVersion(CHILD_MAJOR, 0));
  }

  private static LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static SnapshotGovState emptySeed() {
    return new SnapshotGovState(
        GovState.EMPTY,
        Map.of(),
        Ratio.of(1, 2),
        Map.of(),
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of()),
        Map.of(),
        Map.of());
  }

  private static byte[] emptyBlock() {
    return Ws58ChainFixtures.block(new byte[0][]);
  }

  private static LedgerPoint point(long slot, int id) {
    byte[] hash = new byte[32];
    hash[0] = (byte) id;
    return new LedgerPoint(slot, hash);
  }
}

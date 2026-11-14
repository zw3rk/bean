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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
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
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X26. A block is judged under the protocol parameters and the protocol major of the ledger state
 * ticked to its slot. For a slot of the next epoch the tick runs the epoch boundary first and
 * installs the array decided for that epoch: cardano-ledger {@code a8202cd7f3} {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:175-178} (NEWEPOCH before the body),
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/NewEpoch.hs:161-175} (EPOCH only for a
 * slot of the next epoch) and {@code Conway/Rules/Epoch.hs:327} ({@code cgsCurPParamsL .~
 * nextEpochPParams govState0}). The header's envelope is checked against the forecast for its slot,
 * which installs the same array ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/
 * Tickf.hs:42-65}; {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:230-250},
 * {@code lvChainChecks} of that state), and {@code chainChecks} bounds the declared body size and
 * the major by it ({@code eras/shelley/impl/src/Cardano/Ledger/Chain.hs:71-80}, {@code
 * BlockSizeTooLargeCHAIN}). cardano-ledger-conway-1.22.1.0 has the same rules ({@code Tick.hs:176-
 * 179}, {@code NewEpoch.hs:165-179}, {@code Epoch.hs:330}, {@code Tickf.hs:68-91}, {@code
 * API.hs:200-220}, {@code Chain.hs:68-75}).
 *
 * <p>A rollback to before a boundary restores the state of the parent epoch, so the first block of
 * the re-crossed boundary is judged exactly as it was the first time: under the child epoch's
 * array. Bean's one-shot {@link GovernanceEnactor} puts the parent's array back into the block
 * validator's LIVE values on such a rollback (N21) and leaves the boundary's history entry alone.
 * Three answers for that first block were the parent's:
 *
 * <ol>
 *   <li>without a RATIFY monitor (a snapshot boot whose σ did not seed), the protocol major: the
 *       validator answered the live major for the newest recorded epoch, never its entry;
 *   <li>with {@code -Dcardano.bean.ratify.enact}, the parameters and the major: the monitor's
 *       boundary undo re-delivers the parent array under the boundary's epoch key, and that entry
 *       hid the frozen pulser's decision for an epoch the tip has not entered;
 *   <li>the receive-side body-size ceiling ({@code NodeFollower.receiveBodyCeiling}) read the live
 *       {@code maxBlockBodySize}, not the one the block is judged under, so the first block of any
 *       epoch that raises it was measured against the previous bound, at the first crossing too.
 * </ol>
 *
 * <p>The node is wired as a snapshot boot wires it ({@code GovernanceBoot.oneShotEnactSink}, {@code
 * GovernanceBoot.buildRatifyMonitor}, {@code NodeBootstrap.composeFollowSink}); the snapshot's
 * {@code RatifyState} enacts a hard fork 10 → 11 and doubles the block limits.
 */
final class Regression_x26_recrossed_boundary_first_block_rules {

  private static final String PROPERTY = "cardano.bean.ratify.enact";

  private static final long MAGIC = 2L;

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
  private static final long CROSSING_AGAIN = 505; // the other branch's first block of the child
  private static final long PARENT_SLOT = 460; // a block of the parent epoch after the rollback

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

  // ---- 1. no RATIFY monitor: the major --------------------------------------------------------

  /**
   * (−) Without a RATIFY monitor, the first block of the re-crossed boundary is judged under the
   * major its boundary enacted, as the parameters beside it already are.
   */
  @Test
  void withoutAMonitorTheReCrossedBoundarysFirstBlockIsJudgedUnderTheChildMajor(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir, false);
    assertNull(n.monitor(), "fixture: σ did not seed, so no RATIFY monitor was built");
    crossAndRollBack(n);
    assertEquals(PARENT_MAJOR, n.blocks().enactedProtocolMajorOrDefault(), "fixture: live major");

    BlockValidator.Rules crossing = n.blocks().rulesForSlot(CROSSING_AGAIN);

    assertAll(
        () -> assertEquals(CHILD_MAJOR, crossing.major(), "the child epoch's major"),
        () ->
            assertEquals(
                CHILD_BODY_SIZE,
                crossing.params().maxBlockBodySize(),
                "the child epoch's parameters"));
  }

  /**
   * (+) Without a monitor, a block of the parent epoch after the rollback keeps the parent's major
   * and parameters, and before any rollback a block of the child epoch has the child's.
   */
  @Test
  void withoutAMonitorTheParentAndTheLiveEpochKeepTheirOwnRules(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir, false);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    BlockValidator.Rules live = n.blocks().rulesForSlot(CHILD_SECOND.slot());
    assertEquals(CHILD_MAJOR, live.major(), "a block of the tip's epoch: the child's major");

    n.sink().rollbackTo(PARENT_TIP);

    BlockValidator.Rules parent = n.blocks().rulesForSlot(PARENT_SLOT);
    assertAll(
        () -> assertEquals(PARENT_MAJOR, parent.major(), "the parent epoch's major"),
        () ->
            assertEquals(
                PARENT_BODY_SIZE,
                parent.params().maxBlockBodySize(),
                "the parent epoch's parameters"));
  }

  // ---- 2. -Dcardano.bean.ratify.enact: the parameters and the major ----------------------------

  /**
   * (−) With recurring enactment on, the monitor's undo re-delivers the parent array under the
   * boundary's epoch key. That entry is a restore for an epoch the tip has not entered, so the
   * frozen pulser's decision for that epoch still answers for its first block.
   */
  @Test
  void withRecurringEnactmentTheReCrossedBoundarysFirstBlockIsJudgedUnderTheChildArray(
      @TempDir Path dir) throws IOException {
    System.setProperty(PROPERTY, "true");
    Node n = boot(dir, true);
    crossAndRollBack(n);

    BlockValidator.Rules crossing = n.blocks().rulesForSlot(CROSSING_AGAIN);

    assertAll(
        () ->
            assertEquals(
                CHILD_BODY_SIZE,
                crossing.params().maxBlockBodySize(),
                "the child epoch's parameters"),
        () -> assertEquals(CHILD_MAJOR, crossing.major(), "the child epoch's major"));
  }

  /**
   * (+) With recurring enactment on, a block of the parent epoch after the rollback keeps the
   * parent's parameters and major, and the re-crossed boundary enacts the child's again.
   */
  @Test
  void withRecurringEnactmentTheParentEpochKeepsTheParentArray(@TempDir Path dir)
      throws IOException {
    System.setProperty(PROPERTY, "true");
    Node n = boot(dir, true);
    crossAndRollBack(n);

    BlockValidator.Rules parent = n.blocks().rulesForSlot(PARENT_SLOT);
    assertAll(
        () ->
            assertEquals(
                PARENT_BODY_SIZE,
                parent.params().maxBlockBodySize(),
                "the parent epoch's parameters"),
        () -> assertEquals(PARENT_MAJOR, parent.major(), "the parent epoch's major"));

    n.sink().applyBlock(point(CROSSING_AGAIN, 4), emptyBlock());

    BlockValidator.Rules live = n.blocks().rulesForSlot(CROSSING_AGAIN + 1);
    assertAll(
        () -> assertEquals(CHILD_BODY_SIZE, n.blocks().maxBlockBodySize(), "the live parameters"),
        () -> assertEquals(CHILD_BODY_SIZE, live.params().maxBlockBodySize(), "the child epoch"),
        () -> assertEquals(CHILD_MAJOR, live.major(), "the child epoch's major"));
  }

  // ---- 3. the receive-side body-size ceiling ---------------------------------------------------

  /**
   * (−) The first block of the re-crossed boundary may declare a body up to the child epoch's
   * bound: the receive ceiling is the bound the block is judged under, not the live one.
   */
  @Test
  void theReceiveCeilingOfTheReCrossedBoundarysFirstBlockIsTheChildBound(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir, true); // the =false escape hatch: a monitor, recurring enactment off
    crossAndRollBack(n);
    assertEquals(PARENT_BODY_SIZE, n.blocks().maxBlockBodySize(), "fixture: the live bound");
    Fetched f = fetched(CROSSING_AGAIN, PARENT_BODY_SIZE + 1);

    NodeFollower.validateFetchedBlock(MAGIC, f.raw(), f.header(), f.point(), n.blocks());
  }

  /**
   * (−) The same at the first crossing: the snapshot already decided the child epoch's bound, and
   * the first block of that epoch is fetched before the boundary is applied.
   */
  @Test
  void theReceiveCeilingOfTheFirstCrossingBlockIsTheChildBound(@TempDir Path dir)
      throws IOException {
    Node n = boot(dir, true);
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    Fetched f = fetched(CROSSING.slot(), CHILD_BODY_SIZE);

    NodeFollower.validateFetchedBlock(MAGIC, f.raw(), f.header(), f.point(), n.blocks());
  }

  /**
   * (+) The ceiling still binds: a block of the parent epoch above the parent's bound and a block
   * of the child epoch above the child's are refused.
   */
  @Test
  void theReceiveCeilingStillRefusesABodyAboveItsEpochsBound(@TempDir Path dir) throws IOException {
    Node n = boot(dir, true);
    crossAndRollBack(n);
    Fetched parent = fetched(PARENT_SLOT, PARENT_BODY_SIZE + 1);
    Fetched child = fetched(CROSSING_AGAIN, CHILD_BODY_SIZE + 1);

    ProtocolException parentRefused =
        assertThrows(
            ProtocolException.class,
            () ->
                NodeFollower.validateFetchedBlock(
                    MAGIC, parent.raw(), parent.header(), parent.point(), n.blocks()));
    assertThrows(
        ProtocolException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                MAGIC, child.raw(), child.header(), child.point(), n.blocks()));

    assertTrue(
        parentRefused.getMessage().contains("maxBlockBodySize " + PARENT_BODY_SIZE),
        parentRefused.getMessage());
  }

  // ---- the node, wired as a snapshot boot wires it ---------------------------------------------

  private record Node(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      RatifyMonitor monitor,
      BlockSink sink) {}

  private static void crossAndRollBack(Node n) {
    n.sink().applyBlock(PARENT_TIP, emptyBlock());
    n.sink().applyBlock(CROSSING, emptyBlock());
    assertEquals(CHILD_BODY_SIZE, n.blocks().maxBlockBodySize(), "fixture: the boundary enacted");
    n.sink().rollbackTo(PARENT_TIP);
  }

  /**
   * A snapshot boot. {@code sigmaSeeded == false} is the fail-soft boot whose σ tracker did not
   * seed: {@code GovernanceBoot.buildRatifyMonitor} then wires the served major and builds no
   * monitor.
   */
  private static Node boot(Path dir, boolean sigmaSeeded) throws IOException {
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
            seed,
            governance,
            sigmaSeeded ? new LedgerStateTracker() : null,
            served,
            blocks,
            mempool);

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
    return new Node(served, blocks, monitor, sink);
  }

  // ---- a fetched block -------------------------------------------------------------------------

  private record Fetched(byte[] raw, BlockHeader header, Point point) {}

  /**
   * An empty-bodied Conway block at {@code slot} whose header DECLARES {@code declaredBodySize}.
   */
  private static Fetched fetched(long slot, long declaredBodySize) {
    byte[] headerBytes = conwayHeader(slot, declaredBodySize, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(headerBytes, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    return new Fetched(raw, view.header(), Point.at(slot, Blake2b.hash256(headerBytes)));
  }

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies = []
          new byte[] {(byte) 0x80}, // transaction_witness_sets = []
          new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
          new byte[] {(byte) 0x80}); // invalid_transactions = []

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert
        .writeUInt(bodySize) // 6 block_body_size — the DECLARED field the ceiling binds
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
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

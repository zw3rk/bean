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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction.HardForkInitiation;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Q10 at an epoch boundary that <b>enacts</b> a hard fork, through the production wiring ({@link
 * GovernanceBoot#buildRatifyMonitor} and {@link StatefulValidationWiring#wireGovernanceValidation})
 * and a real RATIFY boundary.
 *
 * <p>GOV judges a {@code HardForkInitiation} against a pair: the enacted protocol version and the
 * enacted hard-fork root (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:488-499}
 * and {@code preceedingHardFork}, {@code :673-695}; {@code cardano-ledger-conway-1.22.1.0}, {@code
 * :499-510} and {@code :685-707}). Upstream reads both from one ledger state. bean keeps the root
 * in the RATIFY monitor and the version in the served parameters, and the monitor advances its
 * chain at a boundary <em>before</em> its enact sinks serve the version, while it holds its lock. A
 * reader in between (the mempool admits on other threads, and the sink itself rebuilds the held
 * set) must not pair the new root with the old version: the valid proposal chained on the action
 * the boundary just enacted would be compared with the version before it and refused.
 *
 * <p>Fixture (the {@code Regression_ws76_served_major_follows_ratify} shape): version 10.0 is
 * enacted, no hard-fork root; one {@code HardForkInitiation} {@link #PARENT} is tabled with every
 * voting threshold zero, so the boundary into {@code E + 1} enacts it. Each case runs for a
 * next-major hard fork (11.0) and for a same-major one (10.1), where the validator's protocol major
 * does not move and so cannot tell the two instants apart.
 */
final class Regression_q10_hard_fork_base_across_an_enacting_boundary {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final ProtocolVersion OLD = new ProtocolVersion(10, 0);

  /** The tabled hard-fork initiation the boundary into {@code E + 1} enacts. */
  private static final GovActionId PARENT = new GovActionId(id(0xA7), 0);

  /** The two hard forks every case runs for: the next major, and the next minor. */
  private static final List<ProtocolVersion> ENACTED =
      List.of(new ProtocolVersion(11, 0), new ProtocolVersion(10, 1));

  private String previous;

  @BeforeEach
  void unsetTheFlag() {
    previous = System.getProperty(PROPERTY);
    System.setProperty(PROPERTY, "false"); // the escape hatch: only the version follows (C5-PP)
  }

  @AfterEach
  void restoreTheFlag() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    }
  }

  private record Boot(
      SnapshotNodeQueryState served,
      BlockValidator blocks,
      Mempool mempool,
      GovernanceTracker governance,
      RatifyMonitor monitor,
      AtomicLong stateEpoch) {

    ProtocolVersion servedVersion() {
      return Enact.protocolVersionOf(served.protocolParametersCbor());
    }

    /** The first block of {@code E + 1} is applied: the boundary is crossed. */
    void crossTheBoundary() {
      monitor.applyBlock(point(E + 1), new byte[0]);
      stateEpoch.set(E + 1);
      mempool.revalidate(); // as the follower does after every adopted block
    }
  }

  /** A node at version 10.0 in epoch {@link #E} with {@code PARENT} (to {@code next}) tabled. */
  private static Boot boot(Path dir, ProtocolVersion next) throws IOException {
    return boot(dir, next, GovRelation.ROOT);
  }

  /** As above, booted from a snapshot whose enacted roots are {@code roots}. */
  private static Boot boot(Path dir, ProtocolVersion next, GovRelation roots) throws IOException {
    Path state = dir.resolve("state-" + next.major() + "-" + next.minor());
    SnapshotBootFixture.writeState(state);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(state), null);
    served.enact(pparams(OLD));
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag = 1; tag <= 40; tag++) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    BlockValidator blocks = new BlockValidator(new HashMap<>(tip), new ProtocolParams(0, 0), -1);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    AtomicLong stateEpoch = new AtomicLong(E);
    blocks.setTickedLedger(stateIn(stateEpoch));
    Mempool mempool = new Mempool(new HashMap<>(tip), new ProtocolParams(0, 0), -1, 1 << 20);
    GovernanceTracker governance =
        new GovernanceTracker(
            GovState.seeded(
                Map.of(
                    PARENT,
                    new ProposalProcedure(
                        0, new byte[0], new HardForkInitiation(Optional.empty(), next))),
                Map.of()),
            VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            roots,
            served::protocolParametersCbor,
            bestEffortInputs(),
            pp -> {
              /* the snapshot arm discards the candidate */
            },
            "snapshot",
            (g, o) -> {
              /* nothing else consumes the outcome in this fixture */
            });
    StatefulValidationWiring.wireGovernanceValidation(mempool, blocks, governance, served);
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), served, blocks, mempool);
    // As the snapshot arm does: the first boundary takes the snapshot's own outcome (nothing
    // enacted), and the pulser frozen on entering E decides the hard fork for E + 1.
    monitor.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(pparams(OLD), roots, List.of(), List.of()));
    monitor.applyBlock(point(E), new byte[0]);
    return new Boot(served, blocks, mempool, governance, monitor, stateEpoch);
  }

  /**
   * Before the boundary both readers judge against (10.0, no root): (−) a repeat of 10.0 from the
   * root is refused; (+) the tabled parent's successor, chained on it, is accepted.
   */
  @Test
  void beforeTheBoundaryTheBaseIsTheOldVersionAndRoot(@TempDir Path dir) throws IOException {
    for (ProtocolVersion next : ENACTED) {
      Boot b = boot(dir, next);
      ProtocolVersion afterNext = new ProtocolVersion(next.major(), next.minor() + 1);
      long slot = slot(E) + 1;

      assertFalse(b.mempool().add(wrap(hardFork(1, Optional.empty(), OLD))), "repeat: " + next);
      assertRefused(
          b.blocks().divergences(slot, block(hardFork(2, Optional.empty(), OLD))), "10.0");
      assertTrue(b.mempool().add(wrap(hardFork(3, Optional.of(PARENT), afterNext))), "" + next);
      assertEquals(
          List.of(),
          b.blocks().divergences(slot, block(hardFork(4, Optional.of(PARENT), afterNext))));
    }
  }

  /**
   * (+) Inside the boundary's fan-out. The probe runs in the monitor's enact sink, under the
   * monitor's lock, after the monitor's chain has advanced to {@code PARENT} and before the sink
   * has served the new version (it asserts that this is where it runs). A proposal chained on
   * {@code PARENT} that follows its version is valid in the state the boundary leaves; the block
   * path reports nothing. With the root read apart from its version it was compared with 10.0 here
   * and refused.
   *
   * <p>G1 (owner flip, 2026-11-14): the base in this window is the chain's own pair. The mempool
   * admits the proposal when its major already is that pair's (the next-minor fork); for the
   * next-major fork its major moves only later in the sink, so the base is of another instant and
   * the submission is refused as unjudged rather than admitted (−). It is never admitted on a
   * guess.
   */
  @Test
  void whileTheBoundaryIsBeingEnactedNothingIsJudgedOnARootAheadOfItsVersion(@TempDir Path dir)
      throws IOException {
    for (ProtocolVersion next : ENACTED) {
      Boot b = boot(dir, next);
      ProtocolVersion afterNext = new ProtocolVersion(next.major(), next.minor() + 1);
      List<String> seen = new ArrayList<>();
      b.governance()
          .onDRepProtocolMajor(
              major -> {
                // Where this runs: the chain is ahead of what is served.
                assertEquals(Optional.of(PARENT), b.monitor().enactedChain().relation().hardFork());
                assertEquals(Optional.of(next), b.monitor().enactedChain().version());
                assertEquals(OLD, b.servedVersion(), "the new version is not served yet");
                assertTrue(Thread.holdsLock(b.monitor()), "under the monitor's lock");

                seen.add(
                    "admitted="
                        + b.mempool().add(wrap(hardFork(5, Optional.of(PARENT), afterNext))));
                b.stateEpoch().set(E + 1);
                seen.add(
                    "divergences="
                        + b.blocks()
                            .divergences(
                                slot(E + 1) + 1,
                                block(hardFork(6, Optional.of(PARENT), afterNext))));
              });

      b.monitor().applyBlock(point(E + 1), new byte[0]);

      boolean sameMajor = next.major() == OLD.major();
      assertEquals(
          List.of("admitted=" + sameMajor, "divergences=[]"), seen, "hard fork to " + next);
      assertEquals(next, b.servedVersion(), "and the boundary completed");
    }
  }

  /**
   * After the boundary both readers judge against (the enacted version, {@code PARENT}): (+) a
   * proposal held across the boundary, chained on {@code PARENT}, is still held, and its sibling is
   * admitted; (−) a repeat of the enacted version chained on {@code PARENT} is refused.
   */
  @Test
  void afterTheBoundaryTheBaseIsTheEnactedVersionAndItsAction(@TempDir Path dir)
      throws IOException {
    for (ProtocolVersion next : ENACTED) {
      Boot b = boot(dir, next);
      ProtocolVersion afterNext = new ProtocolVersion(next.major(), next.minor() + 1);
      Mempool.Tx held = wrap(hardFork(7, Optional.of(PARENT), afterNext));
      assertTrue(b.mempool().add(held), "chained on the tabled parent, before the boundary");

      b.crossTheBoundary();
      long slot = slot(E + 1) + 1;

      assertEquals(
          List.of(HexFormat.of().formatHex(held.transaction().txId())),
          b.mempool().snapshot().stream()
              .map(tx -> HexFormat.of().formatHex(tx.transaction().txId()))
              .toList(),
          "held across the boundary: " + next);
      assertEquals(
          List.of(),
          b.blocks().divergences(slot, block(hardFork(8, Optional.of(PARENT), afterNext))));
      assertFalse(b.mempool().add(wrap(hardFork(9, Optional.of(PARENT), next))), "repeat " + next);
      assertRefused(
          b.blocks().divergences(slot, block(hardFork(10, Optional.of(PARENT), next))),
          next.major() + "." + next.minor());
    }
  }

  /**
   * GOV_PREV_ACTION on the block path (owner flip 2026-11-14, Opus review F1 of fr/govaction-cbor),
   * R1: a hard-fork root the snapshot gave is exact. A proposal with no parent beside it ({@code
   * [1, null, [5, 7]]}) is refused by both upstream revisions with InvalidPrevGovActionId
   * (Gov.hs:564-566 at a8202cd7f3); (−) the block path refuses it. (+) The root's successor is
   * valid.
   */
  @Test
  void theBlockPathRefusesAProposalWithNoParentBesideAnExactRoot(@TempDir Path dir)
      throws IOException {
    GovActionId snapshotRoot = new GovActionId(id(0xC1), 0);
    Boot b =
        boot(
            dir,
            new ProtocolVersion(11, 0),
            new GovRelation(
                Optional.empty(), Optional.empty(), Optional.of(snapshotRoot), Optional.empty()));
    long slot = slot(E) + 1;

    List<String> none =
        b.blocks()
            .divergences(slot, block(hardFork(30, Optional.empty(), new ProtocolVersion(5, 7))));
    assertEquals(1, none.size(), none.toString());
    assertTrue(none.get(0).contains("InvalidPrevGovActionId"), none.get(0));
    assertEquals(
        List.of(),
        b.blocks()
            .divergences(
                slot, block(hardFork(31, Optional.of(snapshotRoot), new ProtocolVersion(10, 1)))));
  }

  /**
   * R1: after the boundary enacted {@code PARENT}, the hard-fork root is one only bean's own RATIFY
   * tally vouches for. A wrong tally would make "no parent beside it" refuse canonical blocks, so
   * (+) the block path counts that proposal instead of refusing it, while (−) the mempool still
   * refuses it. (+) A named parent that is not tabled is counted too, and the root's successor is
   * valid.
   */
  @Test
  void afterTheBoundaryANoParentProposalBesideAnOwnTallyRootIsCounted(@TempDir Path dir)
      throws IOException {
    Boot b = boot(dir, new ProtocolVersion(11, 0));
    b.crossTheBoundary();
    long slot = slot(E + 1) + 1;

    assertEquals(
        java.util.Set.of(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.HARD_FORK),
        b.blocks().enactedGovViewNow().ownTallyRoots());
    assertEquals(
        List.of(),
        b.blocks()
            .divergences(slot, block(hardFork(30, Optional.empty(), new ProtocolVersion(5, 7)))),
        "not refused on chain data");
    long counted = b.blocks().monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION);
    assertTrue(counted >= 1, "but counted");
    assertFalse(
        b.mempool().add(wrap(hardFork(39, Optional.empty(), new ProtocolVersion(11, 1)))),
        "admission is strict");

    GovActionId dangling = new GovActionId(id(0xD9), 0);
    assertEquals(
        List.of(),
        b.blocks()
            .divergences(
                slot, block(hardFork(31, Optional.of(dangling), new ProtocolVersion(11, 1)))),
        "a named parent bean does not hold is not refused on chain data");
    assertTrue(
        b.blocks().monitoredDivergenceCount(MonitoredRule.GOV_PREV_ACTION) > counted,
        "but it is counted");
    assertEquals(
        List.of(),
        b.blocks()
            .divergences(
                slot, block(hardFork(32, Optional.of(PARENT), new ProtocolVersion(11, 1)))));
  }

  /**
   * R2 (M1 withholding, a non-hard-fork proposal): with an exact parameter-change root, a parameter
   * change with no parent is refused on the block path (−). While the RATIFY chain is stale (a
   * boundary skipped for want of a pulser) the roots view is withheld: (+) the same proposal, in a
   * leg of the epoch the state is in, is left unjudged, and the view is null. With the withholding
   * removed it would still be refused.
   */
  @Test
  void whileTheChainIsStaleTheRootsAreWithheldForEveryPurpose(@TempDir Path dir)
      throws IOException {
    GovActionId pparamsRoot = new GovActionId(id(0xC2), 0);
    Boot b =
        boot(
            dir,
            new ProtocolVersion(11, 0),
            new GovRelation(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(pparamsRoot)));
    Transaction noParent = parameterChange(40, Optional.empty());

    assertEquals(
        1, b.blocks().divergences(slot(E) + 1, block(noParent)).size(), "exact root: refused");

    b.monitor().applyBlock(point(E + 2), new byte[0]); // E + 1 never seen: no pulser for it
    b.stateEpoch().set(E + 2);
    assertTrue(b.monitor().enactedChainStale());

    assertNull(b.blocks().enactedGovViewNow(), "the roots are withheld");
    assertEquals(
        List.of(),
        b.blocks().divergences(slot(E + 2) + 1, block(noParent)),
        "unjudged on chain data while stale");
  }

  /**
   * The widened hard-fork versions (minor above Word32, major 13) end to end through the mempool
   * with the production base and roots wired (review note: no such test existed). (−) Every one is
   * refused at admission: a minor that does not follow the enacted 11.0, a major beyond the next,
   * and a proposal with no parent beside the enacted root; (+) the successor is admitted.
   */
  @Test
  void widenedHardForkVersionsAreRefusedAtAdmission(@TempDir Path dir) throws IOException {
    Boot b = boot(dir, new ProtocolVersion(11, 0));
    b.crossTheBoundary();
    java.math.BigInteger aboveWord32 = java.math.BigInteger.ONE.shiftLeft(40);
    java.math.BigInteger bignum = java.math.BigInteger.ONE.shiftLeft(200);

    assertFalse(
        b.mempool()
            .add(wrap(hardFork(33, Optional.of(PARENT), new ProtocolVersion(11, aboveWord32)))),
        "11.2^40 does not follow 11.0");
    assertFalse(
        b.mempool().add(wrap(hardFork(34, Optional.of(PARENT), new ProtocolVersion(11, bignum)))),
        "11.2^200 does not follow 11.0");
    assertFalse(
        b.mempool().add(wrap(hardFork(35, Optional.of(PARENT), new ProtocolVersion(13, 0)))),
        "13.0 is beyond the next major");
    assertFalse(
        b.mempool()
            .add(wrap(hardFork(36, Optional.of(PARENT), new ProtocolVersion(13, aboveWord32)))),
        "13.2^40");
    assertFalse(
        b.mempool().add(wrap(hardFork(37, Optional.empty(), new ProtocolVersion(5, bignum)))),
        "no parent beside the enacted root");
    assertTrue(
        b.mempool().add(wrap(hardFork(38, Optional.of(PARENT), new ProtocolVersion(11, 1)))),
        "the successor");
  }

  /**
   * A rollback across the boundary puts the chain and the served version back together: (−) a
   * repeat of 10.0 from the (again absent) root is refused as before the boundary; (+) its
   * successor is accepted. While the two are apart, the chain's own (version, root) pair is the
   * base, never its root beside the served version (G1).
   */
  @Test
  void aRollbackAcrossTheBoundaryRestoresTheOldBase(@TempDir Path dir) throws IOException {
    for (ProtocolVersion next : ENACTED) {
      Boot b = boot(dir, next);
      b.crossTheBoundary();

      b.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));
      b.stateEpoch().set(E);
      b.mempool().revalidate();
      long slot = slot(E) + 2;

      assertEquals(OLD, b.servedVersion());
      assertEquals(Optional.empty(), b.monitor().enactedChain().relation().hardFork());
      assertEquals(Optional.of(OLD), b.monitor().enactedChain().version());
      assertFalse(b.mempool().add(wrap(hardFork(11, Optional.empty(), OLD))), "repeat: " + next);
      assertRefused(
          b.blocks().divergences(slot, block(hardFork(12, Optional.empty(), OLD))), "10.0");
      assertTrue(b.mempool().add(wrap(hardFork(13, Optional.empty(), new ProtocolVersion(10, 1)))));
      assertEquals(
          List.of(),
          b.blocks()
              .divergences(
                  slot, block(hardFork(14, Optional.empty(), new ProtocolVersion(11, 0)))));
    }
  }

  /**
   * G1 follow-up F1: a from-genesis boot serves no snapshot state, so the base was never wired and
   * its mempool refused every HardForkInitiation, valid ones included, for its whole run. The base
   * is now the seed's own chain-derived parameters (conway-genesis, advanced by the monitor): (+)
   * the mempool admits the successor of the enacted version, (−) it and the block path refuse a
   * repeat of it, as with a snapshot.
   */
  @Test
  void fromGenesisTheBaseIsTheSeedsChainDerivedVersion() {
    FromGenesis g = fromGenesis(false);

    assertTrue(g.monitor().enactedChain().asBuilt());
    assertTrue(
        g.mempool().add(wrap(hardFork(1, Optional.empty(), new ProtocolVersion(11, 0)))),
        "a from-genesis mempool admits the successor of the enacted version");
    assertFalse(g.mempool().add(wrap(hardFork(2, Optional.empty(), OLD))), "and refuses a repeat");
    assertRefused(
        g.blocks().divergences(slot(E) + 1, block(hardFork(3, Optional.empty(), OLD))), "10.0");
  }

  /**
   * H1 (G1 follow-up): the from-genesis arm wires the enacted roots beside the base, so (−) a
   * proposal whose parent is neither the root nor tabled is refused (InvalidPrevGovActionId
   * upstream, Gov.hs:564-566 at a8202cd7f3). With the base alone it was admitted and forged.
   */
  @Test
  void fromGenesisTheRootsAreWiredAndADanglingParentIsRefused() {
    FromGenesis g = fromGenesis(false);

    assertNotNull(
        g.mempool().forgeValidationState().enactedGovView(), "the enacted roots are wired");
    GovActionId dangling = new GovActionId(id(0xD1), 0);
    assertFalse(
        g.mempool().add(wrap(hardFork(4, Optional.of(dangling), new ProtocolVersion(11, 0)))),
        "a dangling parent to 11.0");
    assertFalse(
        g.mempool().add(wrap(hardFork(5, Optional.of(dangling), new ProtocolVersion(10, 1)))),
        "a dangling parent to 10.1");
  }

  /**
   * M1 (G1 follow-up): on a from-genesis boot the version holder, the chain and the mempool's major
   * are all the monitor's, so a boundary it skipped (no pulser frozen for the epoch before) leaves
   * a chain that may be behind the network's. (−) Until it is repaired the base is unknown and the
   * mempool refuses even the would-be successor, at every later boundary too (a missing pulser
   * stays missing). (+) A rollback below the skipped boundary repairs it, and the re-crossing,
   * tallied this time, keeps it repaired.
   */
  @Test
  void fromGenesisABoundaryTheMonitorSkippedMakesTheBaseUnknownUntilOneIsTallied() {
    FromGenesis g = fromGenesis(false);
    g.monitor().applyBlock(point(E), new byte[0]);
    assertFalse(g.monitor().enactedChainStale(), "the first boundary is tallied");

    g.monitor().applyBlock(point(E + 2), new byte[0]); // E + 1 never seen: no pulser for it
    assertTrue(g.monitor().enactedChainStale(), "a skipped boundary");
    assertFalse(
        g.mempool().add(wrap(hardFork(1, Optional.empty(), new ProtocolVersion(11, 0)))),
        "refused while the chain may be behind");

    g.monitor().applyBlock(point(E + 3), new byte[0]);
    assertTrue(g.monitor().enactedChainStale(), "still behind: E + 2 stored no pulser either");

    g.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));
    assertFalse(
        g.monitor().enactedChainStale(), "a rollback below the skip: the re-crossing decides");
    g.monitor().applyBlock(point(E + 1), new byte[0]);
    assertFalse(g.monitor().enactedChainStale(), "tallied this time");
    assertTrue(
        g.mempool().add(wrap(hardFork(2, Optional.empty(), new ProtocolVersion(11, 0)))),
        "admitted again");
  }

  /**
   * L1 (G1 follow-up): a from-genesis version below 9 is lifted to 9.0 at the Conway translation,
   * which upstream keeps only when the translation was triggered by a protocol-parameter update
   * (Conway/PParams.hs:1118 at a8202cd7f3 keeps the Babbage version). Until the monitor enacts a
   * hard fork the version is assumed, not known: (−) the base is unknown and the mempool refuses.
   */
  @Test
  void fromGenesisAnAssumedConwayVersionIsNotABase() {
    assertTrue(GovernanceBoot.protocolMajorBelowConway(pparams(new ProtocolVersion(2, 0))));
    assertTrue(GovernanceBoot.protocolMajorBelowConway(pparams(new ProtocolVersion(8, 0))));
    assertFalse(GovernanceBoot.protocolMajorBelowConway(pparams(new ProtocolVersion(9, 0))));
    assertFalse(GovernanceBoot.protocolMajorBelowConway(pparams(OLD)));

    FromGenesis g = fromGenesis(true);

    assertFalse(
        g.mempool().add(wrap(hardFork(1, Optional.empty(), new ProtocolVersion(11, 0)))),
        "an assumed version judges nothing");
  }

  /**
   * R4 (L1 recovery): the assumed version stops being assumed once the monitor enacts a hard fork.
   * Before the enacting boundary (−) a valid proposal is refused; after it the chain has a
   * hard-fork root and the version is the enacted one, so (+) the successor chained on it is
   * admitted. This is the path that restores admission on a from-genesis mainnet, preview or
   * preprod node.
   */
  @Test
  void fromGenesisTheAssumedVersionIsKnownOnceAHardForkIsEnacted() {
    ProtocolVersion next = new ProtocolVersion(11, 0);
    GovernanceTracker governance =
        new GovernanceTracker(
            GovState.seeded(
                Map.of(
                    PARENT,
                    new ProposalProcedure(
                        0, new byte[0], new HardForkInitiation(Optional.empty(), next))),
                Map.of()),
            VoteDelegationState.EMPTY);
    FromGenesis g = fromGenesis(true, governance, (gov, o) -> {});
    g.monitor().applyBlock(point(E), new byte[0]); // stores the pulser; enacts nothing yet
    assertFalse(g.mempool().add(wrap(hardFork(1, Optional.empty(), next))), "assumed: refused");

    g.monitor().applyBlock(point(E + 1), new byte[0]); // enacts PARENT

    assertEquals(Optional.of(PARENT), g.monitor().enactedChain().relation().hardFork());
    assertTrue(
        g.mempool().add(wrap(hardFork(2, Optional.of(PARENT), new ProtocolVersion(11, 1)))),
        "known once a hard fork is enacted");
  }

  /**
   * R4 (M1 recovery, a tally that threw): the boundary is skipped and the chain stale (−); the
   * pulser was stored before the tally, so the next boundary tallies and clears the mark (+).
   */
  @Test
  void fromGenesisATallyThatThrewIsRepairedByTheNextTalliedBoundary() {
    java.util.concurrent.atomic.AtomicBoolean failing =
        new java.util.concurrent.atomic.AtomicBoolean();
    FromGenesis g =
        fromGenesis(
            false,
            new GovernanceTracker(),
            (gov, o) -> {
              if (failing.get()) {
                throw new IllegalStateException("the tally's adoption throws");
              }
            });
    g.monitor().applyBlock(point(E), new byte[0]);
    failing.set(true);

    g.monitor().applyBlock(point(E + 1), new byte[0]);
    assertTrue(g.monitor().enactedChainStale(), "a tally that threw skips the boundary");
    assertFalse(g.mempool().add(wrap(hardFork(1, Optional.empty(), new ProtocolVersion(11, 0)))));

    failing.set(false);
    g.monitor().applyBlock(point(E + 2), new byte[0]);
    assertFalse(g.monitor().enactedChainStale(), "the next boundary tallies");
    assertTrue(g.mempool().add(wrap(hardFork(2, Optional.empty(), new ProtocolVersion(11, 0)))));
  }

  /**
   * R4 (M1 recovery, an abandoned enactment) and R2 (visibility): an enactment every consumer
   * refuses is abandoned after its retries and marks the chain stale; the metrics and the status
   * line say so (−). The next tallied boundary clears the mark, and both say that too (+).
   */
  @Test
  void anAbandonedEnactmentMarksTheChainStaleVisiblyUntilTheNextTalliedBoundary() {
    java.util.concurrent.atomic.AtomicBoolean failing =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    RatifyMonitor monitor =
        new RatifyMonitor(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            c -> 0L,
            Map::of,
            () -> pparams(OLD),
            bestEffortInputs(),
            pp -> {
              if (failing.get()) {
                throw new IllegalStateException("every enact consumer refuses");
              }
            });
    assertTrue(monitor.healthPrometheus().contains("bean_ratify_monitor_chain_stale 0\n"));

    monitor.applyBlock(point(E), new byte[0]);
    for (int block = 1; block <= 20 && !monitor.enactedChainStale(); block++) {
      monitor.applyBlock(new LedgerPoint(slot(E) + block, new byte[32]), new byte[0]);
    }

    assertTrue(monitor.enactedChainStale(), "abandoned after its retries");
    assertEquals(1, monitor.skippedEnactments());
    String stale = monitor.healthPrometheus();
    assertTrue(stale.contains("bean_ratify_monitor_chain_stale 1\n"), stale);
    assertTrue(stale.contains("bean_ratify_monitor_chain_stale_from_epoch " + E + "\n"), stale);
    assertTrue(stale.contains("bean_ratify_monitor_skipped_enactments_total 1\n"), stale);
    assertTrue(stale.contains("bean_ratify_monitor_missing_pulser_epochs_total 0\n"), stale);
    assertTrue(
        monitor.healthLine(E, "check").contains("STALE since epoch " + E),
        monitor.healthLine(E, "check"));

    failing.set(false);
    monitor.applyBlock(point(E + 1), new byte[0]);

    assertFalse(monitor.enactedChainStale(), "the next tallied boundary clears it");
    assertTrue(monitor.healthPrometheus().contains("bean_ratify_monitor_chain_stale 0\n"));
    assertTrue(monitor.healthLine(E + 1, "check").contains("enacted chain current"));
  }

  /** R1: a root differs from the boot seed's (the exact source) exactly when the tally moved it. */
  @Test
  void aRootIsOwnTallyExactlyWhenItDiffersFromTheBootSeeds() {
    GovActionId a = new GovActionId(id(0xC3), 0);
    GovActionId b = new GovActionId(id(0xC4), 0);
    GovRelation exact =
        new GovRelation(Optional.of(a), Optional.empty(), Optional.empty(), Optional.empty());
    assertEquals(java.util.Set.of(), GovernanceBoot.ownTallyRoots(exact, exact));
    assertEquals(
        java.util.Set.of(
            com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.COMMITTEE,
            com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.HARD_FORK),
        GovernanceBoot.ownTallyRoots(
            new GovRelation(Optional.of(b), Optional.empty(), Optional.of(b), Optional.empty()),
            exact));
    assertEquals(java.util.Set.of(), GovernanceBoot.ownTallyRoots(exact, null), "no seed: exact");
  }

  private record FromGenesis(Mempool mempool, BlockValidator blocks, RatifyMonitor monitor) {}

  /** A from-genesis boot (no snapshot state) at 10.0, its seed's version assumed or not. */
  private static FromGenesis fromGenesis(boolean conwayVersionAssumed) {
    return fromGenesis(conwayVersionAssumed, new GovernanceTracker(), (g, o) -> {});
  }

  /**
   * As above, over {@code governance}, with the seed adopting each outcome through {@code adopt}.
   */
  private static FromGenesis fromGenesis(
      boolean conwayVersionAssumed,
      GovernanceTracker governance,
      java.util.function.BiConsumer<GovState, RatifyLoop.Outcome> adopt) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag = 1; tag <= 5; tag++) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    BlockValidator blocks = new BlockValidator(new HashMap<>(tip), new ProtocolParams(0, 0), -1);
    blocks.setGovStateSource(() -> GovState.EMPTY);
    blocks.setEnactedProtocolMajor(() -> 10);
    Mempool mempool = new Mempool(new HashMap<>(tip), new ProtocolParams(0, 0), -1, 1 << 20);
    StatefulValidationWiring.wireGovernanceValidation(mempool, blocks, governance, null);
    mempool.setProtocolMajor(10);
    java.util.concurrent.atomic.AtomicReference<byte[]> genesisPParams =
        new java.util.concurrent.atomic.AtomicReference<>(pparams(OLD));
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            genesisPParams::get,
            bestEffortInputs(),
            genesisPParams::set,
            "conway-genesis",
            adopt,
            null,
            0L,
            null,
            conwayVersionAssumed);
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), null, blocks, mempool);
    return new FromGenesis(mempool, blocks, monitor);
  }

  /**
   * F2: the chain's own pair stands in for the served version only while the chain is one legal
   * step ahead (the window inside an enacting boundary). A chain two steps ahead, or behind, of
   * what is served is a disagreement of another writer: unknown, so (−) the mempool refuses rather
   * than judge on the monitor alone; (+) one step ahead it judges (admits the successor of the
   * chain's version).
   */
  @Test
  void theChainsOwnPairIsUsedOnlyOneHardForkAheadOfTheServedVersion() {
    assertTrue(GovernanceBoot.oneHardForkAhead(OLD, new ProtocolVersion(11, 0)));
    assertTrue(GovernanceBoot.oneHardForkAhead(OLD, new ProtocolVersion(10, 1)));
    assertFalse(GovernanceBoot.oneHardForkAhead(OLD, new ProtocolVersion(12, 0)));
    assertFalse(GovernanceBoot.oneHardForkAhead(OLD, new ProtocolVersion(10, 2)));
    assertFalse(GovernanceBoot.oneHardForkAhead(OLD, OLD));
    assertFalse(GovernanceBoot.oneHardForkAhead(new ProtocolVersion(11, 0), OLD));

    GovActionId root = new GovActionId(id(0xC7), 0);
    for (ProtocolVersion chainVersion :
        List.of(new ProtocolVersion(11, 0), new ProtocolVersion(12, 0))) {
      Map<Transaction.Input, UtxoEntry> tip =
          new HashMap<>(Map.of(input(4), UtxoEntry.ofCoin(1_000)));
      Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
      mempool.setGovStateSource(() -> GovState.EMPTY);
      mempool.requireGovState();
      mempool.setProtocolMajor(Math.toIntExact(chainVersion.major()));
      GovernanceBoot.wireHardForkBase(
          null,
          mempool,
          () -> pparams(OLD),
          () ->
              new RatifyMonitor.EnactedChain(
                  new GovRelation(
                      Optional.empty(), Optional.empty(), Optional.of(root), Optional.empty()),
                  Optional.of(chainVersion),
                  false));
      ProtocolVersion successor = new ProtocolVersion(chainVersion.major(), 1);
      boolean oneAhead = chainVersion.major() == 11;
      assertEquals(
          oneAhead,
          mempool.add(wrap(hardFork(4, Optional.of(root), successor))),
          "chain at " + chainVersion + " beside served " + OLD);
    }
  }

  // ── fixture ─────────────────────────────────────────────────────────────────────────────────

  private static void assertRefused(List<String> divergences, String followed) {
    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("ProposalCantFollow"), divergences.get(0));
    assertTrue(divergences.get(0).contains("cannot follow " + followed), divergences.get(0));
  }

  /** A ledger state that says which epoch it has folded into and cannot show a transition. */
  private static TickedLedgerView.Source stateIn(AtomicLong epoch) {
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return epoch.get();
      }

      @Override
      public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
        return Optional.empty();
      }

      @Override
      public Set<String> poolsChangedAtBoundary(long boundaryEpoch) {
        return Set.of();
      }
    };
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

  private static ProposalProcedure hardForkProposal(
      Optional<GovActionId> previousAction, ProtocolVersion version) {
    return new ProposalProcedure(
        0, filled(29, 0xE0), new HardForkInitiation(previousAction, version));
  }

  /** The transaction {@code id(tag)}, spending {@code input(tag)}, with one hard-fork proposal. */
  private static Transaction hardFork(
      int tag, Optional<GovActionId> previousAction, ProtocolVersion version) {
    return new Transaction(
        id(tag),
        List.of(input(tag)),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(hardForkProposal(previousAction, version)), Map.of()));
  }

  /** The transaction {@code id(tag)}, spending {@code input(tag)}, with one parameter change. */
  private static Transaction parameterChange(int tag, Optional<GovActionId> previousAction) {
    return new Transaction(
        id(tag),
        List.of(input(tag)),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(
            List.of(
                new ProposalProcedure(
                    0,
                    filled(29, 0xE0),
                    new Governance.GovAction.ParameterChange(
                        previousAction,
                        new byte[] {(byte) 0xa1, 0x02, 0x19, 0x03, (byte) 0xe8},
                        Optional.empty()))),
            Map.of()));
  }

  private static ConwayBlockBody block(Transaction tx) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.of(tx);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {(byte) tag});
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
  }

  /** Conway PParams, 31 fields, every voting threshold zero (the ws41 fixture's array). */
  private static byte[] pparams(ProtocolVersion version) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i <= 8; i++) {
      w.writeUInt(0); // 0..8 minFeeA .. nOpt
    }
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(version.major()).writeUInt(version.minor()); // 12
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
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
    w.writeUInt(0); // 27 govActionDeposit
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

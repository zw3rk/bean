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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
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
import com.zw3rk.bean.ledger.conway.LedgerValidator.HardForkBase;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.RatifyMonitor.EnactedChain;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Q10 on the block path and at the composition root: a block whose transaction proposes a {@code
 * HardForkInitiation} that is not the successor of the version it builds on is one every stock node
 * refuses ({@code ProposalCantFollow}). The block validator handed its ledger validator the enacted
 * protocol <em>major</em> only, and nothing handed anyone the minor or the enacted hard-fork root,
 * so the rule could not be judged and such a block was applied.
 *
 * <p>The rule, at cardano-ledger {@code a8202cd7f3} (and at {@code cardano-ledger-conway-1.22.1.0},
 * what the relays run): {@code Conway/Rules/Gov.hs:488-499} ({@code :499-510}) raises {@code
 * ProposalCantFollow} when {@code preceedingHardFork}, {@code :673-695} ({@code :685-707}), names a
 * version that {@code pvCanFollow}, {@code Shelley/PParams.hs:301-309} ({@code :298-306}), says the
 * proposed one does not follow. The version to follow is the enacted one ({@code pp ^.
 * ppProtocolVersionL}) when the proposal's previous action is the enacted hard-fork root ({@code st
 * ^. pRootsL}) or its major is more than one above the enacted major, and otherwise the version of
 * the tabled {@code HardForkInitiation} that previous action names. The rule itself is pinned in
 * {@code ledger-conway} ({@code Regression_q10_hard_fork_initiation_must_propose_a_successor});
 * this class pins that the block path, a fork of it, and the production wiring reach it.
 */
final class Regression_q10_block_path_judges_a_hard_fork_initiations_version {

  /**
   * A served protocol-parameter array: 13 entries, index 12 the protocol version {@code [10, 0]}.
   */
  private static final byte[] SERVED_10_0 =
      HexFormat.of().parseHex("8D000000000000000000000000820A00");

  private static final ProtocolVersion V10_0 = new ProtocolVersion(10, 0);
  private static final ProtocolVersion V11_0 = new ProtocolVersion(11, 0);

  /** A tabled next-major proposal, chained on the root (none enacted yet). */
  private static final GovActionId NEXT_MAJOR = new GovActionId(id(0xB0), 0);

  // ── the block path ──────────────────────────────────────────────────────────────────────────

  /** (−) A block that repeats the enacted version is a divergence; (+) its successor is not. */
  @Test
  void aBlockProposingANonSuccessorIsADivergenceAndTheSuccessorIsNot() {
    BlockValidator validator = validatorAt(V10_0, Optional.empty(), GovState.EMPTY, 1, 2);

    List<String> repeat = validator.divergences(10, block(hardFork(1, Optional.empty(), 10, 0)));
    assertEquals(1, repeat.size(), repeat.toString());
    assertTrue(repeat.get(0).contains("ProposalCantFollow"), repeat.get(0));

    assertEquals(List.of(), validator.divergences(10, block(hardFork(2, Optional.empty(), 11, 0))));
  }

  /**
   * (+) A block validator nobody handed the enacted version and root reports nothing, as before: a
   * validator with no minor wired must not refuse.
   */
  @Test
  void aBlockValidatorWithoutABaseReportsNothing() {
    BlockValidator validator = bare(GovState.EMPTY, 3);

    assertEquals(List.of(), validator.divergences(10, block(hardFork(3, Optional.empty(), 10, 0))));
  }

  /**
   * (−) A second transaction of the block is judged against the state the first one left: chained
   * on the proposal the first transaction tabled, it must follow that proposal's version.
   */
  @Test
  void aLaterTransactionOfTheBlockIsComparedWithWhatAnEarlierOneTabled() {
    BlockValidator validator = validatorAt(V10_0, Optional.empty(), GovState.EMPTY, 4, 5);
    Transaction first = hardFork(4, Optional.empty(), 10, 1);
    Transaction second = hardFork(5, Optional.of(new GovActionId(first.txId(), 0)), 10, 1);

    List<String> divergences =
        validator.divergences(10, new ConwayBlockBody(List.of(blockTx(first), blockTx(second))));

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("cannot follow 10.1"), divergences.get(0));
  }

  /**
   * The first block of an epoch the ledger state has not entered is judged against the governance
   * state, the version and the root of the epoch before (the fold crosses the boundary only while
   * it applies that block). That boundary may have enacted the tabled 11.0, after which 12.0
   * chained on it is valid, so the major bound is not applied to such a leg (+); inside the state's
   * epoch the same block is a divergence (−), and a repeat of the tabled parent is a divergence on
   * both sides of the boundary (−).
   */
  @Test
  void theFirstBlockOfAnEpochIsNotRefusedForAMajorTheBoundaryMayHaveEnacted() {
    GovState tabled = table(GovState.EMPTY, NEXT_MAJOR, Optional.empty(), 11, 0);
    BlockValidator validator = validatorAt(V10_0, Optional.empty(), tabled, 6, 7);
    validator.setEpochOfSlot(slot -> slot / 100);
    validator.setTickedLedger(stateInEpoch(3));
    ConwayBlockBody twoAhead = block(hardFork(6, Optional.of(NEXT_MAJOR), 12, 0));
    ConwayBlockBody repeat = block(hardFork(7, Optional.of(NEXT_MAJOR), 11, 0));

    assertEquals(List.of(), validator.divergences(400, twoAhead), "first block of epoch 4");
    List<String> inside = validator.divergences(399, twoAhead);
    assertEquals(1, inside.size(), inside.toString());
    assertTrue(inside.get(0).contains("cannot follow 10.0"), inside.get(0));

    for (long slot : new long[] {399, 400}) {
      List<String> refused = validator.divergences(slot, repeat);
      assertEquals(1, refused.size(), slot + ": " + refused);
      assertTrue(refused.get(0).contains("cannot follow 11.0"), refused.get(0));
    }
  }

  // ── forks of the block validator ────────────────────────────────────────────────────────────

  /**
   * (−) An isolated fork (the validator pinned at a parent point) judges with the base of the
   * validator it was forked from, as a value: a later change of the live source does not reach it.
   */
  @Test
  void aForkJudgesWithTheBaseItWasForkedWith() {
    AtomicReference<HardForkBase> live =
        new AtomicReference<>(new HardForkBase(V10_0, Optional.empty()));
    BlockValidator validator = bare(GovState.EMPTY, 8);
    validator.setEnactedProtocolMajor(() -> 10);
    validator.setHardForkBaseSource(live::get);
    Map<Transaction.Input, UtxoEntry> utxo =
        new HashMap<>(Map.of(input(8), UtxoEntry.ofCoin(1_000)));

    BlockValidator fork = validator.forkFor(utxo, null, GovState.EMPTY, null);
    live.set(null);

    List<String> divergences = fork.divergences(10, block(hardFork(8, Optional.empty(), 10, 0)));
    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("ProposalCantFollow"), divergences.get(0));
  }

  /**
   * A candidate branch is judged per epoch against its own governance state, anchored up to k
   * blocks back, with the live tip's base: an epoch boundary can lie between the two. Such a fork
   * keeps what holds across one, a non-successor from the root (−), and leaves out the major bound
   * (+).
   */
  @Test
  void aCandidateBranchForkKeepsOnlyTheTestsThatHoldAcrossAnEpochBoundary() {
    GovState tabled = table(GovState.EMPTY, NEXT_MAJOR, Optional.empty(), 11, 0);
    BlockValidator validator = validatorAt(V10_0, Optional.empty(), tabled, 9, 10);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input(9), UtxoEntry.ofCoin(1_000));
    utxo.put(input(10), UtxoEntry.ofCoin(1_000));

    BlockValidator candidate = validator.forkForEpoch(7, utxo, null, tabled, null).orElseThrow();

    List<String> fromRoot = candidate.divergences(10, block(hardFork(9, Optional.empty(), 10, 0)));
    assertEquals(1, fromRoot.size(), fromRoot.toString());
    assertTrue(fromRoot.get(0).contains("ProposalCantFollow"), fromRoot.get(0));
    assertEquals(
        List.of(), candidate.divergences(10, block(hardFork(10, Optional.of(NEXT_MAJOR), 12, 0))));
  }

  // ── the production wiring ───────────────────────────────────────────────────────────────────

  /**
   * A chain that enacted {@code root} under {@code version} (not the one the monitor booted on).
   */
  private static EnactedChain enacted(GovActionId root, ProtocolVersion version) {
    return new EnactedChain(
        GovRelation.ROOT.withEnacted(RatifyRules.Purpose.HARD_FORK, root),
        Optional.of(version),
        false);
  }

  /** The chain a monitor is built with: no hard fork enacted, no array of its own yet. */
  private static final EnactedChain AS_BUILT =
      new EnactedChain(GovRelation.ROOT, Optional.empty(), true);

  /**
   * (−) {@link GovernanceBoot#wireHardForkBase} hands the block validator and the mempool one
   * source, so the block path and admission refuse the same proposal; (+) and both follow that
   * source: once 11.0 is enacted, served and the root, 12.0 chained on it is accepted by both and a
   * repeat of 11.0 is refused by both.
   */
  @Test
  void theWiringGivesTheBlockPathAndTheMempoolOneSourceAndBothFollowIt() {
    AtomicReference<byte[]> served = new AtomicReference<>(SERVED_10_0);
    AtomicReference<EnactedChain> chain = new AtomicReference<>(AS_BUILT);
    AtomicReference<Integer> major = new AtomicReference<>(10);
    BlockValidator validator = bare(GovState.EMPTY, 11, 12, 13, 14);
    validator.setEnactedProtocolMajor(major::get);
    Mempool mempool = mempool(21, 22, 23, 24);
    GovernanceBoot.wireHardForkBase(validator, mempool, served::get, chain::get);

    assertFalse(validator.divergences(10, block(hardFork(11, Optional.empty(), 10, 0))).isEmpty());
    assertFalse(mempool.add(wrap(hardFork(21, Optional.empty(), 10, 0))));
    assertEquals(
        List.of(), validator.divergences(10, block(hardFork(12, Optional.empty(), 11, 0))));
    assertTrue(mempool.add(wrap(hardFork(22, Optional.empty(), 11, 0))));

    // The boundary enacts a hard fork to 11.0: the monitor's chain names the action, and the enact
    // sinks serve the new version and hand the major to both consumers.
    GovActionId root = new GovActionId(id(0xC0), 0);
    chain.set(enacted(root, V11_0));
    served.set(Enact.applyHardFork(SERVED_10_0, V11_0));
    major.set(11);
    mempool.setProtocolMajor(11);

    assertEquals(
        List.of(), validator.divergences(10, block(hardFork(13, Optional.of(root), 12, 0))));
    assertTrue(mempool.add(wrap(hardFork(23, Optional.of(root), 12, 0))));
    List<String> repeat = validator.divergences(10, block(hardFork(14, Optional.of(root), 11, 0)));
    assertEquals(1, repeat.size(), repeat.toString());
    assertTrue(repeat.get(0).contains("cannot follow 11.0"), repeat.get(0));
    assertFalse(mempool.add(wrap(hardFork(24, Optional.of(root), 11, 0))));
  }

  /**
   * (+) The monitor advances its chain at a boundary before the enact sinks serve that boundary's
   * version. A root one boundary ahead of the served version is not paired with it: the valid
   * proposal chained on the action just enacted would be compared with the version before it. Here
   * the boundary enacted 10.1 (the same major, so the validator's own major does not tell the two
   * instants apart) and 10.0 is still served: the valid proposal is refused by neither consumer.
   * G1: in that window the base is the chain's own pair (10.1, root), so (−) a repeat of 10.1 is
   * already refused, and still is once 10.1 is served.
   */
  @Test
  void aChainAheadOfTheServedVersionIsUnknownUntilThatVersionIsServed() {
    GovActionId root = new GovActionId(id(0xC2), 0);
    AtomicReference<byte[]> served = new AtomicReference<>(SERVED_10_0);
    BlockValidator validator = bare(GovState.EMPTY, 17, 18);
    validator.setEnactedProtocolMajor(() -> 10);
    Mempool mempool = mempool(27, 28);
    GovernanceBoot.wireHardForkBase(
        validator, mempool, served::get, () -> enacted(root, new ProtocolVersion(10, 1)));

    assertEquals(
        List.of(), validator.divergences(10, block(hardFork(17, Optional.of(root), 10, 2))));
    assertTrue(mempool.add(wrap(hardFork(27, Optional.of(root), 10, 2))));
    List<String> early = validator.divergences(10, block(hardFork(18, Optional.of(root), 10, 1)));
    assertEquals(1, early.size(), early.toString());
    assertTrue(early.get(0).contains("cannot follow 10.1"), early.get(0));

    served.set(Enact.applyHardFork(SERVED_10_0, new ProtocolVersion(10, 1)));

    List<String> repeat = validator.divergences(10, block(hardFork(18, Optional.of(root), 10, 1)));
    assertEquals(1, repeat.size(), repeat.toString());
    assertTrue(repeat.get(0).contains("cannot follow 10.1"), repeat.get(0));
    assertFalse(mempool.add(wrap(hardFork(28, Optional.of(root), 10, 1))));
  }

  /**
   * (+) A served array that cannot be read, a monitor without a chain, and a chain whose own
   * version is not known are all "unknown": nothing is refused on a guess.
   */
  @Test
  void anUnreadableVersionOrAMissingChainIsUnknownAndRefusesNothing() {
    BlockValidator unreadable = bare(GovState.EMPTY, 15);
    unreadable.setEnactedProtocolMajor(() -> 10);
    GovernanceBoot.wireHardForkBase(
        unreadable, null, () -> new byte[] {(byte) 0x80}, () -> AS_BUILT);
    assertEquals(
        List.of(), unreadable.divergences(10, block(hardFork(15, Optional.empty(), 10, 0))));

    BlockValidator noChain = bare(GovState.EMPTY, 16);
    noChain.setEnactedProtocolMajor(() -> 10);
    GovernanceBoot.wireHardForkBase(noChain, null, () -> SERVED_10_0, () -> null);
    assertEquals(List.of(), noChain.divergences(10, block(hardFork(16, Optional.empty(), 10, 0))));

    BlockValidator versionless = bare(GovState.EMPTY, 19);
    versionless.setEnactedProtocolMajor(() -> 10);
    GovernanceBoot.wireHardForkBase(
        versionless,
        null,
        () -> SERVED_10_0,
        () -> new EnactedChain(GovRelation.ROOT, Optional.empty(), false));
    assertEquals(
        List.of(), versionless.divergences(10, block(hardFork(19, Optional.empty(), 10, 0))));
  }

  /**
   * The chain comes from the RATIFY monitor, and the mempool reads it under its own monitor while
   * {@code RatifyMonitor.applyBlock} holds the monitor's lock across the enact sink's calls into
   * the mempool. So the read must not take that lock: it returns while another thread holds it. A
   * monitor that has enacted nothing answers the chain it was built with.
   */
  @Test
  void theMonitorsEnactedChainIsReadWithoutItsLock() {
    GovActionId root = new GovActionId(id(0xC1), 0);
    GovRelation built = GovRelation.ROOT.withEnacted(RatifyRules.Purpose.HARD_FORK, root);
    RatifyMonitor monitor =
        new RatifyMonitor(
            EpochSchedule.forNetwork("preview"),
            1000,
            built,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            (Credential c) -> 0L,
            Map::of,
            () -> SERVED_10_0,
            epoch ->
                new Inputs(
                    new DRepStakeDistribution(Map.of()),
                    cred -> false,
                    List.of(),
                    0L,
                    new CommitteeState(List.of(), Ratio.ZERO, false, false),
                    id -> 1_000_000L,
                    GovernanceEnactment.UNBOUNDED_TREASURY));

    synchronized (monitor) {
      EnactedChain read =
          assertTimeoutPreemptively(
              Duration.ofSeconds(20),
              () ->
                  CompletableFuture.supplyAsync(
                          monitor::enactedChain, task -> Thread.ofVirtual().start(task))
                      .get());
      assertSame(built, read.relation());
      assertTrue(read.asBuilt(), "nothing enacted, undone or restored yet");
      assertTrue(read.standsAt(V10_0) && read.standsAt(V11_0), "the boot parameters are its own");
    }
  }

  /**
   * (−) The carve-out that keeps a stale {@code govActionDeposit} from halting the follower
   * (monitor-only {@code ProposalDepositIncorrect}) must not hide this rule: a transaction whose
   * hard-fork proposal also has the stale deposit, and one whose <em>earlier</em> proposal has it,
   * are reported, and refused by an enforcing validator, as {@code ProposalCantFollow}. (+) The
   * successor with the same stale deposit is still only the carved-out deposit report.
   */
  @Test
  void aStaleProposalDepositDoesNotHideANonSuccessor() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    for (int tag = 31; tag <= 33; tag++) {
      live.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    ProtocolParams staleDeposit =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 200);
    BlockValidator validator = new BlockValidator(live, staleDeposit, -1, true);
    validator.setGovStateSource(() -> GovState.EMPTY);
    validator.setEnactedProtocolMajor(() -> 10);
    validator.setHardForkBaseSource(() -> new HardForkBase(V10_0, Optional.empty()));
    ProposalProcedure info =
        new ProposalProcedure(0, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    ConwayBlockBody repeat = block(hardFork(31, Optional.empty(), 10, 0));
    ConwayBlockBody repeatAfterAnother =
        block(proposals(32, info, hardForkProposal(Optional.empty(), 10, 0)));
    ConwayBlockBody successor = block(hardFork(33, Optional.empty(), 11, 0));

    for (ConwayBlockBody body : List.of(repeat, repeatAfterAnother)) {
      List<String> divergences = validator.divergences(10, body);
      assertEquals(1, divergences.size(), divergences.toString());
      assertTrue(divergences.get(0).contains("ProposalCantFollow"), divergences.get(0));
      assertThrows(ValidationException.class, () -> validator.check(10, body));
    }

    List<String> depositOnly = validator.divergences(10, successor);
    assertEquals(1, depositOnly.size(), depositOnly.toString());
    assertTrue(depositOnly.get(0).contains("ProposalDepositIncorrect"), depositOnly.get(0));
    assertFalse(
        validator.check(10, successor),
        "the stale deposit alone is reported and never halts the follower");
  }

  // ── builders ────────────────────────────────────────────────────────────────────────────────

  /** A block validator over inputs {@code tags} with governance state {@code state}, no base. */
  private static BlockValidator bare(GovState state, int... tags) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    for (int tag : tags) {
      live.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    BlockValidator validator = new BlockValidator(live, new ProtocolParams(0, 0), -1);
    validator.setGovStateSource(() -> state);
    return validator;
  }

  /** As {@link #bare}, judging under {@code enacted}'s major with that version and {@code root}. */
  private static BlockValidator validatorAt(
      ProtocolVersion enacted, Optional<GovActionId> root, GovState state, int... tags) {
    BlockValidator validator = bare(state, tags);
    int major = Math.toIntExact(enacted.major());
    validator.setEnactedProtocolMajor(() -> major);
    validator.setHardForkBaseSource(() -> new HardForkBase(enacted, root));
    return validator;
  }

  /** A mempool at protocol major 10 over inputs {@code tags}, with an empty governance state. */
  private static Mempool mempool(int... tags) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag : tags) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setGovStateSource(() -> GovState.EMPTY);
    mempool.requireGovState();
    return mempool;
  }

  /** A ledger state that has folded into {@code epoch} and cannot show the next transition. */
  private static TickedLedgerView.Source stateInEpoch(long epoch) {
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return epoch;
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

  /** {@code state} with a {@code HardForkInitiation} tabled under {@code id}. */
  private static GovState table(
      GovState state, GovActionId id, Optional<GovActionId> previous, long major, long minor) {
    return state.applyTx(
        id.txId(),
        new Governance.TxGovernance(List.of(hardForkProposal(previous, major, minor)), Map.of()));
  }

  private static ProposalProcedure hardForkProposal(
      Optional<GovActionId> previous, long major, long minor) {
    return new ProposalProcedure(
        0, filled(29, 0xE0), new HardForkInitiation(previous, new ProtocolVersion(major, minor)));
  }

  /** The transaction {@code id(tag)}, spending {@code input(tag)}, with one hard-fork proposal. */
  private static Transaction hardFork(
      int tag, Optional<GovActionId> previous, long major, long minor) {
    return proposals(tag, hardForkProposal(previous, major, minor));
  }

  private static Transaction proposals(int tag, ProposalProcedure... proposals) {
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
        new Governance.TxGovernance(List.of(proposals), Map.of()));
  }

  private static ConwayBlockBody block(Transaction tx) {
    return new ConwayBlockBody(List.of(blockTx(tx)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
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
}

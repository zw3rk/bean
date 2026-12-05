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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Fold L0 step S7: {@code LAP.viewAt(Frontier)} over first-touch priors plus the LAP frame priors
 * (X7, design §2.5). No behaviour change: the view is not wired to any consumer (S8/S9 do that),
 * and the header component stays out (S5 owns X2+X3).
 */
final class LedgerAccountingProviderViewAtTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long FIRST_SLOT = 10_000L;

  // ---------------------------------------------------------------------------
  // D (P): viewAt(p) = a fresh LAP folded to p, for every retained point
  // ---------------------------------------------------------------------------

  @Test
  void viewAtEqualsFreshFoldForEveryRetainedPoint() throws Exception {
    int depth = 8;
    List<LedgerAccountingProvider.Block> blocks = span(12, 0x7A);
    Span main = Span.fold(depth);
    for (LedgerAccountingProvider.Block block : blocks) {
      main.apply(block);
    }
    // Twelve blocks, k = 8 (frames for blocks 4..11): the retained points are the eight
    // applied points f4..f11, crossing the epoch-42/43 boundary on the way down.
    List<LedgerAccountingProvider.Frontier> frontiers = main.frontiers;
    // B1 guard: every eager component the span moves takes at least two different values over
    // the retained window, so a view that read the live tip instead of the frame's priors
    // cannot agree everywhere. The committee stays empty throughout this span (no seed facet
    // carries one); it is covered instead by viewAtSurvivesEnactmentAndReadsPreEnactParams,
    // where the tabling block seats it.
    assertDistinct("gov", govHashes(main, frontiers, 4));
    assertDistinct("vote delegation", voteDelegationHashes(main, frontiers, 4));
    assertDistinct("treasury", treasuryValues(main, frontiers, 4));
    for (int index = 4; index < blocks.size(); index++) {
      assertViewEqualsFreshFold(main, frontiers.get(index), blocks, "retained block " + index);
    }
    // The tip view also agrees with the live accessors directly, not only with the fresh
    // fold's tip view: the shared-oracle half of the D comparison is pinned here.
    LedgerAccountingProvider.PointView tipView =
        main.provider
            .viewAt(main.provider.state().frontier())
            .orElseThrow(AssertionError::new);
    assertEquals(
        main.provider.state().pots().orElseThrow().treasury(),
        tipView.treasury().orElseThrow(),
        "tip treasury matches state()");
    assertArrayEquals(
        main.provider.protocol().orElseThrow().identity().sha256(),
        sha256(tipView.protocolParams().orElseThrow()),
        "tip pparams match protocol()");

    // After a rollback and a replay the retained points answer the same way again, and the
    // points that fell out of the replayed window read empty.
    main.provider.rollbackTo(frontiers.get(6));
    for (int index = 7; index < blocks.size(); index++) {
      main.apply(blocks.get(index));
    }
    for (int index = 4; index < blocks.size(); index++) {
      assertViewEqualsFreshFold(main, frontiers.get(index), blocks, "replayed block " + index);
    }
    for (int index = 0; index < 3; index++) {
      assertTrue(
          main.provider.viewAt(frontiers.get(index)).isEmpty(),
          "evicted block reads empty, block " + index);
    }
  }

  /**
   * Compares {@code main.viewAt(point)} component by component against a fresh provider folded
   * from the same seed to exactly that point. Runs in the default posture (typed priors off, P).
   */
  private static void assertViewEqualsFreshFold(
      Span main,
      LedgerAccountingProvider.Frontier point,
      List<LedgerAccountingProvider.Block> blocks,
      String what)
      throws Exception {
    LedgerAccountingProvider.PointView view =
        main.provider.viewAt(point).orElseThrow(() -> new AssertionError("missing view: " + what));
    assertEquals(point, view.frontier(), "frontier, " + what);
    int prefix = blockIndexOf(blocks, point) + 1;
    Span fresh = Span.fold(64);
    for (int index = 0; index < prefix; index++) {
      fresh.apply(blocks.get(index));
    }
    LedgerAccountingProvider.PointView expect =
        fresh.provider
            .viewAt(fresh.provider.state().frontier())
            .orElseThrow(() -> new AssertionError("missing fresh view: " + what));
    com.zw3rk.bean.ledger.conway.RewardAccountView.Accounts expectAccounts =
        expect.accounts(CREDENTIALS);
    com.zw3rk.bean.ledger.conway.RewardAccountView.Accounts viewAccounts =
        view.accounts(CREDENTIALS);
    assertEquals(expectAccounts.queried(), viewAccounts.queried(), "accounts queried, " + what);
    assertEquals(
        expectAccounts.registeredBalances(),
        viewAccounts.registeredBalances(),
        "accounts balances, " + what);
    assertEquals(
        expect.certState(CREDENTIALS, POOL_IDS),
        view.certState(CREDENTIALS, POOL_IDS),
        "certs, " + what);
    assertArrayEquals(
        GovStateCheckpointCodec.encode(expect.govState(), expect.voteDelegation()),
        GovStateCheckpointCodec.encode(view.govState(), view.voteDelegation()),
        "gov + vote delegation, " + what);
    assertEquals(expect.committee(), view.committee(), "committee, " + what);
    assertArrayEquals(
        expect.protocolParams().orElseThrow(),
        view.protocolParams().orElseThrow(),
        "protocol params, " + what);
    assertEquals(expect.treasury(), view.treasury(), "treasury, " + what);
    for (Transaction.Input input : regInputs(blocks)) {
      assertEquals(
          expect.utxoCoinAt(input), view.utxoCoinAt(input), "utxo coin " + input + ", " + what);
    }
    assertEquals(
        expect.utxoCoinAt(MISSING_INPUT),
        view.utxoCoinAt(MISSING_INPUT),
        "missing output, " + what);
  }

  // ---------------------------------------------------------------------------
  // B1 (pparams): a view before an enacted parameter change reads the old array
  // ---------------------------------------------------------------------------

  /**
   * Protocol parameters only move on enactment (or the pre-Conway transition), which the
   * snapshot-seeded span above cannot reach: no vote in it ratifies. This test folds an enacted
   * change through {@code EnactedUpdateFold} instead: a pre-enactment view reads the old array
   * while the tip reads the new one, and the committee the tabling block seats is empty before
   * and present after.
   */
  @Test
  void viewAtSurvivesEnactmentAndReadsPreEnactParams() {
    byte[] update =
        HexFormat.of()
            .parseHex("a50819012c09d81e8201020ad81e820118c80bd81e820104181d1828");
    EnactedUpdateFold fold = EnactedUpdateFold.throughBabbage();
    LedgerAccountingProvider.Frontier pre = fold.provider.state().frontier();
    // The independent oracle for the pre-enact array: the live protocol identity before
    // enactment (the Babbage array), not another viewAt.
    byte[] expectedPre =
        fold.provider.protocol().orElseThrow(AssertionError::new).identity().sha256();
    Optional<LedgerAccountingProvider.CommitteeView> expectedCommittee =
        fold.provider.viewAt(pre).orElseThrow(AssertionError::new).committee();
    assertTrue(expectedCommittee.isEmpty(), "no committee seated before enactment");

    long entered = fold.enact(update);

    // The tabling block is the first Conway block: blockNo 5 at epoch 5, ordinal 0, by the
    // point scheme of EnactedUpdateFold.block (hash filled 0x40, bytes 30/31 = ordinal/epoch,
    // slot = epoch * 86400 + 1 + ordinal). It carries the authorize-hot-key certificate, so
    // the committee is seated from its point on, before anything is enacted.
    byte[] tablingHash = bytes(32, 0x40);
    tablingHash[30] = 0;
    tablingHash[31] = 5;
    LedgerAccountingProvider.Frontier tabling =
        LedgerAccountingProvider.Frontier.at(
            new LedgerAccountingProvider.Point(5 * 86_400L + 1L, tablingHash), 5L);
    LedgerAccountingProvider.PointView preView =
        fold.provider.viewAt(pre).orElseThrow(AssertionError::new);
    assertArrayEquals(
        expectedPre,
        sha256(preView.protocolParams().orElseThrow(AssertionError::new)),
        "pre-enactment view reads the live pre-enact array");
    assertEquals(
        expectedCommittee, preView.committee(), "pre-enactment committee stays empty");
    LedgerAccountingProvider.PointView tablingView =
        fold.provider.viewAt(tabling).orElseThrow(AssertionError::new);
    byte[] tablingParams = tablingView.protocolParams().orElseThrow(AssertionError::new);
    assertTrue(
        !Arrays.equals(expectedPre, sha256(tablingParams)),
        "the Conway translation changes the array at the tabling block");
    assertTrue(tablingView.committee().orElseThrow().present(), "tabling seats the committee");

    EnactedUpdateFold fresh = EnactedUpdateFold.throughBabbage();
    assertEquals(
        entered, fresh.enact(update), "the same update enacts at the same boundary again");
    assertArrayEquals(
        fresh.provider
            .viewAt(pre)
            .orElseThrow(AssertionError::new)
            .protocolParams()
            .orElseThrow(AssertionError::new),
        preView.protocolParams().orElseThrow(AssertionError::new),
        "pre-enactment pparams equal a fresh fold");
    assertArrayEquals(
        fresh.provider
            .viewAt(tabling)
            .orElseThrow(AssertionError::new)
            .protocolParams()
            .orElseThrow(AssertionError::new),
        tablingParams,
        "tabling-block pparams equal a fresh fold");
    assertEquals(
        expectedCommittee,
        fresh.provider.viewAt(pre).orElseThrow(AssertionError::new).committee(),
        "pre-enactment committee equals a fresh fold");

    LedgerAccountingProvider.PointView tipView =
        fold.provider.viewAt(fold.provider.state().frontier()).orElseThrow(AssertionError::new);
    byte[] tipParams = tipView.protocolParams().orElseThrow(AssertionError::new);
    assertTrue(
        !Arrays.equals(sha256(tablingParams), sha256(tipParams)),
        "enactment changes the array again after the translation");
    assertArrayEquals(
        fold.provider.protocol().orElseThrow(AssertionError::new).identity().sha256(),
        sha256(tipParams),
        "tip pparams match protocol()");
    assertTrue(tipView.committee().orElseThrow().present(), "the enacted tip keeps the committee");
  }

  // ---------------------------------------------------------------------------
  // B2: the answers do not depend on the typed-priors posture, and pinAt is out
  // ---------------------------------------------------------------------------

  @Test
  void viewAtAgreesAcrossPosturesAndNeverPins() throws Exception {
    List<LedgerAccountingProvider.Block> blocks = span(6, 0x7A);
    Span off = Span.fold(8);
    setTypedPriors(off.provider, false);
    assertTrue(!recordsTypedPriors(off.provider), "posture P pins typed priors off");
    Span on = Span.fold(8, true);
    assertTrue(recordsTypedPriors(on.provider), "control posture has typed priors on");
    for (LedgerAccountingProvider.Block block : blocks) {
      off.apply(block);
      on.apply(block);
    }
    // Compare at a past point (not the tip): at the tip lookupAt answers from the live state
    // without reading priors in either posture.
    LedgerAccountingProvider.Frontier point = off.frontiers.get(2);
    LedgerAccountingProvider.PointView viewOff =
        off.provider.viewAt(point).orElseThrow(AssertionError::new);
    LedgerAccountingProvider.PointView viewOn =
        on.provider.viewAt(point).orElseThrow(AssertionError::new);
    assertEquals(
        viewOn.accounts(CREDENTIALS).registeredBalances(),
        viewOff.accounts(CREDENTIALS).registeredBalances(),
        "accounts agree across P");
    assertEquals(
        viewOn.certState(CREDENTIALS, POOL_IDS),
        viewOff.certState(CREDENTIALS, POOL_IDS),
        "certs agree across P");
    assertArrayEquals(
        GovStateCheckpointCodec.encode(viewOn.govState(), viewOn.voteDelegation()),
        GovStateCheckpointCodec.encode(viewOff.govState(), viewOff.voteDelegation()),
        "gov agrees across P");
    for (Transaction.Input input : regInputs(blocks)) {
      assertEquals(viewOn.utxoCoinAt(input), viewOff.utxoCoinAt(input), "utxo agrees across P");
    }
    // The implementation answers from first-touch and frame priors only: no pinAt call exists
    // on the view path (grep the main source for pinAt: only the javadoc cites it).
  }

  // ---------------------------------------------------------------------------
  // -: an evicted point reads empty, with no mutation
  // ---------------------------------------------------------------------------

  @Test
  void evictedPointReadsEmptyWithoutMutation() throws Exception {
    int depth = 4;
    List<LedgerAccountingProvider.Block> blocks = span(8, 0x7A);
    Span main = Span.fold(depth);
    for (LedgerAccountingProvider.Block block : blocks) {
      main.apply(block);
    }
    byte[] before = main.provider.checkpoint();
    List<LedgerAccountingProvider.Frontier> frontiers = main.frontiers;
    // k = 4 over eight blocks (frames for blocks 4..7): the retained points are the four
    // applied points f4..f7. The pre-image parent f3 reads empty: its own ledger entry has left
    // the window even though the oldest frame's whole-object priors still describe it.
    for (int index = 0; index < 4; index++) {
      assertTrue(
          main.provider.viewAt(frontiers.get(index)).isEmpty(),
          "evicted point reads empty, block " + index);
    }
    for (int index = 4; index < blocks.size(); index++) {
      assertTrue(
          main.provider.viewAt(frontiers.get(index)).isPresent(),
          "retained point reads, block " + index);
    }
    // A future point and a same-slot wrong-hash point are off the chain, not retained.
    assertTrue(
        main.provider
            .viewAt(
                LedgerAccountingProvider.Frontier.at(
                    new LedgerAccountingProvider.Point(1L, new byte[32]), 999L))
            .isEmpty(),
        "future point reads empty");
    assertTrue(
        main.provider
            .viewAt(
                LedgerAccountingProvider.Frontier.at(
                    new LedgerAccountingProvider.Point(
                        frontiers.get(4).point().orElseThrow().slot(), new byte[32]),
                    frontiers.get(4).blockNo().orElseThrow()))
            .isEmpty(),
        "wrong-hash point reads empty");
    assertArrayEquals(before, main.provider.checkpoint(), "refused captures mutate nothing");

    // B2: rolling back to the floor empties the journal, and then even the tip reads empty:
    // a present-but-unusable tip view would fail its first lazy read instead.
    Span floor = Span.fold(8);
    List<LedgerAccountingProvider.Block> floorBlocks = span(6, 0x7A);
    for (LedgerAccountingProvider.Block block : floorBlocks) {
      floor.apply(block);
    }
    floor.provider.rollbackTo(LedgerAccountingProvider.Frontier.origin());
    assertEquals(
        LedgerAccountingProvider.Frontier.origin(),
        floor.provider.state().frontier(),
        "rollback to the floor lands on origin");
    byte[] floorBefore = floor.provider.checkpoint();
    assertTrue(
        floor.provider.viewAt(floor.provider.state().frontier()).isEmpty(),
        "the tip reads empty once the journal is empty");
    assertArrayEquals(floorBefore, floor.provider.checkpoint(), "the empty view mutates nothing");

    // A fork switch (roll back below the point, apply a different block at the same height)
    // retires the old point through content equality on Point.
    Span fork = Span.fold(8);
    for (LedgerAccountingProvider.Block block : floorBlocks) {
      fork.apply(block);
    }
    LedgerAccountingProvider.Frontier forkPoint = fork.frontiers.get(4);
    fork.provider.rollbackTo(fork.frontiers.get(3));
    List<LedgerAccountingProvider.Block> altBlocks = span(6, 0x7A);
    Optional<LedgerAccountingProvider.Point> altParent =
        fork.frontiers.get(3).point();
    for (int index = 4; index < 6; index++) {
      LedgerAccountingProvider.Block old = altBlocks.get(index);
      LedgerAccountingProvider.Block alt =
          new LedgerAccountingProvider.Block(
              old.chain(),
              old.blockNo(),
              altParent,
              new LedgerAccountingProvider.Point(old.point().slot(), bytes(32, 0xB0 + index)),
              old.epoch(),
              old.protocolMajor(),
              old.protocolMinor(),
              old.issuerPoolId(),
              old.transactions());
      fork.apply(alt);
      altParent = Optional.of(alt.point());
    }
    assertTrue(
        fork.provider.viewAt(forkPoint).isEmpty(), "the replaced fork point reads empty");
    assertTrue(
        fork.provider.viewAt(fork.provider.state().frontier()).isPresent(),
        "the new fork tip reads");
  }

  // ---------------------------------------------------------------------------
  // +: a view held while further blocks apply still answers for its own point
  // ---------------------------------------------------------------------------

  @Test
  void viewHeldAcrossAppliesAnswersForItsPointThenFailsClosed() throws Exception {
    int depth = 8;
    List<LedgerAccountingProvider.Block> blocks = span(14, 0x7A);
    Span main = Span.fold(depth);
    for (int index = 0; index < 6; index++) {
      main.apply(blocks.get(index));
    }
    LedgerAccountingProvider.Frontier point = main.frontiers.get(3);
    LedgerAccountingProvider.PointView view =
        main.provider.viewAt(point).orElseThrow(AssertionError::new);
    byte[] govBefore = GovStateCheckpointCodec.encode(view.govState(), view.voteDelegation());

    // Two more blocks, still inside the window: the held view answers for its own point.
    main.apply(blocks.get(6));
    main.apply(blocks.get(7));
    assertViewEqualsFreshFold(main, point, blocks, "held view across applies");

    // Applying past k evicts the point: the lazy reads fail closed, the eager values stand,
    // and the failed reads mutate nothing.
    for (int index = 8; index < blocks.size(); index++) {
      main.apply(blocks.get(index));
    }
    assertTrue(main.provider.viewAt(point).isEmpty(), "the point is evicted");
    byte[] checkpointBefore = main.provider.checkpoint();
    assertThrows(
        LedgerAccountingProvider.StateUnavailable.class,
        () -> view.accounts(CREDENTIALS),
        "evicted accounts fail closed");
    assertThrows(
        LedgerAccountingProvider.StateUnavailable.class,
        () -> view.certState(CREDENTIALS, POOL_IDS),
        "evicted certs fail closed");
    assertThrows(
        LedgerAccountingProvider.StateUnavailable.class,
        () -> view.utxoCoinAt(regInputs(blocks).get(0)),
        "evicted utxo fails closed");
    assertArrayEquals(
        govBefore,
        GovStateCheckpointCodec.encode(view.govState(), view.voteDelegation()),
        "eager gov values survive eviction");
    assertArrayEquals(checkpointBefore, main.provider.checkpoint(), "failed reads mutate nothing");
  }

  // ---------------------------------------------------------------------------
  // Fixtures
  // ---------------------------------------------------------------------------

  /** One fold in the default posture (typed priors off, P). */
  private static final class Span {
    final LedgerAccountingProvider provider;
    final List<LedgerAccountingProvider.Frontier> frontiers = new ArrayList<>();

    private Span(LedgerAccountingProvider provider) {
      this.provider = provider;
    }

    static Span fold(int depth) throws Exception {
      return fold(depth, false);
    }

    static Span fold(int depth, boolean keepTypedPriors) throws Exception {
      LedgerAccountingProvider provider =
          LedgerAccountingProvider.fromLedgerCheckpoint(
              new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
              "CONWAY",
              new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, depth),
              LedgerAccountingProviderTest.rewardLedgerCheckpoint(),
              LedgerAccountingProviderTest.bootstrapProtocol(),
              true,
              LedgerAccountingProvider.Frontier.origin(),
              List.of(),
              0L);
      if (!keepTypedPriors) {
        setTypedPriors(provider, false);
      }
      return new Span(provider);
    }

    void apply(LedgerAccountingProvider.Block block) {
      provider.apply(block);
      frontiers.add(provider.state().frontier());
    }
  }

  private static int blockIndexOf(
      List<LedgerAccountingProvider.Block> blocks, LedgerAccountingProvider.Frontier point) {
    for (int index = 0; index < blocks.size(); index++) {
      if (blocks.get(index).point().equals(point.point().orElseThrow())) {
        return index;
      }
    }
    throw new AssertionError("point is not a block of the span: " + point);
  }

  private static void assertDistinct(String what, Set<String> values) {
    assertTrue(values.size() > 1, what + " takes one value at every retained point: " + values);
  }

  private static Set<String> govHashes(
      Span span, List<LedgerAccountingProvider.Frontier> frontiers, int from) {
    Set<String> hashes = new LinkedHashSet<>();
    for (int index = from; index < frontiers.size(); index++) {
      LedgerAccountingProvider.PointView view =
          span.provider.viewAt(frontiers.get(index)).orElseThrow(AssertionError::new);
      hashes.add(
          HexFormat.of()
              .formatHex(
                  sha256(
                      GovStateCheckpointCodec.encode(
                          view.govState(), VoteDelegationState.EMPTY))));
    }
    return hashes;
  }

  private static Set<String> voteDelegationHashes(
      Span span, List<LedgerAccountingProvider.Frontier> frontiers, int from) {
    Set<String> hashes = new LinkedHashSet<>();
    for (int index = from; index < frontiers.size(); index++) {
      LedgerAccountingProvider.PointView view =
          span.provider.viewAt(frontiers.get(index)).orElseThrow(AssertionError::new);
      hashes.add(
          HexFormat.of()
              .formatHex(
                  sha256(
                      GovStateCheckpointCodec.encode(
                          GovState.EMPTY, view.voteDelegation()))));
    }
    return hashes;
  }

  private static Set<String> treasuryValues(
      Span span, List<LedgerAccountingProvider.Frontier> frontiers, int from) {
    Set<String> values = new LinkedHashSet<>();
    for (int index = from; index < frontiers.size(); index++) {
      LedgerAccountingProvider.PointView view =
          span.provider.viewAt(frontiers.get(index)).orElseThrow(AssertionError::new);
      values.add(view.treasury().toString());
    }
    return values;
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static void setTypedPriors(LedgerAccountingProvider provider, boolean on)
      throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("ledger");
    field.setAccessible(true);
    ((LedgerState) field.get(provider)).recordTypedPriors(on);
  }

  private static boolean recordsTypedPriors(LedgerAccountingProvider provider) throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("ledger");
    field.setAccessible(true);
    return ((LedgerState) field.get(provider)).recordsTypedPriors();
  }

  /** Blocks over two epochs (epoch flips after the eighth): each registers one fresh credential. */
  private static List<LedgerAccountingProvider.Block> span(int count, int poolByte) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    byte[] prevTxId = null;
    for (int index = 0; index < count; index++) {
      long epoch = index < 8 ? 42L : 43L;
      List<byte[]> txs = new ArrayList<>();
      byte[] regTx =
          LedgerAccountingProviderTest.stakeRegistrationDelegationTx(
              0x40 + index, poolByte, 9_000_000L, 170_000L);
      txs.add(regTx);
      if (prevTxId != null) {
        txs.add(spendPriorOutput(prevTxId, 0L, 0x40 + index, 8_800_000L, 200_000L));
      }
      // B1: move the eager components inside the retained window — a DRep registration (block
      // 5) and a vote delegation (block 6) for voteDelegation, a tabled parameter-change
      // proposal (block 8) for govState. Protocol parameters only move on enactment or the
      // pre-Conway transition, neither of which this seed can reach, so pparams are covered by
      // viewAtSurvivesEnactmentAndReadsPreEnactParams instead, as is the committee (which this
      // span never seats).
      if (index == 5) {
        txs.add(regDRepBody(0xD0));
      }
      if (index == 6) {
        txs.add(voteDelegBody(0x40, 0xD0));
      }
      if (index == 8) {
        txs.add(proposalTx());
      }
      prevTxId = ConwayTx.txId(ConwayTx.decodeTransaction(regTx).rawBody());
      List<LedgerAccountingProvider.BlockTransaction> decoded = new ArrayList<>();
      for (byte[] body : txs) {
        ConwayTx.DecodedTransaction parsed = ConwayTx.decodeTransaction(body);
        decoded.add(
            new LedgerAccountingProvider.BodyTransaction(
                parsed.rawBody(),
                parsed.valid(),
                LedgerStateEventProjection.BodyFormat.CONWAY));
      }
      LedgerAccountingProvider.Block block =
          new LedgerAccountingProvider.Block(
              new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
              index,
              Optional.ofNullable(parent),
              new LedgerAccountingProvider.Point(FIRST_SLOT + index, bytes(32, 0xA0 + index)),
              epoch,
              9,
              0,
              bytes(28, poolByte),
              List.copyOf(decoded));
      blocks.add(block);
      parent = block.point();
    }
    return blocks;
  }

  /** The registration output of every block: created once, then spent by the next block. */
  private static List<Transaction.Input> regInputs(List<LedgerAccountingProvider.Block> blocks) {
    List<Transaction.Input> inputs = new ArrayList<>();
    for (LedgerAccountingProvider.Block block : blocks) {
      LedgerAccountingProvider.BlockTransaction first = block.transactions().get(0);
      LedgerAccountingProvider.BodyTransaction body = (LedgerAccountingProvider.BodyTransaction) first;
      inputs.add(new Transaction.Input(ConwayTx.txId(body.bodyCbor()), 0));
    }
    return inputs;
  }

  /** A transaction body carrying only {@code certificates}, funded from nothing. */
  private static byte[] certBody(List<byte[]> certificates) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(baseAddress((byte) 0x60))
        .writeUInt(1)
        .writeUInt(9_000_000L);
    body.writeUInt(2).writeUInt(170_000L);
    body.writeUInt(4).writeArrayHeader(certificates.size());
    certificates.forEach(body::writeEncoded);
    return body.toByteArray();
  }

  private static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** {@code (16, drep, coin, nil)} — a DRep registration without anchor. */
  private static byte[] regDRepBody(int drep) {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(bytes(28, drep))
            .writeUInt(500_000L)
            .writeNull()
            .toByteArray();
    return standaloneTx(certBody(List.of(cert)));
  }

  /** {@code (9, staker, drep)} — a vote delegation to a key DRep. */
  private static byte[] voteDelegBody(int staker, int drep) {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(9)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(bytes(28, staker))
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(bytes(28, drep))
            .toByteArray();
    return standaloneTx(certBody(List.of(cert)));
  }

  /**
   * A parameter-change proposal tabling the a2 canonical update map. The deposit and the change
   * output are unfunded (conservation is unchecked at this layer); tabling alone moves govState
   * without any vote or enactment.
   */
  private static byte[] proposalTx() {
    byte[] update =
        HexFormat.of()
            .parseHex("a50819012c09d81e8201020ad81e820118c80bd81e820104181d1828");
    byte[] govAction =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeNull()
            .writeEncoded(update)
            .writeNull()
            .toByteArray();
    byte[] anchor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("https://example.invalid/s7")
            .writeBytes(bytes(32, 0x24))
            .toByteArray();
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    Arrays.fill(rewardAccount, 1, 29, (byte) 0x71);
    byte[] proposals =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(100_000_000L)
            .writeBytes(rewardAccount)
            .writeEncoded(govAction)
            .writeEncoded(anchor)
            .toByteArray();
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(baseAddress((byte) 0x60))
        .writeUInt(1)
        .writeUInt(9_000_000L);
    body.writeUInt(2).writeUInt(170_000L);
    body.writeUInt(20).writeEncoded(proposals);
    return standaloneTx(body.toByteArray());
  }

  private static byte[] baseAddress(byte credential) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, credential);
    return address;
  }

  /** A minimal phase-2-valid Conway spend of one prior output to a base address. */
  private static byte[] spendPriorOutput(
      byte[] inputTxId, long inputIndex, int outCredential, long outCoin, long fee) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) outCredential);
    CborWriter body = new CborWriter().writeMapHeader(3);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIndex);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(outCoin);
    body.writeUInt(2).writeUInt(fee);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static final List<Credential> CREDENTIALS = new ArrayList<>();
  private static final List<String> POOL_IDS = new ArrayList<>();
  private static final Transaction.Input MISSING_INPUT = new Transaction.Input(bytes(32, 0xEE), 0);

  static {
    CREDENTIALS.add(Credential.keyHash(bytes(28, 0x71)));
    CREDENTIALS.add(Credential.keyHash(bytes(28, 0x72)));
    for (int index = 0; index < 14; index++) {
      CREDENTIALS.add(Credential.keyHash(bytes(28, 0x40 + index)));
    }
    CREDENTIALS.add(Credential.keyHash(bytes(28, 0xD0)));
    POOL_IDS.add(bytesHex(bytes(28, 0x7A)));
    POOL_IDS.add(bytesHex(bytes(28, 0x10)));
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static String bytesHex(byte[] value) {
    return HexFormat.of().formatHex(value);
  }
}

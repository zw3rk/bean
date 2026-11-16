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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction.HardForkInitiation;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LedgerValidator.HardForkBase;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Q10: a {@code HardForkInitiation} must propose the successor of the protocol version it builds
 * on. The GOV rule ({@code conwayGovTransition}) refuses any other with {@code ProposalCantFollow};
 * the validator never read the proposed version, so the transaction was applied, the action tabled,
 * and a ratified copy would have written that version into the served parameters.
 *
 * <p>The rule, at cardano-ledger {@code a8202cd7f3} (what bean follows) and at {@code
 * cardano-ledger-conway-1.22.1.0} (what the relays run):
 *
 * <ul>
 *   <li>{@code Conway/Rules/Gov.hs:488-499} (relays {@code :499-510}): {@code badHardFork}, which
 *       fails with {@code ProposalCantFollow} when {@code preceedingHardFork} names a version and
 *       {@code pvCanFollow} does not hold for it;
 *   <li>{@code Conway/Rules/Gov.hs:673-695} (relays {@code :685-707}): {@code preceedingHardFork}.
 *       The version to follow is the enacted one when the previous action is the enacted hard-fork
 *       root, or when the proposed major is more than one above the enacted major; else the version
 *       of the tabled {@code HardForkInitiation} the previous action names; else none;
 *   <li>{@code Shelley/PParams.hs:301-309} (relays {@code :298-306}): {@code pvCanFollow}, the next
 *       major with minor 0, or the same major with the next minor.
 * </ul>
 *
 * <p>The two revisions differ in one place. The pin looks the previous action up in the fold's
 * accumulator ({@code Gov.hs:491}, the state plus the transaction's own earlier proposals); the
 * relays look it up in the state before the transaction ({@code Gov.hs:502}). Owner ruling of
 * 2026-10-13: bean accepts what either accepts, so it reads the state before the transaction.
 */
final class Regression_q10_hard_fork_initiation_must_propose_a_successor {

  private static final ProtocolVersion V10_0 = new ProtocolVersion(10, 0);
  private static final ProtocolVersion V10_1 = new ProtocolVersion(10, 1);
  private static final ProtocolVersion V11_0 = new ProtocolVersion(11, 0);

  /** The last hard-fork action governance enacted, in the cases that have one. */
  private static final GovActionId ROOT = new GovActionId(id(0xA0), 0);

  // ── (−) the enacted version is the one to follow ────────────────────────────────────────────

  /**
   * (−) The previous action is the enacted root, and none was enacted yet (both absent): {@code
   * mPrev == pgaids ^. grHardForkL} holds, so the enacted version is the one to follow ({@code
   * Gov.hs:682,690} at the pin). A repeat of it is not a successor.
   */
  @Test
  void aRepeatOfTheEnactedVersionIsRefused() {
    LedgerValidator validator = validatorAt(V10_0, Optional.empty(), GovState.EMPTY);

    ValidationException refused = refuses(validator, hardFork(1, Optional.empty(), 10, 0));

    assertTrue(refused.getMessage().contains("ProposalCantFollow"), refused.getMessage());
    ConwayApplyTxErr.ProposalCantFollow structured =
        (ConwayApplyTxErr.ProposalCantFollow) refused.structuredError().orElseThrow();
    assertNull(structured.prevAction(), "the previous action as proposed: none");
    assertEquals(10, structured.proposedMajor());
    assertEquals(java.math.BigInteger.ZERO, structured.proposedMinor());
    assertEquals(10, structured.currentMajor(), "expected: the version it had to follow");
    assertEquals(java.math.BigInteger.ZERO, structured.currentMinor());
  }

  /**
   * (−) From the enacted root: a version behind the enacted one, a skipped minor, a skipped major.
   */
  @Test
  void aBackwardOrSkippedVersionFromTheEnactedRootIsRefused() {
    for (long[] version : new long[][] {{9, 0}, {9, 1}, {10, 2}, {11, 1}, {12, 0}}) {
      LedgerValidator validator = validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY);
      ValidationException refused =
          refuses(validator, hardFork(2, Optional.of(ROOT), version[0], version[1]));
      assertTrue(
          refused.getMessage().contains("ProposalCantFollow"),
          version[0] + "." + version[1] + ": " + refused.getMessage());
    }
  }

  /**
   * (−) A major more than one above the enacted one is compared with the enacted version whatever
   * the previous action is ({@code Just (pvMajor newProtVer) > succVersion (pvMajor current)},
   * {@code Gov.hs:689}): chained on a tabled next-major proposal, on an action nobody knows, and on
   * a proposal the same transaction tables. Both revisions refuse all three.
   */
  @Test
  void aMajorMoreThanOneAboveTheEnactedOneIsRefusedWhateverItIsChainedOn() {
    GovActionId tabledId = new GovActionId(id(0xB0), 0);
    GovState tabled = table(GovState.EMPTY, tabledId, Optional.of(ROOT), 11, 0);

    ValidationException onTabled =
        refuses(
            validatorAt(V10_0, Optional.of(ROOT), tabled),
            hardFork(3, Optional.of(tabledId), 12, 0));
    assertTrue(onTabled.getMessage().contains("cannot follow 10.0"), onTabled.getMessage());

    GovActionId unknown = new GovActionId(id(0xB1), 0);
    refuses(
        validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY),
        hardFork(4, Optional.of(unknown), 12, 0));

    Transaction chained =
        proposals(
            5,
            hardForkProposal(Optional.of(ROOT), 11, 0),
            hardForkProposal(Optional.of(new GovActionId(id(5), 0)), 12, 0));
    refuses(validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY), chained);
  }

  // ── (−) a tabled hard-fork initiation is the one to follow ──────────────────────────────────

  /**
   * (−) The previous action is a tabled {@code HardForkInitiation}, not the root: its version is
   * the one to follow ({@code Gov.hs:691-694}). A repeat of the parent's version, and a version
   * that follows the enacted one instead of the parent's, are refused.
   */
  @Test
  void aVersionThatDoesNotFollowItsTabledParentIsRefused() {
    GovActionId parent = new GovActionId(id(0xB2), 0);
    GovState tabled = table(GovState.EMPTY, parent, Optional.of(ROOT), 10, 1);

    ValidationException repeat =
        refuses(
            validatorAt(V10_0, Optional.of(ROOT), tabled), hardFork(6, Optional.of(parent), 10, 1));
    assertTrue(repeat.getMessage().contains("cannot follow 10.1"), repeat.getMessage());
    ConwayApplyTxErr.ProposalCantFollow structured =
        (ConwayApplyTxErr.ProposalCantFollow) repeat.structuredError().orElseThrow();
    assertEquals(new Transaction.Input(parent.txId(), parent.index()), structured.prevAction());
    assertEquals(10, structured.currentMajor());
    assertEquals(
        java.math.BigInteger.ONE,
        structured.currentMinor(),
        "expected: the parent's version, not the enacted");

    refuses(validatorAt(V10_0, Optional.of(ROOT), tabled), hardFork(7, Optional.of(parent), 10, 3));
  }

  /**
   * (−) The state a later transaction is judged against holds what the earlier ones tabled: a
   * proposal chained on one an earlier transaction of the same block or pass tabled is compared
   * with that parent (upstream's {@code st} for the second transaction).
   */
  @Test
  void aProposalChainedOnOneAnEarlierTransactionTabledIsComparedWithIt() {
    LedgerValidator validator =
        validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY, input(8), input(9));
    Transaction first = hardFork(8, Optional.of(ROOT), 10, 1);
    assertDoesNotThrow(() -> validator.applyTransaction(first, noWits()));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    hardFork(9, Optional.of(new GovActionId(first.txId(), 0)), 10, 1), noWits()));
    assertTrue(refused.getMessage().contains("cannot follow 10.1"), refused.getMessage());
  }

  // ── (+) the valid neighbours ────────────────────────────────────────────────────────────────

  /** (+) From the enacted root: the next major with minor 0, and the next minor. */
  @Test
  void theNextMajorAndTheNextMinorOfTheEnactedVersionAreAccepted() {
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.empty(), GovState.EMPTY)
                .applyTransaction(hardFork(10, Optional.empty(), 11, 0), noWits()));
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY)
                .applyTransaction(hardFork(11, Optional.of(ROOT), 10, 1), noWits()));
  }

  /** (+) Chained on a tabled parent: the parent's next minor, and the parent's next major. */
  @Test
  void theSuccessorOfATabledParentIsAccepted() {
    GovActionId minorBump = new GovActionId(id(0xB3), 0);
    GovState tabled = table(GovState.EMPTY, minorBump, Optional.of(ROOT), 10, 1);
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), tabled)
                .applyTransaction(hardFork(12, Optional.of(minorBump), 10, 2), noWits()));
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), tabled)
                .applyTransaction(hardFork(13, Optional.of(minorBump), 11, 0), noWits()));

    GovActionId majorBump = new GovActionId(id(0xB4), 0);
    GovState next = table(GovState.EMPTY, majorBump, Optional.of(ROOT), 11, 0);
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), next)
                .applyTransaction(hardFork(14, Optional.of(majorBump), 11, 1), noWits()));
  }

  /**
   * (+) The one place the two revisions differ: a proposal chained on one the SAME transaction
   * tables. The relays look in the state before the transaction, find nothing, and do not test the
   * version ({@code Gov.hs:502} of {@code cardano-ledger-conway-1.22.1.0}); the pin tests it
   * against the same-transaction parent ({@code Gov.hs:491}). bean accepts what either accepts
   * (owner ruling, 2026-10-13), so a repeat of the same-transaction parent's version is not refused
   * here.
   */
  @Test
  void aProposalChainedOnOneOfItsOwnTransactionIsNotTestedAsTheRelaysDoNot() {
    Transaction sameTransaction =
        proposals(
            15,
            hardForkProposal(Optional.of(ROOT), 11, 0),
            hardForkProposal(Optional.of(new GovActionId(id(15), 0)), 11, 0));

    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY)
                .applyTransaction(sameTransaction, noWits()));
  }

  /**
   * (+) A previous action that is neither the root nor a tabled {@code HardForkInitiation} gives no
   * version to follow ({@code preceedingHardFork} returns {@code Nothing}, {@code Gov.hs:691-695}):
   * this rule says nothing, and {@code InvalidPrevGovActionId} is another test.
   */
  @Test
  void aPreviousActionThatNamesNoHardForkIsNotJudgedByThisRule() {
    GovActionId unknown = new GovActionId(id(0xB5), 0);
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), GovState.EMPTY)
                .applyTransaction(hardFork(16, Optional.of(unknown), 10, 0), noWits()));

    GovActionId info = new GovActionId(id(0xB6), 0);
    GovState tabled =
        GovState.EMPTY.applyTx(
            info.txId(),
            new Governance.TxGovernance(
                List.of(new ProposalProcedure(0, account(), new Governance.GovAction.InfoAction())),
                Map.of()));
    assertDoesNotThrow(
        () ->
            validatorAt(V10_0, Optional.of(ROOT), tabled)
                .applyTransaction(hardFork(17, Optional.of(info), 10, 0), noWits()));
  }

  // ── when the rule is silent ─────────────────────────────────────────────────────────────────

  /**
   * (+) A chain-data validator nobody handed the enacted version and root leaves a proposal with no
   * tabled parent unjudged: the major alone cannot tell a repeated minor from its successor, and a
   * validator on its compiled-in default major would refuse the hard forks of every other major.
   * (G1: an admission validator refuses it instead, see {@link
   * #aMempoolWithoutABaseRefusesWhatItCannotJudge}.)
   */
  @Test
  void aValidatorWithoutABaseRefusesNothing() {
    LedgerValidator validator = validatorWith(GovState.EMPTY, input(18));
    validator.setProtocolMajor(10);

    assertDoesNotThrow(
        () -> validator.applyTransaction(hardFork(18, Optional.empty(), 10, 0), noWits()));
  }

  /**
   * (+) A base whose major is not the one the validator judges under is of another instant (a leg
   * across a hard-fork boundary, a candidate in another epoch, a forge re-judge under the next
   * epoch's rules). Version 12.0 follows 11.0; a base still at 10.0 would call it two majors ahead.
   */
  @Test
  void aBaseOfAnotherMajorThanTheValidatorsIsNotUsed() {
    LedgerValidator validator = validatorWith(GovState.EMPTY, input(19));
    validator.setProtocolMajor(11);
    validator.setHardForkBase(new HardForkBase(V10_0, Optional.of(ROOT)));

    assertDoesNotThrow(
        () -> validator.applyTransaction(hardFork(19, Optional.of(ROOT), 12, 0), noWits()));
  }

  /**
   * A base read before an epoch boundary the judged transactions are past. The boundary may have
   * enacted the tabled 11.0, after which 12.0 chained on it is valid, so the major bound is left
   * out (+). What upstream refuses whatever the boundary enacted is still refused (−): a
   * non-successor of the old root's version, and a non-successor of a tabled parent.
   */
  @Test
  void aBaseBehindAnEpochBoundaryKeepsOnlyTheTestsThatHoldAcrossIt() {
    GovActionId next = new GovActionId(id(0xB7), 0);
    GovState tabled = table(GovState.EMPTY, next, Optional.of(ROOT), 11, 0);
    HardForkBase behind = new HardForkBase(V10_0, Optional.of(ROOT)).beforeBoundary();

    LedgerValidator across = validatorWith(tabled, input(20));
    across.setProtocolMajor(10);
    across.setHardForkBase(behind);
    assertDoesNotThrow(
        () -> across.applyTransaction(hardFork(20, Optional.of(next), 12, 0), noWits()));

    LedgerValidator repeatOfParent = validatorWith(tabled, input(21));
    repeatOfParent.setProtocolMajor(10);
    repeatOfParent.setHardForkBase(behind);
    refuses(repeatOfParent, hardFork(21, Optional.of(next), 11, 0));

    LedgerValidator fromOldRoot = validatorWith(tabled, input(22));
    fromOldRoot.setProtocolMajor(10);
    fromOldRoot.setHardForkBase(behind);
    refuses(fromOldRoot, hardFork(22, Optional.of(ROOT), 10, 0));
  }

  /**
   * The two revisions count the next minor differently and bean accepts either: the pin's minor is
   * a {@code Word32} whose {@code + 1} wraps ({@code BaseTypes.hs:212}, {@code PParams.hs:309}),
   * the relays' is a {@code Natural} ({@code BaseTypes.hs:209}). After minor {@code 2^32 - 1} both
   * 0 (the pin) and {@code 2^32} (the relays) are accepted (+); any other minor is refused (−).
   */
  @Test
  void theNextMinorIsCountedAsEitherRevisionCountsIt() {
    ProtocolVersion last = new ProtocolVersion(10, 0xFFFF_FFFFL);
    assertDoesNotThrow(
        () ->
            validatorAt(last, Optional.empty(), GovState.EMPTY)
                .applyTransaction(hardFork(23, Optional.empty(), 10, 0), noWits()));
    assertDoesNotThrow(
        () ->
            validatorAt(last, Optional.empty(), GovState.EMPTY)
                .applyTransaction(hardFork(24, Optional.empty(), 10, 0x1_0000_0000L), noWits()));
    refuses(
        validatorAt(last, Optional.empty(), GovState.EMPTY), hardFork(25, Optional.empty(), 10, 1));
  }

  // ── the mempool and the forge re-check judge as the validator does ──────────────────────────

  /** (−) Admission refuses the non-successor; (+) the successor is admitted. */
  @Test
  void theMempoolRefusesANonSuccessorAndAdmitsTheSuccessor() {
    Mempool mempool =
        mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, Optional.empty()), 26, 27);

    assertFalse(
        mempool.add(wrap(hardFork(26, Optional.empty(), 10, 0))),
        "a repeat of the enacted version must not be admitted");
    assertTrue(
        mempool.add(wrap(hardFork(27, Optional.empty(), 11, 0))), "the next major is admitted");
  }

  /**
   * (−) G1 (owner flip, 2026-11-14): a mempool nobody handed a base cannot judge the proposal and
   * refuses it; it admitted it before, and the forge packed what every stock node refuses.
   */
  @Test
  void aMempoolWithoutABaseRefusesWhatItCannotJudge() {
    Mempool mempool = mempool(() -> GovState.EMPTY, null, 28);

    assertFalse(mempool.add(wrap(hardFork(28, Optional.empty(), 10, 0))));
  }

  /**
   * (−) The held set is re-judged against the base of the tip it is re-judged at, and the forge's
   * last gate before signing reads the same base: a held proposal that the enacted version and
   * root, once known, show to be a non-successor is dropped by revalidation and is not forgeable.
   * (+) The successor held beside it stays.
   */
  @Test
  void revalidationAndTheForgeReCheckDropAHeldNonSuccessor() {
    // G1: an unknown base no longer admits. The held 10.1 is admitted as the successor of 10.0 and
    // repeats the enacted version once 10.1 is enacted; 11.0 follows both.
    AtomicReference<HardForkBase> base =
        new AtomicReference<>(new HardForkBase(V10_0, Optional.empty()));
    Mempool mempool = mempool(() -> GovState.EMPTY, base::get, 29, 30);
    Mempool.Tx repeat = wrap(hardFork(29, Optional.empty(), 10, 1));
    Mempool.Tx successor = wrap(hardFork(30, Optional.empty(), 11, 0));
    assertTrue(mempool.add(repeat), "admitted as the successor of the then-enacted version");
    assertTrue(mempool.add(successor));
    List<Mempool.Tx> held = mempool.snapshot();

    base.set(new HardForkBase(V10_1, Optional.empty()));

    assertEquals(
        ids(List.of(successor)),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())),
        "the forge re-check must not sign the non-successor");
    mempool.revalidate();
    assertEquals(
        ids(List.of(successor)), ids(mempool.snapshot()), "revalidation drops the non-successor");
  }

  /**
   * The forge re-judges under the rules of the forging slot's epoch. When that epoch's major is not
   * the base's, the base is of the epoch before and is not used. G1 (owner flip, 2026-11-14): the
   * forge re-check is an admission validator, so the proposal it cannot judge is not packed (−); it
   * stays held (+), and the revalidation after the crossing block judges it against the new base.
   */
  @Test
  void theForgeReCheckUnderAnotherMajorDoesNotUseTheParentStatesBase() {
    Mempool mempool =
        mempool(() -> GovState.EMPTY, () -> new HardForkBase(V11_0, Optional.of(ROOT)), 31);
    mempool.setProtocolMajor(11);
    Mempool.Tx next = wrap(hardFork(31, Optional.of(ROOT), 12, 0));
    assertTrue(mempool.add(next));
    List<Mempool.Tx> held = mempool.snapshot();

    Mempool.ForgeValidationState ticked =
        mempool.forgeValidationState().under(new ProtocolParams(0, 0), 12);

    assertEquals(List.of(), ids(Mempool.retainForgeable(held, held, null, ticked)));
    assertEquals(ids(List.of(next)), ids(mempool.snapshot()), "held, not dropped");
  }

  // ── builders ────────────────────────────────────────────────────────────────────────────────

  /** A validator judging under {@code enacted}'s major, with that version and {@code root}. */
  private static LedgerValidator validatorAt(
      ProtocolVersion enacted, Optional<GovActionId> root, GovState state) {
    Transaction.Input[] inputs = new Transaction.Input[32];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = input(i);
    }
    return validatorAt(enacted, root, state, inputs);
  }

  private static LedgerValidator validatorAt(
      ProtocolVersion enacted,
      Optional<GovActionId> root,
      GovState state,
      Transaction.Input... inputs) {
    LedgerValidator validator = validatorWith(state, inputs);
    validator.setProtocolMajor(Math.toIntExact(enacted.major()));
    validator.setHardForkBase(new HardForkBase(enacted, root));
    return validator;
  }

  private static LedgerValidator validatorWith(GovState state, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : inputs) {
      tip.put(input, UtxoEntry.ofCoin(1_000));
    }
    LedgerValidator validator = new LedgerValidator(tip, new ProtocolParams(0, 0));
    validator.setGovState(state);
    return validator;
  }

  /** A mempool at protocol major 10 over inputs {@code tags}, with the two sources wired. */
  private static Mempool mempool(
      java.util.function.Supplier<GovState> governance,
      java.util.function.Supplier<HardForkBase> base,
      int... tags) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag : tags) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setGovStateSource(governance);
    mempool.requireGovState();
    if (base != null) {
      mempool.setHardForkBaseSource(base);
    }
    return mempool;
  }

  private static ValidationException refuses(LedgerValidator validator, Transaction tx) {
    return assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, noWits()));
  }

  /** {@code state} with a {@code HardForkInitiation} tabled under {@code id}. */
  private static GovState table(
      GovState state, GovActionId id, Optional<GovActionId> previous, long major, long minor) {
    if (id.index() != 0) {
      throw new IllegalArgumentException("the fixture tables one proposal per transaction");
    }
    return state.applyTx(
        id.txId(),
        new Governance.TxGovernance(List.of(hardForkProposal(previous, major, minor)), Map.of()));
  }

  private static ProposalProcedure hardForkProposal(
      Optional<GovActionId> previous, long major, long minor) {
    return new ProposalProcedure(
        0, account(), new HardForkInitiation(previous, new ProtocolVersion(major, minor)));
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

  private static byte[] account() {
    return filled(29, 0xE0);
  }

  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.of(tx);
  }

  /** The transaction ids of {@code txs}, in order. */
  private static List<String> ids(List<Mempool.Tx> txs) {
    return txs.stream().map(tx -> HexFormat.of().formatHex(tx.transaction().txId())).toList();
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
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

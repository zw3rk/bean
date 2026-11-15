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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
 * G2 (re-find of P15): the {@code DisallowedVoters} and {@code DisallowedVotesDuringBootstrap}
 * rejects sit inside {@code action.isPresent()}, and {@code GovActionsDoNotExist} fired only on a
 * validator whose governance state was required. A mempool (or forge re-check) without a required
 * governance state, or with none at all, therefore resolved every voted action to "unknown" and
 * deferred: a stake-pool vote on a {@code NewConstitution}, or a vote on an action that does not
 * exist, was admitted and packed, and every stock node rejected the block.
 *
 * <p>Upstream, cardano-ledger {@code a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/
 * Rules/Gov.hs:604-608}: {@code GovActionsDoNotExist} for a vote on an action neither tabled nor
 * proposed by the transaction, then {@code checkBootstrapVotes} and {@code checkVotersAreValid}
 * ({@code :364-391}) with the role matrix of {@code Governance/Internal.hs}. Upstream always holds
 * the proposals.
 *
 * <p>The fix: an admission validator (the mempool, the forge re-check) judges {@code
 * GovActionsDoNotExist} against the governance state it holds, and refuses a vote it cannot resolve
 * for want of any governance state. Chain data keeps the required-state posture: an incomplete
 * record never refuses a followed block.
 */
final class Regression_g2_votes_without_governance_state_are_not_admitted {

  private static final GovActionId ACTION = new GovActionId(id(0xA1), 0);

  // Test-ring keys (HC29): the vote each casts carries a real witness.
  private static final Governance.Voter SPO =
      new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
  private static final Governance.Voter DREP =
      new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0xCC));

  private static final Governance.GovAction NEW_CONSTITUTION =
      new Governance.GovAction.NewConstitution(Optional.empty());

  // ── (−) the mempool ─────────────────────────────────────────────────────────────────────────

  /** (−) No governance source at all: the vote cannot be judged and is not admitted. */
  @Test
  void aMempoolWithoutGovernanceStateRefusesAVote() {
    Mempool mempool = mempool(null, false, 1, 2);

    assertFalse(
        mempool.add(wrap(vote(1, SPO))),
        "a stake-pool vote whose action bean cannot resolve must not be admitted");
    assertFalse(mempool.add(wrap(vote(2, DREP))), "nor any other unjudged vote");
    assertTrue(mempool.snapshot().isEmpty());
  }

  /**
   * (−) A governance source wired but not required: a vote on an action the state does not hold is
   * {@code GovActionsDoNotExist}, and one the state answers null for is unjudged.
   */
  @Test
  void aMempoolWithAnUnrequiredGovernanceStateJudgesTheVote() {
    Mempool absent = mempool(() -> GovState.EMPTY, false, 3);
    assertFalse(absent.add(wrap(vote(3, DREP))), "GovActionsDoNotExist");

    Mempool unanswered = mempool(() -> null, false, 4);
    assertFalse(unanswered.add(wrap(vote(4, DREP))), "no state answered: unjudged, not admitted");
  }

  /** (−) With the action resolved, the disallowed voter is refused at admission. */
  @Test
  void aMempoolRefusesADisallowedVoterOnAResolvedAction() {
    Mempool mempool = mempool(() -> tabled(NEW_CONSTITUTION), false, 5);

    assertFalse(mempool.add(wrap(vote(5, SPO))), "DisallowedVoters");
  }

  // ── (−) the forge re-check ──────────────────────────────────────────────────────────────────

  /**
   * (−) A vote admitted while the action was known; the forge then reads no governance state. The
   * last gate before signing must not sign the unjudged vote.
   */
  @Test
  void theForgeReCheckDropsAVoteItCannotJudge() {
    AtomicReference<GovState> state = new AtomicReference<>(tabled(NEW_CONSTITUTION));
    Mempool mempool = mempool(state::get, false, 6);
    Mempool.Tx allowed = wrap(vote(6, DREP));
    assertTrue(mempool.add(allowed), "a DRep may vote on a NewConstitution");
    List<Mempool.Tx> held = mempool.snapshot();

    state.set(null);

    assertEquals(
        List.of(),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())),
        "the forge re-check must not sign an unjudged vote");
  }

  /** (−) The forge re-check refuses a vote on an action the state no longer holds. */
  @Test
  void theForgeReCheckDropsAVoteOnAnActionThatNoLongerExists() {
    AtomicReference<GovState> state = new AtomicReference<>(tabled(NEW_CONSTITUTION));
    Mempool mempool = mempool(state::get, false, 7);
    assertTrue(mempool.add(wrap(vote(7, DREP))));
    List<Mempool.Tx> held = mempool.snapshot();

    state.set(GovState.EMPTY);

    assertEquals(
        List.of(), ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  // ── (−) block validation ────────────────────────────────────────────────────────────────────

  /** (−) A followed block's disallowed vote on a resolved action is refused. */
  @Test
  void theBlockPathRefusesADisallowedVoter() {
    LedgerValidator validator = chainValidator(8);
    validator.setGovState(tabled(NEW_CONSTITUTION));

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.applyBlockTransaction(block(vote(8, SPO))));
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedVoters.class, refused.structuredError().orElseThrow());
  }

  /** (−) With the governance state required, a vote on a missing action is refused. */
  @Test
  void theBlockPathWithARequiredStateRefusesAVoteOnAMissingAction() {
    LedgerValidator validator = chainValidator(9);
    validator.setGovState(GovState.EMPTY);
    validator.requireGovState();

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.applyBlockTransaction(block(vote(9, DREP))));
    assertInstanceOf(
        ConwayApplyTxErr.GovActionsDoNotExist.class, refused.structuredError().orElseThrow());
  }

  // ── (+) the valid neighbours ────────────────────────────────────────────────────────────────

  /** (+) An allowed vote on a resolved action is admitted and survives the forge re-check. */
  @Test
  void anAllowedVoteIsAdmittedAndForged() {
    Mempool mempool = mempool(() -> tabled(NEW_CONSTITUTION), true, 10);
    Mempool.Tx allowed = wrap(vote(10, DREP));

    assertTrue(mempool.add(allowed));
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(
        ids(List.of(allowed)),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  /** (+) The block path applies an allowed vote on a resolved action. */
  @Test
  void theBlockPathAppliesAnAllowedVote() {
    LedgerValidator validator = chainValidator(11);
    validator.setGovState(tabled(NEW_CONSTITUTION));

    assertDoesNotThrow(() -> validator.applyBlockTransaction(block(vote(11, DREP))));
  }

  /**
   * (+) Chain data without a required governance state is not refused on a gap in bean's own
   * record: the vote is left unjudged there, as before.
   */
  @Test
  void theBlockPathWithoutARequiredStateLeavesAnUnresolvedVoteUnjudged() {
    assertDoesNotThrow(() -> chainValidator(12).applyBlockTransaction(block(vote(12, SPO))));
  }

  // ── builders ────────────────────────────────────────────────────────────────────────────────

  /** {@link #ACTION} tabled as {@code action}. */
  private static GovState tabled(Governance.GovAction action) {
    return GovState.EMPTY.applyTx(
        ACTION.txId(),
        new Governance.TxGovernance(
            List.of(new Governance.ProposalProcedure(0, filled(29, 0xE0), action)), Map.of()));
  }

  /** A mempool at protocol major 10 over inputs {@code tags}; {@code governance} may be null. */
  private static Mempool mempool(
      java.util.function.Supplier<GovState> governance, boolean required, int... tags) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag : tags) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    if (governance != null) {
      mempool.setGovStateSource(governance);
    }
    if (required) {
      mempool.requireGovState();
    }
    return mempool;
  }

  /** A chain-data validator (not armed for the admission rules) at protocol major 10. */
  private static LedgerValidator chainValidator(int tag) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    LedgerValidator validator = new LedgerValidator(tip, null);
    validator.setProtocolMajor(10);
    return validator;
  }

  private static ConwayBlockBody.BlockTransaction block(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
  }

  /**
   * The transaction {@code id(tag)}, spending {@code input(tag)}, voting YES on {@link #ACTION}.
   */
  private static Transaction vote(int tag, Governance.Voter voter) {
    return new Transaction(
        id(tag),
        List.of(input(tag)),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1_000))),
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
        new Governance.TxGovernance(List.of(), Map.of(voter, Map.of(ACTION, Governance.Vote.YES))));
  }

  /** HC29: held as decoded from its bytes, with a vkey witness for every key its body requires. */
  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    return txs.stream().map(tx -> HexFormat.of().formatHex(tx.transaction().txId())).toList();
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

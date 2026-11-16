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

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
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
 * G1 (re-find of Q10): {@code requireHardForkSuccessor} returned before judging anything when no
 * {@link HardForkBase} was supplied, or one whose major was not the validator's. The mempool reads
 * the base only inside a governance pass and only from a wired source; the forge re-check reads the
 * same source. So a {@code HardForkInitiation} every stock node refuses with {@code
 * ProposalCantFollow} was admitted and packed whenever the base was unknown, and the producer's
 * block was rejected by the network (self-orphaning, plantable by any submitter).
 *
 * <p>Upstream, cardano-ledger {@code a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/
 * Rules/Gov.hs:488-499} ({@code badHardFork}) and {@code :673-695} ({@code preceedingHardFork}),
 * {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:301-309} ({@code pvCanFollow}):
 * the version followed is the enacted one ({@code pp ^. ppProtocolVersionL}) when the previous
 * action is the enacted root or the major is beyond the next, else the tabled parent's. Upstream
 * always knows both; bean may not.
 *
 * <p>The fix: a non-successor of a tabled parent is refused on every path (upstream refuses it
 * whatever the enacted version is), and whatever else cannot be judged is refused by an admission
 * validator (the mempool, the forge re-check), never admitted or forged. Chain data is not refused
 * on a gap in bean's own record.
 */
final class Regression_g1_unjudged_hard_fork_initiation_is_not_admitted {

  private static final ProtocolVersion V10_0 = new ProtocolVersion(10, 0);
  private static final ProtocolVersion V10_1 = new ProtocolVersion(10, 1);
  private static final GovActionId ROOT = new GovActionId(id(0xA0), 0);
  private static final Optional<GovActionId> AT_ROOT = Optional.of(ROOT);
  private static final GovActionId PARENT = new GovActionId(id(0xB0), 0);
  private static final GovActionId DANGLING = new GovActionId(id(0xD0), 0);

  // ── (−) the mempool refuses what it cannot judge ────────────────────────────────────────────

  /** (−) No base: neither the repeat of the enacted version nor anything else is admitted. */
  @Test
  void aMempoolWithoutABaseRefusesAHardForkInitiation() {
    Mempool mempool = mempool(() -> GovState.EMPTY, null, 1, 2);

    assertFalse(
        mempool.add(wrap(hardFork(1, Optional.empty(), 10, 0))),
        "a ProposalCantFollow candidate must not be admitted unjudged");
    assertFalse(
        mempool.add(wrap(hardFork(2, Optional.empty(), 11, 0))),
        "no HardForkInitiation is admitted while the enacted version is unknown");
    assertTrue(mempool.snapshot().isEmpty());
  }

  /** (−) A base answering null (the boot window, the boundary standsAt gap) is unknown too. */
  @Test
  void aMempoolWhoseBaseSourceAnswersNullRefuses() {
    Mempool mempool = mempool(() -> GovState.EMPTY, () -> null, 3);

    assertFalse(mempool.add(wrap(hardFork(3, Optional.empty(), 10, 0))));
  }

  /** (−) A base of another major than the mempool judges under is of another instant: refused. */
  @Test
  void aMempoolWithABaseOfAnotherMajorRefuses() {
    Mempool mempool = mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, AT_ROOT), 4);
    mempool.setProtocolMajor(11);

    assertFalse(mempool.add(wrap(hardFork(4, AT_ROOT, 10, 0))));
  }

  // ── (−) the forge re-check refuses what it cannot judge ─────────────────────────────────────

  /**
   * (−) A successor admitted while the base was known, then the base becomes unknown: the forge's
   * last gate before signing must not sign it unjudged, and revalidation refuses it too.
   */
  @Test
  void theForgeReCheckDropsAHeldInitiationOnceTheBaseIsUnknown() {
    AtomicReference<HardForkBase> base =
        new AtomicReference<>(new HardForkBase(V10_0, Optional.empty()));
    Mempool mempool = mempool(() -> GovState.EMPTY, base::get, 5);
    Mempool.Tx successor = wrap(hardFork(5, Optional.empty(), 11, 0));
    assertTrue(mempool.add(successor), "admitted while the enacted version is known");
    List<Mempool.Tx> held = mempool.snapshot();

    base.set(null);

    assertEquals(
        List.of(),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())),
        "the forge re-check must not sign an unjudged HardForkInitiation");
    mempool.revalidate();
    assertTrue(mempool.snapshot().isEmpty(), "revalidation refuses it as admission does");
  }

  /**
   * (−) The forge re-check refuses the upstream-rejected candidate with a known base: admitted as
   * the successor of 10.0, it repeats the enacted version once 10.1 is enacted.
   */
  @Test
  void theForgeReCheckDropsANonSuccessorAgainstTheKnownBase() {
    AtomicReference<HardForkBase> base =
        new AtomicReference<>(new HardForkBase(V10_0, Optional.empty()));
    Mempool mempool = mempool(() -> GovState.EMPTY, base::get, 6);
    assertTrue(mempool.add(wrap(hardFork(6, Optional.empty(), 10, 1))));
    List<Mempool.Tx> held = mempool.snapshot();

    base.set(new HardForkBase(V10_1, Optional.empty()));

    assertEquals(
        List.of(), ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  // ── (−) block validation ────────────────────────────────────────────────────────────────────

  /**
   * (−) Without a base, a followed block's proposal that does not follow its tabled parent is
   * refused: upstream refuses it whatever the enacted version is.
   */
  @Test
  void theBlockPathRefusesANonSuccessorOfATabledParentWithoutABase() {
    GovState tabled = table(PARENT, AT_ROOT, 10, 1);
    for (HardForkBase base : new HardForkBase[] {null, new HardForkBase(V10_0, AT_ROOT)}) {
      LedgerValidator validator = chainValidator(tabled, 11, input(7)); // major 11: base unusable
      validator.setHardForkBase(base);

      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator.applyBlockTransaction(block(hardFork(7, Optional.of(PARENT), 10, 1))));
      assertInstanceOf(
          ConwayApplyTxErr.ProposalCantFollow.class, refused.structuredError().orElseThrow());
      assertTrue(refused.getMessage().contains("cannot follow 10.1"), refused.getMessage());
    }
  }

  /** (−) With a known base the block path refuses the repeat of the enacted version. */
  @Test
  void theBlockPathRefusesARepeatOfTheKnownEnactedVersion() {
    LedgerValidator validator = chainValidator(GovState.EMPTY, 10, input(8));
    validator.setHardForkBase(new HardForkBase(V10_0, Optional.empty()));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(block(hardFork(8, Optional.empty(), 10, 0))));
    assertInstanceOf(
        ConwayApplyTxErr.ProposalCantFollow.class, refused.structuredError().orElseThrow());
  }

  // ── (−) H1: a known base without the enacted roots ──────────────────────────────────────────

  /**
   * (−) H1: with a known base but no enacted roots, a parent that is neither the root nor tabled
   * names no version for this rule, and the parent rule cannot run (no roots): upstream refuses it
   * as InvalidPrevGovActionId (Gov.hs:564-566 at a8202cd7f3). A dangling parent, and no parent once
   * a root is enacted, are refused at admission; the root's successor is admitted (+).
   */
  @Test
  void aKnownBaseWithoutRootsRefusesAParentItCannotPlace() {
    Mempool mempool =
        mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, AT_ROOT), 12, 13, 14, 15);

    assertFalse(mempool.add(wrap(hardFork(12, Optional.of(DANGLING), 10, 1))), "dangling to 10.1");
    assertFalse(mempool.add(wrap(hardFork(13, Optional.of(DANGLING), 11, 0))), "dangling to 11.0");
    assertFalse(
        mempool.add(wrap(hardFork(14, Optional.empty(), 10, 1))), "no parent beside a root");
    assertTrue(mempool.add(wrap(hardFork(15, AT_ROOT, 10, 1))), "the root's successor");
  }

  /** (−) The same proposals with the roots known are refused by the parent rule itself. */
  @Test
  void theRootsRefuseAParentThatIsNeitherTheRootNorTabled() {
    Mempool mempool =
        mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, AT_ROOT), 16, 17, 18);
    mempool.setEnactedGovViewSource(
        () ->
            new LedgerValidator.EnactedGovView(
                new com.zw3rk.bean.ledger.conway.GovStateChecks.PrevRoots(
                    Optional.empty(), AT_ROOT, Optional.empty(), Optional.empty()),
                null));

    assertFalse(mempool.add(wrap(hardFork(16, Optional.of(DANGLING), 10, 1))));
    assertFalse(mempool.add(wrap(hardFork(17, Optional.empty(), 10, 1))));
    assertTrue(mempool.add(wrap(hardFork(18, AT_ROOT, 10, 1))));
  }

  /**
   * (−) H1, forge re-check: a proposal admitted as the root's successor, then the root moves (an
   * enacted hard fork the view does not show): its parent is neither the new root nor tabled, so
   * the forge's last gate refuses to sign it without the roots.
   */
  @Test
  void theForgeReCheckDropsAParentItCannotPlace() {
    AtomicReference<HardForkBase> base = new AtomicReference<>(new HardForkBase(V10_0, AT_ROOT));
    Mempool mempool = mempool(() -> GovState.EMPTY, base::get, 19);
    assertTrue(mempool.add(wrap(hardFork(19, AT_ROOT, 10, 1))));
    List<Mempool.Tx> held = mempool.snapshot();

    base.set(new HardForkBase(V10_0, Optional.of(DANGLING)));

    assertEquals(
        List.of(), ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  /**
   * (+) A parent proposed earlier in the same transaction is placed by the parent rule without the
   * roots: the chain root → own proposal is admitted.
   */
  @Test
  void aParentProposedEarlierInTheSameTransactionIsAdmitted() {
    Mempool mempool = mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, AT_ROOT), 20);
    Transaction chained =
        proposals(
            20,
            hardForkProposal(AT_ROOT, 10, 1),
            hardForkProposal(Optional.of(new GovActionId(id(20), 0)), 10, 2));

    assertTrue(mempool.add(selfReferencing(chained)));
  }

  // ── (+) the valid neighbours ────────────────────────────────────────────────────────────────

  /** (+) With a known base the successor is admitted and survives the forge re-check. */
  @Test
  void theSuccessorIsAdmittedAndForgedWithAKnownBase() {
    Mempool mempool =
        mempool(() -> GovState.EMPTY, () -> new HardForkBase(V10_0, Optional.empty()), 9);
    Mempool.Tx successor = wrap(hardFork(9, Optional.empty(), 11, 0));

    assertTrue(mempool.add(successor));
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(
        ids(List.of(successor)),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  /** (+) The block path accepts the successor of a tabled parent without a base. */
  @Test
  void theBlockPathAcceptsTheSuccessorOfATabledParentWithoutABase() {
    LedgerValidator validator = chainValidator(table(PARENT, AT_ROOT, 10, 1), 10, input(10));

    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(block(hardFork(10, Optional.of(PARENT), 10, 2))));
  }

  /**
   * (+) Chain data is not refused on a gap in bean's own record: with no base and no tabled parent
   * the followed block's proposal is left unjudged, as before.
   */
  @Test
  void theBlockPathLeavesAProposalItCannotJudgeUnjudged() {
    LedgerValidator validator = chainValidator(GovState.EMPTY, 10, input(11));

    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(block(hardFork(11, Optional.empty(), 10, 0))));
  }

  // ── builders ────────────────────────────────────────────────────────────────────────────────

  /** A chain-data validator (not armed for the admission rules) at {@code major}. */
  private static LedgerValidator chainValidator(
      GovState state, int major, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : inputs) {
      tip.put(input, UtxoEntry.ofCoin(1_000));
    }
    LedgerValidator validator = new LedgerValidator(tip, null);
    validator.setGovState(state);
    validator.setProtocolMajor(major);
    return validator;
  }

  private static ConwayBlockBody.BlockTransaction block(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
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

  /** The empty state with a {@code HardForkInitiation} tabled under {@code id}. */
  private static GovState table(
      GovActionId id, Optional<GovActionId> previous, long major, long minor) {
    return GovState.EMPTY.applyTx(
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

  /** The transaction {@code id(tag)}, spending {@code input(tag)}, with {@code proposals}. */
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

  /** HC29: held as decoded from its bytes, with a vkey witness for every key its body requires. */
  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  /**
   * HC29: a held tx with the real bytes of {@code tx}'s body but {@code tx}'s own typed id. Only for
   * a transaction whose later proposal names an earlier proposal of the same transaction: that
   * parent's id is the transaction's own id, a hash fixed point no real body can name, so the
   * parent rule is exercised on the typed id while admission still runs feesOK over the bytes.
   */
  private static Mempool.Tx selfReferencing(Transaction tx) {
    WitnessSet none = new WitnessSet(List.of());
    byte[] rawBody = MempoolTxs.body(tx);
    byte[] rawWitnessSet = MempoolTxs.witnessSet(none);
    byte[] standalone = TxEnvelope.conway(rawBody, rawWitnessSet, true, null);
    return new Mempool.Tx(
        tx, none, rawBody, rawWitnessSet, null, standalone, true, standalone.length);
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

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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ChainDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-B18 fix4 (upstream review MAJOR): the committee view of a ledger point is only a committee
 * state once the RATIFY monitor has entered that point's epoch. The ledger tracker crosses a
 * boundary, and the mempool publishes forge readiness, BEFORE the monitor adopts the enacted
 * committee and prunes the hot keys; until it has, the pair {@code (GovernanceTracker hot keys,
 * LiveCommittee members)} read at the new point is the previous epoch's committee, which a stock
 * node does not judge the block against (cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Rules/Epoch.hs:341-348, 423-427}). The view is then {@code BOUNDARY_PENDING}, not the old
 * pair.
 *
 * <p>Fixture: a real {@link GovernanceTracker} and {@link FullNodeMain.LiveCommittee}, the preview
 * schedule; epoch {@code E} holds {@code P0}, epoch {@code E + 1} starts at the crossing block
 * {@code N}. The boundary's enacted {@code UpdateCommittee} removes {@code OLD} and keeps {@code
 * KEPT}.
 */
final class Regression_ndc4_fix4_committee_view_is_pending_until_the_boundary_is_entered {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long E = 5L;

  private static final Credential OLD_COLD = Credential.keyHash(MempoolTxs.keyHash(0xC0));
  private static final Credential OLD_HOT = Credential.keyHash(MempoolTxs.keyHash(0xC1));
  private static final Credential KEPT_COLD = Credential.keyHash(MempoolTxs.keyHash(0xD0));
  private static final Credential KEPT_HOT = Credential.keyHash(MempoolTxs.keyHash(0xD1));
  private static final GovActionId UPDATE = new GovActionId(filled(32, 0x32), 0);
  private static final byte[] INFO_TX = filled(32, 0x70);
  private static final GovActionId INFO = new GovActionId(INFO_TX, 0);

  /** Block 0 in epoch E (both members authorise), block 1 the crossing block N of epoch E+1. */
  private static final long[] SLOTS = {EPOCHS.firstSlotOf(E) + 10, EPOCHS.firstSlotOf(E + 1)};

  private static final LedgerPoint P0 = new LedgerPoint(SLOTS[0], Ws39SettledFixtures.hashFor(1));
  private static final LedgerPoint N = new LedgerPoint(SLOTS[1], Ws39SettledFixtures.hashFor(2));

  private final GovernanceTracker tracker = new GovernanceTracker();
  private final FullNodeMain.LiveCommittee committee =
      new FullNodeMain.LiveCommittee(
              Map.of(OLD_COLD, 10_000L, KEPT_COLD, 10_000L), Ratio.of(1, 2), true)
          .enteredEpochSeed(E);
  private final CommitteeStateSource source =
      CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf);

  /** Both members authorised in epoch E, then the crossing block N folded by the ledger. */
  private void crossTheBoundaryInTheLedger(Path dir) {
    byte[][][] bodies = {
      {Ws39SettledFixtures.certsTx(authorize(OLD_COLD, OLD_HOT), authorize(KEPT_COLD, KEPT_HOT))},
      {}
    };
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, bodies)) {
      Ws39SettledFixtures.follow(db, tracker, p -> {});
    }
  }

  /** The RATIFY monitor's boundary work for N, in its order: adopt, prune, then publish. */
  private void ratifyEntersTheEpoch() {
    committee.adoptingAt(N.slot());
    committee.adopt(removesOld(), enactsTheUpdate());
    tracker.pruneCommitteeHotKeys(N, committee.members().keySet());
    committee.enteredEpoch(E + 1);
  }

  // ---- the view ---------------------------------------------------------------------------------

  /** (-) The ledger is at N (epoch E+1), the monitor has not entered it: pending. */
  @Test
  void aPointInAnEpochTheMonitorHasNotEnteredIsPending(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);

    ConstitutionalCommitteeState view = source.atPoint().apply(N).orElseThrow();

    assertEquals(ConstitutionalCommitteeState.BOUNDARY_PENDING, view);
    assertFalse(view.known());
    assertTrue(view.withheldFromForge());
  }

  /** (-) ...and the decorated snapshot carries it, counted as a pending view, not a fallback. */
  @Test
  void theDecoratedSnapshotCarriesThePendingViewAndCountsIt(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;

    CertState state = source.decorateAtParent(inner, () -> N).snapshot(List.of(), List.of());

    assertEquals(ConstitutionalCommitteeState.BOUNDARY_PENDING, state.committee());
    assertEquals(0, source.fallbackCount(), "a posture, not a miss");
    assertEquals(1, source.pendingCount());
  }

  /** (+) A point in the epoch the monitor has entered is the KNOWN pair, as before. */
  @Test
  void aPointInAnEnteredEpochIsTheKnownOldPair(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);

    ConstitutionalCommitteeState view = source.atPoint().apply(P0).orElseThrow();

    assertTrue(view.known());
    assertEquals(Set.of(OLD_COLD, KEPT_COLD), view.members().keySet());
    assertEquals(Set.of(OLD_HOT, KEPT_HOT), view.authorizedHot());
  }

  /** (+) Once the monitor has adopted and pruned, N is KNOWN with the NEW members and keys. */
  @Test
  void afterTheAdoptionThePointIsKnownWithTheNewCommittee(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    ratifyEntersTheEpoch();

    ConstitutionalCommitteeState atN = source.atPoint().apply(N).orElseThrow();
    assertTrue(atN.known());
    assertEquals(Set.of(KEPT_COLD), atN.members().keySet());
    assertEquals(Set.of(KEPT_HOT), atN.authorizedHot(), "OLD's hot key is pruned");

    ConstitutionalCommitteeState atP0 = source.atPoint().apply(P0).orElseThrow();
    assertEquals(Set.of(OLD_COLD, KEPT_COLD), atP0.members().keySet(), "history: the old pair");
    assertEquals(Set.of(OLD_HOT, KEPT_HOT), atP0.authorizedHot());
  }

  /** (-) A rollback across the boundary lowers the entered epoch: the point is pending again. */
  @Test
  void aRollbackThatLowersTheEnteredEpochMakesThePointPendingAgain(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    ratifyEntersTheEpoch();
    committee.enteredEpoch(E);

    assertEquals(
        ConstitutionalCommitteeState.BOUNDARY_PENDING, source.atPoint().apply(N).orElseThrow());
  }

  /** (+) Without a schedule (the two-argument form) nothing is ever pending. */
  @Test
  void withoutAScheduleNothingIsPending(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource noSchedule = CommitteeStateSource.of(tracker, committee);

    assertTrue(noSchedule.atPoint().apply(N).orElseThrow().known());
  }

  /** (+) NDC-B11 stays first: an unknown-markers tracker is UNKNOWN, not pending. */
  @Test
  void unknownMarkersAreStillUnknownNotPending(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    tracker.markCommitteeMarkersUnknown();

    assertEquals(ConstitutionalCommitteeState.UNKNOWN, source.atPoint().apply(N).orElseThrow());
  }

  // ---- end to end through the mempool and the forge ---------------------------------------------

  /**
   * The forge reads the decorated source: pending, it signs no committee transaction; after the
   * adoption the same source refuses the removed member's vote and the tag-14 of a credential no
   * longer elected, and still packs the kept member's vote.
   */
  @Test
  void theForgeSignsNoCommitteeTransactionInTheWindowAndTheRightOnesAfterIt(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;
    AtomicReference<LedgerPoint> applied = new AtomicReference<>(N);
    CertStateSource decorated = source.decorateAtParent(inner, applied::get);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 1; i <= 3; i++) {
      utxo.put(input(i), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(this::infoActionTabled);
    mempool.requireGovState();
    mempool.setCertStateSource(decorated);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(EPOCHS::epochOf);
    Transaction oldVote = tx(0x51, input(1), Certificates.NONE, vote(OLD_HOT));
    Transaction keptVote = tx(0x52, input(2), Certificates.NONE, vote(KEPT_HOT));
    Transaction oldRotation =
        tx(
            0x53,
            input(3),
            new Certificates(
                0, 0, false, 0, 0, List.of(new Cert.AuthHotCommittee(OLD_COLD, KEPT_HOT))),
            Governance.TxGovernance.EMPTY);
    for (Transaction tx : List.of(oldVote, keptVote, oldRotation)) {
      assertTrue(
          mempool.add(MempoolTxs.signedOf(tx)),
          "fixture: a pending view judges nothing, so all three are admitted");
    }
    long slotInNewEpoch = N.slot() + 5;

    // the window: the monitor has not entered E+1
    assertEquals(0, packed(mempool, slotInNewEpoch), "pending: no committee transaction");
    assertEquals(3, mempool.size(), "withheld at the forge, still held");

    // after RATIFY's boundary work
    ratifyEntersTheEpoch();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    List<Mempool.Tx> kept;
    try {
      System.setErr(new PrintStream(errBuf, true));
      List<Mempool.Tx> held = mempool.forgeSnapshot();
      kept =
          Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(slotInNewEpoch));
    } finally {
      System.setErr(savedErr);
    }
    assertEquals(
        List.of(java.util.HexFormat.of().formatHex(MempoolTxs.txId(keptVote))),
        kept.stream().map(t -> java.util.HexFormat.of().formatHex(t.transaction().txId())).toList(),
        "only the kept member's vote is signed:\n" + errBuf);
    assertEquals(2, occurrences(errBuf.toString(), "dropping packed tx"), errBuf.toString());
  }

  private int packed(Mempool mempool, long slot) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(slot)).size();
  }

  private static int occurrences(String text, String needle) {
    int n = 0;
    for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
      n++;
    }
    return n;
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, 0x40 + tag), 0);
  }

  private static Governance.TxGovernance vote(Credential hot) {
    return new Governance.TxGovernance(
        List.of(),
        Map.of(
            new Governance.Voter(Governance.Role.CC_HOT_KEY, hot.hash()),
            Map.of(INFO, Governance.Vote.YES)));
  }

  private GovState infoActionTabled() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    return GovState.EMPTY.applyTx(
        INFO_TX,
        new Governance.TxGovernance(
            List.of(new ProposalProcedure(0, rewardAccount, new GovAction.InfoAction())),
            Map.of()));
  }

  private static Transaction tx(
      int seed, Transaction.Input in, Certificates certs, Governance.TxGovernance governance) {
    return new Transaction(
        filled(32, seed),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        certs,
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
        governance);
  }

  /** An UpdateCommittee that removes OLD_COLD and keeps KEPT_COLD. */
  private static GovState removesOld() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        UPDATE,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.UpdateCommittee(
                Optional.empty(),
                List.of(OLD_COLD),
                List.of(),
                new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO)),
            Optional.empty()));
    return GovState.seeded(tabled, Map.of());
  }

  private static RatifyLoop.Outcome enactsTheUpdate() {
    return new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(UPDATE), List.of());
  }

  private static CborWriter credential(CborWriter w, Credential c) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(c.hash());
  }

  private static CborWriter authorize(Credential cold, Credential hot) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    return credential(w, hot);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

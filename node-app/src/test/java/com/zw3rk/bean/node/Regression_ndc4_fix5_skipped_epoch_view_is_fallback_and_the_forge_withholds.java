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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC fix5 (L2/R4): the committee view of a point in an epoch whose RATIFY boundary the monitor
 * SKIPPED is {@code FALLBACK} (not a committee state), until a tallied boundary or a sidecar
 * repairs it; the forge then withholds every boundary-sensitive governance transaction (NDC-B21)
 * and still packs a payment. The mapping is behind {@code -Dcardano.bean.forge.skipFallback}
 * (default on); the count and the WARNING are not.
 *
 * <p>Fixture: a real {@link GovernanceTracker} and {@link FullNodeMain.LiveCommittee}, the preview
 * schedule; block {@code P0} in epoch {@code E}, the crossing block {@code N} in epoch {@code E+1},
 * whose boundary the monitor skipped.
 */
final class Regression_ndc4_fix5_skipped_epoch_view_is_fallback_and_the_forge_withholds {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long E = 5L;

  private static final Credential COLD = Credential.keyHash(MempoolTxs.keyHash(0xC0));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0xC1));
  private static final byte[] DREP_HASH = MempoolTxs.keyHash(0x44);
  private static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));
  private static final byte[] INFO_TX = filled(32, 0x70);
  private static final Governance.GovActionId INFO = new Governance.GovActionId(INFO_TX, 0);

  private static final long[] SLOTS = {EPOCHS.firstSlotOf(E) + 10, EPOCHS.firstSlotOf(E + 1)};
  private static final LedgerPoint P0 = new LedgerPoint(SLOTS[0], Ws39SettledFixtures.hashFor(1));
  private static final LedgerPoint N = new LedgerPoint(SLOTS[1], Ws39SettledFixtures.hashFor(2));

  private final GovernanceTracker tracker = new GovernanceTracker();
  private final FullNodeMain.LiveCommittee committee =
      new FullNodeMain.LiveCommittee(Map.of(COLD, 10_000L), Ratio.of(1, 2), true)
          .enteredEpochSeed(E);

  /** The hot key authorised in epoch E, then the crossing block N folded by the ledger. */
  private void crossTheBoundaryInTheLedger(Path dir) {
    byte[][][] bodies = {{Ws39SettledFixtures.certsTx(authorize(COLD, HOT))}, {}};
    try (ChainDb db = Ws39SettledFixtures.chain(dir.resolve("chain"), SLOTS, bodies)) {
      Ws39SettledFixtures.follow(db, tracker, p -> {});
    }
  }

  // ---- the view ---------------------------------------------------------------------------------

  /** (-) The monitor entered E+1 but skipped its boundary: N is FALLBACK, counted. */
  @Test
  void aPointInASkippedEpochIsFallback(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, true);
    committee.skipped(E + 1);
    committee.enteredEpoch(E + 1);

    ConstitutionalCommitteeState view = source.atPoint().apply(N).orElseThrow();

    assertEquals(ConstitutionalCommitteeState.FALLBACK, view);
    assertTrue(view.withheldFromForge());
    assertEquals(1, source.skipFallbackCount());
    assertEquals(0, source.fallbackCount(), "a posture, not a missing parent pair");
  }

  /** (+) A point in the epoch before the skipped one is the KNOWN pair, and is not counted. */
  @Test
  void aPointBeforeTheSkippedEpochIsKnown(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, true);
    committee.skipped(E + 1);
    committee.enteredEpoch(E + 1);

    ConstitutionalCommitteeState view = source.atPoint().apply(P0).orElseThrow();

    assertTrue(view.known());
    assertEquals(Set.of(HOT), view.authorizedHot());
    assertEquals(0, source.skipFallbackCount());
  }

  /** (+) A tallied boundary after the skip repairs the view. */
  @Test
  void aTalliedBoundaryRepairsTheView(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, true);
    committee.skipped(E + 1);
    committee.enteredEpoch(E + 1);
    committee.tallied(E + 2);
    committee.enteredEpoch(E + 2);

    assertTrue(source.atPoint().apply(N).orElseThrow().known());
  }

  /** (+) With the mapping off the view is KNOWN as before, and the skip is still counted. */
  @Test
  void withTheMappingOffTheViewIsKnownAndStillCounted(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, false);
    committee.skipped(E + 1);
    committee.enteredEpoch(E + 1);

    assertTrue(source.atPoint().apply(N).orElseThrow().known());
    assertEquals(1, source.skipFallbackCount());
  }

  /** (+) The pending posture still comes first: an epoch the monitor has not entered. */
  @Test
  void anEpochNotYetEnteredIsStillPendingNotFallback(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, true);
    committee.skipped(E + 1); // announced before the epoch is published as entered

    assertEquals(
        ConstitutionalCommitteeState.BOUNDARY_PENDING, source.atPoint().apply(N).orElseThrow());
    assertEquals(0, source.skipFallbackCount());
  }

  /** (+) The default of the mapping is on; the property turns it off. */
  @Test
  void theMappingIsOnByDefaultAndTheSystemPropertyTurnsItOff() {
    String key = "cardano.bean.forge.skipFallback";
    String saved = System.getProperty(key);
    try {
      System.clearProperty(key);
      assertTrue(CommitteeStateSource.skipFallbackDefault());
      System.setProperty(key, "false");
      assertEquals(false, CommitteeStateSource.skipFallbackDefault());
    } finally {
      if (saved == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, saved);
      }
    }
  }

  // ---- end to end through the mempool and the forge ---------------------------------------------

  /**
   * In the skipped epoch the forge signs no governance transaction (a DRep vote, a proposal) and
   * packs the payment; once a tallied boundary repairs the view it signs all three.
   */
  @Test
  void theForgeWithholdsGovernanceInASkippedEpochAndPacksAfterTheRepair(@TempDir Path dir) {
    crossTheBoundaryInTheLedger(dir);
    CommitteeStateSource source =
        CommitteeStateSource.of(tracker, committee, EPOCHS::epochOf, true);
    committee.skipped(E + 1);
    committee.enteredEpoch(E + 1);
    CertState chain =
        CertState.EMPTY
            .registerStakeKey(RETURN_ACCOUNT, 0)
            .registerDRep(Credential.keyHash(DREP_HASH), 0);
    CertStateSource inner = (credentials, pools) -> chain;
    AtomicReference<LedgerPoint> applied = new AtomicReference<>(N);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 1; i <= 3; i++) {
      utxo.put(input(i), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(this::infoActionTabled);
    mempool.requireGovState();
    mempool.setCertStateSource(source.decorateAtParent(inner, applied::get));
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(EPOCHS::epochOf);
    mempool.setLedgerEpochSource(() -> E + 1);
    mempool.setRatifyEnteredEpochSource(source.enteredEpochSource());
    Transaction drepVote =
        tx(
            0x51,
            input(1),
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    new Governance.Voter(Governance.Role.DREP_KEY, DREP_HASH),
                    Map.of(INFO, Governance.Vote.YES))));
    Transaction proposal =
        tx(
            0x52,
            input(2),
            new Governance.TxGovernance(
                List.of(
                    new Governance.ProposalProcedure(
                        0, returnAccount(), new Governance.GovAction.InfoAction())),
                Map.of()));
    Transaction payment = tx(0x53, input(3), Governance.TxGovernance.EMPTY);
    for (Transaction tx : List.of(drepVote, proposal, payment)) {
      assertTrue(
          mempool.add(MempoolTxs.signedOf(tx)),
          "fixture: a fallback view judges no committee rule, the rest are valid");
    }
    long slotInE1 = N.slot() + 5;

    List<byte[]> kept = forged(mempool, slotInE1);
    assertEquals(1, kept.size(), "only the payment is signed in the skipped epoch");
    assertTrue(Arrays.equals(MempoolTxs.txId(payment), kept.get(0)));
    assertEquals(3, mempool.size(), "withheld at the forge only");

    // A tallied boundary repairs the view.
    committee.tallied(E + 2);
    committee.enteredEpoch(E + 2);
    mempool.setLedgerEpochSource(() -> E + 2);
    assertEquals(3, forged(mempool, slotInE1).size(), "KNOWN again: all three are signed");
  }

  private static List<byte[]> forged(Mempool mempool, long slot) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(slot)).stream()
        .map(t -> t.transaction().txId())
        .toList();
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static byte[] returnAccount() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_ACCOUNT.hash(), 0, rewardAccount, 1, 28);
    return rewardAccount;
  }

  private GovState infoActionTabled() {
    return GovState.EMPTY.applyTx(
        INFO_TX,
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    0, returnAccount(), new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, 0x40 + tag), 0);
  }

  private static Transaction tx(
      int seed, Transaction.Input in, Governance.TxGovernance governance) {
    return new Transaction(
        filled(32, seed),
        List.of(in),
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
        governance);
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

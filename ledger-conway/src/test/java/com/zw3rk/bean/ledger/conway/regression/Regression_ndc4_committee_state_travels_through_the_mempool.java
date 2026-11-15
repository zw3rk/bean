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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.hotKey;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.votes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the committee state reaches the rules through the mempool's existing pass
 * machinery. A transaction whose ONLY committee-relevant content is a tag-14/15 certificate has no
 * withdrawal, no pool registration and no governance; before the committee seam such a transaction
 * entered no pass, and with no certificate state pinned the rule would have failed closed. The seam
 * rides in {@link CertState#committee()} of the snapshot the certificate-state source returns, is
 * advanced by the transactions the pass has already accepted, and is re-read by the revalidation
 * after every adopted block and by the forge re-check before signing.
 */
final class Regression_ndc4_committee_state_travels_through_the_mempool {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential STRANGER = Credential.keyHash(MempoolTxs.keyHash(0x02));
  private static final Credential CANDIDATE = Credential.keyHash(MempoolTxs.keyHash(0x03));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));
  private static final Credential HOT_OTHER = Credential.keyHash(MempoolTxs.keyHash(0x12));

  private static final GovState GOV = gov(CANDIDATE);

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  private static Mempool mempool(
      AtomicReference<ConstitutionalCommitteeState> tip, int major, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> GOV);
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(tip.get()));
    mempool.requireCertState();
    mempool.setProtocolMajor(major);
    return mempool;
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static Transaction certTx(int seed, Transaction.Input in, Cert... certs) {
    return tx(seed, in, Ndc4CommitteeFixture.certs(certs), Governance.TxGovernance.EMPTY);
  }

  private static ConstitutionalCommitteeState member() {
    return committee(Map.of(), MEMBER);
  }

  // ---- certificates ---------------------------------------------------------------------------

  /** (+) A certificate-only transaction enters a pass and is judged against the committee. */
  @Test
  void aMembersAuthorisationIsAdmitted() {
    Transaction.Input in = input(1);
    Mempool m = mempool(new AtomicReference<>(member()), 10, in);
    assertTrue(m.add(held(certTx(1, in, new Cert.AuthHotCommittee(MEMBER, HOT)))));
  }

  /** (-) ...and an unknown cold credential is refused: bean must not forge what GOVCERT refuses. */
  @Test
  void anUnknownColdCredentialIsRefused() {
    Transaction.Input in = input(2);
    Mempool m = mempool(new AtomicReference<>(member()), 10, in);
    assertFalse(m.add(held(certTx(2, in, new Cert.AuthHotCommittee(STRANGER, HOT)))));
  }

  /**
   * (+) A cold credential a TABLED UpdateCommittee adds is admitted (the pass reads the gov state).
   */
  @Test
  void aPotentialFutureMemberIsAdmitted() {
    Transaction.Input in = input(3);
    Mempool m = mempool(new AtomicReference<>(member()), 10, in);
    assertTrue(m.add(held(certTx(3, in, new Cert.AuthHotCommittee(CANDIDATE, HOT)))));
  }

  /** (-) The pass overlay: a held resignation is seen by the candidate that follows it. */
  @Test
  void anAuthorisationBehindAHeldResignationIsRefused() {
    Transaction.Input first = input(4);
    Transaction.Input second = input(5);
    Mempool m = mempool(new AtomicReference<>(member()), 10, first, second);
    assertTrue(m.add(held(certTx(4, first, new Cert.ResignColdCommittee(MEMBER)))));
    assertFalse(
        m.add(held(certTx(5, second, new Cert.AuthHotCommittee(MEMBER, HOT)))),
        "the held resignation already made MEMBER resigned: CommitteeHasPreviouslyResigned");
  }

  /** (-) Held while valid, then the chain resigns the member: revalidation drops it. */
  @Test
  void aHeldAuthorisationIsDroppedOnceTheTipResignsTheMember() {
    Transaction.Input in = input(6);
    AtomicReference<ConstitutionalCommitteeState> tip = new AtomicReference<>(member());
    Mempool m = mempool(tip, 10, in);
    assertTrue(m.add(held(certTx(6, in, new Cert.AuthHotCommittee(MEMBER, HOT)))));

    tip.set(committee(Map.of(MEMBER, Optional.empty()), MEMBER));
    m.revalidate();

    assertTrue(m.snapshot().isEmpty());
  }

  /** (-) The same change between the last revalidation and the forge: not signed into a block. */
  @Test
  void anAuthorisationIsNotPackedOnceTheTipResignsTheMember() {
    Transaction.Input in = input(7);
    AtomicReference<ConstitutionalCommitteeState> tip = new AtomicReference<>(member());
    Mempool m = mempool(tip, 10, in);
    assertTrue(m.add(held(certTx(7, in, new Cert.AuthHotCommittee(MEMBER, HOT)))));
    List<Mempool.Tx> held = m.snapshot();

    tip.set(committee(Map.of(MEMBER, Optional.empty()), MEMBER));

    assertTrue(
        Mempool.retainForgeable(held, held, null, m.forgeValidationState()).isEmpty(),
        "a certificate GOVCERT refuses at the tip must not be signed into a block");
  }

  /** (+) ...and the unchanged tip still packs it. */
  @Test
  void anAuthorisationIsPackedWhileTheTipHoldsTheMember() {
    Transaction.Input in = input(8);
    Mempool m = mempool(new AtomicReference<>(member()), 10, in);
    assertTrue(m.add(held(certTx(8, in, new Cert.AuthHotCommittee(MEMBER, HOT)))));
    List<Mempool.Tx> held = m.snapshot();
    assertEquals(1, Mempool.retainForgeable(held, held, null, m.forgeValidationState()).size());
  }

  /**
   * (+) NDC-B1: with no committee in the snapshot (UNKNOWN) a committee certificate is neither
   * judged nor refused, under requireCertState too. See Regression_ndc4_unknown_committee_is_inert.
   */
  @Test
  void anUnwiredCommitteeAdmitsACommitteeCertificate() {
    Transaction.Input in = input(9);
    Mempool m = mempool(new AtomicReference<>(ConstitutionalCommitteeState.UNKNOWN), 10, in);
    assertTrue(m.add(held(certTx(9, in, new Cert.AuthHotCommittee(MEMBER, HOT)))));
  }

  /** (+) ...and a transaction with no committee content is unaffected by an unwired committee. */
  @Test
  void anUnwiredCommitteeDoesNotAffectOtherTransactions() {
    Transaction.Input in = input(10);
    Mempool m = mempool(new AtomicReference<>(ConstitutionalCommitteeState.UNKNOWN), 10, in);
    assertTrue(m.add(held(tx(10, in, Certificates.NONE, Governance.TxGovernance.EMPTY))));
  }

  // ---- voters ---------------------------------------------------------------------------------

  /** (+) An elected member's authorised hot credential votes. */
  @Test
  void anAuthorisedElectedHotCredentialVotes() {
    Transaction.Input in = input(11);
    ConstitutionalCommitteeState c = committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
    Mempool m = mempool(new AtomicReference<>(c), 11, in);
    assertTrue(m.add(held(tx(11, in, Certificates.NONE, votes(hotKey(HOT))))));
  }

  /**
   * (-) A hot credential nobody authorised is refused (VotersDoNotExist, UnelectedCommitteeVoters).
   */
  @Test
  void anUnauthorisedHotCredentialDoesNotVote() {
    Transaction.Input in = input(12);
    ConstitutionalCommitteeState c = committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
    for (int major : new int[] {10, 11}) {
      Mempool m = mempool(new AtomicReference<>(c), major, in);
      assertFalse(
          m.add(held(tx(12, in, Certificates.NONE, votes(hotKey(HOT_OTHER))))),
          "refused at major " + major);
    }
  }

  /** (-) Held while valid, then the member rotates to another hot credential on chain. */
  @Test
  void aHeldVoteIsDroppedOnceTheTipRotatesTheHotCredential() {
    Transaction.Input in = input(13);
    AtomicReference<ConstitutionalCommitteeState> tip =
        new AtomicReference<>(committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER));
    Mempool m = mempool(tip, 11, in);
    assertTrue(m.add(held(tx(13, in, Certificates.NONE, votes(hotKey(HOT))))));

    tip.set(committee(Map.of(MEMBER, Optional.of(HOT_OTHER)), MEMBER));
    m.revalidate();

    assertTrue(m.snapshot().isEmpty());
  }
}

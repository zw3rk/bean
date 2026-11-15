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
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC fix round 2, items 1 and 3: the committee a mempool pass judges against advances with the
 * pass, whichever path folded the earlier transaction.
 *
 * <p>The accumulator's maps are live, the committee is an immutable value that a tag-14/15
 * certificate replaces ({@code CertState.Accumulator.state()} then hands out a fresh view). Item 1:
 * the validator of the pass kept the old view when the caller folded (the incremental revalidation
 * and the Dijkstra seam path never run {@code applyTransaction} on the earlier transaction), so a
 * committee vote or certificate behind a held committee certificate was judged against the
 * committee as it was before it. Item 3: a mempool with no protocol parameters skipped the fold
 * altogether.
 */
final class Regression_ndc4_fix2_committee_follows_the_pass {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential CANDIDATE = Credential.keyHash(MempoolTxs.keyHash(0x03));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final GovState GOV = gov(CANDIDATE);

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  private static Mempool mempool(
      ProtocolParams pparams,
      AtomicReference<ConstitutionalCommitteeState> tip,
      int major,
      Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, pparams, -1, 1 << 20);
    mempool.setGovStateSource(() -> GOV);
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(tip.get()));
    mempool.requireCertState();
    mempool.setProtocolMajor(major);
    return mempool;
  }

  private static Mempool mempool(
      AtomicReference<ConstitutionalCommitteeState> tip, int major, Transaction.Input... inputs) {
    return mempool(new ProtocolParams(0, 0), tip, major, inputs);
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static Transaction certTx(int seed, Transaction.Input in, Cert... certs) {
    return tx(seed, in, Ndc4CommitteeFixture.certs(certs), Governance.TxGovernance.EMPTY);
  }

  private static Transaction voteTx(int seed, Transaction.Input in) {
    return tx(seed, in, Certificates.NONE, votes(hotKey(HOT)));
  }

  /** The tip: MEMBER elected, no hot credential authorised yet. */
  private static ConstitutionalCommitteeState electedNoHot() {
    return committee(Map.of(), MEMBER);
  }

  /** A Dijkstra-era seam that claims exactly the given transactions and judges them valid. */
  private static TxAdmissionSeam claiming(Transaction... claimed) {
    return new TxAdmissionSeam() {
      @Override
      public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
        return false;
      }

      @Override
      public boolean claims(Mempool.Tx tx) {
        return Arrays.stream(claimed)
            .anyMatch(c -> Arrays.equals(c.txId(), tx.transaction().txId()));
      }

      @Override
      public Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor) {
        return Optional.empty();
      }
    };
  }

  // ---- item 1: the validator follows the committee of the pass --------------------------------

  /**
   * (+) A vote behind a held authorisation: admitted (the pass replays the authorisation), and kept
   * by the revalidation that replays it again without running applyTransaction on it.
   */
  @Test
  void aVoteBehindAHeldAuthorisationSurvivesRevalidation() {
    Transaction.Input first = input(1);
    Transaction.Input second = input(2);
    Mempool m = mempool(new AtomicReference<>(electedNoHot()), 11, first, second);
    assertTrue(m.add(held(certTx(1, first, new Cert.AuthHotCommittee(MEMBER, HOT)))));
    assertTrue(m.add(held(voteTx(2, second))), "HOT is authorised by the held certificate");

    m.revalidate();

    assertEquals(2, m.snapshot().size(), "the vote is judged against the committee the pass built");
  }

  /** (+) The same on the Dijkstra seam path: the authorisation is judged and folded by the seam. */
  @Test
  void aVoteBehindASeamAdmittedAuthorisationSurvivesRevalidation() {
    Transaction.Input first = input(3);
    Transaction.Input second = input(4);
    Mempool m = mempool(new AtomicReference<>(electedNoHot()), 12, first, second);
    Transaction auth = certTx(3, first, new Cert.AuthHotCommittee(MEMBER, HOT));
    m.setTxAdmissionSeam(claiming(auth));
    assertTrue(m.add(held(auth)));
    assertTrue(m.add(held(voteTx(4, second))));

    m.revalidate();

    assertEquals(2, m.snapshot().size());
  }

  /**
   * (-) ...and the pass carries only what it kept: when the tip resigns the member, the held
   * authorisation is dropped and the vote that was valid only because of it falls with it.
   */
  @Test
  void aVoteBehindADroppedAuthorisationIsDropped() {
    Transaction.Input first = input(5);
    Transaction.Input second = input(6);
    AtomicReference<ConstitutionalCommitteeState> tip = new AtomicReference<>(electedNoHot());
    Mempool m = mempool(tip, 11, first, second);
    assertTrue(m.add(held(certTx(5, first, new Cert.AuthHotCommittee(MEMBER, HOT)))));
    assertTrue(m.add(held(voteTx(6, second))));

    tip.set(committee(Map.of(MEMBER, Optional.empty()), MEMBER));
    m.revalidate();

    assertTrue(m.snapshot().isEmpty(), "a resigned member cannot re-authorise; the vote falls");
  }

  /**
   * (-) A resignation behind a held authorisation, then a re-authorisation: the third transaction
   * is judged against the resignation the second made and refused, at admission and not only
   * because the revalidation drops it.
   */
  @Test
  void anAuthorisationBehindAHeldResignationIsRefusedOnTheSeamPath() {
    Transaction.Input first = input(7);
    Transaction.Input second = input(8);
    Mempool m = mempool(new AtomicReference<>(electedNoHot()), 12, first, second);
    Transaction resign = certTx(7, first, new Cert.ResignColdCommittee(MEMBER));
    m.setTxAdmissionSeam(claiming(resign));
    assertTrue(m.add(held(resign)));
    assertFalse(
        m.add(held(certTx(8, second, new Cert.AuthHotCommittee(MEMBER, HOT)))),
        "CommitteeHasPreviouslyResigned");
  }

  // ---- item 3: no protocol parameters -----------------------------------------------------------

  /** (+) With no protocol parameters the committee still advances with the pass. */
  @Test
  void theCommitteeAdvancesWithoutProtocolParameters() {
    Transaction.Input first = input(9);
    Transaction.Input second = input(10);
    Mempool m = mempool(null, new AtomicReference<>(electedNoHot()), 11, first, second);
    assertTrue(m.add(held(certTx(9, first, new Cert.AuthHotCommittee(MEMBER, HOT)))));
    assertTrue(
        m.add(held(voteTx(10, second))),
        "HOT is authorised by the held certificate, with or without pparams");
  }

  /** (-) ...and a re-authorisation behind a held resignation is refused without them too. */
  @Test
  void aResignationIsSeenWithoutProtocolParameters() {
    Transaction.Input first = input(11);
    Transaction.Input second = input(12);
    Mempool m = mempool(null, new AtomicReference<>(electedNoHot()), 11, first, second);
    assertTrue(m.add(held(certTx(11, first, new Cert.ResignColdCommittee(MEMBER)))));
    assertFalse(m.add(held(certTx(12, second, new Cert.AuthHotCommittee(MEMBER, HOT)))));
  }
}

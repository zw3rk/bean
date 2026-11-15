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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4 (upstream review MAJOR): the forge withholds a committee-reading transaction when
 * the committee view of the parent point is not a committee state. The ledger tracker crosses an
 * epoch boundary, and the mempool publishes its readiness, before the RATIFY monitor adopts the
 * enacted committee and prunes the hot keys ({@code BOUNDARY_PENDING}); and a snapshot whose parent
 * pair was not retained carries {@code FALLBACK} (m2). A stock node judges the first block of the
 * epoch against the committee after the transition (cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Rules/Epoch.hs:341-348, 423-427}; {@code Gov.hs:604}; {@code GovCert.hs:197-205}), so a
 * removed member's vote or a tag-14 of a cold credential no longer elected must not be signed.
 * UNKNOWN (not wired) still withholds nothing (NDC-B1).
 */
final class Regression_ndc4_fix4_forge_withholds_a_pending_committee {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long SAME_EPOCH_SLOT = STATE_EPOCH * EPOCH_LENGTH + 1;

  private static OptionalLong treasuryInEpoch(long asked) {
    return asked >= 0 && asked != STATE_EPOCH ? OptionalLong.empty() : OptionalLong.of(1_000L);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  /** A mempool whose certificate source answers {@code committee}; the tx is admitted under it. */
  private static Mempool holding(
      ConstitutionalCommitteeState committee, Transaction.Input in, Transaction tx) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(1_000));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> gov());
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(committee));
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setTreasury(Regression_ndc4_fix4_forge_withholds_a_pending_committee::treasuryInEpoch);
    assertTrue(
        mempool.add(MempoolTxs.signedOf(tx)),
        "fixture: admitted at the parent state (a pending or fallback view judges nothing)");
    return mempool;
  }

  private static Transaction vote(int seed, Transaction.Input in) {
    return tx(seed, in, Certificates.NONE, votes(hotKey(HOT)));
  }

  private static Transaction rotation(int seed, Transaction.Input in) {
    return tx(
        seed,
        in,
        Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
        Governance.TxGovernance.EMPTY);
  }

  private static int packed(Mempool mempool, long slot) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(slot)).size();
  }

  /** (-) A pending view: the vote is left out, in the SAME epoch as the state, and stays held. */
  @Test
  void aVoteIsWithheldUnderAPendingView() {
    Transaction.Input in = input(0x71);
    Mempool mempool = holding(ConstitutionalCommitteeState.BOUNDARY_PENDING, in, vote(0x71, in));
    assertEquals(1, mempool.forgeSnapshot().size(), "fixture: held");

    assertEquals(0, packed(mempool, SAME_EPOCH_SLOT));
    assertEquals(1, mempool.size(), "a forge-time decision: the mempool still holds it");
  }

  /** (-) ...and so is a hot-key authorisation (tag 14). */
  @Test
  void aHotKeyCertificateIsWithheldUnderAPendingView() {
    Transaction.Input in = input(0x72);
    Mempool mempool =
        holding(ConstitutionalCommitteeState.BOUNDARY_PENDING, in, rotation(0x72, in));

    assertEquals(0, packed(mempool, SAME_EPOCH_SLOT));
    assertEquals(1, mempool.size());
  }

  /** (-) m2: a fallback view (no consistent parent pair) is withheld the same way. */
  @Test
  void aVoteIsWithheldUnderAFallbackView() {
    Transaction.Input in = input(0x73);
    Mempool mempool = holding(ConstitutionalCommitteeState.FALLBACK, in, vote(0x73, in));

    assertEquals(0, packed(mempool, SAME_EPOCH_SLOT));
    assertEquals(1, mempool.size());
  }

  /** (+) A transaction that reads no committee state is packed under a pending view. */
  @Test
  void aTransactionThatReadsNoCommitteeStateIsPackedUnderAPendingView() {
    Transaction.Input in = input(0x74);
    Mempool mempool =
        holding(
            ConstitutionalCommitteeState.BOUNDARY_PENDING,
            in,
            tx(0x74, in, Certificates.NONE, Governance.TxGovernance.EMPTY));

    assertEquals(1, packed(mempool, SAME_EPOCH_SLOT));
  }

  /** (+) UNKNOWN (not wired) still claims nothing and withholds nothing (NDC-B1). */
  @Test
  void anUnwiredCommitteeStillWithholdsNothing() {
    Transaction.Input in = input(0x75);
    Mempool mempool = holding(ConstitutionalCommitteeState.UNKNOWN, in, vote(0x75, in));

    assertEquals(1, packed(mempool, SAME_EPOCH_SLOT));
  }

  /** (+) A known committee in the state's own epoch packs the vote, as before. */
  @Test
  void aKnownCommitteeInTheStatesEpochPacksTheVote() {
    Transaction.Input in = input(0x76);
    Mempool mempool =
        holding(committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER), in, vote(0x76, in));

    assertEquals(1, packed(mempool, SAME_EPOCH_SLOT));
  }
}

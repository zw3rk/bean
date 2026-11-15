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

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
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
 * NDC-B18 fix4 (upstream review MAJOR, consequence (c)): the revalidation that follows the crossing
 * block runs with the ledger tracker at the new point and the committee still the previous epoch's.
 * A vote by the hot key of a member this boundary ELECTS is {@code UnelectedCommitteeVoters} under
 * that old committee (protocol major 11, {@code Gov.hs:478-481}) and was dropped: a liveness loss.
 * Under the pending view nothing is judged and it is kept; once the committee is adopted the same
 * source refuses the vote of a member this boundary REMOVED.
 */
final class Regression_ndc4_fix4_crossing_block_revalidation_keeps_a_pending_vote {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential STRANGER = Credential.keyHash(MempoolTxs.keyHash(0x02));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));
  private static final Credential HOT_OTHER = Credential.keyHash(MempoolTxs.keyHash(0x12));

  /** The member the old committee seats; its hot key is pruned when the boundary removes it. */
  private static final Credential OLD_MEMBER = MEMBER;

  private static final Credential OLD_HOT = HOT;

  /** The member the boundary elects, and its already-authorised hot key. */
  private static final Credential NEW_MEMBER = STRANGER;

  private static final Credential NEW_HOT = HOT_OTHER;

  private static final Map<Credential, Optional<Credential>> BOTH_AUTHORISED =
      Map.of(OLD_MEMBER, Optional.of(OLD_HOT), NEW_MEMBER, Optional.of(NEW_HOT));

  /** The previous epoch's committee: only the old member is seated. */
  private static ConstitutionalCommitteeState oldCommittee() {
    return committee(BOTH_AUTHORISED, OLD_MEMBER);
  }

  /** The committee after the boundary: the old member removed (hot key pruned), the new seated. */
  private static ConstitutionalCommitteeState newCommittee() {
    return committee(Map.of(NEW_MEMBER, Optional.of(NEW_HOT)), NEW_MEMBER);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  private static Mempool mempool(
      int major,
      AtomicReference<ConstitutionalCommitteeState> view,
      Transaction.Input in,
      Transaction tx) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(1_000));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> gov());
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(view.get()));
    mempool.requireCertState();
    mempool.setProtocolMajor(major);
    assertTrue(
        mempool.add(MempoolTxs.signedOf(tx)), "fixture: admitted under the view it was built with");
    return mempool;
  }

  private static Transaction vote(int seed, Transaction.Input in, Credential hot) {
    return tx(seed, in, Certificates.NONE, votes(hotKey(hot)));
  }

  private static int packed(Mempool mempool) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size();
  }

  /** (+) The pending view judges nothing: the newly elected member's vote survives the pass. */
  @Test
  void aNewlyElectedMembersVoteSurvivesTheCrossingBlockRevalidationWhilePending() {
    Transaction.Input in = input(0x81);
    AtomicReference<ConstitutionalCommitteeState> view =
        new AtomicReference<>(ConstitutionalCommitteeState.BOUNDARY_PENDING);
    Mempool mempool = mempool(11, view, in, vote(0x81, in, NEW_HOT));

    mempool.revalidate();

    assertEquals(1, mempool.size());
  }

  /** (-) Control: the OLD committee, known, drops it as unelected. That is the hazard. */
  @Test
  void underTheOldCommitteeTheSameVoteIsDropped() {
    Transaction.Input in = input(0x82);
    AtomicReference<ConstitutionalCommitteeState> view =
        new AtomicReference<>(ConstitutionalCommitteeState.BOUNDARY_PENDING);
    Mempool mempool = mempool(11, view, in, vote(0x82, in, NEW_HOT));

    view.set(oldCommittee());
    mempool.revalidate();

    assertEquals(0, mempool.size(), "UnelectedCommitteeVoters under the previous epoch's members");
  }

  /** (+) Once the committee is adopted the vote is judged under the new members: kept, packed. */
  @Test
  void underTheNewCommitteeTheVoteIsKeptAndPacked() {
    Transaction.Input in = input(0x83);
    AtomicReference<ConstitutionalCommitteeState> view =
        new AtomicReference<>(ConstitutionalCommitteeState.BOUNDARY_PENDING);
    Mempool mempool = mempool(11, view, in, vote(0x83, in, NEW_HOT));

    view.set(newCommittee());
    mempool.revalidate();

    assertEquals(1, mempool.size());
    assertEquals(1, packed(mempool));
  }

  /**
   * (-) A removed member's vote (hot key pruned) is dropped by the pass under the new committee.
   */
  @Test
  void aRemovedMembersVoteIsDroppedByTheRevalidationUnderTheNewCommittee() {
    Transaction.Input in = input(0x84);
    AtomicReference<ConstitutionalCommitteeState> view = new AtomicReference<>(oldCommittee());
    Mempool mempool = mempool(10, view, in, vote(0x84, in, OLD_HOT));
    assertEquals(1, mempool.size(), "fixture: valid under the old committee");

    view.set(newCommittee());
    mempool.revalidate();

    assertEquals(0, mempool.size(), "VotersDoNotExist after the prune");
  }

  /** (-) ...and, if it is still held when the forge asks, the forge re-check drops it as well. */
  @Test
  void aRemovedMembersVoteIsNotPackedWhileItIsStillHeld() {
    Transaction.Input in = input(0x85);
    AtomicReference<ConstitutionalCommitteeState> view = new AtomicReference<>(oldCommittee());
    Mempool mempool = mempool(10, view, in, vote(0x85, in, OLD_HOT));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size());

    view.set(newCommittee());

    assertEquals(
        0,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size(),
        "the forge reads the source live, and the new committee refuses the vote");
  }
}

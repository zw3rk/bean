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
 * NDC-B12 (forge re-check at the epoch boundary). The forge re-check reads the committee of the
 * parent state. A block in the next epoch is judged by the ledger ticked across the boundary, where
 * an enacted {@code UpdateCommittee} replaces the members and the epoch transition prunes the hot
 * keys of members no longer elected (cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Rules/Epoch.hs:347, 423-427}); a vote of a removed member is then {@code VotersDoNotExist}
 * in the block. The validator holds no boundary view, so, like X45's treasury declaration, a
 * committee vote or hot-key certificate is left out of a block whose epoch starts after the parent
 * state's; it stays in the mempool, and the revalidation after the crossing block judges it. An
 * unknown committee claims nothing and withholds nothing (NDC-B1).
 */
final class Regression_ndc4_forge_committee_at_the_boundary {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long NEXT_EPOCH_SLOT = (STATE_EPOCH + 1) * EPOCH_LENGTH;

  /** The treasury view of a state in {@link #STATE_EPOCH}: it answers for no other epoch. */
  private static OptionalLong treasuryInEpoch(long asked) {
    return asked >= 0 && asked != STATE_EPOCH ? OptionalLong.empty() : OptionalLong.of(1_000L);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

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
    mempool.setTreasury(Regression_ndc4_forge_committee_at_the_boundary::treasuryInEpoch);
    assertTrue(mempool.add(MempoolTxs.signedOf(tx)), "fixture: admitted at the parent state");
    return mempool;
  }

  private static ConstitutionalCommitteeState seated() {
    return committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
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

  /** (-) A committee vote is not packed into the first block of the next epoch; it stays held. */
  @Test
  void aCommitteeVoteIsLeftOutOfTheFirstBlockOfTheNextEpoch() {
    Transaction.Input in = input(0x61);
    Mempool mempool = holding(seated(), in, vote(0x61, in));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size(), "fixture: the vote is forgeable in the parent state's epoch");

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .isEmpty());
    assertEquals(1, mempool.size(), "a forge-time decision: the mempool still holds it");
  }

  /** (-) ...and so is a hot-key authorisation (tag 14). */
  @Test
  void aHotKeyCertificateIsLeftOutOfTheFirstBlockOfTheNextEpoch() {
    Transaction.Input in = input(0x62);
    Mempool mempool = holding(seated(), in, rotation(0x62, in));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size());

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .isEmpty());
  }

  /** (+) A forge in the parent state's own epoch packs both, as before. */
  @Test
  void aForgeInTheParentStatesEpochKeepsTheCommitteeTransactions() {
    Transaction.Input in = input(0x63);
    Mempool mempool = holding(seated(), in, vote(0x63, in));
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT - 1))
            .size());
  }

  /** (+) A transaction that reads no committee state is packed across the boundary. */
  @Test
  void aTransactionThatReadsNoCommitteeStateIsKeptAcrossTheBoundary() {
    Transaction.Input in = input(0x64);
    Mempool mempool =
        holding(seated(), in, tx(0x64, in, Certificates.NONE, Governance.TxGovernance.EMPTY));
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .size());
  }

  /** (+) Unknown committee: nothing is claimed, so nothing is withheld across the boundary. */
  @Test
  void anUnknownCommitteeWithholdsNothingAcrossTheBoundary() {
    Transaction.Input in = input(0x65);
    Mempool mempool = holding(ConstitutionalCommitteeState.UNKNOWN, in, vote(0x65, in));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size());

    assertEquals(
        1,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState(NEXT_EPOCH_SLOT))
            .size());
  }
}

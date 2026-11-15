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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4 (m1): the committee withhold keys on the epoch relation itself. Before, a known
 * committee was withheld across a boundary only when the treasury pots were seeded (X45's proxy:
 * "the treasury view holds a treasury, but not the forging slot's epoch's"); a node without pots
 * signed a committee vote the ledger ticked across the boundary would judge differently. With the
 * ledger's epoch on the forge state (the tracker's {@code currentEpoch}), the withhold is {@code
 * ledgerEpoch < forgeEpoch} whether or not pots are held.
 */
final class Regression_ndc4_fix4_committee_withhold_without_pots {

  // HC29: the mempool admits these transactions from their bytes, so each credential that
  // authorises one is a test-ring key whose witness is real (the fixture's are bare hashes).
  private static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long NEXT_EPOCH_SLOT = (STATE_EPOCH + 1) * EPOCH_LENGTH;

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(Ndc4CommitteeFixture.filled(32, tag), 0);
  }

  /** No {@code setTreasury}: the pots are not seeded. */
  private static Mempool holding(Transaction.Input in, Transaction tx) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(1_000));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> gov());
    mempool.requireGovState();
    ConstitutionalCommitteeState seated = committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(seated));
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    assertTrue(mempool.add(MempoolTxs.signedOf(tx)), "fixture");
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

  /** (-) The ledger has not crossed into the forging slot's epoch: the vote is withheld. */
  @Test
  void aVoteIsWithheldWhileTheLedgerIsBehindTheForgeEpoch() {
    Transaction.Input in = input(0x91);
    Mempool mempool = holding(in, vote(0x91, in));
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);

    assertEquals(0, packed(mempool, NEXT_EPOCH_SLOT));
    assertEquals(1, mempool.size());
  }

  /** (-) ...and so is a tag-14. */
  @Test
  void aHotKeyCertificateIsWithheldWhileTheLedgerIsBehindTheForgeEpoch() {
    Transaction.Input in = input(0x92);
    Mempool mempool = holding(in, rotation(0x92, in));
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);

    assertEquals(0, packed(mempool, NEXT_EPOCH_SLOT));
  }

  /** (+) The tracker has crossed: the committee is the epoch's, and the vote is packed. */
  @Test
  void aVoteIsPackedOnceTheLedgerHasCrossedIntoTheForgeEpoch() {
    Transaction.Input in = input(0x93);
    Mempool mempool = holding(in, vote(0x93, in));
    mempool.setLedgerEpochSource(() -> STATE_EPOCH + 1);

    assertEquals(1, packed(mempool, NEXT_EPOCH_SLOT));
  }

  /**
   * (+) The inert legacy case: no epoch source and no pots claims nothing and withholds nothing.
   */
  @Test
  void withoutAnEpochSourceAndWithoutPotsNothingIsWithheld() {
    Transaction.Input in = input(0x94);
    Mempool mempool = holding(in, vote(0x94, in));

    assertEquals(-1L, mempool.forgeValidationState(NEXT_EPOCH_SLOT).ledgerEpoch());
    assertEquals(1, packed(mempool, NEXT_EPOCH_SLOT));
  }

  /** (+) The epoch is read when the state is taken and rides through the derived states. */
  @Test
  void theLedgerEpochRidesOnTheForgeStateAndItsDerivations() {
    Transaction.Input in = input(0x95);
    Mempool mempool = holding(in, vote(0x95, in));
    AtomicLong epoch = new AtomicLong(STATE_EPOCH);
    mempool.setLedgerEpochSource(epoch::get);

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(STATE_EPOCH, state.ledgerEpoch());
    assertEquals(NEXT_EPOCH_SLOT / EPOCH_LENGTH, state.forgeEpoch());
    assertEquals(STATE_EPOCH, state.under(new ProtocolParams(0, 0), 11).ledgerEpoch());

    epoch.set(STATE_EPOCH + 1);
    assertEquals(STATE_EPOCH + 1, mempool.forgeValidationState(NEXT_EPOCH_SLOT).ledgerEpoch());
  }
}

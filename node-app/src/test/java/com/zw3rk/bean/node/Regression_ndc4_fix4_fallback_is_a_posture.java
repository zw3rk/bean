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

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4 (m2): when no consistent parent pair is found, {@link
 * CommitteeStateSource#decorateAtParent} no longer hands the validators the LIVE committee, which
 * is another point's (NDC-B12/B18 pin against exactly that). The snapshot carries the {@code
 * FALLBACK} posture: nothing is judged against it (admission accepts, as for an unwired committee),
 * the miss is still counted and logged at WARNING, and the forge withholds a committee-reading
 * transaction instead of signing it under the wrong committee.
 */
final class Regression_ndc4_fix4_fallback_is_a_posture {

  private static final Credential COLD = Credential.keyHash(MempoolTxs.keyHash(0xC0));
  private static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0xC1));
  private static final byte[] INFO_TX = filled(32, 0x70);
  private static final Governance.GovActionId INFO = new Governance.GovActionId(INFO_TX, 0);

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /** The live committee seats COLD and has authorised HOT: judged, a vote by HOT would pack. */
  private static ConstitutionalCommitteeState live() {
    return ConstitutionalCommitteeState.of(Map.of(COLD, Optional.of(HOT)), Map.of(COLD, 500L));
  }

  /** A source whose point view retains nothing: every snapshot misses. */
  private static CommitteeStateSource missing() {
    return CommitteeStateSource.of(
        Regression_ndc4_fix4_fallback_is_a_posture::live, p -> Optional.empty());
  }

  /** (-) The miss yields the FALLBACK posture, not the live committee; counted; logged. */
  @Test
  void aMissYieldsTheFallbackPostureCountedAndLogged() {
    CommitteeStateSource source = missing();
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    CertState state;
    try {
      System.setErr(new PrintStream(errBuf, true));
      state = source.decorateAtParent(inner, () -> point(15)).snapshot(List.of(), List.of());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(ConstitutionalCommitteeState.FALLBACK, state.committee());
    assertEquals(1, source.fallbackCount());
    assertTrue(errBuf.toString().contains("committee view not retained"), errBuf.toString());
  }

  /** (+) A null inner snapshot stays null even on a miss. */
  @Test
  void aNullSnapshotStaysNullOnAMiss() {
    assertEquals(
        null,
        missing()
            .decorateAtParent((credentials, pools) -> null, () -> point(15))
            .snapshot(List.of(), List.of()));
  }

  /** (-) End to end: admission accepts the vote, the forge body carries no committee tx. */
  @Test
  void theForgeSignsNoCommitteeTransactionUnderAFallbackAndAdmissionAcceptsIt() {
    CertStateSource decorated =
        missing().decorateAtParent((credentials, pools) -> CertState.EMPTY, () -> point(15));
    Transaction.Input in = new Transaction.Input(filled(32, 0x41), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(1_000));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    GovState gov =
        GovState.EMPTY.applyTx(
            INFO_TX,
            new Governance.TxGovernance(
                List.of(
                    new Governance.ProposalProcedure(0, rewardAccount, new GovAction.InfoAction())),
                Map.of()));
    mempool.setGovStateSource(() -> gov);
    mempool.requireGovState();
    mempool.setCertStateSource(decorated);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    Transaction vote =
        tx(
            0x51,
            in,
            Certificates.NONE,
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    new Governance.Voter(Governance.Role.CC_HOT_KEY, HOT.hash()),
                    Map.of(INFO, Governance.Vote.YES))));

    assertTrue(
        mempool.add(MempoolTxs.signedOf(vote)),
        "admission judges nothing under a fallback view");
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(1, held.size());
    assertEquals(
        0,
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size(),
        "the forge withholds a committee transaction it cannot judge");
    assertEquals(1, mempool.size());
  }

  /** (+) A retained point is not a fallback and carries the KNOWN committee of that point. */
  @Test
  void aRetainedPointIsKnownAndNotAFallback() {
    CommitteeStateSource source =
        CommitteeStateSource.of(
            () -> ConstitutionalCommitteeState.UNKNOWN, p -> Optional.of(live()));

    CertState state =
        source
            .decorateAtParent((credentials, pools) -> CertState.EMPTY, () -> point(15))
            .snapshot(List.of(), List.of());

    assertEquals(live(), state.committee());
    assertEquals(0, source.fallbackCount());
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

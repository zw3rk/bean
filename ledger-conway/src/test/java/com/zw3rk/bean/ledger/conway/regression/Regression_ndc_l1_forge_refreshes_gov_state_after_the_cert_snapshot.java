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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-L1: the pre-sign forge re-check refreshes the governance state from the live source after it
 * takes the certificate snapshot, so the proposal set and the committee view come from the same
 * post-RATIFY state. A vote on an action RATIFY tabled between the forge state's capture and the
 * forge is judged against the refreshed set, and the refresh itself is pinned by counting the
 * source reads across the forge.
 */
final class Regression_ndc_l1_forge_refreshes_gov_state_after_the_cert_snapshot {

  private static final byte[] DREP_HASH = filled(28, 0x44);
  private static final Credential DREP = Credential.keyHash(DREP_HASH);
  private static final Governance.Voter VOTER =
      new Governance.Voter(Governance.Role.DREP_KEY, DREP_HASH);

  private static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));

  private static final byte[] TABLED_TX = id(0x70);
  private static final Governance.GovActionId TABLED = new Governance.GovActionId(TABLED_TX, 0);

  private static final GovState WITH_TABLED =
      GovState.EMPTY.applyTx(
          TABLED_TX, new Governance.TxGovernance(List.of(infoProposal()), Map.of()));

  private static final CertState REGISTERED =
      CertState.EMPTY.registerStakeKey(RETURN_ACCOUNT, 0).registerDRep(DREP, 0);

  // ---- (+) the refreshed proposal set judges the vote
  // -------------------------------------------------

  @Test
  void aVoteOnAnActionTabledAfterCaptureIsKept() {
    Transaction.Input in = input(1);
    AtomicReference<GovState> live = new AtomicReference<>(GovState.EMPTY);
    Mempool mempool = mempool(live, in);
    Mempool.Tx vote = held(vote(1, in, VOTER));

    // The forge state captures the pre-RATIFY set (no tabled action) ...
    Mempool.ForgeValidationState parentState = mempool.forgeValidationState();
    // ... then RATIFY tables the action before the forge runs.
    live.set(WITH_TABLED);

    assertEquals(
        1,
        Mempool.retainForgeable(List.of(vote), List.of(vote), null, parentState).size(),
        "the forge must judge the vote against the post-RATIFY proposal set");
  }

  // ---- the refresh itself: the forge re-reads the live source after its snapshot --------------
  //
  // The forge re-check deliberately keeps votes on not-yet-tabled actions pending (they may arrive
  // by the forging slot), so keep/drop cannot discriminate the refresh for a vote. This test pins
  // the mechanism instead: between the state's capture and the forge, the source is read exactly
  // once more.

  @Test
  void theForgeReReadsTheGovernanceSourceAfterItsCertificateSnapshot() {
    Transaction.Input in = input(2);
    AtomicReference<GovState> live = new AtomicReference<>(GovState.EMPTY);
    java.util.concurrent.atomic.AtomicInteger reads =
        new java.util.concurrent.atomic.AtomicInteger();
    Mempool mempool = mempool(live, reads, in);
    Mempool.Tx vote = held(vote(2, in, VOTER));

    Mempool.ForgeValidationState parentState = mempool.forgeValidationState();
    int atCapture = reads.get();
    Mempool.retainForgeable(List.of(vote), List.of(vote), null, parentState);

    assertEquals(
        atCapture + 1,
        reads.get(),
        "the forge must refresh the proposal set from the live source after its snapshot");
  }

  // ---- fixture
  // -----------------------------------------------------------------------------------------

  /**
   * A full-validation mempool over {@code inputs} whose certificate source projects the registered
   * DRep and whose governance source answers the live post-RATIFY state, counting every read.
   */
  private static Mempool mempool(
      AtomicReference<GovState> live,
      java.util.concurrent.atomic.AtomicInteger reads,
      Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(
        () -> {
          if (reads != null) {
            reads.incrementAndGet();
          }
          return live.get();
        });
    mempool.setCertStateSource((credentials, pools) -> projected(credentials));
    mempool.requireCertState();
    return mempool;
  }

  private static Mempool mempool(AtomicReference<GovState> live, Transaction.Input... inputs) {
    return mempool(live, null, inputs);
  }

  private static CertState projected(Collection<Credential> requested) {
    CertState projection = CertState.EMPTY;
    for (Credential credential : requested) {
      if (REGISTERED.isStakeRegistered(credential)) {
        projection = projection.registerStakeKey(credential, 0);
      }
      if (REGISTERED.isDRepRegistered(credential)) {
        projection = projection.registerDRep(credential, 0);
      }
    }
    return projection;
  }

  private static Transaction vote(int seed, Transaction.Input in, Governance.Voter voter) {
    return tx(
        seed,
        in,
        Certificates.NONE,
        new Governance.TxGovernance(List.of(), Map.of(voter, Map.of(TABLED, Governance.Vote.YES))));
  }

  private static Governance.ProposalProcedure infoProposal() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_ACCOUNT.hash(), 0, rewardAccount, 1, 28);
    return new Governance.ProposalProcedure(
        0, rewardAccount, new Governance.GovAction.InfoAction());
  }

  private static Transaction tx(
      int seed, Transaction.Input in, Certificates certs, Governance.TxGovernance governance) {
    return new Transaction(
        id(seed),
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

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.of(tx);
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {0x51, 0x13, (byte) tag});
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}

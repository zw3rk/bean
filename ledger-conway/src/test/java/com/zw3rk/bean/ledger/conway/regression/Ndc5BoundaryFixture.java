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
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.filled;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.hotKey;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * NDC fix5 fixture: a full-validation mempool whose certificate source holds every account a
 * governance transaction names (return account, DRep, pool) plus a seated committee, with the
 * tabled info action of {@link Ndc4CommitteeFixture#gov}, and one transaction of each
 * boundary-sensitive kind (vote of every voter kind, proposals, a committee certificate), so a
 * forge test can ask which of them survive a given epoch relation.
 */
final class Ndc5BoundaryFixture {

  // HC29: the mempool admits these transactions from their bytes, so the committee member and its
  // hot key are test-ring keys whose witnesses are real (Ndc4CommitteeFixture's are bare hashes).
  static final Credential MEMBER = Credential.keyHash(MempoolTxs.keyHash(0x01));
  static final Credential HOT = Credential.keyHash(MempoolTxs.keyHash(0x11));

  static final long EPOCH_LENGTH = 100L;

  /** The epoch the ledger state of the fixture describes. */
  static final long STATE_EPOCH = 4L;

  /** The first slot of the epoch after {@link #STATE_EPOCH}. */
  static final long NEXT_EPOCH_SLOT = (STATE_EPOCH + 1) * EPOCH_LENGTH;

  static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));
  static final byte[] DREP_HASH = MempoolTxs.keyHash(0x44);
  static final byte[] POOL_HASH = MempoolTxs.keyHash(0x55);

  private Ndc5BoundaryFixture() {}

  /** A certificate state that answers every credential, with {@code committee}. */
  static CertState certState(ConstitutionalCommitteeState committee) {
    return CertState.EMPTY
        .registerStakeKey(RETURN_ACCOUNT, 0)
        .registerDRep(Credential.keyHash(DREP_HASH), 0)
        .registerPool(java.util.HexFormat.of().formatHex(POOL_HASH), 0)
        .withCommittee(committee);
  }

  static ConstitutionalCommitteeState seated() {
    return committee(Map.of(MEMBER, Optional.of(HOT)), MEMBER);
  }

  static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  /**
   * A mempool over {@code inputs} judging against {@code committee}, with the epoch map and one
   * admitted payment (which also publishes the forge sources). The ledger and RATIFY epoch sources
   * are left to the caller.
   */
  static Mempool mempool(ConstitutionalCommitteeState committee, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(Ndc4CommitteeFixture::gov);
    mempool.requireGovState();
    // The enacted roots, as production wires them: an admission validator refuses a proposal whose
    // parent it cannot place without them (G1 follow-up). No lineage enacted; guardrails unknown.
    mempool.setEnactedGovViewSource(
        () -> new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null));
    CertState certState = certState(committee);
    mempool.setCertStateSource((credentials, pools) -> certState);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    return mempool;
  }

  static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  static Transaction payment(int seed, Transaction.Input in) {
    return tx(seed, in, Certificates.NONE, Governance.TxGovernance.EMPTY);
  }

  /** A committee hot-key vote on the tabled action. */
  static Transaction ccVote(int seed, Transaction.Input in) {
    return vote(seed, in, hotKey(HOT));
  }

  static Transaction drepVote(int seed, Transaction.Input in) {
    return vote(seed, in, new Governance.Voter(Governance.Role.DREP_KEY, DREP_HASH));
  }

  static Transaction poolVote(int seed, Transaction.Input in) {
    return vote(seed, in, new Governance.Voter(Governance.Role.POOL_KEY, POOL_HASH));
  }

  private static Transaction vote(int seed, Transaction.Input in, Governance.Voter voter) {
    return tx(seed, in, Certificates.NONE, Ndc4CommitteeFixture.votes(voter));
  }

  static Transaction infoProposal(int seed, Transaction.Input in) {
    return proposing(seed, in, new Governance.GovAction.InfoAction());
  }

  static Transaction parameterChangeProposal(int seed, Transaction.Input in) {
    // {0: 44}: minFeeA. No parent, no guardrails script.
    return proposing(
        seed,
        in,
        new Governance.GovAction.ParameterChange(
            Optional.empty(), new byte[] {(byte) 0xa1, 0x00, 0x18, 0x2c}, Optional.empty()));
  }

  private static Transaction proposing(
      int seed, Transaction.Input in, Governance.GovAction action) {
    return tx(
        seed,
        in,
        Certificates.NONE,
        new Governance.TxGovernance(List.of(Ndc4CommitteeFixture.proposal(action)), Map.of()));
  }

  static Transaction hotKeyCertificate(int seed, Transaction.Input in) {
    return tx(
        seed,
        in,
        Ndc4CommitteeFixture.certs(new Cert.AuthHotCommittee(MEMBER, HOT)),
        Governance.TxGovernance.EMPTY);
  }

  /** How many of {@code txs} the forge re-check keeps for a block at {@code slot}. */
  static List<Mempool.Tx> packed(Mempool mempool, List<Mempool.Tx> txs, long slot) {
    return Mempool.retainForgeable(txs, txs, null, mempool.forgeValidationState(slot));
  }

  static List<Mempool.Tx> packed(Mempool mempool, long slot, Transaction... txs) {
    return packed(
        mempool, java.util.Arrays.stream(txs).map(Ndc5BoundaryFixture::held).toList(), slot);
  }
}

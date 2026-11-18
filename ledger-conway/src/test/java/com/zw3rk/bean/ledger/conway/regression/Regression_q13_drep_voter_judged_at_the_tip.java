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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Q13: a DRep's vote is judged against the DRep registrations at the tip, as this transaction's own
 * certificates leave them, at admission, after every adopted block and before signing.
 *
 * <p>The rule is GOV's, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:472} and {@code :593-604} (the relays'
 * {@code cardano-ledger-conway-1.22.1.0}: {@code :483} and {@code :605-616}, the same text):
 *
 * <pre>{@code
 * knownDReps = vsDReps certVState
 * ...
 * internVoter = \case
 *   CommitteeVoter hotCred -> CommitteeVoter <$> internSet hotCred knownCommitteeMembers
 *   DRepVoter cred -> DRepVoter <$> internMap cred knownDReps
 *   StakePoolVoter poolId -> StakePoolVoter <$> internMap poolId knownStakePools
 * (unknownVoters, knownVoters) = ...
 * failOnNonEmpty unknownVoters (injectFailure . VotersDoNotExist)
 * }</pre>
 *
 * and the {@code certState} GOV reads is the one CERTS left ({@code Rules/Ledger.hs:410-433},
 * {@code certStateAfterCERTS}), so a DRep the same transaction registers may vote and one it
 * deregisters may not.
 *
 * <p>The mempool judged a voter's role against the action type and nothing else. A vote by a DRep
 * that was never registered was admitted, and one by a registered DRep stayed held after another
 * transaction deregistered it. Either is packed into a block every stock node refuses.
 */
final class Regression_q13_drep_voter_judged_at_the_tip {

  private static final byte[] DREP_HASH = MempoolTxs.keyHash(0x44);
  private static final Credential DREP = Credential.keyHash(DREP_HASH);
  private static final Governance.Voter VOTER =
      new Governance.Voter(Governance.Role.DREP_KEY, DREP_HASH);

  /** The return account of this fixture's proposals; registered at every tip of this class. */
  private static final Credential RETURN_ACCOUNT = Credential.keyHash(filled(28, 0x60));

  /** A tabled info action the votes of this class target. */
  private static final byte[] TABLED_TX = id(0x70);

  private static final Governance.GovActionId TABLED = new Governance.GovActionId(TABLED_TX, 0);
  private static final GovState GOV =
      GovState.EMPTY.applyTx(
          TABLED_TX, new Governance.TxGovernance(List.of(infoProposal()), Map.of()));

  private static final CertState UNREGISTERED = CertState.EMPTY.registerStakeKey(RETURN_ACCOUNT, 0);
  private static final CertState REGISTERED = UNREGISTERED.registerDRep(DREP, 0);

  // ---------------------------------------------------------------------------------------------
  // (−) the voter the state does not hold
  // ---------------------------------------------------------------------------------------------

  /** (−) A vote by a credential that is not a registered DRep. */
  @Test
  void aVoteByAnUnregisteredDRepIsRefusedAtAdmission() {
    Transaction.Input in = input(1);
    Mempool mempool = mempool(new AtomicReference<>(UNREGISTERED), in);

    assertFalse(mempool.add(held(vote(1, in, VOTER))), "no such DRep: VotersDoNotExist");
  }

  /**
   * (−) Held while valid, then another transaction deregisters the DRep on chain. Upstream's
   * mempool re-applies the held vote to the new tip and refuses it.
   */
  @Test
  void aHeldVoteIsDroppedOnceTheTipDeregistersItsDRep() {
    Transaction.Input in = input(2);
    AtomicReference<CertState> tipState = new AtomicReference<>(REGISTERED);
    Mempool mempool = mempool(tipState, in);
    assertTrue(mempool.add(held(vote(2, in, VOTER))), "valid while the DRep is registered");

    tipState.set(UNREGISTERED); // the chain deregistered it
    mempool.revalidate();

    assertTrue(mempool.snapshot().isEmpty(), "the voter is gone at the tip");
  }

  /** (−) The same change of the tip between the last revalidation and the forge. */
  @Test
  void aVoteIsNotPackedOnceTheTipDeregistersItsDRep() {
    Transaction.Input in = input(3);
    AtomicReference<CertState> tipState = new AtomicReference<>(REGISTERED);
    Mempool mempool = mempool(tipState, in);
    assertTrue(mempool.add(held(vote(3, in, VOTER))));
    List<Mempool.Tx> held = mempool.snapshot();

    tipState.set(UNREGISTERED);

    assertTrue(
        Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).isEmpty(),
        "a vote by a DRep the tip does not hold must not be signed into a block");
  }

  /** (−) A vote behind the held deregistration of its own DRep. */
  @Test
  void aVoteBehindAHeldDeregistrationOfItsDRepIsRefused() {
    Transaction.Input first = input(4);
    Transaction.Input second = input(5);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), first, second);
    Certificates unreg = new Certificates(0, 0, false, 0, 0, List.of(new Cert.UnRegDRep(DREP, 0)));

    assertTrue(mempool.add(held(tx(4, first, unreg, Governance.TxGovernance.EMPTY))));
    assertFalse(
        mempool.add(held(vote(5, second, VOTER))),
        "the held deregistration already removed the DRep that votes here");
  }

  /** (−) GOV reads the state CERTS left: a transaction cannot vote as the DRep it deregisters. */
  @Test
  void aVoteAsTheDRepTheSameTransactionDeregistersIsRefused() {
    Transaction.Input in = input(6);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);
    Certificates unreg = new Certificates(0, 0, false, 0, 0, List.of(new Cert.UnRegDRep(DREP, 0)));

    assertFalse(mempool.add(held(tx(6, in, unreg, votes(VOTER)))));
  }

  /** (−) A key voter is not the script DRep that happens to carry the same 28 bytes. */
  @Test
  void aKeyVoterIsNotTheScriptDRepWithTheSameHash() {
    Transaction.Input in = input(7);
    CertState scriptOnly = UNREGISTERED.registerDRep(Credential.scriptHash(DREP_HASH), 0);
    Mempool mempool = mempool(new AtomicReference<>(scriptOnly), in);

    assertFalse(
        mempool.add(held(vote(7, in, VOTER))),
        "a DRep is a credential, key or script, not a bare hash");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) A registered DRep's vote on a tabled action: admitted, kept and packed. */
  @Test
  void aVoteByARegisteredDRepIsAdmittedKeptAndPacked() {
    Transaction.Input in = input(9);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);

    assertTrue(mempool.add(held(vote(9, in, VOTER))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "the tip still holds the voter");
    assertEquals(
        1, Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size());
  }

  /** (+) CERTS runs before GOV: the DRep a transaction registers may vote in it. */
  @Test
  void aVoteAsTheDRepTheSameTransactionRegistersIsAdmitted() {
    Transaction.Input in = input(10);
    Mempool mempool = mempool(new AtomicReference<>(UNREGISTERED), in);
    Certificates reg =
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.RegDRep(DREP, 0, Optional.empty())));

    assertTrue(mempool.add(held(tx(10, in, reg, votes(VOTER)))));
  }

  /** (+) A vote behind the held registration of its DRep. */
  @Test
  void aVoteBehindAHeldRegistrationOfItsDRepIsAdmitted() {
    Transaction.Input first = input(11);
    Transaction.Input second = input(12);
    Mempool mempool = mempool(new AtomicReference<>(UNREGISTERED), first, second);
    Certificates reg =
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.RegDRep(DREP, 0, Optional.empty())));

    assertTrue(mempool.add(held(tx(11, first, reg, Governance.TxGovernance.EMPTY))));
    assertTrue(mempool.add(held(vote(12, second, VOTER))));
  }

  /**
   * (+) A transaction that tables a proposal and votes as a registered DRep. The pass then needs
   * the proposal's return account and the voter from one snapshot of the tip, and the snapshot
   * answers only for the credentials it is asked about.
   */
  @Test
  void aProposalAndAVoteInOneTransactionAreAdmitted() {
    Transaction.Input in = input(13);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);
    Governance.TxGovernance governance =
        new Governance.TxGovernance(
            List.of(infoProposal()), Map.of(VOTER, Map.of(TABLED, Governance.Vote.YES)));

    assertTrue(mempool.add(held(tx(13, in, Certificates.NONE, governance))));
  }

  /**
   * (+) A registered stake pool's vote is not a DRep's: this rule reads DRep voters only. The pool
   * must exist (NDC-4, {@code Gov.hs:473, 604}: a stake-pool voter is judged against the pool set),
   * so the tip holds it; a pool that merely shares the DRep's 28 bytes is not a DRep.
   */
  @Test
  void aStakePoolVoteIsNotJudgedAgainstTheDRepSet() {
    Transaction.Input in = input(14);
    Mempool mempool =
        mempool(
            new AtomicReference<>(
                UNREGISTERED.registerPool(java.util.HexFormat.of().formatHex(DREP_HASH), 0)),
            in);
    Governance.Voter pool = new Governance.Voter(Governance.Role.POOL_KEY, DREP_HASH);

    assertTrue(mempool.add(held(vote(14, in, pool))));
  }

  /**
   * (−) The twin: the same pool vote when the tip does not hold the pool is refused as {@code
   * VotersDoNotExist}, though a DRep of the same 28 bytes is registered.
   */
  @Test
  void aStakePoolVoteNeedsARegisteredPoolNotARegisteredDRep() {
    Transaction.Input in = input(16);
    Mempool mempool = mempool(new AtomicReference<>(REGISTERED), in);
    Governance.Voter pool = new Governance.Voter(Governance.Role.POOL_KEY, DREP_HASH);

    assertFalse(mempool.add(held(vote(16, in, pool))));
  }

  /**
   * (+) A followed block is not judged by this rule. Verdicts on blocks stay logged only, and a
   * tightening there needs a history replay first: bean's DRep record has gaps a canonical block
   * must never be refused over.
   */
  @Test
  void aFollowedBlockIsNotJudgedByThisRule() {
    Transaction.Input in = input(15);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(1_000));
    LedgerValidator blockPath = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    blockPath.setCertState(UNREGISTERED);
    blockPath.setGovState(GOV);
    ConwayBlockBody.BlockTransaction inBlock =
        new ConwayBlockBody.BlockTransaction(
            vote(15, in, VOTER),
            filled(10, 0),
            MempoolTxs.voterSignatures(vote(15, in, VOTER)),
            filled(10, 0),
            null,
            true);

    blockPath.beginBlock();
    assertDoesNotThrow(() -> blockPath.applyBlockTransaction(inBlock));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /**
   * A full-validation mempool over {@code inputs} whose certificate source is a <em>targeted</em>
   * projection of {@code tip}, as the node's is: it answers for the credentials a pass asks about
   * and for no others.
   */
  private static Mempool mempool(AtomicReference<CertState> tip, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(() -> GOV);
    mempool.setCertStateSource((credentials, pools) -> projected(tip.get(), credentials, pools));
    mempool.requireCertState();
    return mempool;
  }

  private static CertState projected(
      CertState tip, Collection<Credential> requested, Collection<String> requestedPools) {
    CertState projection = CertState.EMPTY;
    for (String pool : requestedPools) {
      if (tip.isPoolRegistered(pool)) {
        projection = projection.registerPool(pool, 0);
      }
    }
    for (Credential credential : requested) {
      if (tip.isStakeRegistered(credential)) {
        projection = projection.registerStakeKey(credential, 0);
      }
      if (tip.isDRepRegistered(credential)) {
        projection = projection.registerDRep(credential, 0);
      }
    }
    return projection;
  }

  private static Transaction vote(int seed, Transaction.Input in, Governance.Voter voter) {
    return tx(seed, in, Certificates.NONE, votes(voter));
  }

  private static Governance.TxGovernance votes(Governance.Voter voter) {
    return new Governance.TxGovernance(
        List.of(), Map.of(voter, Map.of(TABLED, Governance.Vote.YES)));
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
    return MempoolTxs.signedOf(tx);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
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

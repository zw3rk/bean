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

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.filled;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.voting;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (vector 00166): a stake pool that votes must be in the pool set CERTS left, or the
 * transaction is refused with {@code VotersDoNotExist} (GOV Sum 14).
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs}: {@code knownStakePools = psStakePools
 * certPState} ({@code :473}), {@code internVoter (StakePoolVoter poolId) = ... internMap poolId
 * knownStakePools} ({@code :593-600}), {@code failOnNonEmpty unknownVoters} ({@code :604}); the
 * relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :484}, {@code :605-612}, {@code :616}. GOV
 * reads the state CERTS left, so a pool the transaction registers votes in it; a retirement removes
 * nothing until the epoch boundary, so a pool the transaction retires still votes.
 *
 * <p>Bean judged DRep voters only. The pool rule binds at admission and is counted on the block
 * path as {@link MonitoredRule#GOV_VOTERS_EXIST} (which also counts DRep voters there). The
 * mempool's certificate snapshot answers only for the pools it is asked about, so it must be asked
 * about the voters.
 */
final class Regression_ndc4_pool_voters_must_exist {

  private static final byte[] POOL_HASH = filled(28, 0x55);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL_HASH);
  private static final Governance.Voter POOL =
      new Governance.Voter(Governance.Role.POOL_KEY, POOL_HASH);

  private static final Governance.GovActionId ACTION = new Governance.GovActionId(id(0x70), 0);

  private static GovState tabledInfo() {
    return GovState.seeded(
        Map.of(
            ACTION,
            new Governance.ProposalProcedure(
                0, NdcGovFixtures.account(0x60), new Governance.GovAction.InfoAction())),
        Map.of());
  }

  private static LedgerValidator admission(CertState tip) {
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(tabledInfo());
    if (tip != null) {
      v.setCertState(tip);
    }
    return v;
  }

  private static Transaction poolVote() {
    return voting(1, input(1), POOL, ACTION);
  }

  // ---- (-) ---------------------------------------------------------------------------------

  /** (-) 00166: a pool the state does not hold. */
  @Test
  void anUnregisteredPoolVoterIsRefused() {
    LedgerValidator v = admission(CertState.EMPTY);

    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(poolVote(), noWits()));

    ConwayApplyTxErr.VotersDoNotExist err =
        assertInstanceOf(
            ConwayApplyTxErr.VotersDoNotExist.class, refused.structuredError().orElseThrow());
    assertEquals(1, err.voters().size());
    assertEquals(4, err.voters().get(0).tag(), "a stake pool voter");
    assertArrayEquals(POOL_HASH, err.voters().get(0).hash());
  }

  /** (-) An armed validator that was promised certificate state and has none fails closed. */
  @Test
  void missingRequiredCertificateStateFailsClosed() {
    LedgerValidator v = admission(null);
    v.requireCertState();

    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(poolVote(), noWits()));
    assertTrue(
        refused.getMessage().contains("certificate state unavailable"), refused.getMessage());
  }

  // ---- (+) ---------------------------------------------------------------------------------

  /** (+) A registered pool. */
  @Test
  void aRegisteredPoolVoterIsAccepted() {
    LedgerValidator v = admission(CertState.EMPTY.registerPool(POOL_HEX, 0));
    assertDoesNotThrow(() -> v.applyTransaction(poolVote(), noWits()));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_VOTERS_EXIST));
  }

  /** (+) CERTS runs first: the pool the transaction registers may vote in it. */
  @Test
  void aPoolTheSameTransactionRegistersMayVote() {
    LedgerValidator v = admission(CertState.EMPTY);
    Transaction tx =
        NdcGovFixtures.tx(
            1,
            input(1),
            new Certificates(
                0, 0, true, 0, 0, List.of(new Cert.PoolRegister(POOL_HASH, new byte[32], null))),
            new Governance.TxGovernance(
                List.of(), Map.of(POOL, Map.of(ACTION, Governance.Vote.YES))));

    assertDoesNotThrow(() -> v.applyTransaction(tx, noWits()));
  }

  /**
   * (+) A retirement takes effect at the epoch boundary: the pool still votes in its transaction.
   */
  @Test
  void aPoolTheSameTransactionRetiresStillVotes() {
    LedgerValidator v = admission(CertState.EMPTY.registerPool(POOL_HEX, 0));
    Transaction tx =
        NdcGovFixtures.tx(
            1,
            input(1),
            new Certificates(0, 0, false, 0, 0, List.of(new Cert.PoolRetire(POOL_HASH, 5))),
            new Governance.TxGovernance(
                List.of(), Map.of(POOL, Map.of(ACTION, Governance.Vote.YES))));

    assertDoesNotThrow(() -> v.applyTransaction(tx, noWits()));
  }

  /** (+) With no certificate state and none required, nothing is judged. */
  @Test
  void withoutCertificateStateNothingIsJudged() {
    LedgerValidator v = admission(null);
    assertDoesNotThrow(() -> v.applyTransaction(poolVote(), noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_VOTERS_EXIST));
  }

  /** (+) A validator not armed for the registration rules (chain data) does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtAdmission() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabledInfo());
    v.setCertState(CertState.EMPTY);
    assertDoesNotThrow(() -> v.applyTransaction(poolVote(), noWits()));
  }

  // ---- the block path ----------------------------------------------------------------------

  /** The block path counts the unknown pool voter and refuses only when the rule is enforced. */
  @Test
  void theBlockPathCountsAnUnknownPoolVoter() {
    LedgerValidator counting = blockValidator(input(1));
    counting.setGovState(tabledInfo());
    counting.setCertState(CertState.EMPTY);
    counting.beginBlock();
    assertDoesNotThrow(() -> counting.applyBlockTransaction(inBlock(poolVote()), 10));
    assertEquals(1, counting.monitoredDivergenceCount(MonitoredRule.GOV_VOTERS_EXIST));
    assertEquals(1, counting.monitoredJudged(MonitoredRule.GOV_VOTERS_EXIST));

    LedgerValidator enforcing = blockValidator(input(1));
    enforcing.setGovState(tabledInfo());
    enforcing.setCertState(CertState.EMPTY);
    enforcing.setBlockEnforce(MonitoredRule.GOV_VOTERS_EXIST, true);
    enforcing.beginBlock();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.applyBlockTransaction(inBlock(poolVote()), 10));
    assertInstanceOf(
        ConwayApplyTxErr.VotersDoNotExist.class, refused.structuredError().orElseThrow());
  }

  /** The block path counts DRep voters too, one list for both kinds. */
  @Test
  void theBlockPathCountsAnUnknownDRepVoterAlongsideAPool() {
    Governance.Voter drep = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x44));
    Transaction both =
        NdcGovFixtures.tx(
            1,
            input(1),
            Certificates.NONE,
            new Governance.TxGovernance(
                List.of(),
                Map.of(
                    POOL,
                    Map.of(ACTION, Governance.Vote.YES),
                    drep,
                    Map.of(ACTION, Governance.Vote.YES))));
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabledInfo());
    v.setCertState(CertState.EMPTY);
    v.setBlockEnforce(MonitoredRule.GOV_VOTERS_EXIST, true);

    v.beginBlock();
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyBlockTransaction(inBlock(both), 10));

    ConwayApplyTxErr.VotersDoNotExist err =
        (ConwayApplyTxErr.VotersDoNotExist) refused.structuredError().orElseThrow();
    assertEquals(2, err.voters().size());
    assertEquals(2, err.voters().get(0).tag(), "the DRep, then the pool");
    assertEquals(4, err.voters().get(1).tag());
  }

  /** The block path with a registered pool counts a judgement and no divergence. */
  @Test
  void theBlockPathCountsARegisteredPoolAsJudged() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabledInfo());
    v.setCertState(CertState.EMPTY.registerPool(POOL_HEX, 0));
    v.beginBlock();
    v.applyBlockTransaction(inBlock(poolVote()), 10);
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.GOV_VOTERS_EXIST));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_VOTERS_EXIST));
  }

  // ---- the snapshot ------------------------------------------------------------------------

  /** The snapshot a pass takes is asked about the voting pools: it answers for no others. */
  @Test
  void theCertificateSnapshotIsAskedAboutTheVotingPool() {
    assertEquals(Set.of(POOL_HEX), CertStateSource.poolIdsFor(List.of(poolVote())));
    assertTrue(
        CertStateSource.poolIdsFor(
                List.of(
                    NdcGovFixtures.tx(
                        2, input(2), Certificates.NONE, Governance.TxGovernance.EMPTY)))
            .isEmpty());
  }

  /**
   * The mempool asks its source for the voting pool, and admits the vote only because it was
   * answered: a source that, like the node's, answers for the pools named and no others.
   */
  @Test
  void theMempoolRequestsTheVotingPoolFromItsSnapshotSource() {
    List<Collection<String>> asked = new ArrayList<>();
    Mempool mempool = NdcGovFixtures.mempool(input(1), input(2));
    mempool.setCertStateSource(
        (credentials, pools) -> {
          asked.add(Set.copyOf(pools));
          CertState tip = CertState.EMPTY;
          for (String pool : pools) {
            if (pool.equals(POOL_HEX)) {
              tip = tip.registerPool(pool, 0);
            }
          }
          return tip;
        });
    mempool.requireCertState();
    mempool.setGovStateSource(Regression_ndc4_pool_voters_must_exist::tabledInfo);

    assertTrue(mempool.add(NdcGovFixtures.held(poolVote())), "the registered pool votes");
    assertTrue(asked.stream().anyMatch(pools -> pools.contains(POOL_HEX)), asked.toString());

    // (-) the same vote by a pool the tip does not hold is refused through the same source.
    Governance.Voter stranger = new Governance.Voter(Governance.Role.POOL_KEY, filled(28, 0x56));
    assertFalse(mempool.add(NdcGovFixtures.held(voting(2, input(2), stranger, ACTION))));
  }
}

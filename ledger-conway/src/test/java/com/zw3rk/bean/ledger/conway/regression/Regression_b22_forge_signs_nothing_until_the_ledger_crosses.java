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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 (owner decision "Empty body", 2026-10-19): the first block of epoch E is forged from a
 * parent in E-1, and the forge's pre-signing re-check ({@code retainForgeable}, the call {@code
 * ProducerWiring.packForForgeRechecked} makes) reads the PARENT's reward accounts and the PARENT's
 * pool registrations. A stock node ticks the ledger to the forge slot first: TICK runs NEWEPOCH,
 * which applies the reward update (RUPD) to the reward accounts and POOLREAP to the pool set, and
 * only then judges the block (cardano-ledger {@code a8202cd7f3}, {@code Shelley/Rules/Tick.hs},
 * {@code Shelley/Rules/NewEpoch.hs}; ouroboros-consensus {@code NodeKernel.hs:672-701}: {@code
 * applyChainTick}, then {@code getSnapshotFor}).
 *
 * <p>The rule: when the forging slot's epoch (the mempool's slot-to-epoch map) is ahead of the
 * epoch the ledger has reached ({@code setLedgerEpochSource}), nothing is signed. Nothing is
 * dropped from the mempool either: the transactions are re-judged after the crossing block.
 *
 * <p>The five probe cases (withdrawal of the pre-RUPD balance, zero withdrawal from an account RUPD
 * credits, delegation to / retirement of / re-registration of a pool POOLREAP removes) are the
 * {@code A_...} and {@code B1..B3_...} tests; the {@code upstream_...} tests are the oracle (what
 * the ticked state says, by bean's own rules given the ticked view).
 */
final class Regression_b22_forge_signs_nothing_until_the_ledger_crosses {

  private static final long EPOCH_LENGTH = 100L;

  /** The epoch the ledger state of the fixture describes. */
  private static final long STATE_EPOCH = 4L;

  private static final long FORGE_EPOCH = STATE_EPOCH + 1;

  /** The first slot of the epoch after {@link #STATE_EPOCH}. */
  private static final long NEXT_EPOCH_SLOT = FORGE_EPOCH * EPOCH_LENGTH;

  /** A later slot of the new epoch. */
  private static final long LATER_SLOT_OF_NEW_EPOCH = NEXT_EPOCH_SLOT + 1;

  /** A slot inside E-1 (no boundary between it and the parent). */
  private static final long LATER_SLOT_OF_PARENT_EPOCH = STATE_EPOCH * EPOCH_LENGTH + 50;

  /** The reward balance of the account in E-1. */
  private static final long X = 700L;

  /** What the reward update credits at the E boundary. */
  private static final long R = 300L;

  private static final long POOL_DEPOSIT = 500L;

  private static final Credential STAKER = Credential.keyHash(MempoolTxs.keyHash(0x77));

  private static final byte[] POOL_HASH = MempoolTxs.keyHash(0x55);

  private static final String POOL_HEX = HexFormat.of().formatHex(POOL_HASH);

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {0x42, 0x32, 0x32, (byte) tag});
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  /** A reward-account view whose balance the test fixes; the tracker's view of the parent. */
  private static final class Rewards implements RewardAccountView {
    private final long balance;

    Rewards(long balance) {
      this.balance = balance;
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      Set<Credential> queried = new LinkedHashSet<>(credentials);
      Map<Credential, Long> registered = new HashMap<>();
      if (queried.contains(STAKER)) {
        registered.put(STAKER, balance);
      }
      return new Accounts(queried, registered, 1L);
    }

    @Override
    public long accountsVersion() {
      return 1L;
    }
  }

  private static byte[] poolRewardAccount() {
    return rewardAccount(Credential.keyHash(POOL_HASH));
  }

  private static byte[] rewardAccount(Credential c) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(c.hash(), 0, account, 1, 28);
    return account;
  }

  /** A transaction over {@code in} (1000 lovelace) with the given withdrawal and certificates. */
  private static Transaction tx(
      int seed, Transaction.Input in, long withdrawn, Certificates certs) {
    List<Transaction.Withdrawal> entries =
        withdrawn < 0
            ? List.of()
            : List.of(new Transaction.Withdrawal(rewardAccount(STAKER), withdrawn));
    long drawn = Math.max(withdrawn, 0);
    return new Transaction(
        id(seed),
        List.of(in),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.noCredential(),
                Transaction.Value.ada(1_000 + drawn))),
        0,
        drawn,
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
        entries,
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Transaction payment(int seed, Transaction.Input in) {
    return tx(seed, in, -1, Certificates.NONE);
  }

  private static Transaction withdrawing(int seed, Transaction.Input in, long amount) {
    return tx(seed, in, amount, Certificates.NONE);
  }

  private static Transaction certifying(int seed, Transaction.Input in, Cert... certs) {
    boolean pool = false;
    for (Cert c : certs) {
      pool |= c instanceof Cert.PoolRegister;
    }
    return tx(seed, in, -1, new Certificates(0, 0, pool, 0, 0, List.of(certs)));
  }

  /**
   * A mempool as the producer holds it in E-1: the tracker (ledger source) is in {@code
   * ledgerEpoch}, the reward accounts are {@code rewards}, and the pool is registered in the
   * certificate state (retiring at E, but still in {@code psStakePools} until POOLREAP).
   *
   * @param ledgerEpoch the epoch the ledger source reports, or {@code null} for no source
   * @param withMap whether the slot-to-epoch map is wired
   */
  private static Mempool mempool(
      Rewards rewards, CertState certState, AtomicLong ledgerEpoch, boolean withMap) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 0; i < 0x30; i++) {
      utxo.put(input(i), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0, 0, POOL_DEPOSIT), -1, 1 << 20);
    mempool.setCertStateSource((credentials, pools) -> certState);
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    if (withMap) {
      mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    }
    mempool.setDRepDelegations(ignored -> true); // WdrlNotDelegatedToDRep is not the subject
    mempool.setRewardAccounts(rewards);
    if (ledgerEpoch != null) {
      mempool.setLedgerEpochSource(ledgerEpoch::get);
    }
    return mempool;
  }

  private static Mempool mempoolInParentEpoch(Rewards rewards, CertState certState) {
    return mempool(rewards, certState, new AtomicLong(STATE_EPOCH), true);
  }

  /** The certificate state of the parent: the staker and the pool are registered. */
  private static CertState parentCerts() {
    return CertState.EMPTY.registerStakeKey(STAKER, 0).registerPool(POOL_HEX, 0);
  }

  /** The certificate state after NEWEPOCH/POOLREAP at the E boundary: the pool is gone. */
  private static CertState tickedCerts() {
    return parentCerts().retirePool(POOL_HEX);
  }

  /** Bean's forge re-check for a block at {@code slot}: the call ProducerWiring makes. */
  private static List<Mempool.Tx> beanForge(Mempool mempool, long slot, List<Mempool.Tx> held) {
    Mempool.ForgeValidationState state = mempool.forgeValidationState(slot);
    assertNotNull(state, "fixture: the forge sources are published");
    return Mempool.retainForgeable(held, held, mempool.rewardAccountsView(), state);
  }

  /**
   * The same re-check with the view a stock node has after the tick: the ledger is in E (the
   * crossing has been applied), the reward accounts and the pool set are the post-boundary ones.
   */
  private static List<Mempool.Tx> tickedForge(
      Mempool mempool,
      RewardAccountView tickedRewards,
      CertState tickedCerts,
      long slot,
      List<Mempool.Tx> held) {
    Mempool.ForgeValidationState s = mempool.forgeValidationState(slot);
    assertNotNull(s);
    Mempool.ForgeValidationState ticked =
        new Mempool.ForgeValidationState(
            s.base(),
            s.pparams(),
            CertStateSource.fixed(tickedCerts),
            s.certStateRequired(),
            s.govState(),
            s.govStateRequired(),
            s.networkId(),
            s.treasury(),
            s.drepDelegations(),
            s.protocolMajor(),
            s.poolVrfKeyHashSource(),
            s.poolBlsKeyHashSource(),
            s.registrationRefusals(),
            s.hardForkBase(),
            s.forgeEpoch(),
            s.enactedGovView(),
            FORGE_EPOCH);
    return Mempool.retainForgeable(held, held, tickedRewards, ticked);
  }

  private static boolean contains(List<Mempool.Tx> txs, Transaction tx) {
    // HC29: a held tx's id is the hash of its body, not the typed fixture's id.
    return txs.stream().anyMatch(t -> Arrays.equals(t.transaction().txId(), MempoolTxs.txId(tx)));
  }

  // ---------------------------------------------------------------------------------------------
  // (A) the reward update
  // ---------------------------------------------------------------------------------------------

  /** Control: the withdrawal of exactly X is admitted in E-1 and forgeable inside E-1. */
  @Test
  void controlA_theWithdrawalIsAdmittedAndForgedAtALaterSlotOfTheParentEpoch() {
    Mempool mempool = mempoolInParentEpoch(new Rewards(X), parentCerts());
    Transaction w = withdrawing(0x01, input(0x01), X);
    assertTrue(mempool.add(held(w)), "fixture: withdrawing exactly X is valid in E-1");

    List<Mempool.Tx> kept = beanForge(mempool, LATER_SLOT_OF_PARENT_EPOCH, List.of(held(w)));

    assertTrue(contains(kept, w), "no boundary between the parent and the slot: forged");
  }

  /**
   * Upstream's verdict at the ticked state (the oracle): the same transaction withdraws X from an
   * account that holds X + R after RUPD, which is {@code IncompleteWithdrawals}. Bean's own rule
   * agrees given the ticked view; it is the forge's INPUT that is the parent's.
   */
  @Test
  void upstream_theTickedStateRefusesTheWithdrawalOfThePreBoundaryBalance() {
    Transaction w = withdrawing(0x02, input(0x02), X);
    RewardAccountView.Accounts ticked = new Rewards(X + R).lookup(Set.of(STAKER));

    assertThrows(
        ValidationException.class,
        () ->
            LedgerValidator.requireWithdrawals(
                w, ticked, LedgerValidator.WithdrawalRule.EXACT_DRAIN));

    Mempool mempool = mempoolInParentEpoch(new Rewards(X), parentCerts());
    assertTrue(mempool.add(held(w)));
    List<Mempool.Tx> keptByTickedView =
        tickedForge(mempool, new Rewards(X + R), parentCerts(), NEXT_EPOCH_SLOT, List.of(held(w)));
    assertEquals(0, keptByTickedView.size(), "given the post-RUPD balance, bean drops it too");
  }

  /**
   * (A) The first slot of E, forged from the E-1 parent whose account still holds X. A stock node
   * ticks first (balance X + R) and refuses the withdrawal of X, so the block would be invalid:
   * nothing is signed, and the mempool keeps the transaction.
   */
  @Test
  void A_withdrawalOfThePreBoundaryBalanceAtTheFirstSlotOfTheNextEpoch_isWithheld() {
    Mempool mempool = mempoolInParentEpoch(new Rewards(X), parentCerts());
    Transaction w = withdrawing(0x03, input(0x03), X);
    assertTrue(mempool.add(held(w)));
    int sizeBefore = mempool.size();

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(w)));

    assertEquals(
        0,
        kept.size(),
        "bean signs a withdrawal of X into the first block of E; the ticked ledger holds X + R"
            + " and refuses it (IncompleteWithdrawals): the block is invalid");
    assertEquals(sizeBefore, mempool.size(), "nothing is dropped from the mempool");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /**
   * (A') The same for an account with balance 0 that the reward update credits: a withdrawal of 0
   * (valid in E-1) is not the balance R afterwards.
   */
  @Test
  void A_zeroWithdrawalFromAnAccountTheRewardUpdateCredits_isWithheld() {
    Mempool mempool = mempoolInParentEpoch(new Rewards(0), parentCerts());
    Transaction w = withdrawing(0x04, input(0x04), 0);
    assertTrue(mempool.add(held(w)), "fixture: a zero withdrawal from an empty account is valid");

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(w)));

    assertEquals(0, kept.size(), "the ticked account holds R > 0, so withdrawing 0 is incomplete");
  }

  // ---------------------------------------------------------------------------------------------
  // (B) the pool retirement (POOLREAP) at the boundary
  // ---------------------------------------------------------------------------------------------

  private static Transaction delegation(int seed, Transaction.Input in) {
    return certifying(seed, in, new Cert.DelegStaking(STAKER, new Cert.Delegatee.Stake(POOL_HASH)));
  }

  private static Transaction secondRetirement(int seed, Transaction.Input in) {
    return certifying(seed, in, new Cert.PoolRetire(POOL_HASH, FORGE_EPOCH + 3));
  }

  private static Transaction reRegistration(int seed, Transaction.Input in) {
    // The wire has no empty reward account (HC29 encodes the certificate): the operator's own.
    return certifying(
        seed,
        in,
        new Cert.PoolRegister(
            POOL_HASH, new byte[32], null, 0L, 0L, 0.0, poolRewardAccount(), List.of(), List.of()));
  }

  /** The three pool-reading kinds, each on its own input. */
  private static List<Transaction> poolReaders() {
    return List.of(
        delegation(0x11, input(0x0a)),
        secondRetirement(0x12, input(0x0b)),
        reRegistration(0x13, input(0x0c)));
  }

  private static Mempool holdingPoolReaders() {
    Mempool mempool = mempoolInParentEpoch(new Rewards(X), parentCerts());
    for (Transaction t : poolReaders()) {
      assertTrue(mempool.add(held(t)), "fixture: valid in E-1, the pool is in psStakePools");
    }
    return mempool;
  }

  private static List<Mempool.Tx> heldPoolReaders() {
    return poolReaders().stream()
        .map(Regression_b22_forge_signs_nothing_until_the_ledger_crosses::held)
        .toList();
  }

  /** Control: the three are forgeable at a later slot of E-1. */
  @Test
  void controlB_thePoolReadersAreForgedAtALaterSlotOfTheParentEpoch() {
    Mempool mempool = holdingPoolReaders();

    List<Mempool.Tx> kept = beanForge(mempool, LATER_SLOT_OF_PARENT_EPOCH, heldPoolReaders());

    assertEquals(3, kept.size());
  }

  /**
   * Upstream's verdict at the ticked state: after POOLREAP the pool is not in {@code psStakePools},
   * so the delegation, the second retirement and (through value conservation, since it is now a
   * first registration owing the deposit) the re-registration are all refused. Bean's own forge
   * re-check, given the ticked certificate state, refuses the re-registration only: it does not
   * judge a delegation to, or a retirement of, an unregistered pool. That is the incompleteness of
   * any per-rule list, and why the owner chose the empty body over one.
   */
  @Test
  void upstream_theTickedStateRefusesTheReRegistration() {
    Mempool mempool = holdingPoolReaders();
    Transaction p = poolReaders().get(2);

    List<Mempool.Tx> kept =
        tickedForge(mempool, new Rewards(X), tickedCerts(), NEXT_EPOCH_SLOT, List.of(held(p)));

    assertEquals(0, kept.size(), "with the pool reaped, a re-registration owes the deposit");
  }

  /** (B1) A delegation to a pool that is reaped at the E boundary. */
  @Test
  void B1_delegationToAPoolReapedAtTheBoundaryAtTheFirstSlotOfTheNextEpoch_isWithheld() {
    Mempool mempool = holdingPoolReaders();
    Transaction d = poolReaders().get(0);

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(d)));

    assertEquals(
        0,
        kept.size(),
        "DelegateeStakePoolNotRegisteredDELEG at the ticked state; bean judges the parent's pools");
  }

  /** (B2) A retirement certificate for a pool reaped at the boundary. */
  @Test
  void B2_retirementOfAPoolReapedAtTheBoundaryAtTheFirstSlotOfTheNextEpoch_isWithheld() {
    Mempool mempool = holdingPoolReaders();
    Transaction r = poolReaders().get(1);

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(r)));

    assertEquals(0, kept.size(), "StakePoolNotRegisteredOnKeyPOOL at the ticked state");
  }

  /**
   * (B3) A re-registration (built in E-1 without a deposit, the pool being registered) of a pool
   * reaped at the boundary is a first registration at the ticked state.
   */
  @Test
  void B3_reRegistrationOfAPoolReapedAtTheBoundaryAtTheFirstSlotOfTheNextEpoch_isWithheld() {
    Mempool mempool = holdingPoolReaders();
    Transaction p = poolReaders().get(2);

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(p)));

    assertEquals(0, kept.size(), "ValueNotConservedUTxO: the deposit is owed after POOLREAP");
  }

  // ---------------------------------------------------------------------------------------------
  // the rule itself: what it covers, what it leaves alone
  // ---------------------------------------------------------------------------------------------

  /**
   * The owner's rule is "nothing is forged", not "the known-bad kinds are dropped": a plain payment
   * waits for the crossing block too. (The probe's version of this test asserted the payment was
   * forged; under the empty-body rule it is not.)
   */
  @Test
  void controlC_aPlainPaymentWaitsOneBlockToo() {
    Mempool mempool = mempoolInParentEpoch(new Rewards(X), parentCerts());
    Transaction pay = payment(0x21, input(0x08));
    assertTrue(mempool.add(held(pay)));
    int sizeBefore = mempool.size();

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(pay)));

    assertEquals(0, kept.size());
    assertEquals(sizeBefore, mempool.size(), "the payment stays in the mempool");
  }

  /**
   * Owner test 2: a later slot of E forges normally once the ledger has crossed. The ledger source
   * moves to E when the crossing block is applied; the post-boundary balance is X + R and the pool
   * is still registered.
   */
  @Test
  void aLaterSlotOfTheNewEpochForgesNormally() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = mempool(new Rewards(X + R), parentCerts(), ledgerEpoch, true);
    Transaction pay = payment(0x31, input(0x14));
    Transaction w = withdrawing(0x32, input(0x15), X + R);
    Transaction d = delegation(0x33, input(0x16));
    List<Mempool.Tx> all = List.of(held(pay), held(w), held(d));
    for (Mempool.Tx t : all) {
      assertTrue(mempool.add(t));
    }
    assertEquals(
        0,
        beanForge(mempool, LATER_SLOT_OF_NEW_EPOCH, all).size(),
        "until the crossing block is applied, nothing is signed in the new epoch");

    ledgerEpoch.set(FORGE_EPOCH); // the crossing block was applied

    assertEquals(3, beanForge(mempool, LATER_SLOT_OF_NEW_EPOCH, all).size());
  }

  /** The relation, not the slot, decides: the first slot of E packs once the ledger is in E. */
  @Test
  void theSameSlotPacksOnceTheLedgerHasCrossed() {
    AtomicLong ledgerEpoch = new AtomicLong(FORGE_EPOCH);
    Mempool mempool = mempool(new Rewards(X), parentCerts(), ledgerEpoch, true);
    Transaction pay = payment(0x41, input(0x17));
    assertTrue(mempool.add(held(pay)));

    List<Mempool.Tx> kept = beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(pay)));

    assertTrue(contains(kept, pay));
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /** Fixture compatibility: with no ledger-epoch source the epoch relation is unknown; pack. */
  @Test
  void withoutALedgerEpochSourceNothingIsEmptied() {
    Mempool mempool = mempool(new Rewards(X), parentCerts(), null, true);
    Transaction pay = payment(0x51, input(0x18));
    assertTrue(mempool.add(held(pay)));

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertNotNull(state);
    assertEquals(-1L, state.ledgerEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(state));
    assertTrue(contains(beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(pay))), pay));
  }

  /** Fixture compatibility: with no slot-to-epoch map the forge epoch is unknown; pack. */
  @Test
  void withoutAnEpochMapNothingIsEmptied() {
    Mempool mempool = mempool(new Rewards(X), parentCerts(), new AtomicLong(STATE_EPOCH), false);
    Transaction pay = payment(0x52, input(0x19));
    assertTrue(mempool.add(held(pay)));

    Mempool.ForgeValidationState state = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertNotNull(state);
    assertEquals(-1L, state.forgeEpoch());
    assertEquals(STATE_EPOCH, state.ledgerEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(state));
    assertTrue(contains(beanForge(mempool, NEXT_EPOCH_SLOT, List.of(held(pay))), pay));
  }

  /** The state carries both epochs and the predicate is the strict relation between them. */
  @Test
  void thePredicateIsTheStrictRelationBetweenTheTwoEpochs() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = mempool(new Rewards(X), parentCerts(), ledgerEpoch, true);
    assertTrue(mempool.add(held(payment(0x61, input(0x1a)))));

    Mempool.ForgeValidationState inParent =
        mempool.forgeValidationState(LATER_SLOT_OF_PARENT_EPOCH);
    assertEquals(STATE_EPOCH, inParent.forgeEpoch());
    assertEquals(STATE_EPOCH, inParent.ledgerEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(inParent), "same epoch: not ahead");

    Mempool.ForgeValidationState ahead = mempool.forgeValidationState(NEXT_EPOCH_SLOT);
    assertEquals(FORGE_EPOCH, ahead.forgeEpoch());
    assertTrue(Mempool.ledgerBoundaryAhead(ahead));
    assertTrue(Mempool.ledgerBoundaryAhead(ahead.under(ahead.pparams(), 10)), "under() keeps it");

    // A ledger AHEAD of the slot (a forge slot behind the applied tip) is not the boundary case.
    ledgerEpoch.set(FORGE_EPOCH + 1);
    assertFalse(Mempool.ledgerBoundaryAhead(mempool.forgeValidationState(NEXT_EPOCH_SLOT)));
    assertFalse(Mempool.ledgerBoundaryAhead(null));
  }

  /** The belt counts once per empty forge, and a forge that packs does not count. */
  @Test
  void theBeltCountsEachEmptyForge() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = mempool(new Rewards(X), parentCerts(), ledgerEpoch, true);
    Transaction pay = payment(0x71, input(0x1b));
    assertTrue(mempool.add(held(pay)));
    List<Mempool.Tx> txs = List.of(held(pay));
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());

    beanForge(mempool, NEXT_EPOCH_SLOT, txs);
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
    beanForge(mempool, NEXT_EPOCH_SLOT + 5, txs);
    assertEquals(2L, mempool.registrationRefusals().boundaryEmptyBodies());

    beanForge(mempool, LATER_SLOT_OF_PARENT_EPOCH, txs); // same epoch: packs, no count
    assertEquals(2L, mempool.registrationRefusals().boundaryEmptyBodies());
  }
}

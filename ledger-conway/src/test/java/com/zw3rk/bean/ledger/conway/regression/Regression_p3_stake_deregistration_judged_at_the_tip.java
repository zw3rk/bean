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
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * P3: a stake deregistration is judged against the registered accounts at the tip, at admission,
 * after every adopted block and before signing.
 *
 * <p>The rule is DELEG's, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-275} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text at the same lines):
 *
 * <pre>{@code
 * ConwayUnRegCert stakeCred sMayRefund -> do
 *   let (mAccountState, newAccounts) = unregisterConwayAccount stakeCred accounts
 *   ...
 *   case mAccountState of
 *     Nothing -> do
 *       failBecause $ injectFailure (StakeKeyNotRegisteredDELEG stakeCred)   -- :274
 * }</pre>
 *
 * and conservation credits no refund for such a credential ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660}, {@code
 * shelleyTotalRefundsTxCerts}: a refund only for a credential this transaction registered, or one
 * {@code lookupDeposit} finds).
 *
 * <p>The mempool judged neither. Its conservation credits {@code keyDeposit} for every tag-1
 * deregistration and the declared refund for every tag-8 one, registered or not, and nothing looked
 * at a held deregistration again after the block that deregistered the same credential.
 */
final class Regression_p3_stake_deregistration_judged_at_the_tip {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 11_000_000L;
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0);

  private static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x33));

  // ---------------------------------------------------------------------------------------------
  // (−) the deregistration the tip no longer allows
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) Held while valid, then another transaction deregisters the credential on chain. Upstream's
   * mempool re-applies the held one to the new tip and gets {@code StakeKeyNotRegisteredDELEG}.
   */
  @Test
  void aHeldDeregistrationIsDroppedOnceTheTipDeregistersThatCredential() {
    Transaction.Input in = input(1);
    TipAccounts tip = new TipAccounts().register(STAKE, 0);
    Mempool mempool = mempool(tip, in);
    assertTrue(mempool.add(held(tag1Unreg(1, in))), "valid while the credential is registered");

    tip.deregister(STAKE); // the chain deregistered it
    mempool.revalidate();

    assertTrue(
        mempool.snapshot().isEmpty(),
        "the account is gone at the tip, so the held deregistration is StakeKeyNotRegisteredDELEG");
  }

  /** (−) The same change of the tip between the last revalidation and the forge. */
  @Test
  void aDeregistrationIsNotPackedOnceTheTipDeregistersThatCredential() {
    Transaction.Input in = input(2);
    TipAccounts tip = new TipAccounts().register(STAKE, 0);
    Mempool mempool = mempool(tip, in);
    assertTrue(mempool.add(held(tag1Unreg(2, in))));
    List<Mempool.Tx> held = mempool.snapshot();

    tip.deregister(STAKE);

    assertTrue(
        Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).isEmpty(),
        "a deregistration of an account the tip does not hold must not be signed into a block");
  }

  /**
   * (−) The deprecated tag-1 form for a credential that was never registered. It carries no refund
   * to bound, and conservation credits {@code keyDeposit} per certificate.
   */
  @Test
  void aTag1DeregistrationOfAnUnregisteredCredentialIsRefusedAtAdmission() {
    Transaction.Input in = input(3);
    Mempool mempool = mempool(new TipAccounts(), in);

    assertFalse(
        mempool.add(held(tag1Unreg(3, in))),
        "no registration locked the deposit this transaction takes out");
  }

  /** (−) The tag-8 form, refunding exactly {@code keyDeposit}: the refund bound lets it through. */
  @Test
  void aTag8DeregistrationOfAnUnregisteredCredentialIsRefusedAtAdmission() {
    Transaction.Input in = input(4);
    Mempool mempool = mempool(new TipAccounts(), in);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            KEY_DEPOSIT,
            List.of(new Cert.UnRegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT))));

    assertFalse(mempool.add(held(tx(4, in, INPUT + KEY_DEPOSIT - FEE, certs))));
  }

  /** (−) Two deregistrations of one credential from different inputs: the second has no account. */
  @Test
  void aSecondDeregistrationBehindAHeldOneIsRefused() {
    Transaction.Input first = input(5);
    Transaction.Input second = input(6);
    Mempool mempool = mempool(new TipAccounts().register(STAKE, 0), first, second);

    assertTrue(mempool.add(held(tag1Unreg(5, first))));
    assertFalse(
        mempool.add(held(tag1Unreg(6, second))),
        "the held deregistration already removed the account the second one names");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) A registered credential, balanced at {@code keyDeposit}: admitted, kept and packed. */
  @Test
  void aDeregistrationOfARegisteredCredentialIsAdmittedKeptAndPacked() {
    Transaction.Input in = input(7);
    TipAccounts tip = new TipAccounts().register(STAKE, 0);
    Mempool mempool = mempool(tip, in);

    assertTrue(mempool.add(held(tag1Unreg(7, in))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "the tip still holds the account");
    assertEquals(
        1, Mempool.retainForgeable(held, held, tip, mempool.forgeValidationState()).size());
  }

  /** (+) Registering and deregistering in one transaction never touches the tip's accounts. */
  @Test
  void registeringAndDeregisteringInOneTransactionIsAdmitted() {
    Transaction.Input in = input(8);
    Mempool mempool = mempool(new TipAccounts(), in);
    Certificates certs =
        new Certificates(
            1,
            1,
            false,
            0,
            0,
            List.of(
                new Cert.RegStaking(STAKE, OptionalLong.empty()),
                new Cert.UnRegStaking(STAKE, OptionalLong.empty())));

    assertTrue(mempool.add(held(tx(8, in, INPUT - FEE, certs))));
  }

  /** (+) A deregistration behind the held registration of the same credential is admitted. */
  @Test
  void aDeregistrationBehindAHeldRegistrationIsAdmitted() {
    Transaction.Input first = input(9);
    Transaction.Input second = input(10);
    Mempool mempool = mempool(new TipAccounts(), first, second);
    Certificates registration =
        new Certificates(
            1, 0, false, 0, 0, List.of(new Cert.RegStaking(STAKE, OptionalLong.empty())));

    assertTrue(mempool.add(held(tx(9, first, INPUT - KEY_DEPOSIT - FEE, registration))));
    assertTrue(
        mempool.add(held(tag1Unreg(10, second))), "the held registration is what it deregisters");
  }

  /**
   * (+) A mempool with no reward-account view wired, and not told to require its parent state,
   * judges nothing new: the rule cannot be evaluated there, and a tool or test fixture keeps
   * accepting what it accepted.
   */
  @Test
  void aMempoolWithoutAccountStateJudgesNothingNew() {
    Transaction.Input in = input(11);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT));
    Mempool unwired = new Mempool(utxo, PP, -1, 1 << 20);

    assertTrue(unwired.add(held(tag1Unreg(11, in))));
  }

  /**
   * (+) A followed block is not judged by this rule. Verdicts on blocks stay logged only, and a
   * tightening there needs a history replay first.
   */
  @Test
  void aFollowedBlockIsNotJudgedByThisRule() {
    Transaction.Input in = input(12);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT));
    LedgerValidator blockPath = new LedgerValidator(utxo, PP);
    blockPath.setRewardAccounts(new TipAccounts());
    ConwayBlockBody.BlockTransaction inBlock =
        new ConwayBlockBody.BlockTransaction(
            tag1Unreg(12, in), filled(10, 0), noWits(), filled(10, 0), null, true);

    blockPath.beginBlock();
    assertDoesNotThrow(() -> blockPath.applyBlockTransaction(inBlock));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /** The registered accounts at the tip, as the test moves them: credential to reward balance. */
  private static final class TipAccounts implements RewardAccountView {
    private final Map<Credential, Long> registered = new HashMap<>();
    private long version;

    TipAccounts register(Credential credential, long balance) {
      registered.put(credential, balance);
      version++;
      return this;
    }

    void deregister(Credential credential) {
      registered.remove(credential);
      version++;
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      Set<Credential> queried = new LinkedHashSet<>(credentials);
      Map<Credential, Long> resolved = new HashMap<>();
      for (Credential credential : queried) {
        if (registered.containsKey(credential)) {
          resolved.put(credential, registered.get(credential));
        }
      }
      return new Accounts(queried, resolved, version);
    }

    @Override
    public long accountsVersion() {
      return version;
    }
  }

  /** A full-validation mempool over {@code inputs}, judging accounts from {@code tip}. */
  private static Mempool mempool(TipAccounts tip, Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(INPUT));
    }
    Mempool mempool = new Mempool(utxo, PP, -1, 1 << 20);
    mempool.setRewardAccounts(tip);
    return mempool;
  }

  /**
   * The deprecated {@code stake_deregistration} (tag 1) of {@link #STAKE}, taking out keyDeposit.
   */
  private static Transaction tag1Unreg(int seed, Transaction.Input in) {
    Certificates certs =
        new Certificates(
            0, 1, false, 0, 0, List.of(new Cert.UnRegStaking(STAKE, OptionalLong.empty())));
    return tx(seed, in, INPUT + KEY_DEPOSIT - FEE, certs);
  }

  private static Transaction tx(int seed, Transaction.Input in, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x03, (byte) seed}),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
        FEE,
        0,
        0,
        certs);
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

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}

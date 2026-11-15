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
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * E10: a registration is judged against what is already registered, in the same transaction and at
 * the tip, at admission, after every adopted block and before signing.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>DELEG, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:236-238} ({@code
 *       ConwayRegCert}) and {@code :296-298} ({@code ConwayRegDelegCert}): {@code
 *       Shelley.checkAccountAlreadyRegistered accounts stakeCred}, which is {@code not
 *       (isAccountRegistered cred accounts) ?!. AccountAlreadyRegistered cred} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:101-109}). The relays' {@code
 *       cardano-ledger-conway-1.22.1.0} spells the same predicate {@code
 *       checkStakeKeyNotRegistered} ({@code Deleg.hs:215-217}, called at {@code :238} and {@code
 *       :298}) and names the failure {@code StakeKeyRegisteredDELEG}: the same verdict, the same
 *       wire tag 2.
 *   <li>GOVCERT, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:210-212}
 *       ({@code ConwayRegDRep}; the relays: {@code :213-215}): {@code Map.notMember cred vsDReps ?!
 *       ConwayDRepAlreadyRegistered}.
 * </ul>
 *
 * <p>The mempool checked the deposit coin of a registration and nothing else. Conservation locks a
 * deposit per registration certificate while the certificate state keeps one deposit per
 * credential, so a repeated registration loses a deposit the chain never accepted in the first
 * place; and a registration that was valid when it was admitted stayed held after another
 * transaction registered the same credential.
 */
final class Regression_e10_repeated_registration_judged_at_the_tip {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 2_000_000_000L;

  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          KEY_DEPOSIT,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT);

  private static final Credential STAKE = Credential.keyHash(MempoolTxs.keyHash(0x33));
  private static final Credential DREP = Credential.keyHash(MempoolTxs.keyHash(0x44));

  // ---------------------------------------------------------------------------------------------
  // (−) stake registrations
  // ---------------------------------------------------------------------------------------------

  /** (−) One credential registered twice by one transaction: the second is already registered. */
  @Test
  void aSecondStakeRegistrationInOneTransactionIsRefused() {
    Transaction.Input in = input(1);
    Tip tip = new Tip();

    assertFalse(
        tip.mempool(in).add(twice(tx(1, in, List.of(regStake(), regStake())))),
        "the first certificate registered the credential the second names");
  }

  /** (−) A registration of a credential the tip already holds. */
  @Test
  void aStakeRegistrationOfARegisteredCredentialIsRefusedAtAdmission() {
    Transaction.Input in = input(2);
    Tip tip = new Tip();
    tip.accounts.put(STAKE, 0L);

    assertFalse(tip.mempool(in).add(held(tx(2, in, List.of(regStake())))));
  }

  /** (−) The delegating form (tag 11) is the same rule. */
  @Test
  void aRegisterAndDelegateOfARegisteredCredentialIsRefusedAtAdmission() {
    Transaction.Input in = input(3);
    Tip tip = new Tip();
    tip.accounts.put(STAKE, 0L);
    Cert regDeleg =
        new Cert.RegDeleg(STAKE, new Cert.Delegatee.Stake(filled(28, 0x77)), KEY_DEPOSIT);

    assertFalse(tip.mempool(in).add(held(tx(3, in, List.of(regDeleg)))));
  }

  /**
   * (−) Held while valid, then another transaction registers the credential on chain. Upstream's
   * mempool re-applies the held one to the new tip and refuses it.
   */
  @Test
  void aHeldStakeRegistrationIsDroppedOnceTheTipRegistersThatCredential() {
    Transaction.Input in = input(4);
    Tip tip = new Tip();
    Mempool mempool = tip.mempool(in);
    assertTrue(mempool.add(held(tx(4, in, List.of(regStake())))), "valid while unregistered");

    tip.accounts.put(STAKE, 0L); // the chain registered it
    mempool.revalidate();

    assertTrue(mempool.snapshot().isEmpty(), "the account exists at the tip now");
  }

  /** (−) The same change of the tip between the last revalidation and the forge. */
  @Test
  void aStakeRegistrationIsNotPackedOnceTheTipRegistersThatCredential() {
    Transaction.Input in = input(5);
    Tip tip = new Tip();
    Mempool mempool = tip.mempool(in);
    assertTrue(mempool.add(held(tx(5, in, List.of(regStake())))));
    List<Mempool.Tx> held = mempool.snapshot();

    tip.accounts.put(STAKE, 0L);

    assertTrue(
        Mempool.retainForgeable(held, held, tip.accountsView(), mempool.forgeValidationState())
            .isEmpty());
  }

  /** (−) Two registrations of one credential from different inputs. */
  @Test
  void aSecondStakeRegistrationBehindAHeldOneIsRefused() {
    Transaction.Input first = input(6);
    Transaction.Input second = input(7);
    Mempool mempool = new Tip().mempool(first, second);

    assertTrue(mempool.add(held(tx(6, first, List.of(regStake())))));
    assertFalse(
        mempool.add(held(tx(7, second, List.of(regStake())))),
        "the held registration already created the account the second one names");
  }

  // ---------------------------------------------------------------------------------------------
  // (−) DRep registrations
  // ---------------------------------------------------------------------------------------------

  /** (−) One DRep registered twice by one transaction. */
  @Test
  void aSecondDRepRegistrationInOneTransactionIsRefused() {
    Transaction.Input in = input(8);

    assertFalse(new Tip().mempool(in).add(twice(tx(8, in, List.of(regDRep(), regDRep())))));
  }

  /** (−) A registration of a DRep the tip already holds. */
  @Test
  void aDRepRegistrationOfARegisteredDRepIsRefusedAtAdmission() {
    Transaction.Input in = input(9);
    Tip tip = new Tip();
    tip.dreps.set(CertState.EMPTY.registerDRep(DREP, DREP_DEPOSIT));

    assertFalse(tip.mempool(in).add(held(tx(9, in, List.of(regDRep())))));
  }

  /** (−) Held while valid, then the chain registers that DRep: dropped, and never packed. */
  @Test
  void aHeldDRepRegistrationIsDroppedOrWithheldOnceTheTipRegistersThatDRep() {
    Transaction.Input in = input(10);
    Tip tip = new Tip();
    Mempool mempool = tip.mempool(in);
    assertTrue(mempool.add(held(tx(10, in, List.of(regDRep())))), "valid while unregistered");
    List<Mempool.Tx> held = mempool.snapshot();

    tip.dreps.set(CertState.EMPTY.registerDRep(DREP, DREP_DEPOSIT));

    assertTrue(
        Mempool.retainForgeable(held, held, tip.accountsView(), mempool.forgeValidationState())
            .isEmpty(),
        "not signed into a block");
    mempool.revalidate();
    assertTrue(mempool.snapshot().isEmpty(), "and dropped by the next revalidation");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) First registrations of a fresh credential and a fresh DRep: admitted, kept, packed. */
  @Test
  void firstRegistrationsAreAdmittedKeptAndPacked() {
    Transaction.Input stakeIn = input(11);
    Transaction.Input drepIn = input(12);
    Tip tip = new Tip();
    Mempool mempool = tip.mempool(stakeIn, drepIn);

    assertTrue(mempool.add(held(tx(11, stakeIn, List.of(regStake())))));
    assertTrue(mempool.add(held(tx(12, drepIn, List.of(regDRep())))));
    mempool.revalidate();
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(2, held.size());
    assertEquals(
        2,
        Mempool.retainForgeable(held, held, tip.accountsView(), mempool.forgeValidationState())
            .size());
  }

  /** (+) Register, deregister and register again in one transaction: each step is valid. */
  @Test
  void registerDeregisterRegisterInOneTransactionIsAdmitted() {
    Transaction.Input stakeIn = input(13);
    Transaction.Input drepIn = input(14);
    Mempool mempool = new Tip().mempool(stakeIn, drepIn);
    Cert unregStake = new Cert.UnRegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT));
    Cert unregDRep = new Cert.UnRegDRep(DREP, DREP_DEPOSIT);

    assertTrue(mempool.add(twice(tx(13, stakeIn, List.of(regStake(), unregStake, regStake())))));
    assertTrue(mempool.add(twice(tx(14, drepIn, List.of(regDRep(), unregDRep, regDRep())))));
  }

  /**
   * (+) A followed block is not judged by this rule. Verdicts on blocks stay logged only, and a
   * tightening there needs a history replay first.
   */
  @Test
  void aFollowedBlockIsNotJudgedByThisRule() {
    Transaction.Input in = input(15);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(INPUT));
    LedgerValidator blockPath = new LedgerValidator(utxo, PP);
    Tip tip = new Tip();
    tip.accounts.put(STAKE, 0L);
    blockPath.setRewardAccounts(tip.accountsView());
    blockPath.setCertState(CertState.EMPTY.registerDRep(DREP, DREP_DEPOSIT));
    ConwayBlockBody.BlockTransaction inBlock =
        new ConwayBlockBody.BlockTransaction(
            tx(15, in, List.of(regStake(), regDRep())),
            filled(10, 0),
            noWits(),
            filled(10, 0),
            null,
            true);

    blockPath.beginBlock();
    assertDoesNotThrow(() -> blockPath.applyBlockTransaction(inBlock));
  }

  // ---------------------------------------------------------------------------------------------
  // fixture
  // ---------------------------------------------------------------------------------------------

  /** The tip as the test moves it: the registered accounts and the registered DReps. */
  private static final class Tip {
    final Map<Credential, Long> accounts = new HashMap<>();
    final AtomicReference<CertState> dreps = new AtomicReference<>(CertState.EMPTY);

    RewardAccountView accountsView() {
      return new RewardAccountView() {
        @Override
        public Accounts lookup(Collection<Credential> credentials) {
          Set<Credential> queried = new LinkedHashSet<>(credentials);
          Map<Credential, Long> resolved = new HashMap<>();
          for (Credential credential : queried) {
            if (accounts.containsKey(credential)) {
              resolved.put(credential, accounts.get(credential));
            }
          }
          return new Accounts(queried, resolved, 0);
        }

        @Override
        public long accountsVersion() {
          return 0;
        }
      };
    }

    /** A full-validation mempool over {@code inputs}, wired to this tip as the node wires it. */
    Mempool mempool(Transaction.Input... inputs) {
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      for (Transaction.Input in : inputs) {
        utxo.put(in, UtxoEntry.ofCoin(INPUT));
      }
      Mempool mempool = new Mempool(utxo, PP, -1, 1 << 20);
      mempool.setRewardAccounts(accountsView());
      mempool.setCertStateSource((credentials, pools) -> dreps.get());
      mempool.requireCertState();
      return mempool;
    }
  }

  private static Cert regStake() {
    return new Cert.RegStaking(STAKE, OptionalLong.of(KEY_DEPOSIT));
  }

  private static Cert regDRep() {
    return new Cert.RegDRep(DREP, DREP_DEPOSIT, Optional.empty());
  }

  /** A transaction carrying {@code certs}, balanced over the deposits and refunds they declare. */
  private static Transaction tx(int seed, Transaction.Input in, List<Cert> certs) {
    long deposits = 0;
    long refunds = 0;
    for (Cert cert : certs) {
      switch (cert) {
        case Cert.RegStaking r -> deposits += r.deposit().orElse(0);
        case Cert.RegDeleg r -> deposits += r.deposit();
        case Cert.RegDRep r -> deposits += r.deposit();
        case Cert.UnRegStaking u -> refunds += u.refund().orElse(0);
        case Cert.UnRegDRep u -> refunds += u.refund();
        default -> throw new IllegalArgumentException("not a certificate of this fixture: " + cert);
      }
    }
    return new Transaction(
        Blake2b.hash256(new byte[] {0x50, 0x10, (byte) seed}),
        List.of(in),
        List.of(
            new Transaction.Output(
                com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(INPUT + refunds - deposits - FEE))),
        FEE,
        0,
        0,
        new Certificates(0, 0, false, deposits, refunds, new ArrayList<>(certs)));
  }

  private static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  /**
   * A transaction naming one certificate twice: the PV 9 decoder refuses its {@code OSet} (two
   * equal items), so it is held undecoded — the typed rules under test see it as built (HC29).
   */
  private static Mempool.Tx twice(Transaction tx) {
    return MempoolTxs.undecoded(tx, new WitnessSet(List.of()));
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

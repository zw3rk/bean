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

package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-11 Phase-1 multi-predicate collection: when a transaction violates several phase-1 rules, the
 * first refusal stays the primary {@link ValidationException#structuredError()} (at {@link
 * ValidationException#allStructuredErrors()}{@code .get(0)}) and every further enforced failure is
 * collected alongside it, so the fixture's expected error matches whichever predicate it names.
 * Upstream accumulates every failure, so the order of two rejections is free; the primary never
 * moves.
 *
 * <p>Fixture coverage:
 *
 * <ul>
 *   <li>{@code 00125} ({@code ConwayWdrlNotDelegatedToDRep} + {@code WithdrawalsNotInRewardsCERTS})
 *       end to end through {@link LedgerValidator#applyTransaction}.
 *   <li>{@code 00124} (invalid arm: {@code InsufficientCollateral} + {@code ValueNotConservedUTxO})
 *       and {@code 00148}/{@code 00150} (per proposal: {@code ProposalReturnAccountDoesNotExist} +
 *       {@code InvalidPrevGovActionId}): the exact primary/secondary pairs, composed through {@link
 *       ValidationException#withAdditionalStructuredErrors}, with the full-path behaviour proven by
 *       {@code :ledger-conway:ndcLedgerReport} ({@code 273 / 277}).
 * </ul>
 *
 * <p>Also pinned: a rejected multi-failure transaction leaves the ledger state bit-for-bit
 * unchanged (snapshot equality, then the next transaction applies, rolls back and reapplies
 * identically); count-only {@code blockMonitored} rules never leak into {@code
 * allStructuredErrors}; and collecting extras never alters {@code getMessage()} (the {@code
 * BlockValidator} substring suppression keeps seeing only the primary).
 */
final class MultiPredicateStsParityTest {

  private static final Credential KEY = Credential.keyHash(filled(28, 0x11));
  private static final Credential DELEGATED = Credential.keyHash(filled(28, 0x33));

  private static final Transaction.Input FIRST = input(0x01);
  private static final Transaction.Input SECOND = input(0x02);
  private static final long FUNDED = 10_000_000L;

  // ---- composition: the exact primary/secondary pairs of 00124, 00125, 00148, 00150 -----------

  @Test
  void invalidArmKeepsInsufficientCollateralFirstAndCollectsValueNotConserved() {
    ConwayApplyTxErr primaryErr = new ConwayApplyTxErr.InsufficientCollateral(5L, 10L);
    ConwayApplyTxErr secondaryErr =
        new ConwayApplyTxErr.ValueNotConserved(0L, MultiAsset.EMPTY, 1L, MultiAsset.EMPTY);
    ValidationException combined =
        new ValidationException("primary refusal", primaryErr)
            .withAdditionalStructuredErrors(List.of(secondaryErr));
    assertSame(primaryErr, combined.allStructuredErrors().get(0), "00124 primary");
    assertEquals(2, combined.allStructuredErrors().size());
    assertSame(secondaryErr, combined.allStructuredErrors().get(1), "00124 secondary");
    assertEquals("primary refusal", combined.getMessage());
    assertSame(primaryErr, combined.structuredError().orElseThrow());
  }

  @Test
  void withdrawalArmKeepsDelegationFailureFirstAndCollectsMissingAccounts() {
    ConwayApplyTxErr primaryErr =
        new ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep(List.of(KEY.hash()));
    ConwayApplyTxErr secondaryErr =
        new ConwayApplyTxErr.WithdrawalsMissingAccounts(
            List.of(new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(rewardAccount(KEY), 0L)));
    ValidationException combined =
        new ValidationException("primary refusal", primaryErr)
            .withAdditionalStructuredErrors(List.of(secondaryErr));
    assertSame(primaryErr, combined.allStructuredErrors().get(0), "00125 primary");
    assertEquals(2, combined.allStructuredErrors().size());
    assertSame(secondaryErr, combined.allStructuredErrors().get(1), "00125 secondary");
    assertEquals("primary refusal", combined.getMessage());
  }

  @Test
  void governanceArmKeepsReturnAccountFailureFirstAndCollectsPrevAction() {
    ConwayApplyTxErr primaryErr =
        new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(rewardAccount(KEY));
    ConwayApplyTxErr secondaryErr =
        new ConwayApplyTxErr.InvalidPrevGovActionId(0, "url", filled(32, 0x77));
    ValidationException combined =
        new ValidationException("primary refusal", primaryErr)
            .withAdditionalStructuredErrors(List.of(secondaryErr));
    assertSame(primaryErr, combined.allStructuredErrors().get(0), "00148/00150 primary");
    assertEquals(2, combined.allStructuredErrors().size());
    assertSame(secondaryErr, combined.allStructuredErrors().get(1), "00148/00150 secondary");
    assertEquals("primary refusal", combined.getMessage());
  }

  @Test
  void collectingNeverDuplicatesThePrimaryInstanceAndKeepsDistinctCopies() {
    ConwayApplyTxErr primaryErr = new ConwayApplyTxErr.InsufficientCollateral(5L, 10L);
    ConwayApplyTxErr equalCopy = new ConwayApplyTxErr.InsufficientCollateral(5L, 10L);
    ValidationException primary = new ValidationException("primary refusal", primaryErr);
    assertEquals(
        1,
        primary.withAdditionalStructuredErrors(List.of(primaryErr)).allStructuredErrors().size(),
        "the exact primary instance is not duplicated");
    assertEquals(
        2,
        primary.withAdditionalStructuredErrors(List.of(equalCopy)).allStructuredErrors().size(),
        "distinct errors are preserved with multiplicity");
    assertEquals(
        List.of(equalCopy),
        new ValidationException("text-only")
            .withAdditionalStructuredErrors(List.of(equalCopy))
            .allStructuredErrors(),
        "no primary: the collected errors stand alone");
  }

  @Test
  void collectingExtrasDoesNotAlterThePrimaryMessage() {
    ValidationException primaryOnly =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithAccounts(Set.of(KEY, DELEGATED))
                    .applyTransaction(withdrawalTx(0x51, FIRST, KEY), wits()));
    ValidationException combined =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithAccounts(Set.of(DELEGATED))
                    .applyTransaction(withdrawalTx(0x51, FIRST, KEY), wits()));
    assertEquals(
        primaryOnly.getMessage(), combined.getMessage(), "BlockValidator sees only the primary");
  }

  // ---- 00125 end to end: unregistered and undelegated withdrawal -------------------------------

  @Test
  void unregisteredAndUndelegatedWithdrawalCollectsBothPredicates() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithAccounts(Set.of(DELEGATED))
                    .applyTransaction(withdrawalTx(0x52, FIRST, KEY), wits()));
    assertTrue(
        rejected.structuredError().orElse(null)
            instanceof ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep,
        "primary stays ConwayWdrlNotDelegatedToDRep: " + rejected.getMessage());
    List<ConwayApplyTxErr> all = rejected.allStructuredErrors();
    assertEquals(2, all.size(), "primary plus the drain failure: " + rejected.getMessage());
    assertTrue(
        all.get(1) instanceof ConwayApplyTxErr.WithdrawalsMissingAccounts,
        "secondary is the drain failure (WithdrawalsNotInRewardsCERTS): " + rejected.getMessage());
  }

  // ---- rejected multi-failure transactions change nothing -------------------------------------

  @Test
  void rejectedMultiFailureLeavesStateUnchangedAndNextTxAppliesRollsBackAndReapplies() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FIRST, UtxoEntry.ofCoin(FUNDED));
    utxo.put(SECOND, UtxoEntry.ofCoin(FUNDED));
    LedgerValidator validator = validatorWithAccounts(Map.of(DELEGATED, 0L), utxo);
    Map<Transaction.Input, UtxoEntry> before = new HashMap<>(utxo);

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(withdrawalTx(0x53, FIRST, KEY), wits()));
    assertEquals(2, rejected.allStructuredErrors().size());
    assertEquals(before, utxo, "a rejected multi-failure transaction applies nothing");
    assertTrue(validator.contains(FIRST));

    Transaction next = withdrawalTx(0x54, FIRST, DELEGATED);
    validator.applyTransaction(next, wits());
    assertFalse(validator.contains(FIRST), "the next transaction still applies");

    Map<Transaction.Input, UtxoEntry> reapplyUtxo = new HashMap<>(before);
    LedgerValidator reapply = validatorWithAccounts(Map.of(DELEGATED, 0L), reapplyUtxo);
    reapply.applyTransaction(next, wits());
    // NB: UtxoEntry.paymentAddress keeps the raw address bytes by identity, so two separate
    // applications never compare equal as whole maps; compare the spent/produced shape instead.
    assertEquals(utxo.keySet(), reapplyUtxo.keySet(), "reapply on the snapshot is identical");
    for (Transaction.Input in : utxo.keySet()) {
      assertEquals(
          utxo.get(in).coin(), reapplyUtxo.get(in).coin(), "reapplied coin matches for " + in);
    }
  }

  // ---- count-only rules never leak -------------------------------------------------------------

  @Test
  void countOnlyMonitoredRulesNeverLeakIntoAllStructuredErrors() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FIRST, UtxoEntry.ofCoin(FUNDED));
    LedgerValidator validator = validatorWithAccounts(Map.of(KEY, 0L, DELEGATED, 0L), utxo);
    // Force the count-only posture explicitly: WITHDRAWALS_DELEGATED is enforced by default.
    validator.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, false);

    Transaction unbalanced = unbalancedTx(0x61, FIRST, KEY);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyBlockTransaction(
                    new ConwayBlockBody.BlockTransaction(
                        unbalanced, filled(20, 0), wits(), filled(10, 0), null, true)));
    assertTrue(
        rejected.structuredError().orElse(null) instanceof ConwayApplyTxErr.ValueNotConserved,
        "the enforced failure is the primary: " + rejected.getMessage());
    assertEquals(
        1,
        rejected.allStructuredErrors().size(),
        "the count-only delegation divergence is counted, not attached: " + rejected.getMessage());
    assertEquals(
        1,
        validator.monitoredDivergenceCount(MonitoredRule.WITHDRAWALS_DELEGATED),
        "the count-only rule still counted its divergence");
    assertTrue(validator.contains(FIRST), "the rejected block transaction applied nothing");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A validator judging withdrawals against {@code registered} zero-balance accounts. */
  private static LedgerValidator validatorWithAccounts(Set<Credential> registered) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FIRST, UtxoEntry.ofCoin(FUNDED));
    utxo.put(SECOND, UtxoEntry.ofCoin(FUNDED));
    Map<Credential, Long> balances = new HashMap<>();
    for (Credential credential : registered) {
      balances.put(credential, 0L);
    }
    return validatorWithAccounts(balances, utxo);
  }

  private static LedgerValidator validatorWithAccounts(
      Map<Credential, Long> balances, Map<Transaction.Input, UtxoEntry> utxo) {
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setProtocolMajor(10);
    validator.setRewardAccounts(accounts(balances));
    validator.setDRepDelegations(DELEGATED::equals);
    return validator;
  }

  /** Spends {@code in}, withdraws 0 from {@code account}'s reward account, pays it all out. */
  private static Transaction withdrawalTx(int id, Transaction.Input in, Credential account) {
    return new Transaction(
        filled(32, id),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(), null, 0),
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount(account), 0)));
  }

  /** Spends {@code in} into an output that exceeds the input: unbalanced by {@code FUNDED}. */
  private static Transaction unbalancedTx(int id, Transaction.Input in, Credential account) {
    return new Transaction(
        filled(32, id),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(2 * FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount(account), 0)));
  }

  private static byte[] rewardAccount(Credential account) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0; // a testnet reward account with a key-hash credential
    System.arraycopy(account.hash(), 0, rewardAccount, 1, 28);
    return rewardAccount;
  }

  private static WitnessSet wits() {
    return new WitnessSet(List.of());
  }

  private static RewardAccountView accounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            Long balance = balances.get(c);
            if (balance != null) {
              resolved.put(c, balance);
            }
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.AccountBalanceIntervals;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PLT5-9: {@code account_balance_intervals} (body key 26) and {@code
 * starting_account_balance_intervals} (key 27) bind an account's balance, and the bound is judged
 * wherever the account state is wired.
 *
 * <p>(-) A balance outside its interval is refused, an interval on an unregistered account is
 * refused, and the interval arithmetic is unsigned: a balance of 0 against a lower bound of 2^63
 * violates the bound. (+) A balance inside its interval validates, and bare unit tests without
 * wired accounts are untouched.
 */
final class Regression_plt5_9_account_balance_intervals_bound {

  private static final long HUGE = Long.MIN_VALUE; // uint64 2^63

  private static byte[] account() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    account[28] = 0x07;
    return account;
  }

  private static Credential credential() {
    return new Credential(false, Arrays.copyOfRange(account(), 1, 29));
  }

  /** Key 26/27 value: a single {@code {account => [lower, upper-or-nil]}} map. */
  private static byte[] intervalsMap(long lower, boolean withUpper, long upper) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeBytes(account());
    w.writeArrayHeader(2).writeUInt(lower);
    if (withUpper) {
      w.writeUInt(upper);
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  private static byte[] bodyWith(long lower, Long balanceUpper, boolean starting) {
    HierarchyWire.Field intervals =
        new HierarchyWire.Field(
            starting ? 27 : 26,
            intervalsMap(lower, balanceUpper != null, balanceUpper == null ? 0 : balanceUpper));
    return HierarchyWire.parentBody(intervals);
  }

  private static RewardAccountView accounts(long balance, boolean registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered && c.equals(credential())) {
            resolved.put(c, balance);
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

  private static void validate(byte[] tx, long balance, boolean registered) {
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    // The pass overlay over exactly the bound account (openAccountsPass would return null: the
    // fixture names no withdrawal or deposit).
    RewardAccountView.Accounts base = accounts(balance, registered).lookup(Set.of(credential()));
    RewardAccountView.Overlay overlay = new RewardAccountView.Overlay(base);
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    DijkstraLedgerValidator validator = HierarchyWire.validator(HierarchyWire.utxo());
    validator.pinAccounts(overlay);
    validator.validate(decoded);
  }

  private static void assertBoundViolated(byte[] tx, long balance, boolean registered) {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validate(tx, balance, registered));
    assertTrue(refused.getMessage().contains("account_balance_intervals"), refused.getMessage());
  }

  @Test
  void balanceBelowUnsignedLowerBoundIsRefused() {
    // (-) balance 0 against lower bound 2^63: unsigned 0 < 2^63 violates the interval (a signed
    // check would accept it).
    assertBoundViolated(signed(bodyWith(HUGE, null, false)), 0L, true);
  }

  @Test
  void unregisteredAccountIsRefused() {
    // (-) an interval on an account the view does not know is refused.
    assertBoundViolated(signed(bodyWith(0L, null, false)), 5L, false);
  }

  @Test
  void startingBoundIsJudgedAgainstOriginalAccounts() {
    // (-) key 27 binds the original balance: 0 against lower bound 2^63 is refused.
    assertBoundViolated(signed(bodyWith(HUGE, null, true)), 0L, true);
  }

  @Test
  void balanceInsideIntervalValidates() {
    // (+) balance 5 in [0, +inf) validates.
    validate(signed(bodyWith(0L, null, false)), 5L, true);
  }

  @Test
  void hugeBalanceAgainstHugeBoundsValidates() {
    // (+) the unsigned arithmetic cuts both ways: 2^63 in [2^63, nil) validates.
    validate(signed(bodyWith(HUGE, null, false)), HUGE, true);
  }

  @Test
  void emptyUnionSkipsTheRule() {
    // (+) a transaction without key 26/27 validates without any account state wired.
    byte[] tx = signed(HierarchyWire.parentBody());
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    DijkstraLedgerValidator validator = HierarchyWire.validator(HierarchyWire.utxo());
    validator.validate(decoded);
  }

  @Test
  void containsIsUnsigned() {
    // Pure unit edge: unsigned magnitude comparison, not signed long comparison.
    AccountBalanceIntervals.Interval lowerBounded =
        AccountBalanceIntervals.Interval.bounded(OptionalLong.of(HUGE), OptionalLong.empty());
    assertFalse(lowerBounded.contains(0L), "0 <u 2^63 violates the lower bound");
    assertTrue(lowerBounded.contains(HUGE), "2^63 satisfies its own lower bound");
    assertTrue(lowerBounded.contains(-1L), "2^64-1 satisfies a 2^63 lower bound");
    AccountBalanceIntervals.Interval upperBounded =
        AccountBalanceIntervals.Interval.bounded(OptionalLong.empty(), OptionalLong.of(5L));
    assertTrue(upperBounded.contains(4L));
    assertFalse(upperBounded.contains(5L), "the upper bound is exclusive");
    assertFalse(upperBounded.contains(-1L), "2^64-1 is not <u 5");
  }
}

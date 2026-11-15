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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HC8: an {@code account_balance_intervals} (key 26/27) account is part of the pass's
 * reward-account union. Upstream resolves the interval against the full account state
 * (cardano-ledger {@code d93c6546} {@code Rules/Entities.hs}, {@code
 * categorizeAccountBalanceIntervals}); bean's pinned pass overlay sees only the accounts its union
 * resolved, and no union builder named an interval account, so a registered account came back
 * "unregistered" whenever the pass was pinned.
 *
 * <p>(-) Before the fix: the union over the interval transaction is empty, and a pass opened over a
 * mixed batch (another transaction's direct deposit) refuses the chain-valid interval transaction
 * as binding an unregistered account. (+) After: the union covers the interval account, the
 * transaction validates, a violated bound is still refused, and a hand-built overlay that omits the
 * account fails loud as a caller bug instead of as a rule verdict.
 */
final class Regression_hc8_interval_accounts_in_pass_union {

  private static byte[] account(int tag) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    account[28] = (byte) tag;
    return account;
  }

  private static Credential credential(int tag) {
    return new Credential(false, Arrays.copyOfRange(account(tag), 1, 29));
  }

  private static final int BOUND = 0x07;
  private static final int PAYEE = 0x09;

  /** A parent whose key 26 binds {@code BOUND}'s balance to {@code [lower, +inf)}. */
  private static DijkstraTx.DecodedTransaction intervalTx(long lower) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeBytes(account(BOUND));
    w.writeArrayHeader(2).writeUInt(lower).writeNull();
    byte[] body = HierarchyWire.parentBody(new HierarchyWire.Field(26, w.toByteArray()));
    return DijkstraTx.decodeTransaction(signed(body), LeiosPrototype.W42);
  }

  /** Another transaction of the pass: a direct deposit into {@code PAYEE} (union-only here). */
  private static DijkstraTx.DecodedTransaction depositTx() {
    byte[] deposits =
        new CborWriter().writeMapHeader(1).writeBytes(account(PAYEE)).writeUInt(1L).toByteArray();
    byte[] body = HierarchyWire.parentBody(new HierarchyWire.Field(25, deposits));
    return DijkstraTx.decodeTransaction(signed(body), LeiosPrototype.W42);
  }

  /** Both accounts registered: {@code BOUND} holds {@code balance}, {@code PAYEE} holds 0. */
  private static RewardAccountView view(long balance) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c.equals(credential(BOUND))) {
            resolved.put(c, balance);
          } else if (c.equals(credential(PAYEE))) {
            resolved.put(c, 0L);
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

  /** The pass union over a mixed batch, exactly as a block / EB-closure driver builds it. */
  private static RewardAccountView.Overlay pass(
      RewardAccountView view, DijkstraTx.DecodedTransaction... batch) {
    List<Transaction> projected = new ArrayList<>();
    for (DijkstraTx.DecodedTransaction tx : batch) {
      projected.addAll(DijkstraLedgerValidator.levelProjections(tx));
    }
    return LedgerValidator.openAccountsPass(view, projected);
  }

  private static void validatePinned(
      DijkstraTx.DecodedTransaction tx, RewardAccountView.Overlay overlay) {
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    DijkstraLedgerValidator validator = HierarchyWire.validator(HierarchyWire.utxo());
    validator.pinAccounts(overlay);
    validator.validate(tx);
  }

  @Test
  void theUnionCoversTheIntervalAccount() {
    // (-) before HC8 the projection carried no interval credential: openAccountsPass returned null.
    RewardAccountView.Overlay overlay = pass(view(5L), intervalTx(0L));
    assertNotNull(overlay, "an interval-only transaction names an account the pass must resolve");
    assertTrue(overlay.covers(credential(BOUND)));
  }

  @Test
  void aMixedPassAcceptsAChainValidInterval() {
    // (-) before HC8: refused as "account_balance_intervals binds an unregistered account".
    DijkstraTx.DecodedTransaction interval = intervalTx(0L);
    validatePinned(interval, pass(view(5L), depositTx(), interval));
  }

  @Test
  void aMixedPassStillRefusesAViolatedBound() {
    // (+) control: the bound is still judged against the resolved balance (5 < 6).
    DijkstraTx.DecodedTransaction interval = intervalTx(6L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validatePinned(interval, pass(view(5L), depositTx(), interval)));
    assertTrue(refused.getMessage().contains("bound violated"), refused.getMessage());
  }

  @Test
  void anOverlayThatOmitsTheAccountFailsLoud() {
    // (+) guard: a hand-built union without the interval account is a caller bug, not a verdict.
    RewardAccountView.Overlay incomplete =
        new RewardAccountView.Overlay(view(5L).lookup(Set.of(credential(PAYEE))));
    assertThrows(IllegalStateException.class, () -> validatePinned(intervalTx(0L), incomplete));
  }

  @Test
  void anUnknownBalanceAbstainsButMembershipStillBinds() {
    // L2 (-): on an epoch-crossing leg judged before the reward payout, the view knows the
    // account's membership but not its amount; the bound abstains (it was judged on the
    // pre-payout balance, either way). (+) membership still binds: an unregistered account is
    // still refused.
    RewardAccountView.Accounts known = view(5L).lookup(Set.of(credential(BOUND)));
    RewardAccountView.Accounts unknown =
        new RewardAccountView.Accounts(
            known.queried(),
            known.registeredBalances(),
            known.version(),
            Set.of(credential(BOUND)));
    validatePinned(intervalTx(6L), new RewardAccountView.Overlay(unknown));
    RewardAccountView.Accounts unregistered =
        new RewardAccountView.Accounts(
            known.queried(), java.util.Map.of(), known.version(), Set.of(credential(BOUND)));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validatePinned(intervalTx(0L), new RewardAccountView.Overlay(unregistered)));
    assertTrue(refused.getMessage().contains("unregistered"), refused.getMessage());
  }
}

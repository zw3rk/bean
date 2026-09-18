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

import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.BALANCE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.altRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.altRewardAccountOnMainnet;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.fundedUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardAccountOnMainnet;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validatorOnNetwork;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withdrawalTx;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 6 — the MEMBERSHIP half of the rule is mode-independent.
 *
 * <p>Both w36 branches route through {@code categorizeWithdrawals} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:231-266} at cardano-ledger {@code
 * 1587f21a7d1306dc590c2749a5c66232ef66aad0}): only the accounts {@code lookupAccount} resolves
 * reach the drain / exceed test, and the rest land in the <em>missing</em> map. So relaxing the
 * amount test must not change what happens to an account the ledger does not hold.
 *
 * <p><b>One upstream detail bean reaches by a different route</b>, deliberately left as it is
 * (finding 2 spec §2.7): upstream's {@code lookupAccount} also returns {@code Nothing} when the
 * account address carries the wrong network id (Account.hs:263-265), so upstream routes a
 * foreign-network withdrawal into the missing map. Bean derives the credential from the 28-byte
 * hash alone ({@code Addresses.rewardAccountCredential}) and catches the network discrimination in
 * the separate {@code requireNetwork} rule. A genuinely foreign account is therefore reported
 * missing (its hash is not in the local account set — the first two cases below), while an account
 * whose hash IS locally registered but is addressed on another network is reported {@code
 * WrongNetwork} (the third case). Both verdicts are mode-independent, which is what this change
 * has to preserve; making the classification byte-faithful to upstream is a separate,
 * pre-existing gap.
 */
final class Regression_w36_missing_account_both_modes {

  private static final long DECLARED = BALANCE - 40_000L;

  @Test
  void anUnregisteredCredentialIsMissingUnderBothGenerations() {
    byte[] input = filled(32, 0xB1);
    byte[] tx = withdrawalTx(input, altRewardAccount(), DECLARED);

    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      ValidationException rejected =
          assertThrows(
              ValidationException.class,
              () ->
                  validator(
                          fundedUtxo(input),
                          registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                      .validate(decode(tx, prototype)),
              "an unregistered account is rejected under " + prototype);
      assertInstanceOf(
          ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
          rejected.structuredError().orElseThrow(),
          "membership is decided before the amount test, in both modes (" + prototype + ")");
    }
  }

  @Test
  void aForeignNetworkAccountIsMissingUnderBothGenerations() {
    byte[] input = filled(32, 0xB2);
    byte[] tx = withdrawalTx(input, altRewardAccountOnMainnet(), DECLARED);

    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      ValidationException rejected =
          assertThrows(
              ValidationException.class,
              () ->
                  validator(
                          fundedUtxo(input),
                          registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                      .validate(decode(tx, prototype)),
              "an account on another network is rejected under " + prototype);
      assertInstanceOf(
          ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
          rejected.structuredError().orElseThrow(),
          "the header nibble must not change the classification (" + prototype + ")");
    }
  }

  @Test
  void aRegisteredHashAddressedOnTheWrongNetworkIsRejectedUnderBothGenerations() {
    byte[] input = filled(32, 0xB3);
    // An EXACT drain, so the amount test passes in BOTH modes and the network rule is what decides
    // — a partial amount here would be IncompleteWithdrawals under w35 and measure nothing.
    byte[] tx = withdrawalTx(input, keyRewardAccountOnMainnet(), BALANCE);

    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      ValidationException rejected =
          assertThrows(
              ValidationException.class,
              () ->
                  validatorOnNetwork(
                          fundedUtxo(input),
                          registeredAccounts(Map.of(keyRewardCredential(), BALANCE)),
                          0)
                      .validate(decode(tx, prototype)),
              "permitting partial withdrawals must not smuggle a cross-network one through ("
                  + prototype
                  + ")");
      // requireNetwork's withdrawal branch carries no structured ConwayApplyTxErr today (only its
      // output and collateral-return branches do) — a separate, pre-existing reject-fidelity gap.
      // The reason string is what is available, and the verdict is what this test is about.
      assertTrue(
          rejected.getMessage().contains("withdrawal reward account on wrong network"),
          "bean discriminates the network in requireNetwork, which this change leaves alone ("
              + prototype
              + "): "
              + rejected.getMessage());
    }
  }
}

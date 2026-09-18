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
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.fundedUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.keyRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withdrawalTx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 2, test 1 — under {@code prototype-2026w36} a script-free transaction may withdraw
 * <b>part</b> of a reward account's balance.
 *
 * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0} moved the withdrawal check out
 * of Dijkstra's LEDGER rule into the new ENTITIES rule ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:288}, {@code validateWithdrawals
 * legacyMode network withdrawals accounts}). The exact-drain predicate {@code
 * withdrawalsThatDoNotDrainAccounts} now survives only on the {@code legacyMode} branch (:59-66);
 * every other transaction is judged by {@code withdrawalsThatExceedAccountBalance} (:67-73), i.e.
 * {@code declared <= balance} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:219-229}).
 *
 * <p>{@code legacyMode} is {@code dsattPlutusLegacyMode = not $ Set.null $ Set.filter (<= PlutusV3)
 * languagesUsed} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:156}) over the
 * <em>needed and resolved</em> Plutus scripts — so a script-free transaction is NON-legacy.
 *
 * <p><b>Teeth:</b> restore the unconditional {@code w.coin() != balance} test in {@code
 * LedgerValidator.requireWithdrawals} and this fails with {@code IncompleteWithdrawals}.
 */
final class Regression_w36_partial_withdrawal_valid {

  private static final byte[] INPUT = filled(32, 0xA1);
  private static final long DECLARED = BALANCE - 40_000L;

  @Test
  void aPartialWithdrawalIsValidUnderW36() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), DECLARED);
    assertDoesNotThrow(
        () ->
            validator(
                    fundedUtxo(INPUT), registeredAccounts(Map.of(keyRewardCredential(), BALANCE)))
                .validate(decode(tx, LeiosPrototype.W36)),
        "w36 judges a script-free withdrawal by declared <= balance (Entities.hs:288 non-legacy"
            + " branch), so a partial drain must be accepted");
  }

  @Test
  void thePassOverlayIsLeftHoldingTheRemainder() {
    byte[] tx = withdrawalTx(INPUT, keyRewardAccount(), DECLARED);
    DijkstraLedgerValidator validator =
        validator(fundedUtxo(INPUT), registeredAccounts(Map.of(keyRewardCredential(), BALANCE)));
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(keyRewardCredential(), BALANCE)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(tx, LeiosPrototype.W36))));
    pass.setWithdrawalPrototype(LeiosPrototype.W36);
    validator.pinAccounts(pass);

    assertDoesNotThrow(() -> validator.validate(decode(tx, LeiosPrototype.W36)));

    assertEquals(
        BALANCE - DECLARED,
        pass.balanceOf(keyRewardCredential()),
        "upstream applyWithdrawals SUBTRACTS the declared amount (Account.hs:284-292); zeroing the"
            + " account manufactures an understated balance for the next transaction");
  }
}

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
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.Ws58ChainFixtures.DEPOSIT;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.Ws58ChainFixtures.WITHDRAWAL;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS58 item 1. σ never applied an ENACTED TreasuryWithdrawals: {@code
 * applyEnactedTreasuryWithdrawals} had callers only on the offline accounting projection, and the
 * boundary tick left it out ("a pre-existing gap, tracked separately"). Upstream EPOCH credits each
 * registered account and debits the treasury by the credited total ({@code
 * applyEnactedWithdrawals}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Epoch.hs:213-246,303-304}). The account's balance stayed short, so its later full
 * withdrawal — the only amount upstream accepts ({@code testIncompleteAndMissingWithdrawals},
 * {@code Conway/Rules/Ledger.hs:402}) — failed σ's drain rule, which the block validator and the
 * mempool enforce.
 *
 * <p>Real instance: none on preview or preprod (Koios {@code proposal_list}, 2026-09-30); 70 on
 * mainnet since epoch 571, 804 427 136 ADA in all, the last entering epoch 650 (120 000 000 ADA to
 * {@code stake1784sdxt6…}), every target later drained in full.
 *
 * <p>(+) After PW enacts, the return account holds the withdrawal and the treasury is short by it;
 * the next freeze's RATIFY treasury is σ's, not debited twice; a transaction that drains the
 * account passes the drain rule and σ's fold does not clamp.
 */
final class Regression_ws58_sigma_applies_the_enacted_treasury_withdrawal {

  @Test
  void theEnactedWithdrawalReachesTheAccountAndLeavesTheTreasury(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    LedgerState sigma = node.sigma().ledgerState();
    long treasuryBefore = sigma.pots().map(Pots::treasury).orElseThrow();
    long balanceBefore = sigma.rewardBalanceOf(RETURN_CRED);

    Ws58ChainFixtures.apply(node.sink(), ENACTING_BLOCK); // enters epoch 2: P1 and PW enact
    long balance = sigma.rewardBalanceOf(RETURN_CRED);
    long treasury = sigma.pots().map(Pots::treasury).orElseThrow();
    assertEquals(
        balanceBefore + 2 * DEPOSIT + WITHDRAWAL,
        balance,
        "P1's and PW's deposits and PW's withdrawal reach the registered account");
    assertEquals(treasuryBefore - WITHDRAWAL, treasury, "the treasury pays the withdrawal");

    LedgerPoint at = Ws58ChainFixtures.point(ENACTING_BLOCK);
    var freeze =
        PulserFreezeSidecarCodec.decode(
            node.monitor().exportPulserSidecar(Point.at(at.slot(), at.hash())).orElseThrow());
    assertEquals(
        treasury,
        freeze.inputs().treasury(),
        "the next boundary's RATIFY bounds withdrawals by σ's treasury, debited once");

    byte[] drain =
        Ws58ChainFixtures.txBody(1)
            .writeUInt(5) // withdrawals
            .writeMapHeader(1)
            .writeBytes(Ws58ChainFixtures.rewardAccount())
            .writeUInt(balance)
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(drain);
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireWithdrawals(
                tx,
                node.sigma().lookup(List.of(RETURN_CRED)),
                LedgerValidator.WithdrawalRule.EXACT_DRAIN),
        "the full withdrawal drains the account exactly");
    long overdrawn = sigma.withdrawalOverdrawals();
    node.sink()
        .applyBlock(
            new LedgerPoint(at.slot() + 2, Ws39SettledFixtures.hashFor(400)),
            Ws58ChainFixtures.block(new byte[][] {drain}));
    assertEquals(0L, sigma.rewardBalanceOf(RETURN_CRED), "drained");
    assertEquals(overdrawn, sigma.withdrawalOverdrawals(), "σ's fold did not clamp it");
    assertTrue(node.sigma().sigmaFoldCensus().clean(), "σ is not quarantined");
  }
}

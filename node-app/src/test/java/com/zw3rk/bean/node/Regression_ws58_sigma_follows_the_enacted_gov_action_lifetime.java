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
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTED_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.GENESIS_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_REMOVED_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.RETURN_CRED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS58 item 2. σ's {@code govActionLifetime} was seeded once (from the snapshot's pparams or from
 * conway-genesis) and never followed an enacted ParameterChange, while the governance tracker reads
 * the enacted lifetime. A proposal tabled after such an enactment then carried two different expiry
 * epochs: governance (and RATIFY) removed it at one boundary, σ returned its deposit at another.
 *
 * <p>Upstream sets {@code gasExpiresAfter = curEpoch + govActionLifetime} from the LEDGER
 * environment's pparams (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:417,562}),
 * which are the pparams the boundary put in force ({@code Conway/Rules/Epoch.hs:327}).
 *
 * <p>The node is the production from-genesis wiring ({@link Ws58ChainFixtures#boot}). (+) After P1
 * enacts {@code govActionLifetime = 3}, σ and governance give PX the same expiry, 2 + 3, and σ
 * returns PX's deposit at the boundary governance removes it. (−) An enactment that does not touch
 * the lifetime leaves σ's alone.
 */
final class Regression_ws58_sigma_follows_the_enacted_gov_action_lifetime {

  @Test
  void aProposalTabledAfterTheEnactmentExpiresTogetherInSigmaAndGovernance(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerState sigma = node.sigma().ledgerState();
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    assertEquals(GENESIS_LIFETIME, sigma.govActionLifetime(), "before the enactment");

    Ws58ChainFixtures.apply(node.sink(), ENACTING_BLOCK);
    assertEquals(
        ENACTED_LIFETIME,
        sigma.govActionLifetime(),
        "the boundary into epoch 2 put P1's govActionLifetime in force");

    Ws58ChainFixtures.apply(node.sink(), PX_BLOCK);
    GovState.ProposalMeta meta = gov.govState().proposalMeta(PX).orElseThrow();
    assertEquals(2 + ENACTED_LIFETIME, meta.expiresAfter(), "fixture: governance follows");
    assertEquals(
        meta.expiresAfter(),
        sigma.proposalDeposits().get(PX).expiresAfter(),
        "σ tracks PX's deposit with the expiry governance gave PX");

    for (int i = PX_BLOCK + 1; i < PX_REMOVED_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    assertTrue(gov.govState().tabledProposals().containsKey(PX), "PX still tabled in epoch 6");
    assertTrue(sigma.proposalDeposits().containsKey(PX), "and its deposit still held");
    long before = sigma.rewardBalanceOf(RETURN_CRED);

    Ws58ChainFixtures.apply(node.sink(), PX_REMOVED_BLOCK);
    assertFalse(gov.govState().tabledProposals().containsKey(PX), "RATIFY removed PX entering 7");
    assertFalse(sigma.proposalDeposits().containsKey(PX), "σ returned PX's deposit at the same");
    assertEquals(
        before + DEPOSIT, sigma.rewardBalanceOf(RETURN_CRED), "to the registered return account");
    assertTrue(node.sigma().sigmaFoldCensus().clean(), "σ is not quarantined");
  }

  @Test
  void anEnactmentThatDoesNotTouchTheLifetimeLeavesSigmasAlone(@TempDir Path dir) {
    // WS56's chain enacts a govActionDeposit change (P1) and a hard fork (P5), no lifetime change.
    try (var full = Ws56GenesisChainFixtures.chain(dir.resolve("full"));
        var empty = Ws56GenesisChainFixtures.chain(dir.resolve("empty"), 0)) {
      Ws56GenesisChainFixtures.Node node =
          Ws56GenesisChainFixtures.boot(
              empty,
              com.zw3rk.bean.storage.CollateralFeeStore.inMemory(),
              null,
              dir.resolve("scratch"),
              null);
      for (int i = 0; i < Ws56GenesisChainFixtures.SLOTS.length; i++) {
        var p = Ws39SettledFixtures.point(full, i);
        node.sink().applyBlock(p, full.get(p.hash()).orElseThrow().body());
      }
      assertTrue(
          node.updates().stream().anyMatch(u -> u.startsWith("3:") && u.length() > 2),
          "fixture: a parameter change was enacted");
      assertEquals(100L, node.sigma().ledgerState().govActionLifetime());
    }
  }
}

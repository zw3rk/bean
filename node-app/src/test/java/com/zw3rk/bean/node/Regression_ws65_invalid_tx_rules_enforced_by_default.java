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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS65 addendum (2026-10-01): {@link MonitoredRule#INVALID_TX_RULES} is now enforced on the block
 * path <b>without any property set</b> — the owner-decision flip from ISVALID-ENFORCE. The fixture
 * mirrors {@code
 * Regression_isvalid_gaps_invalid_tx_utxo_rules#aChainInvalidTxThatDoesNotBalanceIsCountedAndForfeitsItsCollateral}
 * (a chain-invalid transaction whose regular output exceeds its regular input by 1 lovelace — value
 * conservation, which upstream runs on the invalid branch too), built at the {@link BlockValidator}
 * layer so the structured rejection line (WS64) is observable end-to-end.
 */
final class Regression_ws65_invalid_tx_rules_enforced_by_default {

  private static final long FUNDED = 12_000_000L;
  private static final long COLLATERAL_COIN = 5_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  /** A chain-INVALID tx spending {@code spent}, paying out {@code FUNDED + 1} (unbalanced). */
  private static ConwayBlockBody.BlockTransaction unbalancedInvalidTx(
      int id, Transaction.Input spent, Transaction.Input collateral) {
    Transaction tx =
        new Transaction(
            filled(32, id),
            List.of(spent),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED + 1))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
  }

  private static ProtocolParams pparams() {
    return new ProtocolParams(
        0,
        0,
        2_000_000L,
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
        null,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        18);
  }

  private static BlockValidator validatorOver(
      Transaction.Input spent, Transaction.Input collateral) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(FUNDED));
    utxo.put(collateral, UtxoEntry.ofCoin(COLLATERAL_COIN));
    BlockValidator validator = new BlockValidator(utxo, pparams(), -1, true);
    // The fixture's is_valid=false transaction carries no script, which the script-purpose plan
    // refuses on its own (E2); these tests are about INVALID_TX_RULES, so the plan is off.
    validator.setScriptPlanEnforce(false);
    return validator;
  }

  @Test
  void theBlockPathRejectsAnUnbalancedInvalidTxWithNoPropertySet() {
    assertNull(
        System.getProperty(MonitoredRule.INVALID_TX_RULES.property()),
        "this test proves the DEFAULT, not an opt-in — no property may be set");
    Transaction.Input spent = input(0x01);
    Transaction.Input collateral = input(0x02);
    BlockValidator v = validatorOver(spent, collateral);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(unbalancedInvalidTx(0x5B, spent, collateral)));

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.check(10, filled(32, 0x77), body));
    assertEquals(MonitoredRule.INVALID_TX_RULES.name(), v.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains("cause=" + MonitoredRule.INVALID_TX_RULES.name()),
        rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("-D" + MonitoredRule.INVALID_TX_RULES.property()),
        rejected.getMessage());
  }

  @Test
  void theKillSwitchStillRevertsToCountOnly() {
    String property = MonitoredRule.INVALID_TX_RULES.property();
    System.setProperty(property, "false");
    try {
      Transaction.Input spent = input(0x03);
      Transaction.Input collateral = input(0x04);
      BlockValidator v = validatorOver(spent, collateral);
      ConwayBlockBody body =
          new ConwayBlockBody(List.of(unbalancedInvalidTx(0x5C, spent, collateral)));
      assertTrue(
          v.check(10, filled(32, 0x78), body),
          "monitor-only: the per-rule switch is off, so the violation never reaches"
              + " BlockValidator's own divergence list (it is counted inside LedgerValidator)");
      assertEquals(
          1,
          v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES),
          "but it is still counted, via absorbMonitored");
    } finally {
      System.clearProperty(property);
    }
  }
}

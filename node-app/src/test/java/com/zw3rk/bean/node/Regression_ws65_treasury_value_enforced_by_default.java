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
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * WS65 addendum (2026-10-01): {@link MonitoredRule#TREASURY_VALUE} is now enforced on the block
 * path <b>without any property set</b> — the owner-decision flip from ISVALID-ENFORCE. Unlike
 * {@code
 * Regression_ws64_block_validator_rejection_cause#anEnforcedMonitoredRuleNamesItselfAsTheCause},
 * which proves the wiring by setting {@code -Dcardano.bean.treasuryValue.blockEnforce=true}
 * explicitly, this test sets <b>no</b> property at all: the rejection below is produced by the new
 * default, not an opt-in. The companion test proves the kill-switch (explicit {@code =false}) still
 * reverts to count-only, exactly as before the flip.
 */
final class Regression_ws65_treasury_value_enforced_by_default {

  private static final long TREASURY = 1_500_000_000_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  /** A block declaring {@code TREASURY - 1} against a live treasury of {@link #TREASURY}. */
  private static ConwayBlockBody mismatchedTreasuryBody(Transaction.Input spent) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5A),
            List.of(spent),
            List.of(out(10_000_000L)),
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
            TREASURY - 1, // declares the WRONG treasury
            List.of(),
            List.of());
    return new ConwayBlockBody(List.of(blockTx(tx)));
  }

  private static BlockValidator validatorOver(Transaction.Input spent) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(10_000_000L));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setTreasury(epoch -> OptionalLong.of(TREASURY));
    v.setEpochOfSlot(slot -> 0L);
    return v;
  }

  @Test
  void theBlockPathRejectsATreasuryMismatchWithNoPropertySet() {
    assertNull(
        System.getProperty(MonitoredRule.TREASURY_VALUE.property()),
        "this test proves the DEFAULT, not an opt-in — no property may be set");
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    BlockValidator v = validatorOver(spent);
    ConwayBlockBody body = mismatchedTreasuryBody(spent);

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.check(10, filled(32, 0x77), body));
    assertEquals(MonitoredRule.TREASURY_VALUE.name(), v.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains("cause=" + MonitoredRule.TREASURY_VALUE.name()),
        rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("-D" + MonitoredRule.TREASURY_VALUE.property()),
        rejected.getMessage());
  }

  @Test
  void theKillSwitchStillRevertsToCountOnly() {
    String property = MonitoredRule.TREASURY_VALUE.property();
    System.setProperty(property, "false");
    try {
      Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
      BlockValidator v = validatorOver(spent);
      ConwayBlockBody body = mismatchedTreasuryBody(spent);
      assertTrue(
          v.check(10, filled(32, 0x78), body),
          "monitor-only: the per-rule switch is off, so the mismatch never reaches"
              + " BlockValidator's own divergence list (it is counted inside LedgerValidator)");
      assertEquals(
          1,
          v.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE),
          "but it is still counted, via absorbMonitored");
    } finally {
      System.clearProperty(property);
    }
  }
}

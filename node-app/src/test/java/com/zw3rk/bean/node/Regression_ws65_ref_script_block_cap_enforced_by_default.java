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
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS65 addendum (2026-10-01): {@link MonitoredRule#REF_SCRIPT_BLOCK_CAP} is now enforced on the
 * block path <b>without any property set</b> — the owner-decision flip from ISVALID-ENFORCE.
 *
 * <p>The fixture spends {@link #TX_COUNT} distinct inputs, each referencing its own distinct {@link
 * #PER_TX_REF_SCRIPT} byte reference script — under {@link
 * LedgerValidator#MAX_REF_SCRIPT_SIZE_PER_TX} (204 800 bytes) so the always-on, per-transaction
 * baseline cap never fires — but the block's six of them together exceed {@link
 * LedgerValidator#MAX_REF_SCRIPT_SIZE_PER_BLOCK} (1 048 576 bytes), isolating {@link
 * MonitoredRule#REF_SCRIPT_BLOCK_CAP} as the only rule a disagreement can come from. Built at the
 * {@link BlockValidator} layer so the structured rejection line (WS64) is observable end-to-end.
 */
final class Regression_ws65_ref_script_block_cap_enforced_by_default {

  private static final int PER_TX_REF_SCRIPT = 200_000; // < 204_800 (the per-tx cap)
  private static final int TX_COUNT = 6; // 6 * 200_000 = 1_200_000 > 1_048_576 (the block cap)

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  /** Spends {@code spent} (1 lovelace) and pays it straight back out — value-conserving. */
  private static Transaction tx(int id, Transaction.Input spent, Transaction.Input heavy) {
    return new Transaction(
        filled(32, id),
        List.of(spent),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(1))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(heavy),
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  private static BlockValidator validator(Map<Transaction.Input, UtxoEntry> utxo) {
    BlockValidator v = new BlockValidator(utxo, null, -1, true);
    v.setEnactedProtocolMajor(() -> 10);
    return v;
  }

  /** {@link #TX_COUNT} transactions, each spending its own input and referencing its own heavy. */
  private static ConwayBlockBody overTheBlockCapBody(
      Map<Transaction.Input, UtxoEntry> utxo, int idBase) {
    List<ConwayBlockBody.BlockTransaction> txs = new ArrayList<>();
    for (int i = 0; i < TX_COUNT; i++) {
      Transaction.Input spent = input(idBase + 2 * i);
      Transaction.Input heavy = input(idBase + 2 * i + 1);
      utxo.put(spent, UtxoEntry.ofCoin(1));
      utxo.put(heavy, new UtxoEntry(1, null, MultiAsset.EMPTY, PER_TX_REF_SCRIPT));
      txs.add(blockTx(tx(idBase + i, spent, heavy)));
    }
    return new ConwayBlockBody(txs);
  }

  @Test
  void theBlockPathRejectsSixReferenceScriptsOverTheBlockCapWithNoPropertySet() {
    assertNull(
        System.getProperty(MonitoredRule.REF_SCRIPT_BLOCK_CAP.property()),
        "this test proves the DEFAULT, not an opt-in — no property may be set");
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    ConwayBlockBody body = overTheBlockCapBody(utxo, 0x10);
    BlockValidator v = validator(utxo);

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.check(10, filled(32, 0x77), body));
    assertEquals(MonitoredRule.REF_SCRIPT_BLOCK_CAP.name(), v.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains("cause=" + MonitoredRule.REF_SCRIPT_BLOCK_CAP.name()),
        rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("-D" + MonitoredRule.REF_SCRIPT_BLOCK_CAP.property()),
        rejected.getMessage());
  }

  @Test
  void theKillSwitchStillRevertsToCountOnly() {
    String property = MonitoredRule.REF_SCRIPT_BLOCK_CAP.property();
    System.setProperty(property, "false");
    try {
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      ConwayBlockBody body = overTheBlockCapBody(utxo, 0x40);
      BlockValidator v = validator(utxo);
      assertTrue(
          v.check(10, filled(32, 0x78), body),
          "monitor-only: the per-rule switch is off, so the violation never reaches"
              + " BlockValidator's own divergence list (it is counted inside LedgerValidator)");
      assertEquals(
          1,
          v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP),
          "but it is still counted, via absorbMonitored");
    } finally {
      System.clearProperty(property);
    }
  }
}

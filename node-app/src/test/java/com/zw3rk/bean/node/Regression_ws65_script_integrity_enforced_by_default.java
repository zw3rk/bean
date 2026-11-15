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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS65 addendum (2026-10-01): L-SDH's {@code scriptIntegrity.blockEnforce} is now enforced on the
 * block path <b>without any property set</b> — the owner-decision flip from L-SDH-BLOCKENFORCE. The
 * fixture is {@code Regression_l_sdh_script_data_hash}'s {@code blockTx(null)} (a chain-invalid
 * transaction carrying a supplemental datum with NO {@code script_data_hash} at all, key 11
 * absent), built at the {@link BlockValidator} layer so the structured rejection line (WS64) is
 * observable end-to-end.
 */
final class Regression_ws65_script_integrity_enforced_by_default {

  private static final byte[] SPEND_INPUT_ID = filled(32, 0x01);
  private static final byte[] COLLATERAL_INPUT_ID = filled(32, 0x02);

  /** One supplemental datum: the integer 42 (tag 258 definite-set wrapper, as upstream encodes). */
  private static final byte[] DATUMS =
      new CborWriter().writeTag(258).writeArrayHeader(1).writeUInt(42).toByteArray();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A chain-invalid transaction carrying {@link #DATUMS} and the given key 11 (or none, if null).
   */
  private static ConwayBlockBody body(byte[] key11) {
    CborWriter w = new CborWriter().writeMapHeader(key11 == null ? 4 : 5);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(SPEND_INPUT_ID).writeUInt(0);
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(900_000);
    w.writeUInt(2).writeUInt(100_000);
    if (key11 != null) {
      w.writeUInt(11).writeBytes(key11);
    }
    w.writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_INPUT_ID)
        .writeUInt(0);
    byte[] txBody = w.toByteArray();
    byte[] wits =
        new CborWriter().writeMapHeader(1).writeUInt(4).writeEncoded(DATUMS).toByteArray();
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(txBody).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray()); // tx 0 invalid
    return ConwayBlockBody.decode(segments);
  }

  private static BlockValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(SPEND_INPUT_ID, 0), UtxoEntry.ofCoin(1_000_000));
    utxo.put(new Transaction.Input(COLLATERAL_INPUT_ID, 0), UtxoEntry.ofCoin(5_000_000));
    BlockValidator validator = new BlockValidator(utxo, null, -1, true);
    // The fixture carries a datum no output or reference input names, which the script-purpose
    // plan refuses on its own (E2); these tests are about script_data_hash, so the plan is off.
    validator.setScriptPlanEnforce(false);
    return validator;
  }

  @Test
  void theBlockPathRejectsAnAbsentScriptDataHashWithNoPropertySet() {
    assertNull(
        System.getProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE),
        "this test proves the DEFAULT, not an opt-in — no property may be set");
    BlockValidator v = validator();
    ConwayBlockBody body = body(null);

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> v.check(10, filled(32, 0x77), body));
    assertEquals(LedgerValidator.SCRIPT_INTEGRITY_CAUSE, v.lastRejectionCause().orElseThrow());
    assertTrue(
        rejected.getMessage().contains("cause=" + LedgerValidator.SCRIPT_INTEGRITY_CAUSE),
        rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("-D" + LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE),
        rejected.getMessage());
  }

  @Test
  void theKillSwitchStillRevertsToCountOnly() {
    String property = LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE;
    System.setProperty(property, "false");
    try {
      BlockValidator v = validator();
      ConwayBlockBody body = body(null);
      assertTrue(
          v.check(10, filled(32, 0x78), body),
          "monitor-only: the per-rule switch is off, so the mismatch never reaches"
              + " BlockValidator's own divergence list (it is counted inside LedgerValidator)");
      assertEquals(1, v.scriptIntegrityDivergenceCount(), "but it is still counted");
    } finally {
      System.clearProperty(property);
    }
  }
}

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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 after the SCRIPT_WELL_FORMED graduation (44aaf87ec): on the chain-valid arm of a followed
 * block, an enforced well-formedness refusal must yield to the script-purpose plan, as it yields to
 * TX-10.
 *
 * <p>Upstream UTXOW judges {@code missingRequiredDatums} and {@code hasExactSetOfRedeemers} before
 * {@code validateScriptsWellFormed} (cardano-ledger {@code a8202cd7f3}, {@code
 * Babbage/Rules/Utxow.hs:372, :376} before {@code :394}), and bean's admission judges the plan
 * before well-formedness. The graduation made the block path judge well-formedness at the D-AUX
 * position and let only the witness checks preempt it, so a datum-less V2 spend of a malformed
 * script reported {@code MalformedScriptWitnesses} on the block path and {@code
 * UnspendableUTxONoDatumHash} at admission. Both refuse; the reported primary differed.
 */
final class Regression_ndc2_block_path_script_plan_precedes_well_formedness {

  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final Transaction.Input LOCKED_V2 = input(0x14);
  private static final Transaction.Input LOCKED_V3 = input(0x15);

  /** A PlutusV2 script that does not deserialise. */
  private static final WitnessSet.PlutusScript MALFORMED_V2 =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V2, filled(3, 0x22));

  /** A PlutusV3 script that does not deserialise. */
  private static final WitnessSet.PlutusScript MALFORMED_V3 =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, filled(3, 0x23));

  private static final String[] PROPERTIES = {
    ScriptPurposePlan.ENFORCE_PROPERTY, MonitoredRule.SCRIPT_WELL_FORMED.property()
  };

  private final String[] saved = new String[PROPERTIES.length];

  /** Each case starts from the shipped defaults: plan and well-formedness both enforced. */
  @BeforeEach
  void shippedDefaults() {
    for (int i = 0; i < PROPERTIES.length; i++) {
      saved[i] = System.getProperty(PROPERTIES[i]);
      System.clearProperty(PROPERTIES[i]);
    }
  }

  @AfterEach
  void restore() {
    for (int i = 0; i < PROPERTIES.length; i++) {
      if (saved[i] == null) {
        System.clearProperty(PROPERTIES[i]);
      } else {
        System.setProperty(PROPERTIES[i], saved[i]);
      }
    }
  }

  /** (−) Both rules fail: the plan's refusal is the primary, as at admission and upstream. */
  @Test
  void theDatumRefusalPrecedesTheWellFormednessRefusal() {
    assertTrue(MonitoredRule.SCRIPT_WELL_FORMED.isEnforced(), "graduated: enforced by default");
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED_V2), redeemed(MALFORMED_V2))));
    assertTrue(refused.getMessage().contains("missing spending datum"), refused.getMessage());
    assertFalse(refused.getMessage().contains("Malformed"), refused.getMessage());
  }

  /** (−) Only well-formedness fails: it still refuses the block, nothing masks it. */
  @Test
  void aMalformedScriptAloneIsStillRefused() {
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED_V3), redeemed(MALFORMED_V3))));
    assertTrue(refused.getMessage().contains("MalformedScriptWitnesses"), refused.getMessage());
  }

  /** (+) A count-mode plan refuses nothing, so it does not preempt: well-formedness refuses. */
  @Test
  void aCountModePlanDoesNotPreempt() {
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "false");
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED_V2), redeemed(MALFORMED_V2))));
    assertTrue(refused.getMessage().contains("MalformedScriptWitnesses"), refused.getMessage());
    assertEquals(0, enforcing.scriptPlanDivergenceCount(), "the preemption counted nothing");
  }

  /** (+) Well-formedness on its kill-switch: counted, and the plan refuses as before. */
  @Test
  void theWellFormednessKillSwitchCountsAndThePlanRefuses() {
    System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), "false");
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED_V2), redeemed(MALFORMED_V2))));
    assertTrue(refused.getMessage().contains("missing spending datum"), refused.getMessage());
    assertEquals(
        1,
        enforcing.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED),
        "the kill-switch counts the malformed script");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static BlockValidator enforcing() {
    return new BlockValidator(utxo(), null, -1, true);
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(LOCKED_V2, locked(MALFORMED_V2));
    utxo.put(LOCKED_V3, locked(MALFORMED_V3));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000));
    return utxo;
  }

  /** An output locked by {@code script}, with no datum. */
  private static UtxoEntry locked(WitnessSet.PlutusScript script) {
    return new UtxoEntry(2_000_000, Credential.scriptHash(script.scriptHash()), MultiAsset.EMPTY);
  }

  private static Transaction spending(Transaction.Input locked) {
    return new Transaction(
        filled(32, 0x5B),
        List.of(locked),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(2_000_000))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0));
  }

  /** The script with a spend redeemer for input 0 and no datum. */
  private static WitnessSet redeemed(WitnessSet.PlutusScript script) {
    boolean v2 = script.language() == WitnessSet.PlutusScript.Language.V2;
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        v2 ? List.of(script) : List.of(),
        v2 ? List.of() : List.of(script),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0x00},
                100_000_000,
                100_000_000)));
  }

  private static ConwayBlockBody body(Transaction tx, WitnessSet witnesses) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), witnesses, filled(10, 0), null, true)));
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

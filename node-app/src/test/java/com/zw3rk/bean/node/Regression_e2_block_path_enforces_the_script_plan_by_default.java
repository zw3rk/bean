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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * E2: an enforcing block validator that nobody switched refuses a followed block whose transaction
 * spends a script-locked output without the redeemer or the datum the script needs.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: Conway's UTXOW is Babbage's ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:209}), which runs {@code
 * missingRequiredDatums} ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:372};
 * {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:222-245}: {@code
 * UnspendableUTxONoDatumHash}, {@code MissingRequiredDatums}) and {@code hasExactSetOfRedeemers}
 * ({@code Babbage/Rules/Utxow.hs:376}; {@code Alonzo/Rules/Utxow.hs:251-273}: {@code
 * MissingRedeemers}, {@code ExtraRedeemers}) on every transaction, before UTXO and so above the
 * {@code is_valid} split. The relays' {@code cardano-ledger-conway-1.22.1.0} has the same rules
 * ({@code Conway/Rules/Utxow.hs:221}, {@code Babbage/Rules/Utxow.hs:356, :360}, {@code
 * Alonzo/Rules/Utxow.hs:226-249, :255-277}).
 *
 * <p>In bean these rules live in the script-purpose plan. A block-path validator only counted a
 * plan failure unless {@code -Dcardano.bean.script-plan.enforce=true} was set, and with no redeemer
 * there is no script for phase-2 to run, so nothing else refused the spend. The owner's ruling of
 * 2026-10-14 ("count first, then flip") turned the default on after the count over epochs 644 to
 * 661 of mainnet found no disagreement. {@code =false} stays the kill-switch.
 */
final class Regression_e2_block_path_enforces_the_script_plan_by_default {

  private static final Transaction.Input LOCKED = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final Transaction.Input LOCKED_V2 = input(0x04);
  private static final Transaction.Input LOCKED_BY_HASH = input(0x05);

  /** A PlutusV3 validator that succeeds on any arguments. */
  private static final WitnessSet.PlutusScript VALIDATOR =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** A PlutusV2 script. The plan refuses before phase-2 would run it, so its body is never read. */
  private static final WitnessSet.PlutusScript V2_SCRIPT =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V2, filled(3, 0x22));

  /** The datum {@link #LOCKED_BY_HASH} names by hash. */
  private static final byte[] DATUM = {0x00};

  private String killSwitch;

  /** Each case judges the shipped default: the kill-switch property is unset. */
  @BeforeEach
  void unsetTheKillSwitch() {
    killSwitch = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
  }

  @AfterEach
  void restoreTheKillSwitch() {
    if (killSwitch == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, killSwitch);
    }
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) The script is witnessed, the redeemer is not: the default refuses the block. */
  @Test
  void theDefaultRefusesAPlutusSpendWithNoRedeemer() {
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED), scripts(VALIDATOR))));
    assertTrue(refused.getMessage().contains("missing redeemer"), refused.getMessage());
  }

  /** (−) A PlutusV2 output with no datum at all cannot be spent (UnspendableUTxONoDatumHash). */
  @Test
  void theDefaultRefusesAV2SpendOfAnOutputWithNoDatum() {
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spending(LOCKED_V2), redeemed(V2_SCRIPT, List.of()))));
    assertTrue(refused.getMessage().contains("missing spending datum"), refused.getMessage());
  }

  /** (−) The output names its datum by hash and the transaction does not carry it. */
  @Test
  void theDefaultRefusesASpendWhoseRequiredDatumIsMissing() {
    BlockValidator enforcing = enforcing();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                enforcing.check(
                    10, body(spending(LOCKED_BY_HASH), redeemed(VALIDATOR, List.of()))));
    assertTrue(refused.getMessage().contains("missing required datum"), refused.getMessage());
  }

  /** (−) A fork of a default validator judges a competing branch the same way. */
  @Test
  void aForkOfTheDefaultRefusesTheSameBlock() {
    BlockValidator fork = enforcing().forkFor(utxo(), null, null, null);
    assertThrows(
        ValidationException.class,
        () -> fork.check(10, body(spending(LOCKED), scripts(VALIDATOR))));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The same spend with its redeemer (a V3 script needs no datum) is adopted. */
  @Test
  void aPlutusSpendWithItsRedeemerIsAdopted() {
    BlockValidator enforcing = enforcing();
    ConwayBlockBody body = body(spending(LOCKED), redeemed(VALIDATOR, List.of()));
    assertEquals(List.of(), enforcing.divergences(10, body));
    assertTrue(enforcing.check(10, body));
  }

  /** (+) The output's datum is carried: adopted. */
  @Test
  void aSpendThatCarriesItsRequiredDatumIsAdopted() {
    BlockValidator enforcing = enforcing();
    ConwayBlockBody body = body(spending(LOCKED_BY_HASH), redeemed(VALIDATOR, List.of(DATUM)));
    assertEquals(List.of(), enforcing.divergences(10, body));
    assertTrue(enforcing.check(10, body));
  }

  /** (+) The kill-switch: {@code =false} counts the failure and adopts the block. */
  @Test
  void theKillSwitchCountsTheFailureAndAdoptsTheBlock() {
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "false");
    BlockValidator enforcing = enforcing();
    assertFalse(enforcing.scriptPlanEnforce());
    assertDoesNotThrow(() -> enforcing.check(10, body(spending(LOCKED), scripts(VALIDATOR))));
    assertEquals(1, enforcing.scriptPlanDivergenceCount());
  }

  /** (+) Monitor posture: the failure is counted and the block is adopted. */
  @Test
  void aMonitorCountsTheFailureAndAdoptsTheBlock() {
    BlockValidator monitor = new BlockValidator(utxo(), null, -1);
    assertDoesNotThrow(() -> monitor.check(10, body(spending(LOCKED), scripts(VALIDATOR))));
    assertEquals(1, monitor.scriptPlanDivergenceCount());
  }

  /** The boot banner reports the posture the wired block validator runs, not the property. */
  @Test
  void theBannerSaysWhatTheBlockValidatorRuns() {
    assertTrue(BootServices.scriptPlanPosture(true, enforcing()).startsWith("ENFORCE"));
    assertTrue(
        BootServices.scriptPlanPosture(false, new BlockValidator(utxo(), null, -1))
            .startsWith("COUNT"));
    assertTrue(BootServices.scriptPlanPosture(true, null).startsWith("OFF"));
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "false");
    assertTrue(BootServices.scriptPlanPosture(true, enforcing()).startsWith("COUNT"));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** An enforcing validator over {@link #utxo()}, its script-purpose plan left at the default. */
  private static BlockValidator enforcing() {
    return new BlockValidator(utxo(), null, -1, true);
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        LOCKED,
        new UtxoEntry(2_000_000, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    utxo.put(
        LOCKED_V2,
        new UtxoEntry(2_000_000, Credential.scriptHash(V2_SCRIPT.scriptHash()), MultiAsset.EMPTY));
    utxo.put(
        LOCKED_BY_HASH,
        new UtxoEntry(
            2_000_000,
            Credential.scriptHash(VALIDATOR.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(DATUM), null)));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000));
    return utxo;
  }

  /** Spends {@code locked} into one output of the same coin; collateral pledged. */
  private static Transaction spending(Transaction.Input locked) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(locked),
        List.of(output(2_000_000)),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0));
  }

  /** The script alone, no redeemer and no datum. */
  private static WitnessSet scripts(WitnessSet.PlutusScript script) {
    return witnesses(script, List.of(), List.of());
  }

  /** The script with a redeemer for input 0, and the given datums. */
  private static WitnessSet redeemed(WitnessSet.PlutusScript script, List<byte[]> datums) {
    return witnesses(
        script,
        datums,
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0x00},
                100_000_000,
                100_000_000)));
  }

  private static WitnessSet witnesses(
      WitnessSet.PlutusScript script, List<byte[]> datums, List<WitnessSet.Redeemer> redeemers) {
    boolean v2 = script.language() == WitnessSet.PlutusScript.Language.V2;
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        v2 ? List.of(script) : List.of(),
        v2 ? List.of() : List.of(script),
        datums,
        redeemers);
  }

  private static ConwayBlockBody body(Transaction tx, WitnessSet witnesses) {
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), witnesses, filled(10, 0), null, true)));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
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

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import org.junit.jupiter.api.Test;

/**
 * E2: an enforcing block validator with the script-purpose plan switched on refuses a block whose
 * transaction spends a Plutus-locked output without the redeemer the script needs.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: UTXOW runs {@code hasExactSetOfRedeemers} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:251-273}, called from Babbage's UTXOW
 * at {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:376}): every needed Plutus
 * script has a redeemer at its purpose, else {@code MissingRedeemers}, and no redeemer is left
 * over, else {@code ExtraRedeemers}; and {@code missingRequiredDatums} ({@code
 * Alonzo/Rules/Utxow.hs:222-245}, called at {@code Babbage/Rules/Utxow.hs:372}). UTXOW sits above
 * the {@code is_valid} split, so both bind on every transaction of a block. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same rules ({@code Alonzo/Rules/Utxow.hs:255-277,
 * :226-249}, called at {@code Babbage/Rules/Utxow.hs:360, :356}).
 *
 * <p>bean's block path builds the script-purpose plan, which is where these rules live, counts a
 * failure and applies the transaction: with no redeemer there is no script to run, so phase-2 finds
 * nothing to disagree with the validity tag about. {@link BlockValidator#setScriptPlanEnforce}
 * makes the plan a rule of an enforcing validator. It is on by default since the owner's ruling of
 * 2026-10-14 ({@link ScriptPurposePlan#ENFORCE_PROPERTY} set to {@code false} is the kill-switch);
 * every case here sets the switch itself.
 */
final class Regression_e2_followed_block_runs_the_script_plan {

  private static final Transaction.Input LOCKED = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final Transaction.Input PLAIN = input(0x03);

  /** A PlutusV3 validator that succeeds on any arguments. */
  private static final WitnessSet.PlutusScript VALIDATOR =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) The script is witnessed, the redeemer is not: with the plan on, the block is refused. */
  @Test
  void anEnforcingValidatorWithThePlanOnRefusesAPlutusSpendWithNoRedeemer() {
    BlockValidator enforcing = enforcingWithThePlan(true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.check(10, body(spendingLocked(), scriptOnly())));
    assertTrue(refused.getMessage().contains("missing redeemer"), refused.getMessage());
  }

  /**
   * (−) A fork judges a competing branch under the switch of the validator it was forked from: the
   * branch judge refuses the same block.
   */
  @Test
  void aForkOfAValidatorWithThePlanOnRefusesTheSameBlock() {
    BlockValidator fork = enforcingWithThePlan(true).forkFor(utxo(), null, null, null);
    assertTrue(fork.scriptPlanEnforce());
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> fork.check(10, body(spendingLocked(), scriptOnly())));
    assertTrue(refused.getMessage().contains("missing redeemer"), refused.getMessage());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The same spend with its redeemer and collateral is adopted. */
  @Test
  void aPlutusSpendWithItsRedeemerIsAdopted() {
    BlockValidator enforcing = enforcingWithThePlan(true);
    ConwayBlockBody body = body(spendingLocked(), scriptAndRedeemer());
    assertEquals(List.of(), enforcing.divergences(10, body));
    assertTrue(enforcing.check(10, body));
  }

  /** (+) A transaction with no script is adopted as before. */
  @Test
  void aScriptFreeTransactionIsAdopted() {
    BlockValidator enforcing = enforcingWithThePlan(true);
    Transaction tx =
        new Transaction(filled(32, 0x5B), List.of(PLAIN), List.of(output(1_000_000)), 0);
    assertTrue(enforcing.check(10, body(tx, new WitnessSet(List.of()))));
  }

  /**
   * (+) Monitor posture, switch on: the failure is counted and reported, and the block is adopted.
   * A monitor never changes what is applied.
   */
  @Test
  void aMonitorCountsTheFailureAndAdoptsTheBlock() {
    BlockValidator monitor = new BlockValidator(utxo(), null, -1);
    monitor.setScriptPlanEnforce(true);
    assertDoesNotThrow(() -> monitor.check(10, body(spendingLocked(), scriptOnly())));
    assertEquals(1, monitor.scriptPlanDivergenceCount());
  }

  /** (+) Switch off: an enforcing validator counts the failure and adopts the block. */
  @Test
  void anEnforcingValidatorWithThePlanOffCountsTheFailure() {
    BlockValidator enforcing = enforcingWithThePlan(false);
    assertDoesNotThrow(() -> enforcing.check(10, body(spendingLocked(), scriptOnly())));
    assertEquals(1, enforcing.scriptPlanDivergenceCount());
  }

  /**
   * The default is the owner's ruling and nothing else: a validator nobody switched is on unless
   * {@link ScriptPurposePlan#ENFORCE_PROPERTY} is set to {@code false}, the kill-switch.
   */
  @Test
  void theDefaultIsOnUnlessTheKillSwitchIsSet() {
    String killSwitch = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    assertEquals(
        killSwitch == null || Boolean.parseBoolean(killSwitch),
        new BlockValidator(utxo(), null, -1, true).scriptPlanEnforce());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** An enforcing validator over {@link #utxo()} with the script-purpose plan switched as given. */
  private static BlockValidator enforcingWithThePlan(boolean on) {
    BlockValidator enforcing = new BlockValidator(utxo(), null, -1, true);
    enforcing.setScriptPlanEnforce(on);
    return enforcing;
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        LOCKED,
        new UtxoEntry(2_000_000, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000));
    utxo.put(PLAIN, UtxoEntry.ofCoin(1_000_000));
    return utxo;
  }

  /** Spends the script-locked output into one output of the same coin; collateral pledged. */
  private static Transaction spendingLocked() {
    return new Transaction(
        filled(32, 0x5A),
        List.of(LOCKED),
        List.of(output(2_000_000)),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0));
  }

  private static WitnessSet scriptOnly() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(VALIDATOR), List.of(), List.of());
  }

  private static WitnessSet scriptAndRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(VALIDATOR),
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

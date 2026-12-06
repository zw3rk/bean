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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.BlockValidator;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CN146 / CN147 — error ORDER and ATTRIBUTION only; the verdict set is unchanged.
 *
 * <p>CN146: upstream runs LEDGERS before {@code validateExUnits} (Alonzo Bbody.hs), so a bad tx is
 * reported first and {@code TooManyExUnits} is reached only when every tx passes. CN147: a missing
 * input is judged {@code BadInputsUTxO} in UTXO before UTXOS is reachable, so the rejection is
 * attributed to phase 1, not to PHASE2's "NOT JUDGED: input state is incomplete".
 */
final class Regression_cn146_cn147_failure_order_and_attribution {

  private static final byte[] SEED = filled(32, 0x01);
  private static final Transaction.Input INPUT_1 = new Transaction.Input(filled(32, 0x10), 0);
  private static final Transaction.Input COLLATERAL_1 = new Transaction.Input(filled(32, 0x0C), 0);
  private static final Transaction.Input MISSING = new Transaction.Input(filled(32, 0x77), 0);
  private static final long MAX_TX_MEM = 10_000_000L;
  private static final long MAX_TX_STEPS = 10_000_000_000L;

  private static final WitnessSet.PlutusScript VALIDATOR_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static ProtocolParams params(long blockMem, long blockSteps) {
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0,
        MAX_TX_MEM, MAX_TX_STEPS, 0, CostModels.EMPTY, Ratio.ZERO, Ratio.ZERO, 0,
        blockMem, blockSteps);
  }

  @BeforeEach
  @AfterEach
  void clearBlockEnforce() {
    System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
  }

  private static String causeOf(ValidationException e) {
    String m = e.getMessage();
    int i = m.indexOf("cause=") + "cause=".length();
    return m.substring(i, m.indexOf(' ', i));
  }

  // ---- CN146 ----------------------------------------------------------------------------------

  /** (-) a bad tx AND excess ExUnits: the tx failure leads, the block line follows. */
  @Test
  void cn146BadTxIsReportedBeforeTooManyExUnits() {
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                plainTransferTx(new byte[] {1}, MISSING),
                plutusSpendTx(new byte[] {2}, 8_000_000L, 8_000_000_000L, true)));
    List<String> out = validator.divergences(10L, body);
    assertTrue(out.size() >= 2, () -> "both reported: " + out);
    assertTrue(out.get(0).contains("input not found in UTxO"), () -> "LEDGERS leads: " + out);
    assertTrue(out.get(out.size() - 1).contains("TooManyExUnits"), () -> "then BBODY: " + out);
    // The verdict is unchanged: the block is still rejected, now attributed to the tx failure.
    ValidationException e =
        assertThrows(ValidationException.class, () -> validator.check(10L, body));
    assertFalse(causeOf(e).equals(MonitoredRule.BLOCK_EX_UNITS.name()), e.getMessage());
  }

  /** (+) excess ExUnits alone still rejects, attributed to BLOCK_EX_UNITS. */
  @Test
  void cn146ExcessOnlyStillRejectsWithItsOwnCause() {
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(plutusSpendTx(new byte[] {3}, 8_000_000L, 8_000_000_000L, true)));
    List<String> out = validator.divergences(10L, body);
    assertEquals(1, out.size(), () -> "only the block line: " + out);
    assertTrue(out.get(0).contains("TooManyExUnits"));
    ValidationException e =
        assertThrows(ValidationException.class, () -> validator.check(10L, body));
    assertEquals(MonitoredRule.BLOCK_EX_UNITS.name(), causeOf(e));
  }

  /** (+) a clean block under the cap is still accepted. */
  @Test
  void cn146CleanBlockStillAccepted() {
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(plainTransferTx(new byte[] {4}, COLLATERAL_1)));
    assertTrue(validator.check(10L, body));
  }

  // ---- CN147 ----------------------------------------------------------------------------------

  /** (-) a Plutus tx with a missing input: attributed to phase 1 (BadInputs), not PHASE2. */
  @Test
  void cn147MissingInputIsAttributedToPhase1NotPhase2() {
    BlockValidator validator = new BlockValidator(collateralOnlyView(), params(-1, -1), -1, true);
    validator.setPhase2Enforce(true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(plutusSpendTx(new byte[] {5}, 1_000_000L, 1_000_000_000L, true)));
    ValidationException e =
        assertThrows(ValidationException.class, () -> validator.check(10L, body));
    assertFalse(causeOf(e).equals(BlockValidator.PHASE2_CAUSE), e.getMessage());
    assertTrue(e.getMessage().contains("input not found in UTxO"), e.getMessage());
  }

  /**
   * Regression (verdict set identical): with phase 1 NOT enforcing, the same block is still refused
   * by phase 2 under PHASE2, exactly as before.
   */
  @Test
  void cn147RegressionVerdictUnchangedWhenPhase1DoesNotEnforce() {
    BlockValidator validator = new BlockValidator(collateralOnlyView(), params(-1, -1), -1, false);
    validator.setPhase2Enforce(true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(plutusSpendTx(new byte[] {6}, 1_000_000L, 1_000_000_000L, true)));
    ValidationException e =
        assertThrows(ValidationException.class, () -> validator.check(10L, body));
    assertEquals(BlockValidator.PHASE2_CAUSE, causeOf(e));
  }

  /** (+) a block with no missing input is accepted under phase-2 enforcement. */
  @Test
  void cn147CleanBlockStillAcceptedUnderPhase2Enforcement() {
    BlockValidator validator = new BlockValidator(baseView(), params(-1, -1), -1, true);
    validator.setPhase2Enforce(true);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(plainTransferTx(new byte[] {7}, COLLATERAL_1)));
    assertTrue(validator.check(10L, body));
  }

  // ── fixtures (mirroring Regression_sec_plt1_blockexunits_zero_cap) ─────────────────────────

  private static Map<Transaction.Input, UtxoEntry> collateralOnlyView() {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    view.remove(INPUT_1);
    return view;
  }

  private static ConwayBlockBody.BlockTransaction plainTransferTx(
      byte[] idSeed, Transaction.Input spent) {
    byte[] txId = Blake2b.hash256(idSeed);
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(new java.util.ArrayList<>(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
  }

  private static Map<Transaction.Input, UtxoEntry> baseView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    Credential scriptCred = Credential.scriptHash(VALIDATOR_V3.scriptHash());
    Credential keyCred = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(INPUT_1, new UtxoEntry(5_000_000L, scriptCred, MultiAsset.EMPTY));
    view.put(COLLATERAL_1, new UtxoEntry(5_000_000L, keyCred, MultiAsset.EMPTY));
    return view;
  }

  private static ConwayBlockBody.BlockTransaction plutusSpendTx(
      byte[] idSeed, long mem, long steps, boolean valid) {
    byte[] txId = Blake2b.hash256(idSeed);
    Transaction tx =
        new Transaction(
            txId,
            List.of(INPUT_1),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_1), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V3),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, steps)));
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  private static byte[] keyAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

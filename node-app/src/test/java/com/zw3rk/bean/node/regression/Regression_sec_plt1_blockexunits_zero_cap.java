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
 * PLT-1 — the block-level {@code maxBlockExUnits} check used to skip the whole accounting whenever
 * both maxima were non-positive, and judged each dimension only when its own maximum was positive.
 * A block carrying script execution against a zero (or negative) budget was therefore accepted
 * without even a count, where upstream ({@code Alonzo.Rules.Bbody.validateExUnits}, re-used in
 * Conway and Dijkstra {@code Bbody}) rejects any positive total over a zero cap.
 *
 * <p>Oracle: upstream's pointwise {@code (<=)} against {@code maxBlockExUnits}. The default-posture
 * soak gate (count-only unless
 * {@code -Dcardano.bean.blockExUnits.blockEnforce=true}, W4-S302-3) is unchanged: the over-budget
 * tests pin that a zero-cap block is still accepted by default but now counted (and rejected when
 * enforcement is on), while a redeemer-free block against a zero cap stays clean. A negative cap
 * ({@link ProtocolParams#MAX_BLOCK_EX_UNITS_UNSET}) means the params form carries no block maxima
 * — every short constructor form defaults there — and that dimension stays unbounded, so legacy
 * and pre-Alonzo parameter sets keep accepting redeeming blocks.
 */
final class Regression_sec_plt1_blockexunits_zero_cap {

  private static final byte[] SEED = filled(32, 0x01);
  private static final Transaction.Input INPUT_1 = new Transaction.Input(filled(32, 0x10), 0);
  private static final Transaction.Input COLLATERAL_1 = new Transaction.Input(filled(32, 0x0C), 0);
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
  void clearBlockEnforce() {
    System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
  }

  @AfterEach
  void resetBlockEnforce() {
    System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
  }

  @Test
  void zeroBlockCapStillCountsAnOverBudgetBlock() {
    BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(plutusSpendTx(new byte[] {1}, 8_000_000L, 8_000_000_000L, true)));
    // Count-only by default (the W4-S302-3 soak posture): accepted, but the rule fires.
    assertTrue(validator.check(10L, body));
    assertEquals(1, validator.monitoredJudged(MonitoredRule.BLOCK_EX_UNITS));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
    assertTrue(
        validator.monitoredDivergenceDetails(MonitoredRule.BLOCK_EX_UNITS).stream()
            .anyMatch(d -> d.contains("TooManyExUnits")),
        () -> "expected a TooManyExUnits count, got: "
            + validator.monitoredDivergenceDetails(MonitoredRule.BLOCK_EX_UNITS));
  }

  @Test
  void zeroBlockCapRejectsWhenEnforcementIsOn() {
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    try {
      BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
      ConwayBlockBody body =
          new ConwayBlockBody(
              List.of(plutusSpendTx(new byte[] {2}, 8_000_000L, 8_000_000_000L, true)));
      assertTrue(
          validator.divergences(10L, body).stream().anyMatch(d -> d.contains("TooManyExUnits")),
          () -> "expected a TooManyExUnits divergence, got: " + validator.divergences(10L, body));
    } finally {
      System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
    }
  }

  @Test
  void zeroMemCapRejectsMemOveruseAgainstAPositiveStepsCap() {
    BlockValidator validator =
        new BlockValidator(baseView(), params(0, 12_000_000_000L), -1, true);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(plutusSpendTx(new byte[] {3}, 8_000_000L, 8_000_000_000L, true)));
    assertTrue(validator.check(10L, body));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
  }

  @Test
  void absentBlockCapsStayUnboundedForLegacyParams() {
    // The 14-arg form carries no block maxima (MAX_BLOCK_EX_UNITS_UNSET): a redeeming block must
    // stay clean even with enforcement on. Before the absent-vs-zero split this failed — the
    // form defaulted to (0, 0) and the redeeming block was judged over budget.
    ProtocolParams legacy =
        new ProtocolParams(
            0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_TX_MEM, MAX_TX_STEPS, 0, CostModels.EMPTY);
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    try {
      BlockValidator validator = new BlockValidator(baseView(), legacy, -1, true);
      ConwayBlockBody body =
          new ConwayBlockBody(
              List.of(plutusSpendTx(new byte[] {5}, 8_000_000L, 8_000_000_000L, true)));
      assertTrue(validator.check(10L, body));
      assertEquals(0, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
    } finally {
      System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
    }
  }

  @Test
  void zeroBlockCapIgnoresARedeemerFreeBlock() {
    BlockValidator validator = new BlockValidator(baseView(), params(0, 0), -1, true);
    // No scripts, no redeemers: nothing executes, so a zero cap is satisfied. This is the
    // era-safety pin — pre-Alonzo blocks carry no maxima and no redeemers, and must stay clean
    // under the fail-closed accounting (a guard, not a discriminator: it passes before and
    // after the fix).
    ConwayBlockBody body = new ConwayBlockBody(List.of(plainTransferTx(new byte[] {4})));
    assertTrue(validator.check(10L, body));
    assertEquals(1, validator.monitoredJudged(MonitoredRule.BLOCK_EX_UNITS));
    assertEquals(0, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
  }

  private static ConwayBlockBody.BlockTransaction plainTransferTx(byte[] idSeed) {
    byte[] txId = Blake2b.hash256(idSeed);
    Transaction tx =
        new Transaction(
            txId,
            List.of(COLLATERAL_1),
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

  // ── fixtures (mirroring Regression_z_blockexu_max_block_ex_units) ──────────────────────────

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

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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED40-1: Dijkstra's governed reference-script fee tiers ({@code refScriptCostStride}, index 33;
 * {@code refScriptCostMultiplier}, index 34) price the tiered surcharge in {@link
 * ProtocolParams#minFeeExact} instead of the hardcoded Conway constants. The ({@code -}) tests
 * govern non-default tiers and assert the fee moves; the ({@code +}) tests pin the Conway defaults
 * (short arrays, default constructors, non-positive governed values).
 */
final class Regression_led40_1_ref_script_cost_tiers {

  /** Linear fee terms off so every assertion below prices only the tiered surcharge. */
  private static final long COST_PER_BYTE = 15L;

  private static final long REF_SIZE = 25_600L;

  /** Tiered surcharge of {@code REF_SIZE} bytes at 15 lovelace/byte under the Conway constants. */
  private static final long CONWAY_TIER_FEE = 25_600L * COST_PER_BYTE; // 384_000

  /**
   * Tiered surcharge of {@code REF_SIZE} bytes under stride 12_800 / multiplier 2: two tiers of
   * 192_000 + 384_000.
   */
  private static final long GOVERNED_TIER_FEE = 192_000L + 384_000L; // 576_000

  private static ProtocolParams baseParams() {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.of(COST_PER_BYTE, 1));
  }

  // ---- decode ------------------------------------------------------------------------------

  /** A Dijkstra positional array: Conway 0..30, then 31..34 with the given tiers. */
  private static byte[] dijkstraArray(long stride, long multNum, long multDen) {
    CborWriter w = new CborWriter().writeArrayHeader(35);
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(0); // 3  maxTxSize (0 = unchecked)
    w.writeUInt(1_100); // 4  maxBlockHeaderSize
    w.writeUInt(0); // 5  keyDeposit
    w.writeUInt(0); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax
    w.writeUInt(500); // 8  nOpt
    rational(w, 3, 10); // 9  a0
    rational(w, 3, 1000); // 10 rho
    rational(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte (0 = min-UTxO unchecked)
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime
    }
    w.writeUInt(0); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(20); // 29 dRepActivity
    rational(w, COST_PER_BYTE, 1); // 30 minFeeRefScriptCostPerByte
    w.writeUInt(1_048_576); // 31 maxRefScriptSizePerBlock
    w.writeUInt(204_800); // 32 maxRefScriptSizePerTx
    w.writeUInt(stride); // 33 refScriptCostStride
    rational(w, multNum, multDen); // 34 refScriptCostMultiplier
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void dijkstraArrayDecodesGovernedTiers() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(12_800, 2, 1));
    assertEquals(12_800L, pp.effectiveRefScriptCostStride());
    assertEquals(Ratio.of(2, 1), pp.effectiveRefScriptCostMultiplier());
  }

  @Test
  void conwayArrayKeepsTheHardcodedConstants() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    for (int i = 2; i <= 14; i++) {
      w.writeUInt(0); // 2..14 skippable scalars
    }
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    for (int i = 19; i <= 29; i++) {
      w.writeUInt(0); // 19..29 skippable scalars
    }
    rational(w, COST_PER_BYTE, 1); // 30 minFeeRefScriptCostPerByte
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(w.toByteArray());
    assertEquals(ProtocolParams.REF_SCRIPT_COST_STRIDE, pp.effectiveRefScriptCostStride());
    assertEquals(ProtocolParams.REF_SCRIPT_COST_MULTIPLIER, pp.effectiveRefScriptCostMultiplier());
  }

  // ---- minFeeExact ---------------------------------------------------------------------------

  @Test
  void governedTiersPriceTheSurcharge() {
    ProtocolParams governed = baseParams().withRefScriptCosts(12_800L, Ratio.of(2, 1));
    assertEquals(
        BigInteger.valueOf(GOVERNED_TIER_FEE),
        governed.minFeeExact(0, REF_SIZE, BigInteger.ZERO, BigInteger.ZERO));
  }

  @Test
  void conwayConstantsPriceTheSurchargeByDefault() {
    assertEquals(
        BigInteger.valueOf(CONWAY_TIER_FEE),
        baseParams().minFeeExact(0, REF_SIZE, BigInteger.ZERO, BigInteger.ZERO));
  }

  @Test
  void nonPositiveGovernedTiersFallBackToConstants() {
    assertEquals(
        BigInteger.valueOf(CONWAY_TIER_FEE),
        baseParams()
            .withRefScriptCosts(0, null)
            .minFeeExact(0, REF_SIZE, BigInteger.ZERO, BigInteger.ZERO));
    assertEquals(
        BigInteger.valueOf(CONWAY_TIER_FEE),
        baseParams()
            .withRefScriptCosts(-5, Ratio.of(-1, 1))
            .minFeeExact(0, REF_SIZE, BigInteger.ZERO, BigInteger.ZERO));
  }

  // ---- fee rule ------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> utxoWithRefScripts(
      Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(coin, null, MultiAsset.EMPTY, (int) REF_SIZE));
    return utxo;
  }

  private static Transaction txSpending(byte[] txId, Transaction.Input input, long out, long fee) {
    byte[] addr = new byte[29];
    Arrays.fill(addr, (byte) 0x60);
    return new Transaction(
        txId,
        List.of(input),
        List.of(new Transaction.Output(addr, Transaction.Value.ada(out))),
        fee);
  }

  @Test
  void feeBetweenConstantAndGovernedMinimaIsRejectedOnlyWhenGoverned() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0xA0);
    Transaction.Input input = new Transaction.Input(txId, 0);
    long fee = CONWAY_TIER_FEE;
    Transaction tx = txSpending(txId, input, 2_000_000L - fee, fee);

    // (+) under the Conway constants the fee clears the minimum.
    LedgerValidator conway =
        new LedgerValidator(utxoWithRefScripts(input, 2_000_000L), baseParams(), 0);
    assertDoesNotThrow(() -> conway.requireFeeAndSize(tx, 100));

    // (-) under governed tiers the same fee is too small.
    ProtocolParams governed = baseParams().withRefScriptCosts(12_800L, Ratio.of(2, 1));
    LedgerValidator dijkstra =
        new LedgerValidator(utxoWithRefScripts(input, 2_000_000L), governed, 0);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> dijkstra.requireFeeAndSize(tx, 100));
    assertTrue(
        rejected.getMessage().contains("below min-fee"),
        "the rejection names the failure, was: " + rejected.getMessage());
  }

  @Test
  void sufficientFeePassesUnderGovernedTiers() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0xA1);
    Transaction.Input input = new Transaction.Input(txId, 1);
    long fee = GOVERNED_TIER_FEE;
    Transaction tx = txSpending(txId, input, 2_000_000L - fee, fee);
    ProtocolParams governed = baseParams().withRefScriptCosts(12_800L, Ratio.of(2, 1));
    LedgerValidator v = new LedgerValidator(utxoWithRefScripts(input, 2_000_000L), governed, 0);
    assertDoesNotThrow(() -> v.requireFeeAndSize(tx, 100));
  }
}

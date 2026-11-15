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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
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
 * NDC-4 POOL: a pool registration whose declared cost is below {@code ppMinPoolCost} is refused
 * with {@code StakePoolCostTooLowPOOL} (POOL Sum 3, wire {@code [3, supplied, expected]}).
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:252-261}: {@code sppCost >=
 * minPoolCost ?! StakePoolCostTooLowPOOL (Mismatch supplied expected)}, after the network and
 * metadata-hash tests and before the VRF test; the relays' {@code cardano-ledger-conway-1.22.1.0}:
 * {@code :256-265}; Dijkstra pin {@code d93c6546}: {@code Dijkstra/Rules/Pool.hs:131-140}. No
 * protocol-version gate. Fixtures 00110 and 00111.
 *
 * <p>Bean carried no {@code minPoolCost} at all: the pparams decoder skipped positional index 13.
 */
final class Regression_ndc4_pool_min_cost {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;
  private static final long MIN = 340_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] POOL_ID = filled(28, 0xA7);

  // ---- (−) admission ------------------------------------------------------------------------

  /** (−) cost = minimum - 1 and cost = 0 are refused, carrying [supplied, expected]. */
  @Test
  void admissionRefusesACostBelowTheMinimum() {
    for (long cost : new long[] {MIN - 1, 0L, 1L}) {
      LedgerValidator validator = validator(MIN);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyTransaction(tx(cost, false), new WitnessSet(List.of())),
              "cost " + cost);
      ConwayApplyTxErr.StakePoolCostTooLow failure =
          assertInstanceOf(
              ConwayApplyTxErr.StakePoolCostTooLow.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertEquals(cost, failure.declared());
      assertEquals(MIN, failure.minimum());
      assertTrue(validator.contains(SPENT), "a refused registration spends nothing");
    }
  }

  /** (−) The forge re-check seam judges it too. */
  @Test
  void theParentStateRecheckRefusesACostBelowTheMinimum() {
    LedgerValidator validator = validator(MIN);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.requireLevelStateRules(tx(MIN - 1, false)));
    assertInstanceOf(ConwayApplyTxErr.StakePoolCostTooLow.class, refused.structuredError().get());
  }

  // ---- (+) the valid neighbours -------------------------------------------------------------

  /** (+) cost = minimum, above it, and an unsigned cost of 2^63 (a negative long) register. */
  @Test
  void aCostAtOrAboveTheMinimumRegisters() {
    for (long cost : new long[] {MIN, MIN + 1, Long.MIN_VALUE, -1L}) {
      LedgerValidator admitting = validator(MIN);
      assertDoesNotThrow(
          () -> admitting.applyTransaction(tx(cost, false), new WitnessSet(List.of())),
          "admission, cost " + Long.toUnsignedString(cost));
      assertFalse(admitting.contains(SPENT));
      LedgerValidator followed = validator(MIN);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(cost, true), SLOT),
          "block, cost " + Long.toUnsignedString(cost));
    }
  }

  /** (+) minPoolCost = 0 is unset: the rule is inert and a zero cost registers. */
  @Test
  void anUnsetMinimumIsInert() {
    LedgerValidator validator = validator(ProtocolParams.MIN_POOL_COST_UNSET);
    assertDoesNotThrow(() -> validator.applyTransaction(tx(0L, false), new WitnessSet(List.of())));
    assertEquals(0L, validator.monitoredJudged(MonitoredRule.POOL_MIN_COST));
  }

  /**
   * (+) A validator that is not armed is the chain-data posture ({@code applyTransaction} also
   * folds certified closure transactions): the pure admission entry does not judge there.
   */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtTheAdmissionEntry() {
    LedgerValidator validator = unarmed(MIN);
    assertDoesNotThrow(() -> validator.applyTransaction(tx(0L, false), new WitnessSet(List.of())));
    assertDoesNotThrow(() -> validator.requireLevelStateRules(tx(0L, false)));
  }

  // ---- block path ---------------------------------------------------------------------------

  /** The block path counts the violation and applies the transaction as the chain says. */
  @Test
  void aFollowedBlockCountsTheViolationAndAppliesTheTransaction() {
    LedgerValidator validator = unarmed(MIN);
    assertDoesNotThrow(() -> validator.applyBlockTransaction(blockTx(MIN - 1, true), SLOT));
    assertFalse(validator.contains(SPENT), "applied as the chain says");
    assertEquals(1L, validator.monitoredDivergenceCount(MonitoredRule.POOL_MIN_COST));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.POOL_MIN_COST));
  }

  /** A conforming registration is judged and not counted as a divergence. */
  @Test
  void aConformingRegistrationIsJudgedWithoutDivergence() {
    LedgerValidator validator = unarmed(MIN);
    validator.applyBlockTransaction(blockTx(MIN, true), SLOT);
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.POOL_MIN_COST));
    assertEquals(1L, validator.monitoredJudged(MonitoredRule.POOL_MIN_COST));
  }

  /** Enforced (the switch on), the same block is refused with the structured error. */
  @Test
  void enforcedTheBlockPathRefusesTheTransaction() {
    LedgerValidator validator = unarmed(MIN);
    validator.setBlockEnforce(MonitoredRule.POOL_MIN_COST, true);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(blockTx(MIN - 1, true), SLOT));
    assertInstanceOf(ConwayApplyTxErr.StakePoolCostTooLow.class, refused.structuredError().get());
    assertTrue(validator.contains(SPENT));
  }

  /** A chain-invalid transaction runs no CERTS rule: its registration is not judged. */
  @Test
  void aChainInvalidRegistrationIsNotJudged() {
    LedgerValidator validator = unarmed(MIN);
    assertDoesNotThrow(() -> validator.applyBlockTransaction(blockTx(0L, false), SLOT));
    assertEquals(0L, validator.monitoredJudged(MonitoredRule.POOL_MIN_COST));
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.POOL_MIN_COST));
  }

  // ---- the parameter ------------------------------------------------------------------------

  /** The served array's positional index 13 is the minimum (170 ADA on the stock Conway array). */
  @Test
  void theDecoderReadsPositionalIndexThirteen() {
    assertEquals(
        170_000_000L,
        SnapshotLoader.protocolParamsFromArray(ConwayProtocolParams.pparams()).minPoolCost());
  }

  /** A slot that is not an unsigned integer leaves the minimum unset and the rest decoding. */
  @Test
  void aNonIntegerSlotLeavesTheMinimumUnset() {
    byte[] stock = ConwayProtocolParams.pparams();
    byte[] minimum = {0x1A, 0x0A, 0x21, (byte) 0xFE, (byte) 0x80}; // uint 170_000_000
    int at = indexOf(stock, minimum);
    assertTrue(at > 0, "the stock array carries 170_000_000 in the bytes expected");
    byte[] patched = new byte[stock.length - minimum.length + 2];
    System.arraycopy(stock, 0, patched, 0, at);
    patched[at] = (byte) 0x81; // a one-element array instead of a coin
    patched[at + 1] = 0x00;
    System.arraycopy(
        stock, at + minimum.length, patched, at + 2, stock.length - at - minimum.length);
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(patched);
    assertEquals(ProtocolParams.MIN_POOL_COST_UNSET, decoded.minPoolCost());
    assertEquals(4_310L, decoded.coinsPerUtxoByte(), "the fields after it still decode");
  }

  // ---- fixtures -----------------------------------------------------------------------------

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private static Certificates registering(long cost) {
    return new Certificates(
        0,
        0,
        true,
        0,
        0,
        List.of(
            new Cert.PoolRegister(
                POOL_ID, filled(32, 0x44), null, 0, cost, 0.0, null, List.of(), List.of())));
  }

  /** The admission posture: registration rules armed, as the mempool and the forge re-check do. */
  private static LedgerValidator validator(long minPoolCost) {
    LedgerValidator validator = unarmed(minPoolCost);
    validator.enforceRegistrationRules();
    return validator;
  }

  /** The chain-data posture: a bare validator, as the block follower builds one. */
  private static LedgerValidator unarmed(long minPoolCost) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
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
                18,
                ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET,
                ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET,
                ProtocolParams.MAX_BLOCK_HEADER_SIZE_UNSET,
                minPoolCost,
                false, // LED36-1: zero caps, presence unset
                ProtocolParams.REF_SCRIPT_COST_STRIDE, // LED40-1
                ProtocolParams.REF_SCRIPT_COST_MULTIPLIER), // LED40-1
            1);
    validator.setCertState(CertState.EMPTY);
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /** A balanced transaction (no fee, no pool deposit) paying to a mainnet enterprise address. */
  private static Transaction tx(long cost, boolean withCollateral) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61;
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        registering(cost),
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), null, 0)
            : Transaction.Collateral.NONE);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(long cost, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(cost, true), filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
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

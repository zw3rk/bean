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

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The <b>membership pin</b> for the {@link AdmissionRules} seam: every predicate the seam claims to
 * carry must actually fire through it.
 *
 * <p>This is the guard the seam itself cannot give. {@link LedgerValidator}'s own call sites —
 * {@code applyTransaction} and {@code applyBlockTransaction} — invoke the private rules directly,
 * in their own order, so Conway's behavioural tests stay green even if a rule silently drops OUT of
 * {@link LedgerValidator#requireOutputRules} / {@link LedgerValidator#requireTransactionCaps}. The
 * only caller that would notice is {@code DijkstraLedgerValidator}'s per-level path, one module
 * away, and it would notice by <em>accepting</em> a transaction the network rejects. So the
 * membership is pinned here, at the layer that owns it.
 *
 * <p>It replaces (with {@code AdmissionSeamWiringTest} in ledger-dijkstra) the 494-line {@code
 * Phase1RuleMirrorAgreementTest}, whose job was to stop five <em>copied</em> rule bodies from
 * drifting apart. There are no copies any more — Dijkstra runs this code — so agreement is by
 * construction and only membership and wiring remain checkable.
 */
final class AdmissionRulesSeamTest {

  private static final int NETWORK = 0; // testnet

  /**
   * min-fee and max-size off; {@code coinsPerUtxoByte = 5000} (min-UTxO 995_000 for the 39-byte
   * fixture output), {@code maxValSize = 5} (a 5-byte canonical coin sits exactly at the limit),
   * {@code maxCollateralInputs = 2}, {@code maxTxExUnits = (1000, 1000)}.
   */
  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 5_000, Ratio.ZERO, 0, 5, 2, 1_000, 1_000);

  /** The 39-byte fixture output's serialized size — what the min-UTxO rule charges. */
  private static final int OUTPUT_SIZE = 39;

  private static final long MIN_UTXO = PP.minUtxo(OUTPUT_SIZE); // 995_000

  /** A coin whose canonical CBOR is 5 bytes — at {@code maxValSize}, and above min-UTxO. */
  private static final long NEUTRAL_COIN = 2_000_000;

  private static final byte[] TXID = filled(32, 0x7E);

  // ---- requireOutputRules: one negative per member -------------------------------------------

  @Test
  void outputRulesCarryTheMinUtxoRule() {
    ValidationException rejected = rejects(tx(List.of(output(address(NETWORK), MIN_UTXO - 1, 0))));
    assertEquals(
        ConwayApplyTxErr.BabbageOutputTooSmall.class,
        rejected.structuredError().orElseThrow().getClass(),
        "requireOutputRules lost Babbage.validateOutputTooSmallUTxO");
  }

  @Test
  void outputRulesCarryTheValueSizeRule() {
    // valueSize 9 > maxValSize 5, and the canonical re-encode of a 9-byte coin is 9 bytes too.
    ValidationException rejected =
        rejects(tx(List.of(output(address(NETWORK), 5_000_000_000L, 9))));
    assertEquals(
        ConwayApplyTxErr.OutputTooBig.class,
        rejected.structuredError().orElseThrow().getClass(),
        "requireOutputRules lost Alonzo.validateOutputTooBigUTxO");
  }

  @Test
  void outputRulesCarryTheOutputNetworkRule() {
    ValidationException rejected = rejects(tx(List.of(output(address(1), NEUTRAL_COIN, 5))));
    assertEquals(
        ConwayApplyTxErr.WrongNetwork.class,
        rejected.structuredError().orElseThrow().getClass(),
        "requireOutputRules lost Shelley.validateWrongNetwork (output half)");
  }

  @Test
  void outputRulesCarryTheWithdrawalNetworkRule() {
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            Transaction.Collateral.NONE,
            -1,
            List.of(new Transaction.Withdrawal(rewardAccount(1), 1_000)));
    assertTrue(
        rejects(tx).getMessage().contains("withdrawal reward account on wrong network"),
        "requireOutputRules lost validateWrongNetworkWithdrawal");
  }

  @Test
  void outputRulesCarryTheCollateralReturnNetworkRule() {
    // The half the Dijkstra mirror never had: before the seam, a hierarchy level's collateral
    // return output was never network-checked while the single-level path always checked it.
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            new Transaction.Collateral(List.of(), output(address(1), NEUTRAL_COIN, 5), 0),
            -1,
            List.of());
    assertEquals(
        ConwayApplyTxErr.WrongNetwork.class,
        rejects(tx).structuredError().orElseThrow().getClass(),
        "requireOutputRules lost the collateral-return half of the network rule");
  }

  @Test
  void outputRulesCarryTheStructuralAddressRule() {
    // A 29-byte type-0 (key/key) header: the network nibble is right, the shape is not — type 0
    // needs 1 + 28 + 28 bytes. The other half of the gap the mirror had (DEF-03 / W-2).
    byte[] malformed = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    malformed[0] = 0x00;
    assertTrue(
        rejects(tx(List.of(output(malformed, NEUTRAL_COIN, 5))))
            .getMessage()
            .contains("malformed output address"),
        "requireOutputRules lost the structural output-address check");
  }

  @Test
  void outputRulesCarryTheBodyNetworkIdRule() {
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            Transaction.Collateral.NONE,
            1, // declared network_id (body key 15) != the configured network
            List.of());
    assertTrue(
        rejects(tx).getMessage().contains("tx body on wrong network"),
        "requireOutputRules lost Alonzo.validateWrongNetworkInTxBody");
  }

  @Test
  void outputRulesAcceptAConformingBody() {
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            new Transaction.Collateral(List.of(), output(address(NETWORK), NEUTRAL_COIN, 5), 0),
            NETWORK,
            List.of(new Transaction.Withdrawal(rewardAccount(NETWORK), 1_000)));
    assertDoesNotThrow(
        () -> validator().requireOutputRules(tx),
        "the seam must not reject a body that satisfies every member (no false-reject)");
  }

  // ---- requireTransactionCaps: one negative per member ---------------------------------------

  @Test
  void transactionCapsCarryTheCollateralInputCap() {
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            new Transaction.Collateral(
                List.of(input(0xC0), input(0xC1), input(0xC2)), null, 0), // 3 > maxCollateralInputs
            -1,
            List.of());
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> validator().requireTransactionCaps(tx, noWitnesses()));
    assertEquals(
        ConwayApplyTxErr.TooManyCollateralInputs.class,
        rejected.structuredError().orElseThrow().getClass(),
        "requireTransactionCaps lost Alonzo.validateTooManyCollateralInputs");
  }

  @Test
  void transactionCapsCarryTheExUnitsCap() {
    Transaction tx = tx(List.of(output(address(NETWORK), NEUTRAL_COIN, 5)));
    WitnessSet overBudget =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {0}, new byte[] {0}, 1_001, 1)));
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> validator().requireTransactionCaps(tx, overBudget));
    assertEquals(
        ConwayApplyTxErr.ExecutionUnitsTooLarge.class,
        rejected.structuredError().orElseThrow().getClass(),
        "requireTransactionCaps lost Alonzo.validateExUnitsTooBigUTxO");
  }

  @Test
  void transactionCapsAcceptAConformingTransaction() {
    Transaction tx =
        tx(
            List.of(output(address(NETWORK), NEUTRAL_COIN, 5)),
            new Transaction.Collateral(List.of(input(0xC0), input(0xC1)), null, 0),
            -1,
            List.of());
    assertDoesNotThrow(() -> validator().requireTransactionCaps(tx, noWitnesses()));
  }

  // ---- the seam is the type, not just two methods ---------------------------------------------

  @Test
  void theValidatorIsReachableThroughTheSeamType() {
    // A sibling era holds the interface, not the class: this is what makes the seam the ledger-api
    // seed rather than two more public methods on a 2500-line validator.
    AdmissionRules seam = validator();
    assertDoesNotThrow(
        () -> seam.requireOutputRules(tx(List.of(output(address(NETWORK), NEUTRAL_COIN, 5)))));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator() {
    return new LedgerValidator(new HashMap<>(), PP, NETWORK);
  }

  private static ValidationException rejects(Transaction tx) {
    return assertThrows(ValidationException.class, () -> validator().requireOutputRules(tx));
  }

  private static WitnessSet noWitnesses() {
    return new WitnessSet(List.of());
  }

  private static Transaction tx(List<Transaction.Output> outputs) {
    return tx(outputs, Transaction.Collateral.NONE, -1, List.of());
  }

  private static Transaction tx(
      List<Transaction.Output> outputs,
      Transaction.Collateral collateral,
      int declaredNetworkId,
      List<Transaction.Withdrawal> withdrawals) {
    return new Transaction(
        TXID,
        List.of(),
        outputs,
        0L, // fee
        0L, // withdrawals total
        0L, // donation
        Certificates.NONE,
        collateral,
        List.of(), // requiredSigners
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(), // referenceInputs
        declaredNetworkId,
        -1L, // currentTreasuryValue
        List.of(), // requiredKeyWitnesses
        withdrawals,
        List.of(), // requiredScriptWitnesses
        false);
  }

  private static Transaction.Output output(byte[] addr, long coin, int valueSize) {
    return new Transaction.Output(addr, Transaction.Value.ada(coin), OUTPUT_SIZE, valueSize);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  /** A 29-byte CIP-19 enterprise payment address on the given network. */
  private static byte[] address(int networkId) {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) (0x60 | (networkId & 0x0F));
    return a;
  }

  /** A 29-byte type-14 (key) reward account on the given network. */
  private static byte[] rewardAccount(int networkId) {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22);
    a[0] = (byte) (0xE0 | (networkId & 0x0F));
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Q7: an output paying to a Byron (bootstrap) address of another network is refused with {@code
 * WrongNetwork}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code validateWrongNetwork} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-492}) fails when {@code getNetwork
 * a /= netId} for any output address, and Babbage, Conway and Dijkstra run it over every output and
 * the collateral return ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-412}, {@code
 * allSizedOutputsTxBodyF}). For a bootstrap address {@code getNetwork} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:173-178}) reads the Byron attributes:
 * {@code NetworkTestnet} when the network-magic attribute (key 2) is present, {@code Mainnet}
 * otherwise. The relays' {@code cardano-ledger-conway-1.22.1.0} has the same ({@code
 * Shelley/Rules/Utxo.hs:479-490}, {@code Babbage/Rules/Utxo.hs:406-419}, {@code
 * Address.hs:173-178}). UTXO runs before the {@code is_valid} split, so the rule binds on a
 * chain-invalid transaction.
 *
 * <p>bean read the network from the Shelley header's low nibble and answered "none" for every
 * address with header bit 7 set, so a Byron output was never compared.
 */
final class Regression_q7_bootstrap_output_network {

  private static final int MAINNET = 1;
  private static final int TESTNET = 0;
  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);

  /** A Byron address with no attributes: mainnet ({@code NetworkMainOrStage}). */
  private static final byte[] BYRON_MAINNET = byron(new byte[] {(byte) 0xa0});

  /**
   * A Byron address carrying the network-magic attribute {@code {2: h'01'}} (the bytes are the CBOR
   * of the magic, here preprod's 1): testnet.
   */
  private static final byte[] BYRON_TESTNET =
      byron(
          new CborWriter()
              .writeMapHeader(1)
              .writeUInt(2)
              .writeBytes(new CborWriter().writeUInt(1).toByteArray())
              .toByteArray());

  // ---- the helper -----------------------------------------------------------------------------

  /** The network of a Byron address is read from its attributes; a malformed one has none. */
  @Test
  void theNetworkOfAByronAddressIsReadFromItsAttributes() {
    assertEquals(MAINNET, Addresses.networkId(BYRON_MAINNET));
    assertEquals(TESTNET, Addresses.networkId(BYRON_TESTNET));
    byte[] crcBad = BYRON_MAINNET.clone();
    crcBad[crcBad.length - 1] ^= 1;
    assertEquals(-1, Addresses.networkId(crcBad), "a malformed address has no network");
    assertEquals(-1, Addresses.networkId(new byte[] {(byte) 0x82}));
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Admission, both directions. */
  @Test
  void admissionRefusesAByronOutputOfAnotherNetwork() {
    for (Object[] c : new Object[][] {{MAINNET, BYRON_TESTNET}, {TESTNET, BYRON_MAINNET}}) {
      int network = (int) c[0];
      byte[] address = (byte[]) c[1];
      LedgerValidator validator = validator(network);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyTransaction(tx(address, null, false), new WitnessSet(List.of())),
              "network " + network);
      ConwayApplyTxErr.WrongNetwork failure =
          assertInstanceOf(
              ConwayApplyTxErr.WrongNetwork.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertEquals(network, failure.network());
      assertArrayEquals(address, failure.addresses().get(0));
      assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
    }
  }

  /** (−) A followed transaction, on both arms of the {@code is_valid} split. */
  @Test
  void aBlockTransactionWithAByronOutputOfAnotherNetworkIsRefused() {
    for (boolean valid : new boolean[] {true, false}) {
      for (Object[] c : new Object[][] {{MAINNET, BYRON_TESTNET}, {TESTNET, BYRON_MAINNET}}) {
        int network = (int) c[0];
        byte[] address = (byte[]) c[1];
        LedgerValidator validator = validator(network);
        ValidationException refused =
            assertThrows(
                ValidationException.class,
                () ->
                    validator.applyBlockTransaction(blockTx(tx(address, null, true), valid), SLOT),
                "network " + network + ", is_valid " + valid);
        assertInstanceOf(
            ConwayApplyTxErr.WrongNetwork.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
        assertTrue(validator.contains(SPENT));
        assertTrue(validator.contains(COLLATERAL));
      }
    }
  }

  /** (−) The collateral return is an output too ({@code allSizedOutputsTxBodyF}). */
  @Test
  void aByronCollateralReturnOfAnotherNetworkIsRefused() {
    for (boolean valid : new boolean[] {true, false}) {
      LedgerValidator validator = validator(MAINNET);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator.applyBlockTransaction(
                      blockTx(tx(shelley(MAINNET), BYRON_TESTNET, true), valid), SLOT),
              "is_valid " + valid);
      ConwayApplyTxErr.WrongNetwork failure =
          assertInstanceOf(
              ConwayApplyTxErr.WrongNetwork.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertArrayEquals(BYRON_TESTNET, failure.addresses().get(0));
    }
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A Byron output of the node's network is created, on both paths, and as the return. */
  @Test
  void aByronOutputOfTheNodesNetworkIsAccepted() {
    for (Object[] c : new Object[][] {{MAINNET, BYRON_MAINNET}, {TESTNET, BYRON_TESTNET}}) {
      int network = (int) c[0];
      byte[] address = (byte[]) c[1];

      LedgerValidator admitting = validator(network);
      assertDoesNotThrow(
          () -> admitting.applyTransaction(tx(address, null, false), new WitnessSet(List.of())),
          "network " + network);
      assertFalse(admitting.contains(SPENT), "the transaction is admitted");

      LedgerValidator followed = validator(network);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(tx(address, address, true), true), SLOT),
          "network " + network);
      assertFalse(followed.contains(SPENT), "the transaction is applied");
    }
  }

  /** (+) A validator with no expected network judges no network rule. */
  @Test
  void withoutAnExpectedNetworkTheRuleIsOff() {
    assertDoesNotThrow(
        () ->
            validator(-1)
                .applyTransaction(tx(BYRON_TESTNET, null, false), new WitnessSet(List.of())));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A CRC-valid Byron address: {@code [#6.24(bytes .cbor [root, attributes, 0]), crc32]}. */
  private static byte[] byron(byte[] attributes) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(filled(28, 0x77))
            .writeEncoded(attributes)
            .writeUInt(0)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  /** An enterprise key address of {@code network}. */
  private static byte[] shelley(int network) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) (0x60 | network);
    return address;
  }

  private static LedgerValidator validator(int networkId) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0), networkId);
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /**
   * A balanced transaction paying everything to {@code address}, with a collateral input when
   * {@code withCollateral} and, when {@code collateralReturn} is given, a return paying the whole
   * collateral back to it.
   */
  private static Transaction tx(byte[] address, byte[] collateralReturn, boolean withCollateral) {
    Transaction.Output returned =
        collateralReturn == null
            ? null
            : new Transaction.Output(collateralReturn, Transaction.Value.ada(5_000_000L));
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), returned, 0)
            : Transaction.Collateral.NONE);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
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

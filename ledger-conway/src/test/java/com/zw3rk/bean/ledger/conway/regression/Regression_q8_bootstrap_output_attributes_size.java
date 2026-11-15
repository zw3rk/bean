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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Q8: an output paying to a Byron (bootstrap) address whose attributes are larger than 64 bytes is
 * refused with {@code OutputBootAddrAttrsTooBig}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code validateOutputBootAddrAttrsTooBig} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:551-564}) fails for every output whose
 * bootstrap address has {@code bootstrapAddressAttrsSize addr > 64}; Babbage, Conway and Dijkstra
 * run it over the outputs and the collateral return ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-407}). The size ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:334-340}) is the length of the HD
 * derivation-path payload, when the address has one, plus {@code unknownAttributesLength}. In the
 * Byron attribute map ({@code eras/byron/ledger/impl/src/Cardano/Chain/Common/
 * AddrAttributes.hs:121-143, :178-179}, {@code Attributes.hs:140-142, :213-235}) key 1 is that
 * payload, a byte string holding the CBOR of the payload's own byte string; key 2 is the network
 * magic, which is a known attribute and does not count; every other key is unknown and counts the
 * length of its value. The relays' {@code cardano-ledger-conway-1.22.1.0} has the same ({@code
 * Shelley/Rules/Utxo.hs:548-561}, {@code Babbage/Rules/Utxo.hs:406-414}, {@code
 * Address.hs:334-340}; the Byron files are identical). UTXO runs before the {@code is_valid} split.
 *
 * <p>bean decoded a Byron output address and never measured its attributes.
 */
final class Regression_q8_bootstrap_output_attributes_size {

  private static final int MAINNET = 1;
  private static final int TESTNET = 0;
  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);

  /** Attribute 1: a byte string holding the CBOR of the {@code payload}-byte HD payload. */
  private static byte[] derivationPath(int payload) {
    return new CborWriter().writeBytes(filled(payload, 0x11)).toByteArray();
  }

  /** The CBOR attribute map of {@code key => value} pairs, in the order given. */
  private static byte[] attributes(Object... keysAndValues) {
    CborWriter w = new CborWriter().writeMapHeader(keysAndValues.length / 2);
    for (int i = 0; i < keysAndValues.length; i += 2) {
      w.writeUInt((int) keysAndValues[i]).writeBytes((byte[]) keysAndValues[i + 1]);
    }
    return w.toByteArray();
  }

  private static final byte[] MAGIC = new CborWriter().writeUInt(1).toByteArray(); // attribute 2

  /** Mainnet addresses whose attributes measure 65 bytes. */
  private static Map<String, byte[]> tooBig() {
    Map<String, byte[]> addresses = new LinkedHashMap<>();
    addresses.put("a 65-byte HD payload", byron(attributes(1, derivationPath(65))));
    addresses.put("a 65-byte unknown attribute", byron(attributes(3, filled(65, 0x22))));
    addresses.put(
        "a 40-byte HD payload and a 25-byte unknown attribute",
        byron(attributes(1, derivationPath(40), 5, filled(25, 0x22))));
    addresses.put(
        "two unknown attributes of 32 and 33 bytes",
        byron(attributes(3, filled(32, 0x22), 200, filled(33, 0x23))));
    return addresses;
  }

  /** Mainnet addresses whose attributes measure 64 bytes or less. */
  private static Map<String, byte[]> withinTheBound() {
    Map<String, byte[]> addresses = new LinkedHashMap<>();
    addresses.put("no attributes", byron(attributes()));
    addresses.put(
        "a 28-byte HD payload, as Daedalus made", byron(attributes(1, derivationPath(28))));
    addresses.put("a 64-byte HD payload", byron(attributes(1, derivationPath(64))));
    addresses.put("a 64-byte unknown attribute", byron(attributes(3, filled(64, 0x22))));
    addresses.put(
        "a 40-byte HD payload and a 24-byte unknown attribute",
        byron(attributes(1, derivationPath(40), 5, filled(24, 0x22))));
    return addresses;
  }

  // ---- the measure ----------------------------------------------------------------------------

  /** {@code bootstrapAddressAttrsSize}: the HD payload plus the unknown attributes. */
  @Test
  void theAttributesOfAByronAddressAreMeasuredAsUpstreamMeasuresThem() {
    assertEquals(0, Addresses.bootstrapAttributesSize(byron(attributes())));
    assertEquals(28, Addresses.bootstrapAttributesSize(byron(attributes(1, derivationPath(28)))));
    assertEquals(65, Addresses.bootstrapAttributesSize(byron(attributes(1, derivationPath(65)))));
    assertEquals(33, Addresses.bootstrapAttributesSize(byron(attributes(7, filled(33, 0x22)))));
    assertEquals(
        28 + 33,
        Addresses.bootstrapAttributesSize(
            byron(attributes(1, derivationPath(28), 2, MAGIC, 7, filled(33, 0x22)))),
        "the network magic is a known attribute and does not count");
    assertEquals(0, Addresses.bootstrapAttributesSize(byron(attributes(2, MAGIC))));
    assertEquals(-1, Addresses.bootstrapAttributesSize(filled(29, 0x61)), "a Shelley address");
    assertEquals(-1, Addresses.bootstrapAttributesSize(new byte[] {(byte) 0x82}), "malformed");
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Admission refuses the output and names it. */
  @Test
  void admissionRefusesAByronOutputWhoseAttributesExceedSixtyFourBytes() {
    tooBig()
        .forEach(
            (what, address) -> {
              LedgerValidator validator = validator(MAINNET);
              ValidationException refused =
                  assertThrows(
                      ValidationException.class,
                      () ->
                          validator.applyTransaction(
                              tx(address, null, false), new WitnessSet(List.of())),
                      what);
              ConwayApplyTxErr.BootstrapAddrAttrsTooBig failure =
                  assertInstanceOf(
                      ConwayApplyTxErr.BootstrapAddrAttrsTooBig.class,
                      refused.structuredError().orElse(null),
                      what + ": " + refused.getMessage());
              assertEquals(1, failure.outputs().size(), what);
              assertArrayEquals(address, failure.outputs().get(0).address(), what);
              assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
            });
  }

  /** (−) A followed transaction, on both arms of the {@code is_valid} split. */
  @Test
  void aBlockTransactionWithSuchAnOutputIsRefused() {
    for (boolean valid : new boolean[] {true, false}) {
      tooBig()
          .forEach(
              (what, address) -> {
                LedgerValidator validator = validator(MAINNET);
                ValidationException refused =
                    assertThrows(
                        ValidationException.class,
                        () ->
                            validator.applyBlockTransaction(
                                blockTx(tx(address, null, true), valid), SLOT),
                        what + ", is_valid " + valid);
                assertInstanceOf(
                    ConwayApplyTxErr.BootstrapAddrAttrsTooBig.class,
                    refused.structuredError().orElse(null),
                    what + ": " + refused.getMessage());
                assertTrue(validator.contains(SPENT));
                assertTrue(validator.contains(COLLATERAL));
              });
    }
  }

  /** (−) The collateral return is an output too ({@code allSizedOutputsTxBodyF}). */
  @Test
  void aCollateralReturnWithSuchAnAddressIsRefused() {
    byte[] big = tooBig().values().iterator().next();
    for (boolean valid : new boolean[] {true, false}) {
      LedgerValidator validator = validator(MAINNET);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator.applyBlockTransaction(
                      blockTx(tx(shelley(MAINNET), big, true), valid), SLOT),
              "is_valid " + valid);
      ConwayApplyTxErr.BootstrapAddrAttrsTooBig failure =
          assertInstanceOf(
              ConwayApplyTxErr.BootstrapAddrAttrsTooBig.class,
              refused.structuredError().orElse(null),
              refused.getMessage());
      assertArrayEquals(big, failure.outputs().get(0).address());
    }
  }

  /** (−) The bound is not a network rule: it is judged without an expected network too. */
  @Test
  void theBoundIsJudgedWithoutAnExpectedNetwork() {
    byte[] big = tooBig().values().iterator().next();
    assertThrows(
        ValidationException.class,
        () -> validator(-1).applyTransaction(tx(big, null, false), new WitnessSet(List.of())));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Attributes of 64 bytes or less are created on both paths, and as the return. */
  @Test
  void aByronOutputWhoseAttributesFitIsAccepted() {
    withinTheBound()
        .forEach(
            (what, address) -> {
              LedgerValidator admitting = validator(MAINNET);
              assertDoesNotThrow(
                  () ->
                      admitting.applyTransaction(
                          tx(address, null, false), new WitnessSet(List.of())),
                  what);
              assertFalse(admitting.contains(SPENT), "admitted: " + what);

              LedgerValidator followed = validator(MAINNET);
              assertDoesNotThrow(
                  () ->
                      followed.applyBlockTransaction(
                          blockTx(tx(address, address, true), true), SLOT),
                  what);
              assertFalse(followed.contains(SPENT), "applied: " + what);
            });
  }

  /** (+) On a testnet the magic attribute rides along and still does not count. */
  @Test
  void theNetworkMagicDoesNotCountTowardsTheBound() {
    byte[] address = byron(attributes(1, derivationPath(64), 2, MAGIC));
    LedgerValidator followed = validator(TESTNET);
    assertDoesNotThrow(
        () -> followed.applyBlockTransaction(blockTx(tx(address, address, true), true), SLOT));
    assertFalse(followed.contains(SPENT));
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

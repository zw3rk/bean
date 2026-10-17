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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Q20: the collateral return of a Dijkstra transaction may not pay to a pointer address.
 *
 * <p>The rule, the same in all three revisions: the top transaction's UTXO runs {@code
 * validateNoPtrInCollateralReturn}, which fails with {@code PtrPresentInCollateralReturn} when the
 * collateral return's address is {@code Addr _ _ (StakeRefPtr _)} (cardano-ledger {@code
 * a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:250-261}, run at
 * {@code :445}; the Leios testnet's {@code d93c6546}, {@code :245-256}, run at {@code :403}; {@code
 * cardano-ledger-conway-1.22.1.0}, {@code :242-253}, run at {@code :283}). It is a static rule
 * ({@code failOnJustStatic}), so it binds with or without sub-transactions. A sub-transaction body
 * cannot carry key 16 at all.
 *
 * <p>From protocol major 9 a pointer address whose pointer fits its fields is a valid output
 * address, so bean's only check of the collateral return's address kept it, and both the
 * single-level and the hierarchy path accepted the transaction.
 */
final class Regression_q20_collateral_return_is_no_pointer {

  private static final byte[] COLLATERAL_IN = HierarchyWire.filled(32, 0xC0);

  /**
   * A CIP-19 pointer address on network 0: header type {@code headerType} (4: key payment, 5:
   * script payment), a 28-byte payment hash, and the pointer slot 1, tx index 2, cert index 3.
   */
  private static byte[] pointerAddress(int headerType) {
    byte[] address = new byte[1 + 28 + 3];
    address[0] = (byte) (headerType << 4);
    System.arraycopy(HierarchyWire.keyHash(), 0, address, 1, 28);
    address[29] = 1;
    address[30] = 2;
    address[31] = 3;
    return address;
  }

  /** A CIP-19 enterprise address (header type 6) on network 0. */
  private static byte[] enterpriseAddress() {
    byte[] address = new byte[1 + 28];
    address[0] = 0x60;
    System.arraycopy(HierarchyWire.keyHash(), 0, address, 1, 28);
    return address;
  }

  /** {@code {0: address, 1: coin}}. */
  private static byte[] output(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** Key 13: one collateral input. */
  private static Field collateralInputs() {
    return new Field(13, HierarchyWire.set(HierarchyWire.input(COLLATERAL_IN)));
  }

  /** Key 16: the collateral return. */
  private static Field collateralReturn(byte[] address) {
    return new Field(16, output(address, 1_000_000L));
  }

  /** A transaction with no sub-transactions whose collateral return pays to {@code address}. */
  private static byte[] singleLevel(byte[] address) {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            collateralInputs(),
            collateralReturn(address)));
  }

  /** The same as the parent of a hierarchy with one sub-transaction. */
  private static byte[] hierarchy(byte[] address) {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            collateralInputs(),
            collateralReturn(address),
            subTransactions(signed(subBody()))));
  }

  /** The hierarchy's UTxO and a key-locked collateral input. */
  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(COLLATERAL_IN, 0),
        new UtxoEntry(2_000_000L, Credential.keyHash(HierarchyWire.keyHash()), MultiAsset.EMPTY));
    return utxo;
  }

  private static void assertRefused(byte[] tx, LeiosPrototype prototype) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyWire.validator(utxo())
                    .validate(DijkstraTx.decodeTransaction(tx, prototype)));
    assertTrue(refused.getMessage().contains("PtrPresentInCollateralReturn"), refused.getMessage());
  }

  private static void assertAccepted(byte[] tx, LeiosPrototype prototype) {
    assertDoesNotThrow(
        () ->
            HierarchyWire.validator(utxo()).validate(DijkstraTx.decodeTransaction(tx, prototype)));
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) A pointer collateral return on a transaction with no sub-transactions. */
  @Test
  void aSingleLevelPointerCollateralReturnIsRefused() {
    assertRefused(singleLevel(pointerAddress(4)), LeiosPrototype.W36);
    assertRefused(singleLevel(pointerAddress(4)), LeiosPrototype.NONE);
  }

  /** (−) A pointer collateral return whose payment part is a script. */
  @Test
  void aScriptPaymentPointerCollateralReturnIsRefused() {
    assertRefused(singleLevel(pointerAddress(5)), LeiosPrototype.W36);
  }

  /** (−) A pointer collateral return on the parent of a hierarchy. */
  @Test
  void aHierarchyParentsPointerCollateralReturnIsRefused() {
    assertRefused(hierarchy(pointerAddress(4)), LeiosPrototype.W36);
    assertRefused(hierarchy(pointerAddress(4)), LeiosPrototype.NONE);
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) An enterprise collateral return, with and without sub-transactions. */
  @Test
  void anEnterpriseCollateralReturnIsAccepted() {
    assertAccepted(singleLevel(enterpriseAddress()), LeiosPrototype.W36);
    assertAccepted(hierarchy(enterpriseAddress()), LeiosPrototype.W36);
  }

  /** (+) A pointer address in an ordinary output: the rule binds the collateral return alone. */
  @Test
  void aPointerAddressInAnOrdinaryOutputIsAccepted() {
    byte[] tx =
        signed(
            body(
                inputs(PARENT_IN),
                new Field(
                    1,
                    new CborWriter()
                        .writeArrayHeader(1)
                        .writeEncoded(output(pointerAddress(4), PARENT_COIN - FEE))
                        .toByteArray()),
                fee(FEE),
                collateralInputs(),
                collateralReturn(enterpriseAddress())));
    assertAccepted(tx, LeiosPrototype.W36);
  }
}

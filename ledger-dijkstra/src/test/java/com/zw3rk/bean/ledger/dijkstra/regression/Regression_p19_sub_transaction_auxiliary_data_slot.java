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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.auxiliaryDataHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.vkeyWitnesses;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P19: the third element of a sub-transaction is {@code nil} or auxiliary data, and auxiliary data
 * is a map, a list or a tagged item.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: a sub-transaction decodes as {@code [body,
 * witness_set, decodeNullStrictMaybe decCBOR]} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:179-184}), the third field a {@code
 * TxAuxData}, whose decoder picks its form by the first token and fails on every token that opens
 * neither a map, a list nor a tag ({@code decodeTxAuxDataByTokenType}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:302-313}: {@code "Failed to decode
 * AlonzoTxAuxData"}). The relays' {@code cardano-ledger-conway-1.22.1.0} has the same two decoders
 * ({@code Dijkstra/Tx.hs:152-157}, {@code Alonzo/TxAuxData.hs:237-248}).
 *
 * <p>bean kept every item that is not {@code nil} as the sub-transaction's auxiliary data, an
 * integer or a string included, and nothing read it again.
 *
 * <p>The sub-transaction body declares the hash of the third element (key 7), so in the refused
 * hierarchies the shape of that element is the only thing wrong.
 */
final class Regression_p19_sub_transaction_auxiliary_data_slot {

  private static final HexFormat HEX = HexFormat.of();

  /** Items that are not auxiliary data: an unsigned and a negative integer, bytes, text. */
  private static final Map<String, byte[]> NOT_AUXILIARY_DATA = new LinkedHashMap<>();

  /** Auxiliary data in each of its three forms. */
  private static final Map<String, byte[]> AUXILIARY_DATA = new LinkedHashMap<>();

  static {
    NOT_AUXILIARY_DATA.put("the integer 1", HEX.parseHex("01"));
    NOT_AUXILIARY_DATA.put("the integer -1", HEX.parseHex("20"));
    NOT_AUXILIARY_DATA.put("a byte string", HEX.parseHex("4100"));
    NOT_AUXILIARY_DATA.put("a text string", HEX.parseHex("6161"));
    AUXILIARY_DATA.put("a metadata map", HEX.parseHex("a10001"));
    AUXILIARY_DATA.put("a [metadata, scripts] list", HEX.parseHex("82a080"));
    AUXILIARY_DATA.put("a tag-259 map", HEX.parseHex("d90103a100a10001"));
  }

  /** A sub-transaction whose third element is {@code third} and whose body declares its hash. */
  private static byte[] subTransaction(byte[] third) {
    byte[] rawBody = subBody(auxiliaryDataHash(Blake2b.hash256(third)));
    return signed(rawBody, third);
  }

  private static byte[] parent(byte[] subTransaction) {
    return parentBody(subTransactions(subTransaction));
  }

  private static void validate(byte[] rawParentBody) {
    HierarchyWire.validator(HierarchyWire.utxo())
        .validate(DijkstraTx.decodeTransaction(signed(rawParentBody)));
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) The sub-transaction set itself does not decode. */
  @Test
  void aThirdElementThatIsNotAuxiliaryDataFailsTheDecodeOfTheSubTransaction() {
    NOT_AUXILIARY_DATA.forEach(
        (name, third) ->
            assertThrows(
                IllegalStateException.class,
                () ->
                    SubTransaction.decodeOrderedSet(set(subTransaction(third)), LeiosPrototype.NONE),
                name));
  }

  /** (−) So the hierarchy that carries it is not judged valid. */
  @Test
  void aHierarchyWhoseSubTransactionCarriesSuchAnElementIsRefused() {
    NOT_AUXILIARY_DATA.forEach(
        (name, third) ->
            assertThrows(
                IllegalStateException.class, () -> validate(parent(subTransaction(third))), name));
  }

  /** (−) And a block transaction that carries it does not decode under the Dijkstra decoder. */
  @Test
  void aBlockTransactionWhoseSubTransactionCarriesSuchAnElementDoesNotDecode() {
    NOT_AUXILIARY_DATA.forEach(
        (name, third) -> {
          byte[] rawBody = parent(subTransaction(third));
          assertThrows(
              IllegalStateException.class,
              () ->
                  DijkstraTxLevels.INSTANCE.requireEraDecodes(
                      rawBody, vkeyWitnesses(rawBody), new IllegalStateException("conway")),
              name);
        });
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) {@code nil}: the sub-transaction carries no auxiliary data. */
  @Test
  void aNilThirdElementDecodesAsNoAuxiliaryData() {
    byte[] sub = signed(subBody());
    List<SubTransaction> decoded = SubTransaction.decodeOrderedSet(set(sub), LeiosPrototype.NONE);
    assertEquals(1, decoded.size());
    assertNull(decoded.get(0).rawAuxiliaryData());
    assertDoesNotThrow(() -> validate(parent(sub)));
  }

  /** (+) Each form of auxiliary data decodes, is kept verbatim, and the hierarchy validates. */
  @Test
  void auxiliaryDataInEachOfItsFormsDecodes() {
    AUXILIARY_DATA.forEach(
        (name, third) -> {
          byte[] sub = subTransaction(third);
          List<SubTransaction> decoded =
              SubTransaction.decodeOrderedSet(set(sub), LeiosPrototype.NONE);
          assertEquals(
              HEX.formatHex(third), HEX.formatHex(decoded.get(0).rawAuxiliaryData()), name);
          byte[] rawBody = parent(sub);
          assertDoesNotThrow(() -> validate(rawBody), name);
          assertDoesNotThrow(
              () ->
                  DijkstraTxLevels.INSTANCE.requireEraDecodes(
                      rawBody, vkeyWitnesses(rawBody), new IllegalStateException("conway")),
              name);
        });
  }
}

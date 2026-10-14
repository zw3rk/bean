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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guardMap;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.nil;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.requiredTopLevelGuards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.vkeyWitnesses;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.RequiredTopLevelGuards;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P20, the decoding half: a datum of {@code required_top_level_guards} (body key 24) is {@code nil}
 * or Plutus {@code Data}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: key 24 decodes with {@code decodeMap decCBOR
 * (decodeNullStrictMaybe decCBOR)} into a map of credential to {@code StrictMaybe (Data era)}
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:433-439}), and {@code Data}
 * decodes with plutus-core's own decoder ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:99-113}), which knows integers, byte
 * strings of at most 64 bytes a chunk, lists, maps and constructor tags and fails on everything
 * else. The relays' {@code cardano-ledger-conway-1.22.1.0} decodes the key of a sub-transaction
 * body with the same two decoders ({@code Dijkstra/TxBody.hs:408-414}, {@code
 * Plutus/Data.hs:89-97}).
 *
 * <p>bean kept every item that is not {@code nil} as the datum, a text string included, whatever
 * the credential, and the body decoded.
 */
final class Regression_p20_guard_datum_is_plutus_data {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] SCRIPT_HASH = filled(28, 0x5C);

  /** Items plutus-core's {@code Data} decoder fails on. */
  private static final Map<String, byte[]> NOT_DATA = new LinkedHashMap<>();

  /** {@code Data} values, one per constructor of the type. */
  private static final Map<String, byte[]> DATA = new LinkedHashMap<>();

  static {
    NOT_DATA.put("a text string", HEX.parseHex("6161"));
    NOT_DATA.put("a byte string of 65 bytes", HEX.parseHex("5841" + "11".repeat(65)));
    NOT_DATA.put("tag 24", HEX.parseHex("d8184100"));
    NOT_DATA.put("a list holding a text string", HEX.parseHex("816161"));
    DATA.put("the integer 42", HEX.parseHex("182a"));
    DATA.put("a byte string of 64 bytes", HEX.parseHex("5840" + "11".repeat(64)));
    DATA.put("a bignum", HEX.parseHex("c24101"));
    DATA.put("a list", HEX.parseHex("820102"));
    DATA.put("a map", HEX.parseHex("a10102"));
    DATA.put("constructor 0", HEX.parseHex("d87980"));
  }

  /** The body of a hierarchy whose sub-transaction carries {@code guardMap} at key 24. */
  private static byte[] parentOfSubWith(byte[]... credentialsAndDatums) {
    return parentBody(
        subTransactions(signed(subBody(requiredTopLevelGuards(credentialsAndDatums)))));
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) The map does not decode, for a script credential and for a key hash alike. */
  @Test
  void aDatumThatIsNotPlutusDataFailsTheDecodeOfTheMap() {
    NOT_DATA.forEach(
        (name, datum) -> {
          assertThrows(
              IllegalStateException.class,
              () -> RequiredTopLevelGuards.decode(guardMap(scriptCredential(SCRIPT_HASH), datum)),
              name + " under a script credential");
          assertThrows(
              IllegalStateException.class,
              () -> RequiredTopLevelGuards.decode(guardMap(keyHashCredential(), datum)),
              name + " under a key hash");
        });
  }

  /** (−) So a hierarchy whose sub-transaction carries it is not judged valid. */
  @Test
  void aHierarchyWhoseSubTransactionCarriesSuchADatumIsRefused() {
    NOT_DATA.forEach(
        (name, datum) -> {
          byte[] tx = signed(parentOfSubWith(scriptCredential(SCRIPT_HASH), datum));
          assertThrows(
              IllegalStateException.class,
              () ->
                  HierarchyWire.validator(HierarchyWire.utxo())
                      .validate(DijkstraTx.decodeTransaction(tx)),
              name);
        });
  }

  /** (−) And a block transaction that carries it does not decode under the Dijkstra decoder. */
  @Test
  void aBlockTransactionWhoseSubTransactionCarriesSuchADatumDoesNotDecode() {
    NOT_DATA.forEach(
        (name, datum) -> {
          byte[] rawBody = parentOfSubWith(scriptCredential(SCRIPT_HASH), datum);
          assertThrows(
              IllegalStateException.class,
              () ->
                  DijkstraTxLevels.INSTANCE.requireEraDecodes(
                      rawBody, vkeyWitnesses(rawBody), new IllegalStateException("conway")),
              name);
        });
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) Every form of {@code Data} decodes and is kept verbatim. */
  @Test
  void aPlutusDataDatumDecodesAndIsKeptVerbatim() {
    DATA.forEach(
        (name, datum) -> {
          RequiredTopLevelGuards guards =
              RequiredTopLevelGuards.decode(guardMap(scriptCredential(SCRIPT_HASH), datum));
          assertArrayEquals(datum, guards.entries().get(0).datum().orElseThrow(), name);
          byte[] rawBody = parentOfSubWith(scriptCredential(SCRIPT_HASH), datum);
          assertDoesNotThrow(
              () ->
                  DijkstraTxLevels.INSTANCE.requireEraDecodes(
                      rawBody, vkeyWitnesses(rawBody), new IllegalStateException("conway")),
              name);
        });
  }

  /** (+) {@code nil} is no datum. */
  @Test
  void aNilDatumDecodesAsNoDatum() {
    RequiredTopLevelGuards guards =
        RequiredTopLevelGuards.decode(
            guardMap(keyHashCredential(), nil(), scriptCredential(SCRIPT_HASH), nil()));
    assertFalse(guards.entries().get(0).datum().isPresent());
    assertFalse(guards.entries().get(1).datum().isPresent());
  }
}

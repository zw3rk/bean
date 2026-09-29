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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import org.junit.jupiter.api.Test;

/**
 * WS51 M3: a redeemers witness (witness_set key 5) whose legacy-array (list) form is wrapped in
 * CBOR tag 258 was accepted at PV 9-11 ({@code ConwayTx}'s rewrite of the legacy branch kept {@code
 * if (r.peekMajorType() == 6) ConwayCbor.requireSetTag258(r);} in front of the array read).
 * Redeemers are not a {@code set<…>} in the Conway CDDL — upstream's decoder never accepts a tag
 * there, at any protocol version (cardano-ledger {@code a8202cd7f3}, {@code
 * Alonzo/TxWits.hs:552-583}): the {@code peekTokenType} dispatch only recognises {@code
 * TypeMapLenIndef}/{@code TypeMapLen} for the map form; anything else — including a tag token —
 * falls to {@code decodeListRedeemers} = {@code decodeNonEmptyList decodeAnnElement}, whose {@code
 * decodeList} = {@code decodeCollection decodeListLenOrIndef} expects a list-length token directly
 * ({@code cardano-ledger-binary Decoder.hs:536-541}) and fails outright on a tag. A tag-258-wrapped
 * list redeemer's {@code script_data_hash} is taken over the original (tagged) bytes, which bean
 * also hashes raw, so bean would admit and forge a transaction the network cannot even deserialise
 * — a self-fork bean's own follow path shares the same (over-lenient) decoder against.
 */
final class Regression_ws51_m3_tag258_redeemer_list_refused {

  // ---- (−) a tag-258-wrapped legacy list must be refused, at every PV the list form is legal ---

  @Test
  void tag258WrappedListRedeemersAreRefusedAtPv9() {
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSet(tag258ListRedeemer(), 9));
  }

  @Test
  void tag258WrappedListRedeemersAreRefusedAtPv11() {
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSet(tag258ListRedeemer(), 11));
  }

  // ---- (+) not stricter than upstream: the untagged list and the map form still decode ---------

  @Test
  void bareListRedeemersStillDecodeAtPv11() {
    assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(bareListRedeemer(), 11));
  }

  @Test
  void mapFormRedeemersStillDecodeAtPv11() {
    assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(mapFormRedeemer(), 11));
  }

  // ---- fixtures -----------------------------------------------------------------------------

  /** {@code witness_set} = {5: 258([[tag=0, index=0, data=I0, ex_units=[1,1]]])}. */
  private static byte[] tag258ListRedeemer() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  /** {@code witness_set} = {5: [[tag=0, index=0, data=I0, ex_units=[1,1]]]} — no tag. */
  private static byte[] bareListRedeemer() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  /** {@code witness_set} = {5: {[0,0]: [I0, [1,1]]}} — the Conway map form. */
  private static byte[] mapFormRedeemer() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }
}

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression DEF-02 (W-1): {@code (int) r.readUInt()} narrowed uint64 indices and discriminants
 * without verifying that the full 64-bit argument fits in a Word32 domain (0 .. 2^32 - 1).
 * Specifically:
 *
 * <ul>
 *   <li><b>Redeemer index</b> (map and legacy list form) — {@code 0x1_0000_0000L} aliased onto
 *       index 0, silently overwriting index 0 in the deduplication map.
 *   <li><b>Invalid transaction index</b> ({@code ConwayTx.decodeInvalidTransactions} and {@code
 *       ConwayBlockBody}) — {@code 0x1_0000_0000L} aliased to 0.
 *   <li><b>Certificate discriminants</b> ({@code DelegationCerts}, {@code StakeDelegationCerts}) —
 *       {@code 0x1_0000_0000 + k} aliased to certificate tag {@code k}.
 * </ul>
 *
 * Upstream rejects values outside Word32 at CBOR deserialization. Routing all sites through {@code
 * StrictCborReader.readWord32()} enforces Word32 bounds check before narrowing.
 */
final class Regression_def02_word32_index_bounds {

  private static byte[] mapFormRedeemerIndexWitnessSet(long index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2) // key: [tag, index]
        .writeUInt(0)
        .writeUInt(index)
        .writeArrayHeader(2) // value: [data, ex_units]
        .writeUInt(42)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] legacyFormRedeemerIndexWitnessSet(long index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4) // [tag, index, data, ex_units]
        .writeUInt(0)
        .writeUInt(index)
        .writeUInt(42)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] invalidTxArray(long index) {
    return new CborWriter().writeArrayHeader(1).writeUInt(index).toByteArray();
  }

  @Test
  void mapFormRedeemerIndexAliasIsRejected() {
    // 0x1_0000_0000 narrows to 0 via bare (int) cast
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeWitnessSet(mapFormRedeemerIndexWitnessSet(0x1_0000_0000L)));
    assertTrue(e.getMessage().contains("4294967296"), e.getMessage());
  }

  @Test
  void legacyFormRedeemerIndexAliasIsRejected() {
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeWitnessSet(legacyFormRedeemerIndexWitnessSet(0x1_0000_0000L)));
    assertTrue(e.getMessage().contains("4294967296"), e.getMessage());
  }

  @Test
  void validRedeemerIndexDecodesInBothForms() {
    WitnessSet map = ConwayTx.decodeWitnessSet(mapFormRedeemerIndexWitnessSet(42));
    assertEquals(1, map.redeemers().size());
    assertEquals(42, map.redeemers().get(0).index());

    WitnessSet legacy = ConwayTx.decodeWitnessSet(legacyFormRedeemerIndexWitnessSet(42));
    assertEquals(1, legacy.redeemers().size());
    assertEquals(42, legacy.redeemers().get(0).index());
  }

  @Test
  void invalidTransactionsArrayAliasIsRejected() {
    byte[] bytes = invalidTxArray(0x1_0000_0000L);
    assertThrows(
        CborException.class,
        () -> ConwayTx.decodeInvalidTransactions(MemorySegment.ofArray(bytes)));
  }

  @Test
  void validInvalidTransactionsArrayDecodes() {
    byte[] bytes = invalidTxArray(7);
    Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(MemorySegment.ofArray(bytes));
    assertEquals(Set.of(7), invalid);
  }

  @Test
  void delegationCertsTagAliasIsRejected() {
    // A cert array carrying [0x1_0000_0009L, ...]: if narrowed with (int), it aliases to tag 9
    // (VoteDelegation)
    byte[] bytes =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(0x1_0000_0009L)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[28]) // stake credential
            .writeArrayHeader(1)
            .writeUInt(2) // drep abstain
            .toByteArray();
    assertThrows(
        CborException.class,
        () -> DelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(bytes))));
  }

  @Test
  void stakeDelegationCertsTagAliasIsRejected() {
    // A cert array carrying [0x1_0000_0000L, ...]: if narrowed with (int), it aliases to tag 0
    // (StakeRegistration)
    byte[] bytes =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0x1_0000_0000L)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[28]) // stake credential
            .toByteArray();
    assertThrows(
        CborException.class,
        () ->
            StakeDelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(bytes))));
  }

  @Test
  void conwayBlockBodyInvalidTransactionsAliasIsRejected() {
    byte[] txBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(100_000)
            .toByteArray();
    byte[] txWits = new CborWriter().writeMapHeader(0).toByteArray();
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(txBody).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeEncoded(txWits).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter()
                .writeArrayHeader(1)
                .writeUInt(0x1_0000_0000L)
                .toByteArray()); // invalid_transactions with aliased index
    assertThrows(
        CborException.class,
        () -> com.zw3rk.bean.ledger.conway.ConwayBlockBody.decode(segments));
  }

  @Test
  void snapshotGovStateLoaderGovActionIdAliasIsRejected() {
    byte[] txId = new byte[32];
    byte[] gas =
        new CborWriter()
            .writeArrayHeader(7)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0x1_0000_0000L) // gasId index aliased
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(4)
            .writeUInt(1_000_000)
            .writeBytes(new byte[29])
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeNull()
            .writeUInt(100)
            .writeUInt(200)
            .toByteArray();
    CborWriter govState = new CborWriter();
    govState.writeArrayHeader(7);
    govState.writeArrayHeader(1);
    govState.writeEncoded(gas);
    for (int i = 1; i < 7; i++) {
      govState.writeArrayHeader(0);
    }
    assertThrows(
        CborException.class,
        () ->
            com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.loadProposalGovActionStatesRaw(
                govState.toByteArray()));
  }
}

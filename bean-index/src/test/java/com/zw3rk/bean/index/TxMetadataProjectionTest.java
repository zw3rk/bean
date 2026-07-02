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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The per-tx auxiliary-data (metadata) index: folding a tx's aux data indexes its {@code {label =>
 * metadatum}} map by txId, rendered to the cardanoscan no-schema JSON; txs without aux data (or aux
 * carrying only scripts) contribute nothing; rollback removes a rolled-back block's metadata.
 */
final class TxMetadataProjectionTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction tx(byte[] txId) {
    return new Transaction(
        txId,
        List.of(new Transaction.Input(filled(32, 0xA1), 0)),
        List.of(new Transaction.Output(filled(57, 0x05), Transaction.Value.ada(1_000_000L))),
        1_000L);
  }

  private static WitnessSet emptyWits() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  private static BlockTransaction blockTx(byte[] txId, byte[] aux) {
    Transaction t = tx(txId);
    return new BlockTransaction(
        t, new byte[] {(byte) 0xA0}, emptyWits(), new byte[] {(byte) 0xA0}, aux, true);
  }

  /** Alonzo+ aux data (#6.259) carrying label 674 = {@code {msg: <s>}}. */
  private static byte[] aux674(String msg) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(674)
        .writeMapHeader(1)
        .writeText("msg")
        .writeText(msg)
        .toByteArray();
  }

  /** Alonzo+ aux data carrying a CIP-25 (label 721) map with a byte-string and an integer leaf. */
  private static byte[] aux721Mixed() {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(721)
        .writeMapHeader(2)
        .writeText("count")
        .writeUInt(7) // integer leaf → JSON number
        .writeText("hash")
        .writeBytes(new byte[] {0x0A, (byte) 0xBC}) // byte-string leaf → "0x..."
        .toByteArray();
  }

  private static IndexPoint point(long slot, int fill) {
    return new IndexPoint(slot, filled(32, fill));
  }

  @Test
  void indexesMetadataByTxIdAndRendersNoSchemaJson() {
    TxMetadataProjection meta = new TxMetadataProjection();
    byte[] withMeta = filled(32, 0x10);
    byte[] noMeta = filled(32, 0x20);
    meta.apply(
        new IngestBlock(
            point(500, 0x01), 10, List.of(blockTx(withMeta, aux674("gm")), blockTx(noMeta, null))));

    assertEquals(1, meta.size(), "only the tx carrying aux data is indexed");
    assertEquals("{\"674\":{\"msg\":\"gm\"}}", meta.metadataJson(withMeta).orElseThrow());
    assertTrue(meta.metadataJson(noMeta).isEmpty(), "a tx without aux data has no metadata");
  }

  @Test
  void rendersIntegerAndByteStringLeaves() {
    TxMetadataProjection meta = new TxMetadataProjection();
    byte[] txId = filled(32, 0x11);
    meta.apply(new IngestBlock(point(500, 0x01), 10, List.of(blockTx(txId, aux721Mixed()))));

    String json = meta.metadataJson(txId).orElseThrow();
    assertTrue(json.contains("\"721\":"), json);
    assertTrue(json.contains("\"count\":7"), json); // integer leaf → JSON number, unquoted
    assertTrue(json.contains("\"hash\":\"0x0abc\""), json); // byte string → "0x"-prefixed hex
  }

  @Test
  void auxWithOnlyScriptsHasNoMetadata() {
    // #6.259({ 1 => [] }) — native scripts only, no metadata map (key 0 absent).
    byte[] scriptsOnly =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(1) // 1 => native scripts
            .writeArrayHeader(0)
            .toByteArray();
    TxMetadataProjection meta = new TxMetadataProjection();
    byte[] txId = filled(32, 0x12);
    meta.apply(new IngestBlock(point(500, 0x01), 10, List.of(blockTx(txId, scriptsOnly))));

    assertEquals(0, meta.size());
    assertTrue(meta.metadataJson(txId).isEmpty());
  }

  @Test
  void rollbackRemovesTheRolledBackBlocksMetadata() {
    TxMetadataProjection meta = new TxMetadataProjection();
    byte[] tx1 = filled(32, 0x10);
    byte[] tx2 = filled(32, 0x20);
    IndexPoint p1 = point(500, 0x01);
    meta.apply(new IngestBlock(p1, 10, List.of(blockTx(tx1, aux674("first")))));
    meta.apply(new IngestBlock(point(600, 0x02), 11, List.of(blockTx(tx2, aux674("second")))));
    assertEquals(2, meta.size());

    meta.rollbackTo(p1);
    assertEquals(1, meta.size());
    assertTrue(meta.metadataJson(tx1).isPresent(), "tx1's metadata survives the rollback");
    assertTrue(meta.metadataJson(tx2).isEmpty(), "tx2's metadata is removed by the rollback");
    assertEquals(p1, meta.tip().orElseThrow());

    meta.rollbackToOrigin();
    assertEquals(0, meta.size());
    assertTrue(meta.metadataJson(tx1).isEmpty());
    assertTrue(meta.tip().isEmpty());
  }

  @Test
  void rejectsNonMonotonicApply() {
    TxMetadataProjection meta = new TxMetadataProjection();
    IndexPoint p = point(500, 0x01);
    meta.apply(new IngestBlock(p, 10, List.of(blockTx(filled(32, 0x10), aux674("x")))));
    // Re-applying at the same point must be rejected (guards against double-fold on re-delivery).
    assertThrows(
        IllegalArgumentException.class,
        () -> meta.apply(new IngestBlock(p, 10, List.of(blockTx(filled(32, 0x11), aux674("y"))))));
    assertFalse(meta.metadataJson(filled(32, 0x11)).isPresent());
  }
}

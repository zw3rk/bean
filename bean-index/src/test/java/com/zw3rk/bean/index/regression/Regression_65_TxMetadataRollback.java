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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.TxMetadataProjection;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #65 (cardanoscan transaction {@code metadata}). The tx auxiliary data was
 * only known by slot, so the per-tx {@code metadata} field was null-stubbed. The {@link
 * TxMetadataProjection} folds each tx's {@code {label => metadatum}} map by txId off the ingest
 * bus, rollback-aware, so {@code ScanTxApi} serves a real per-tx metadata object.
 *
 * <p>This pins the fold + rollback: a tx with a 674 memo is indexed and served, a tx without aux
 * data is absent, and a reorg that drops the block carrying the metadata removes it (the bug this
 * prevents is metadata that survives a rollback, or is keyed by the wrong tx).
 */
final class Regression_65_TxMetadataRollback {

  /** Alonzo+ aux data (#6.259) with label 674 = {@code {msg: <s>}}. */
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

  private static Transaction tx(int fill) {
    return Fixtures.tx(
        fill,
        List.of(Fixtures.input(0xA1, 0)),
        List.of(Fixtures.adaOut(Fixtures.baseAddress(0x06, 0x07), 6_000_000L)));
  }

  @Test
  void metadataFoldsPerTxAndRollsBack() {
    TxMetadataProjection meta = new TxMetadataProjection();
    Transaction memoTx = tx(0x10);
    Transaction plainTx = tx(0x20);

    // Block 1: one tx with a 674 memo, one tx with no aux data.
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(memoTx, Fixtures.emptyWits(), aux674("gm bean"), true),
                Fixtures.btx(plainTx))));

    assertEquals("{\"674\":{\"msg\":\"gm bean\"}}", meta.metadataJson(memoTx.txId()).orElseThrow());
    assertTrue(meta.metadataJson(plainTx.txId()).isEmpty(), "no aux data ⇒ no metadata");

    // Block 2: a second memo tx.
    Transaction memoTx2 = tx(0x30);
    meta.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(Fixtures.btx(memoTx2, Fixtures.emptyWits(), aux674("second"), true))));
    assertEquals(2, meta.size());

    // A reorg drops block 2: its metadata must be removed, block 1's must survive.
    meta.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(1, meta.size());
    assertTrue(meta.metadataJson(memoTx.txId()).isPresent(), "block-1 metadata survives");
    assertTrue(meta.metadataJson(memoTx2.txId()).isEmpty(), "block-2 metadata is unwound");
  }
}

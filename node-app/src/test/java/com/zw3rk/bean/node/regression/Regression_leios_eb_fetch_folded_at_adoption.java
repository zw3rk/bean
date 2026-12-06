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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B3.4b regression (lode/plan/leios-block-adoption-milestone.md) — the <b>fold-at-adoption</b>
 * path: when the follow loop adopts a ranking block by the ordinary 2-arg {@link
 * BlockSink#applyBlock}, the {@link EbFoldingBlockSink} resolves the fetched Endorser-Block tx
 * bodies for that block's slot and folds their spends into the UTxO — so an EB-only spend is
 * applied even though the follow loop never calls the EB-aware apply directly.
 *
 * <p>This closes the deployment residue of #129: {@code Regression_129} proved {@code
 * SnapshotUtxoLsm.applyBlock(point, rb, ebTxBodies)} tombstones the input when called directly;
 * here the fetched EB txs reach that apply <em>through the follow loop's plain apply</em> via the
 * decorator, and an empty source leaves the RB-only behaviour intact (inert off the Leios path).
 * Reuses the exact magic-164 double-spend shape from {@code Regression_129}.
 */
final class Regression_leios_eb_fetch_folded_at_adoption {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long RB_SLOT = 1_689_116;

  /** The exact input the observed double-spend consumed on magic-164 (spent only in an EB). */
  private static final byte[] TARGET_TXID =
      HexFormat.of().parseHex("01c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d");

  private static final long TARGET_IX = 0;

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] spendBody(byte[] spendTxid, long spendIx, byte[] out, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spendTxid)
        .writeUInt(spendIx)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  private static byte[] loadDijkstraRb() throws Exception {
    try (java.io.InputStream in =
        Regression_leios_eb_fetch_folded_at_adoption.class.getResourceAsStream(
            "/leios/rb-81117-dijkstra.cbor")) {
      return in.readAllBytes();
    }
  }

  private static SnapshotUtxoLsm withTargetPresent(Path dir) throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(
                    new RawUtxoStore.Entry(
                        TARGET_TXID, TARGET_IX, conwayTxOut(enterpriseAddr(0x1f), 10_000_000_000L)))
                .iterator());
    LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK);
    return new SnapshotUtxoLsm(
        null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
  }

  @Test
  void followLoopApplyFoldsTheFetchedEbSpendViaTheDecorator(@TempDir Path dir) throws Exception {
    byte[] rb = loadDijkstraRb();
    byte[] ebSpend =
        spendBody(
            TARGET_TXID,
            TARGET_IX,
            conwayTxOut(enterpriseAddr(0x2a), 9_800_000_000L),
            200_000_000L);
    SnapshotUtxoLsm utxo = withTargetPresent(dir);

    // The producer fetched the EB announced at RB_SLOT and retained its tx body (the capture
    // half); WP7: the decorator folds it ONLY when the direct-child CertRB is adopted.
    EbFoldingBlockSink followSink =
        new EbFoldingBlockSink(
            utxo,
            (slot, ebHash) -> slot == RB_SLOT ? Optional.of(List.of(ebSpend)) : Optional.empty());
    // This test composes the sink for closure mechanics: it declares the structural MONITOR arm
    // explicitly, as the field default is ENFORCE (P3); the captured RB carries leios_cert = [].
    followSink.setCertStructuralEnforce(false);

    assertEquals(
        1,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "target present before adoption");

    // The historical RB (a plain body) applies body-only; then the announcing v2 RB at RB_SLOT
    // and its certifying child — the EB spend folds at the CERT block (the upstream rule), still
    // through the follow loop's ordinary 2-arg apply.
    followSink.applyBlock(new LedgerPoint(RB_SLOT - 10, new byte[32]), rb);
    var announcer =
        com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
            2,
            RB_SLOT,
            new byte[32],
            com.zw3rk.bean.node.SyntheticLeiosBlocks.announcement(new byte[32], 1082),
            false,
            null,
            java.util.List.of());
    followSink.applyBlock(new LedgerPoint(RB_SLOT, announcer.headerHash()), announcer.block());
    assertEquals(
        1,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "WP7: the ANNOUNCING RB must not fold the (uncertified) EB spend");
    var certRb =
        com.zw3rk.bean.node.SyntheticLeiosBlocks.v2Block(
            3,
            RB_SLOT + 11,
            announcer.headerHash(),
            null,
            true,
            com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
            java.util.List.of());
    followSink.applyBlock(new LedgerPoint(RB_SLOT + 11, certRb.headerHash()), certRb.block());

    assertEquals(RB_SLOT + 11, utxo.currentPoint().slot(), "the cert block was applied");
    assertEquals(
        0,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "the certified EB spend folded at the CertRB — the input is tombstoned (no double-spend)");
  }

  @Test
  void withoutRetainedEbTxsTheDecoratorIsInertAndLeavesTheRbOnlyBehaviour(@TempDir Path dir)
      throws Exception {
    byte[] rb = loadDijkstraRb();
    SnapshotUtxoLsm utxo = withTargetPresent(dir);
    // No EB txs known for the slot (e.g. a non-Leios net, or an RB anchoring no EB).
    EbFoldingBlockSink followSink =
        new EbFoldingBlockSink(utxo, (slot, ebHash) -> Optional.empty());
    // Closure mechanics only: declare the structural MONITOR arm (the field default is ENFORCE).
    followSink.setCertStructuralEnforce(false);

    followSink.applyBlock(new LedgerPoint(RB_SLOT, new byte[32]), rb);

    assertEquals(RB_SLOT, utxo.currentPoint().slot(), "the ranking block was still applied");
    assertEquals(
        1,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "no EB txs ⇒ RB-only apply ⇒ the input is untouched (decorator is inert off the Leios"
            + " path)");
  }
}

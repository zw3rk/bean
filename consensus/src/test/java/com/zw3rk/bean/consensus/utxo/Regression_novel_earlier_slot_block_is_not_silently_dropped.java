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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A NOVEL block at an earlier slot must not be silently discarded — it is permanent UTxO loss.
 *
 * <p>{@code applyDiff}'s idempotency guard is {@code point.slot() <= currentPoint.slot() ->
 * return}. DEF-3 already found the {@code slot ==} corner of this hash-blind test and made it fail
 * loud. The {@code slot <} corner was left as "catch-up re-delivery", and {@link
 * SnapshotUtxoLsmTest#applyingADifferentBlockAtTheCurrentSlotWithoutRollbackFailsLoud} pins it with
 * the comment "an EARLIER <i>already-applied</i> block ... is still silently skipped" — while
 * passing {@code LedgerPoint(75, {9})}, a point that test never applied. The guard cannot tell the
 * two apart, so the comment describes an intent the code does not implement: EVERY earlier-slot
 * block is dropped, applied or not.
 *
 * <p><b>Measured on magic-164, 2026-09-15.</b> The node stood at the correct chain tip (block
 * 36012, {@code network 0}, five hours after the tx flood stopped) while its UTxO for one flood
 * address held <b>974 entries / 2997.465571 ADA</b> against the chain's <b>961 / 2963.219399
 * ADA</b>. The node had never applied tx {@code 7dd69ce2e576…} of block 34685: it still held that
 * tx's input {@code 0573c9123cca1265…#0} (3.511028 ADA, created in block 34683) and lacked the
 * 3.345967 ADA output — and 3511028 − 3345967 = 165061 is exactly the fee the chain records, so the
 * parent/child link is certain. A certified EB then legitimately spent the output the node did not
 * have, and the node has reported {@code DISAGREEMENT … input not found in UTxO} ever since.
 *
 * <p>Losing a whole block silently is the worst shape this can take: the chain keeps advancing, the
 * tip stays correct, and the hole is invisible until some later block spends into it. The
 * re-delivery tolerance is load-bearing and must survive — so the fix distinguishes the two cases
 * by the state the class already keeps (the rollback window's points) rather than by slot alone.
 */
final class Regression_novel_earlier_slot_block_is_not_silently_dropped {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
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

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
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
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMapCbor));
    long n = r.readMapHeader();
    if (n >= 0) {
      return (int) n;
    }
    int entries = 0;
    while (!r.tryReadBreak()) {
      r.skipValue();
      r.skipValue();
      entries++;
    }
    return entries;
  }

  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  /**
   * (-) The defect: a block at an earlier slot that this overlay has NEVER applied is dropped
   * without a sound, and its spends and creates are lost for good.
   */
  @Test
  void aNeverAppliedEarlierSlotBlockMustNotBeSilentlyDropped(@TempDir Path dir) throws Exception {
    byte[] spentByFolded = txId(0xA1);
    byte[] spentByNovel = txId(0xA2);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(spentByFolded, 0, conwayTxOut(enterpriseAddr(1), 5)),
                        new RawUtxoStore.Entry(spentByNovel, 0, conwayTxOut(enterpriseAddr(2), 7)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      // Fold a block at slot 100, so currentPoint sits at 100.
      utxo.apply(
          new LedgerPoint(100, new byte[] {1}),
          spendAndCreate(spentByFolded, conwayTxOut(enterpriseAddr(3), 4)));

      // Now a block at slot 90 that this overlay has NEVER seen — not re-delivery, a real block
      // carrying real spends. Today it vanishes: no throw, no counter, no trace.
      LedgerPoint novelEarlier = new LedgerPoint(90, new byte[] {0x5A});
      ConwayBlockBody novel = spendAndCreate(spentByNovel, conwayTxOut(enterpriseAddr(4), 6));

      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () -> utxo.apply(novelEarlier, novel),
              "a never-applied earlier-slot block is UTxO loss and must fail loud, not vanish");
      assertTrue(
          thrown.getMessage().contains("never applied"),
          "the message names the hazard: " + thrown.getMessage());
    }
  }

  /**
   * (+) The load-bearing tolerance must survive: re-delivering a block this overlay HAS applied,
   * at an earlier slot, is the routine catch-up→live overlap and stays a silent no-op.
   */
  @Test
  void reDeliveringAnAlreadyAppliedEarlierBlockStaysASilentNoOp(@TempDir Path dir) throws Exception {
    byte[] txA = txId(0xB1);
    byte[] txB = txId(0xB2);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txA, 0, conwayTxOut(enterpriseAddr(1), 5)),
                        new RawUtxoStore.Entry(txB, 0, conwayTxOut(enterpriseAddr(2), 9)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      LedgerPoint at80 = new LedgerPoint(80, new byte[] {7});
      LedgerPoint at100 = new LedgerPoint(100, new byte[] {1});
      utxo.apply(at80, spendAndCreate(txA, conwayTxOut(enterpriseAddr(3), 4)));
      utxo.apply(at100, spendAndCreate(txB, conwayTxOut(enterpriseAddr(4), 8)));

      // The batch re-fetch hands back the slot-80 block we already folded. Silent no-op, and in
      // particular NOT a double spend of txA.
      utxo.apply(at80, spendAndCreate(txA, conwayTxOut(enterpriseAddr(3), 4)));

      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txA, 0))), "A spent exactly once");
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txB, 0))), "B spent exactly once");
    }
  }

  /**
   * (+) Below the settled frontier the overlay genuinely cannot tell re-delivery from novelty (the
   * rollback window no longer holds those points), so deep-history deliveries stay skipped rather
   * than turning routine catch-up into a crash loop.
   */
  @Test
  void deliveriesBelowTheRollbackWindowStaySkipped(@TempDir Path dir) throws Exception {
    byte[] txA = txId(0xC1);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txA, 0, conwayTxOut(enterpriseAddr(1), 5)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      utxo.apply(
          new LedgerPoint(100, new byte[] {1}),
          spendAndCreate(txA, conwayTxOut(enterpriseAddr(3), 4)));

      // At or below the base point: outside anything this overlay can adjudicate. Skipped quietly.
      utxo.apply(
          new LedgerPoint(40, new byte[] {0x28}),
          spendAndCreate(txId(0xC2), conwayTxOut(enterpriseAddr(5), 3)));
    }
  }
}

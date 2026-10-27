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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class BlockPackerTest {

  @Test
  void keepsAllTransactionsWhenNoLimitIsExceeded() {
    RawTx first = tx(uintItem(1), emptyWitness());
    RawTx second = tx(uintItem(2), redeemerWitness(3, 5));
    List<RawTx> txs = List.of(first, second);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(txs, new BlockPacker.Limits(1_000_000, 10, 10));

    assertEquals(txs, packed.selected());
    assertEquals(txs, packed.rawTxs());
    assertEquals(BlockForge.body(txs).size(), packed.bodySize());
    assertEquals(3, packed.exUnitsMem());
    assertEquals(5, packed.exUnitsSteps());
    assertEquals(0, packed.droppedForSize());
    assertEquals(0, packed.droppedForExUnits());
  }

  @Test
  void skipsOversizedTransactionAndKeepsLaterTransactionsThatFit() {
    RawTx first = tx(uintItem(1), emptyWitness());
    RawTx oversized = tx(bytesItem(96), emptyWitness());
    RawTx later = tx(uintItem(2), emptyWitness());
    long limit = BlockForge.body(List.of(first, later)).size();
    assertTrue(BlockForge.body(List.of(first, oversized)).size() > limit);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(first, oversized, later), new BlockPacker.Limits(limit, 0, 0));

    assertEquals(List.of(first, later), packed.selected());
    assertEquals(List.of(first, later), packed.rawTxs());
    assertEquals(limit, packed.bodySize());
    assertEquals(1, packed.droppedForSize());
    assertEquals(0, packed.droppedForExUnits());
  }

  @Test
  void skipsTransactionThatWouldExceedBlockExUnits() {
    RawTx first = tx(uintItem(1), redeemerWitness(4, 6));
    RawTx overLimit = tx(uintItem(2), redeemerWitness(7, 3));
    RawTx later = tx(uintItem(3), emptyWitness());

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(first, overLimit, later), new BlockPacker.Limits(1_000_000, 8, 10));

    assertEquals(List.of(first, later), packed.selected());
    assertEquals(List.of(first, later), packed.rawTxs());
    assertEquals(4, packed.exUnitsMem());
    assertEquals(6, packed.exUnitsSteps());
    assertEquals(0, packed.droppedForSize());
    assertEquals(1, packed.droppedForExUnits());
  }

  @Test
  void returnsOnlySelectedSourcesForMempoolDrainRegression() {
    RawTx first = tx(uintItem(1), emptyWitness());
    RawTx oversized = tx(bytesItem(96), emptyWitness());
    RawTx later = tx(uintItem(2), emptyWitness());
    Map<String, RawTx> rawById = Map.of("first", first, "oversized", oversized, "later", later);
    long limit = BlockForge.body(List.of(first, later)).size();

    BlockPacker.Packed<String> packed =
        BlockPacker.pack(
            List.of("first", "oversized", "later"),
            rawById::get,
            new BlockPacker.Limits(limit, 0, 0),
            0);

    assertEquals(List.of("first", "later"), packed.selected());
    assertEquals(List.of(first, later), packed.rawTxs());
    assertEquals(1, packed.droppedForSize());
  }

  @Test
  void extraBodyBytesCountAgainstTheBlockBodyLimit() {
    RawTx first = tx(uintItem(1), emptyWitness());
    RawTx oversized = tx(bytesItem(96), emptyWitness());
    RawTx later = tx(uintItem(2), emptyWitness());
    long extraBodyBytes = 7;
    long limit = BlockForge.body(List.of(first, later)).size() + extraBodyBytes;

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(first, oversized, later), new BlockPacker.Limits(limit, 0, 0), extraBodyBytes);

    assertEquals(List.of(first, later), packed.selected());
    assertEquals(limit, packed.bodySize());
    assertEquals(1, packed.droppedForSize());
  }

  /**
   * A projection that reports one extra redeemer drops a transaction whose top alone fits the block
   * cap. With the projection unarmed, the same transaction is packed.
   */
  @Test
  void subTransactionRedeemersCountTowardTheBlockExUnitsLimit() {
    TxLevelProjection.resetForTesting();
    RawTx tx = tx(uintItem(1), redeemerWitness(4, 1));
    WitnessSet.Redeemer extra =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 3L, 0L);
    TxLevelProjection.arm(
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return false;
          }

          @Override
          public List<TxLevelProjection.TxLevel> levelsOf(byte[] rawBody) {
            return List.of();
          }

          @Override
          public List<WitnessSet.Redeemer> subTransactionRedeemers(byte[] rawBody) {
            return List.of(extra);
          }
        });
    try {
      BlockPacker.Packed<RawTx> packed =
          BlockPacker.packRaw(List.of(tx), new BlockPacker.Limits(1_000_000, 6, 10));
      assertEquals(List.of(), packed.selected());
      assertEquals(1, packed.droppedForExUnits());
    } finally {
      TxLevelProjection.resetForTesting();
    }

    BlockPacker.Packed<RawTx> unarmed =
        BlockPacker.packRaw(List.of(tx), new BlockPacker.Limits(1_000_000, 6, 10));
    assertEquals(List.of(tx), unarmed.selected());
    assertEquals(0, unarmed.droppedForExUnits());
  }

  /**
   * FOR26-1: units are summed as 64-bit unsigned words — a candidate whose declaration wraps the
   * running total is past every limit and must be skipped, never packed with a small wrapped sum.
   * Two declarations of 2^63 mem units wrap a signed total to 0; the packer drops the second and
   * still packs a later small transaction.
   */
  @Test
  void aWrappedExUnitsSumSkipsTheCandidateInsteadOfPackingIt() {
    RawTx first = tx(uintItem(1), redeemerWitness(Long.MIN_VALUE, 0));
    RawTx wrapping = tx(uintItem(2), redeemerWitness(Long.MIN_VALUE, 0));
    RawTx later = tx(uintItem(3), emptyWitness());

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(first, wrapping, later), new BlockPacker.Limits(1_000_000, -2L, -2L));

    assertEquals(List.of(first, later), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  /**
   * FOR26-1: a single transaction whose own redeemers already overflow 64 bits (two near-maximum
   * declarations) is beyond every block budget and is dropped, not packed with wrapped units.
   */
  @Test
  void aSingleTransactionBeyondThe64BitWordIsDropped() {
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(-1L)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(-1L)
            .writeUInt(0)
            .toByteArray();
    RawTx huge = tx(uintItem(1), wits);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(huge), new BlockPacker.Limits(1_000_000, -2L, -2L));

    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  /** A projection that cannot read the body drops the transaction instead of wedging the forge. */
  @Test
  void anUnreadableSubTransactionDropsTheCandidate() {
    TxLevelProjection.resetForTesting();
    RawTx tx = tx(uintItem(1), redeemerWitness(1, 1));
    TxLevelProjection.arm(
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return false;
          }

          @Override
          public List<TxLevelProjection.TxLevel> levelsOf(byte[] rawBody) {
            return List.of();
          }

          @Override
          public List<WitnessSet.Redeemer> subTransactionRedeemers(byte[] rawBody) {
            throw new IllegalStateException("undecodable sub-transaction");
          }
        });
    try {
      BlockPacker.Packed<RawTx> packed =
          BlockPacker.packRaw(List.of(tx), new BlockPacker.Limits(1_000_000, 0, 0));
      assertEquals(List.of(), packed.selected());
      assertEquals(1, packed.droppedForExUnits());
    } finally {
      TxLevelProjection.resetForTesting();
    }
  }

  private static RawTx tx(byte[] body, byte[] witnessSet) {
    return new RawTx(body, witnessSet, null, true);
  }

  /**
   * S6-R5-C1 — a redeemer pointer is a (tag, index) pair with tag in 0..6 and index a Word32.
   * Narrowing the wire uints to {@code int} unchecked lets tag 7 alias into the map and lets an
   * index >= 2^32 truncate onto a live pointer, so both Dijkstra forms must refuse out-of-domain
   * pointers before narrowing.
   */
  @Test
  void outOfDomainRedeemerPointersAreRejectedInBothDijkstraForms() throws Exception {
    InvocationTargetException arrayRejected =
        assertThrows(
            InvocationTargetException.class,
            () -> decodeDijkstra(arrayRedeemerWitness(7L, 0L)),
            "tag 7 is outside the 0..6 purpose domain");
    assertOutOfDomain(arrayRejected);

    InvocationTargetException mapRejected =
        assertThrows(
            InvocationTargetException.class,
            () -> decodeDijkstra(mapRedeemerWitness(0L, 0x1_0000_0000L)),
            "index 2^32 does not fit the Word32 pointer domain");
    assertOutOfDomain(mapRejected);

    // The boundary pointers still decode: the guard must refuse, not over-refuse.
    assertArrayEquals(new long[] {3L, 5L}, decodedMemSteps(arrayRedeemerWitness(6L, 0xFFFF_FFFFL)));
    assertArrayEquals(new long[] {3L, 5L}, decodedMemSteps(mapRedeemerWitness(6L, 0xFFFF_FFFFL)));
  }

  private static void assertOutOfDomain(InvocationTargetException thrown) {
    assertTrue(
        thrown.getCause() instanceof IllegalStateException
            && thrown.getCause().getMessage().contains("redeemer pointer out of domain"),
        "the pointer is refused as out of domain, was: " + thrown.getCause());
  }

  private static long[] decodedMemSteps(byte[] witnessSet) throws Exception {
    Object exUnits = decodeDijkstra(witnessSet);
    Method mem = exUnits.getClass().getMethod("mem");
    Method steps = exUnits.getClass().getMethod("steps");
    mem.setAccessible(true);
    steps.setAccessible(true);
    return new long[] {(long) mem.invoke(exUnits), (long) steps.invoke(exUnits)};
  }

  private static Object decodeDijkstra(byte[] witnessSet) throws Exception {
    Method decode = BlockPacker.class.getDeclaredMethod("decodeDijkstraExUnits", byte[].class);
    decode.setAccessible(true);
    return decode.invoke(null, (Object) witnessSet);
  }

  /** Array-form Dijkstra redeemers: key 5 maps to a list of [tag, index, data, ex_units]. */
  private static byte[] arrayRedeemerWitness(long tag, long index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(tag)
        .writeUInt(index)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(3)
        .writeUInt(5)
        .toByteArray();
  }

  /** Map-form Dijkstra redeemers: key 5 maps [tag, index] to [data, ex_units]. */
  private static byte[] mapRedeemerWitness(long tag, long index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeUInt(index)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(3)
        .writeUInt(5)
        .toByteArray();
  }

  private static byte[] uintItem(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static byte[] bytesItem(int length) {
    return new CborWriter().writeBytes(new byte[length]).toByteArray();
  }

  private static byte[] emptyWitness() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] redeemerWitness(long mem, long steps) {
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
        .writeUInt(mem)
        .writeUInt(steps)
        .toByteArray();
  }

  // ---- respin v2 W42 non-segregated body: the packer must budget for the bytes the forge writes.

  private static final long MAX_BODY = 90_112;
  /** Leios cert nil + peras cert nil: what a packing (non-certifying) RB carries. */
  private static final long CERT_BYTES = 2;

  /** A realistic mempool: ~255 B txs, every 3rd with aux data, every 7th phase-2 invalid. */
  private static List<RawTx> mixedMempool(int count) {
    java.util.ArrayList<RawTx> txs = new java.util.ArrayList<>();
    for (int i = 0; i < count; i++) {
      byte[] aux = i % 3 == 0 ? bytesItem(20 + i % 11) : null;
      txs.add(new RawTx(bytesItem(150 + i % 17), vkeyWitness(1), aux, i % 7 != 0));
    }
    return txs;
  }

  /** A witness set carrying {@code n} vkey witnesses ({@code {0: [[vkey 32B, sig 64B] * n]}}). */
  private static byte[] vkeyWitness(int n) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeArrayHeader(2).writeBytes(new byte[32]).writeBytes(new byte[64]);
    }
    return w.toByteArray();
  }

  /** ForgeLoop's w42 assembly, verbatim. */
  private static byte[] w42Body(List<RawTx> txs) {
    List<byte[]> whole = new java.util.ArrayList<>();
    for (RawTx tx : txs) {
      whole.add(
          NonSegregatedBlockBody.blockTransaction(
              tx.body(), tx.witnessSet(), tx.auxiliaryData(), tx.valid()));
    }
    return NonSegregatedBlockBody.assembleW36(
        whole, java.util.Optional.empty(), java.util.Optional.empty());
  }

  private static BlockPacker.Packed<RawTx> packW42(List<RawTx> mempool, BlockPacker.Limits limits) {
    return BlockPacker.pack(
        mempool,
        java.util.function.Function.identity(),
        limits,
        CERT_BYTES,
        BlockPacker.BodyFormat.NON_SEGREGATED_W42);
  }

  @Test
  void w42PackedBodyNeverExceedsMaxBlockBodySizeAndFillsIt() {
    List<RawTx> mempool = mixedMempool(1_000);
    BlockPacker.Packed<RawTx> packed = packW42(mempool, new BlockPacker.Limits(MAX_BODY));

    byte[] written = w42Body(packed.rawTxs());
    assertTrue(
        written.length <= MAX_BODY, "forge would refuse: body " + written.length + " > " + MAX_BODY);
    assertEquals(written.length, packed.bodySize(), "packer size is exact for the W42 body");
    // Not under-filled: no skipped candidate (~270 B each) could still have fit.
    assertTrue(MAX_BODY - written.length < 300, "slack " + (MAX_BODY - written.length));
    assertTrue(packed.selected().size() < mempool.size());
  }

  @Test
  void w42SizeIsExactAtEveryPrefix() {
    List<RawTx> mempool = mixedMempool(300);
    for (int n : new int[] {0, 1, 23, 24, 255, 256, 300}) {
      List<RawTx> prefix = mempool.subList(0, n);
      assertEquals(
          w42Body(prefix).length, packW42(prefix, BlockPacker.Limits.UNBOUNDED).bodySize(), "n=" + n);
    }
  }

  @Test
  void segwitPathIsUnchangedNearTheLimit() {
    List<RawTx> mempool = mixedMempool(1_000);
    BlockPacker.Packed<RawTx> legacy =
        BlockPacker.packRaw(mempool, new BlockPacker.Limits(MAX_BODY));
    BlockPacker.Packed<RawTx> explicit =
        BlockPacker.pack(
            mempool,
            java.util.function.Function.identity(),
            new BlockPacker.Limits(MAX_BODY),
            0,
            BlockPacker.BodyFormat.SEGWIT);
    assertEquals(legacy.selected(), explicit.selected());
    assertEquals(BlockForge.body(legacy.rawTxs()).size(), legacy.bodySize());
    assertTrue(legacy.bodySize() <= MAX_BODY);
    assertTrue(MAX_BODY - legacy.bodySize() < 300);
  }
}

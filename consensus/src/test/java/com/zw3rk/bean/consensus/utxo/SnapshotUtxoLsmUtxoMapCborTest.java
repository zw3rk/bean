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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code UTxO} map a {@code query utxo} reply carries ({@code GetUTxOByTxIn} / {@code
 * GetUTxOByAddress}) must be <b>byte-exact</b> against the stock node, and the stock encoder
 * switches container form at 23 entries: definite ({@code 0xa0|n}) up to and including 23,
 * indefinite ({@code 0xbf … 0xff}) above — the rule {@code StakingQueryCodec.writeMapHeader}
 * already implements for the staking replies. A definite {@code map(n)} header for a 24-entry reply
 * is a different byte string for the same value, so a differential byte comparison against the
 * stock node fails on any wallet-sized query.
 */
class SnapshotUtxoLsmUtxoMapCborTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final HexFormat HEX = HexFormat.of();

  /** CBOR's small-argument ceiling: the largest length encodable in the header byte itself. */
  private static final int LENGTH_THRESHOLD = 23;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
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
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] addrQuery(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  private static byte[] txInSetQuery(List<Transaction.Input> inputs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(inputs.size());
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  /** The two {@code query utxo} replies over a base of {@code n} outputs paying one address. */
  private record Replies(
      byte[] byTxIn, byte[] byAddress, Map<Transaction.Input, String> expected) {}

  private static Replies serve(Path dir, int n) throws Exception {
    byte[] addr = enterpriseAddr(0xAA);
    List<RawUtxoStore.Entry> base = new ArrayList<>();
    List<Transaction.Input> inputs = new ArrayList<>();
    Map<Transaction.Input, String> expected = new LinkedHashMap<>();
    for (int i = 1; i <= n; i++) {
      byte[] id = txId(i);
      byte[] txOut = conwayTxOut(addr, 1_000_000L + i);
      base.add(new RawUtxoStore.Entry(id, 0, txOut));
      inputs.add(new Transaction.Input(id, 0));
      expected.put(new Transaction.Input(id, 0), HEX.formatHex(StockTxOut.encode(txOut)));
    }
    try (RawUtxoStore raw = RawUtxoStore.build(dir.resolve("base"), base.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, raw, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      return new Replies(
          utxo.byTxIn(txInSetQuery(inputs)), utxo.byAddress(addrQuery(addr)), expected);
    }
  }

  /**
   * Decode a UTxO map reply, definite <b>or</b> indefinite, and require it to consume the reply
   * exactly — no trailing bytes after a definite map, no missing break after an indefinite one.
   */
  private static Map<Transaction.Input, String> decodeUtxoMap(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    Map<Transaction.Input, String> m = new LinkedHashMap<>();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txid, ix]
      byte[] txid = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      m.put(new Transaction.Input(txid, ix), HEX.formatHex(r.readRawItem().toArray(JAVA_BYTE)));
    }
    assertFalse(r.hasRemaining(), "the reply decodes exactly — no trailing bytes, no stray break");
    return m;
  }

  @Test
  void moreThan23EntriesEmitAnIndefiniteMap(@TempDir Path dir) throws Exception {
    Replies replies = serve(dir, LENGTH_THRESHOLD + 1); // 24
    for (byte[] reply : List.of(replies.byTxIn(), replies.byAddress())) {
      assertEquals(
          0xbf,
          reply[0] & 0xff,
          "a 24-entry UTxO map must open with the indefinite header 0xbf, not a definite map(24)");
      assertEquals(
          0xff, reply[reply.length - 1] & 0xff, "an indefinite map must be closed by a break byte");
      assertEquals(
          replies.expected(),
          decodeUtxoMap(reply),
          "the indefinite form round-trips to the same entries");
    }
  }

  @Test
  void exactly23EntriesKeepTheDefiniteMap(@TempDir Path dir) throws Exception {
    Replies replies = serve(dir, LENGTH_THRESHOLD); // 23 — still the definite form
    for (byte[] reply : List.of(replies.byTxIn(), replies.byAddress())) {
      assertEquals(
          0xa0 | LENGTH_THRESHOLD,
          reply[0] & 0xff,
          "23 entries stay definite: the one-byte map(23) header 0xb7");
      assertEquals(
          replies.expected(),
          decodeUtxoMap(reply),
          "the definite form round-trips to the same entries");
    }
  }

  @Test
  void anEmptyReplyIsTheOneByteEmptyMap(@TempDir Path dir) throws Exception {
    Replies replies = serve(dir, 0);
    // Both queries short-circuit an empty query set, so both must still emit map(0) = 0xa0.
    assertArrayEquals(
        new byte[] {(byte) 0xa0}, replies.byTxIn(), "an empty GetUTxOByTxIn reply is map(0)");
    assertArrayEquals(
        new byte[] {(byte) 0xa0}, replies.byAddress(), "an empty GetUTxOByAddress reply is map(0)");
  }

  /**
   * Key ORDER is as load-bearing as the container form. cardano-ledger's {@code UTxO} is a {@code
   * Data.Map}, so {@code encodeMap} emits entries in {@code Ord TxIn} order — txId bytes first,
   * then the index. Emitting hash or scan order instead diverges for any reply with more than one
   * entry, even when every key and value is individually correct, so a differential byte comparison
   * fails while every value-level assertion passes. {@code decodeTxInSet} returns a {@code HashSet}
   * and both query paths accumulate into a {@code LinkedHashMap}, so the encoder must impose the
   * order itself rather than trusting its input.
   */
  @Test
  void entriesAreEmittedInOrdTxInOrderNotScanOrder(@TempDir Path dir) throws Exception {
    // 30 entries: above LENGTH_THRESHOLD (so the indefinite form is exercised too) and enough that
    // txId(i) byte order and insertion order genuinely disagree.
    Replies replies = serve(dir, 30);
    for (byte[] reply : List.of(replies.byTxIn(), replies.byAddress())) {
      List<Transaction.Input> emitted = new ArrayList<>(decodeUtxoMap(reply).keySet());
      List<Transaction.Input> sorted = new ArrayList<>(emitted);
      sorted.sort(
          Comparator.<Transaction.Input, byte[]>comparing(
                  Transaction.Input::txId, Arrays::compareUnsigned)
              .thenComparingLong(Transaction.Input::index));
      assertEquals(
          sorted.stream().map(i -> HEX.formatHex(i.txId()) + "#" + i.index()).toList(),
          emitted.stream().map(i -> HEX.formatHex(i.txId()) + "#" + i.index()).toList(),
          "UTxO map keys must be emitted in Ord TxIn order (txId bytes, then index)");
    }
  }

  /** The same ordering rule must hold below the threshold, where the map header is definite. */
  @Test
  void aDefiniteMapIsAlsoOrdered(@TempDir Path dir) throws Exception {
    Replies replies = serve(dir, 5);
    List<Transaction.Input> emitted = new ArrayList<>(decodeUtxoMap(replies.byTxIn()).keySet());
    List<Transaction.Input> sorted = new ArrayList<>(emitted);
    sorted.sort(
        Comparator.<Transaction.Input, byte[]>comparing(
                Transaction.Input::txId, Arrays::compareUnsigned)
            .thenComparingLong(Transaction.Input::index));
    assertEquals(
        sorted.stream().map(i -> HEX.formatHex(i.txId())).toList(),
        emitted.stream().map(i -> HEX.formatHex(i.txId())).toList(),
        "a definite-header UTxO map is ordered too");
  }

  /**
   * T109 — {@code GetUTxOByTxIn} / {@code GetUTxOByAddress} query sets accept the optional set tag
   * only when it is exactly 258, and reject trailing bytes after the set: a foreign tag or a
   * non-empty tail fails closed with {@link CborException} instead of decoding a shifted set.
   */
  @Test
  void non258SetTagsAndTrailingBytesAreRejected(@TempDir Path dir) throws Exception {
    byte[] addr = enterpriseAddr(0xAA);
    byte[] txInBody =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId(1))
            .writeUInt(0)
            .toByteArray(); // one-element TxIn set, untagged
    byte[] addrBody =
        new CborWriter()
            .writeArrayHeader(1)
            .writeBytes(addr)
            .toByteArray(); // one-element address set, untagged
    byte[] emptyMap = new byte[] {(byte) 0xA0};
    try (RawUtxoStore raw =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, raw, overlay, new LedgerPoint(50, new byte[32]), 2160, null);

      // Untagged and tag-258 sets still decode (empty base ⇒ the one-byte empty map).
      assertArrayEquals(emptyMap, utxo.byTxIn(new CborWriter().writeArrayHeader(0).toByteArray()));
      assertArrayEquals(emptyMap, utxo.byTxIn(txInBody));
      assertArrayEquals(
          emptyMap, utxo.byAddress(new CborWriter().writeArrayHeader(0).toByteArray()));
      assertArrayEquals(emptyMap, utxo.byAddress(addrBody));

      // A foreign set tag is refused on both doors.
      CborException txInTag =
          assertThrows(
              CborException.class,
              () -> utxo.byTxIn(withTag(300L, txInBody)),
              "a TxIn set wrapped in tag 300 must be refused");
      assertTrue(
          txInTag.getMessage().contains("expected set tag 258, got 300"),
          "the refusal names the offending tag: " + txInTag.getMessage());
      CborException addrTag =
          assertThrows(
              CborException.class,
              () -> utxo.byAddress(withTag(300L, addrBody)),
              "an address set wrapped in tag 300 must be refused");
      assertTrue(
          addrTag.getMessage().contains("expected set tag 258, got 300"),
          "the refusal names the offending tag: " + addrTag.getMessage());

      // Trailing bytes after the set are refused on both doors.
      CborException txInTrailing =
          assertThrows(
              CborException.class,
              () -> utxo.byTxIn(concat(txInBody, new byte[] {0x00})),
              "trailing bytes after a TxIn set must be refused");
      assertTrue(
          txInTrailing.getMessage().contains("trailing bytes in UTxO query set"),
          "the refusal names the trailing tail: " + txInTrailing.getMessage());
      CborException addrTrailing =
          assertThrows(
              CborException.class,
              () -> utxo.byAddress(concat(addrBody, new byte[] {0x00})),
              "trailing bytes after an address set must be refused");
      assertTrue(
          addrTrailing.getMessage().contains("trailing bytes in UTxO query set"),
          "the refusal names the trailing tail: " + addrTrailing.getMessage());
    }
  }

  /** {@code tag(arrayBody)} — one CBOR tag wrapped around an already-encoded array. */
  private static byte[] withTag(long tag, byte[] taggedArrayBody) {
    byte[] prefix = new CborWriter().writeTag(tag).toByteArray();
    return concat(prefix, taggedArrayBody);
  }

  private static byte[] concat(byte[] first, byte[] second) {
    byte[] out = new byte[first.length + second.length];
    System.arraycopy(first, 0, out, 0, first.length);
    System.arraycopy(second, 0, out, first.length, second.length);
    return out;
  }
}

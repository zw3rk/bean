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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The UTxO section streams with a bounded working set: the entry scan feeds one entry at a time
 * (no materialised map, no counting pass — the first 24 packed entries are buffered to pick the
 * definite small-map form, beyond that the indefinite form streams entry by entry), so the heap
 * beside the output itself stays flat no matter how many entries the section carries. The output
 * is necessarily the whole section; {@code maxSectionBytes} fails closed past it.
 */
final class DebugEpochStateUtxoScaleTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int ENTRIES = 200_000;

  /** A minimal valid Conway TxOut (map form, ada-only, base key address). */
  private static byte[] txOut(long coin) {
    byte[] addr = new byte[57];
    addr[0] = 0x00;
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    Arrays.fill(addr, 29, 57, (byte) 0xBB);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A 32-byte big-endian counter: unique and ascending, so the scan is in TxIn order. */
  private static byte[] txId(long i) {
    byte[] out = new byte[32];
    for (int k = 7; k >= 0; k--) {
      out[31 - k] = (byte) (i >>> (8 * k));
    }
    return out;
  }

  /**
   * A view generating {@code n} entries on the fly: no list, no map — the only large allocation
   * is the section bytes themselves.
   */
  private static SnapshotUtxoView generatingUtxo(int n, byte[] txOut) {
    return new SnapshotUtxoView() {
      @Override
      public byte[] byTxIn(byte[] txInSetCbor) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public byte[] byAddress(byte[] addressSetCbor) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public void scanLiveEntries(LiveEntryVisitor visitor) {
        for (int i = 0; i < n; i++) {
          visitor.entry(txId(i), 0, txOut);
        }
      }
    };
  }

  /**
   * (+) 200k synthetic entries stream to one indefinite-framed UTxO map in TxIn order: the
   * section opens {@code 86 9f}, the first key packs to the zero TxIn, the last key packs to
   * the counter's end, and the map is break-terminated before the trailing fields.
   */
  @Test
  void streamsTwoHundredThousandEntriesInOrder() {
    byte[] section =
        DebugEpochStateSplice.encodeUtxoStreamed(
            generatingUtxo(ENTRIES, txOut(1_500_000L)),
            1L << 31,
            0,
            0L,
            0L,
            HEX.parseHex("a0"),
            Map.of(),
            0L);
    assertTrue(section.length > 1_000_000, "a 200k-entry section is multi-MB, got " + section.length);
    assertEquals("86", HEX.formatHex(Arrays.copyOfRange(section, 0, 1)));
    assertEquals("bf", HEX.formatHex(Arrays.copyOfRange(section, 1, 2)));

    CborReader r = new CborReader(MemorySegment.ofArray(section));
    assertEquals(6L, r.readArrayHeader());
    long mapLen = r.readMapHeader();
    assertEquals(-1L, mapLen, "the large map is indefinite");
    byte[] firstKey = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertArrayEquals(txIdPacked(0), firstKey);
    r.skipValue(); // first value
    byte[] prev = firstKey;
    long count = 1;
    while (r.hasRemaining() && r.peekHeadByte() != 0xff) {
      byte[] key = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      r.skipValue();
      assertTrue(
          Arrays.compareUnsigned(key, prev) > 0, "entries stay in TxIn order at index " + count);
      prev = key;
      count++;
    }
    assertEquals(ENTRIES, count);
    assertTrue(Arrays.equals(txIdPacked(ENTRIES - 1), prev));

    // The break placement is exact: the five trailing fields decode after the
    // 200k-entry indefinite map, consuming the section to its last byte.
    CborReader t = new CborReader(MemorySegment.ofArray(section));
    assertEquals(6L, t.readArrayHeader());
    t.skipValue(); // the UTxO map, break included
    assertEquals(0L, t.readUInt());
    assertEquals(0L, t.readUInt());
    t.skipValue(); // govState
    t.skipValue(); // instantStake
    assertEquals(0L, t.readUInt());
    assertTrue(!t.hasRemaining());
  }

  private static byte[] txIdPacked(long i) {
    byte[] packed = new byte[34];
    System.arraycopy(txId(i), 0, packed, 0, 32);
    packed[32] = 0;
    packed[33] = 0;
    return packed;
  }

  private static void assertArrayEquals(byte[] expected, byte[] actual) {
    assertTrue(
        Arrays.equals(expected, actual),
        "expected " + HEX.formatHex(expected) + " got " + HEX.formatHex(actual));
  }

  /**
   * (−) the section cap fails closed past its budget instead of growing the reply without
   * bound: 200k entries against a 4 KiB cap refuse.
   */
  @Test
  void sectionCapRefusesBeforeUnboundedGrowth() {
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () ->
                DebugEpochStateSplice.encodeUtxoStreamed(
                    generatingUtxo(ENTRIES, txOut(1_500_000L)),
                    4096L,
                    0,
                    0L,
                    0L,
                    HEX.parseHex("a0"),
                    Map.of(),
                    0L));
    assertTrue(e.getMessage().contains("exceeds"), "got: " + e.getMessage());
  }
}

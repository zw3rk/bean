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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.node.localclient.GenTx;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Framing and era-wrapping for a replayable transaction stream.
 *
 * <p>A tx stream is a flat file of standalone transactions as raw CBOR, in one of two framings:
 *
 * <ul>
 *   <li>{@code framed} (default): each record is a 4-byte big-endian unsigned length followed by
 *       that many bytes of CBOR. Appendable and splittable without parsing CBOR.
 *   <li>{@code concat}: raw concatenated CBOR items with no length prefixes, split with {@link
 *       CborReader#readRawItem}. Compact; requires well-formed definite-length items.
 * </ul>
 *
 * <p>Each item is either an already era-wrapped HardFork {@code GenTx} ({@code [eraIndex, tx]}, a
 * definite 2-element array — the shape {@link GenTx#extractStandaloneTx} unwraps) or a bare
 * standalone transaction (Conway 4-element, Dijkstra 3-element). Wrapped items pass through
 * untouched; bare items are wrapped with {@link GenTx#wrapInCbor} under the requested era arm, so
 * what the importer submits is always a well-formed {@code MsgSubmitTx} payload for the local
 * {@code NodeToClientServer} (which re-validates the era on admission).
 */
public final class TxStreamFrames {

  private TxStreamFrames() {}

  /** The two stream framings {@link #readStream} accepts. */
  public enum Framing {
    FRAMED,
    CONCAT
  }

  /**
   * Read every stream item from {@code stream} under {@code framing}.
   *
   * @throws IOException on unreadable input, a truncated framed record, or trailing bytes
   */
  public static List<byte[]> readStream(Path stream, Framing framing) throws IOException {
    byte[] raw = Files.readAllBytes(stream);
    return switch (framing) {
      case FRAMED -> readFramed(raw);
      case CONCAT -> readConcat(raw);
    };
  }

  /** Split {@code framed} (u32be length + CBOR per record) into its items. */
  public static List<byte[]> readFramed(byte[] raw) throws IOException {
    List<byte[]> out = new ArrayList<>();
    ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
    while (buf.hasRemaining()) {
      if (buf.remaining() < 4) {
        throw new IOException(
            "truncated tx stream: " + buf.remaining() + " trailing bytes, want a 4-byte length");
      }
      long length = Integer.toUnsignedLong(buf.getInt());
      if (length > buf.remaining()) {
        throw new IOException(
            "truncated tx stream: record claims "
                + length
                + " bytes, only "
                + buf.remaining()
                + " remain");
      }
      byte[] item = new byte[(int) length];
      buf.get(item);
      out.add(item);
    }
    return out;
  }

  /** Split raw concatenated CBOR items using one-item-at-a-time raw reads. */
  public static List<byte[]> readConcat(byte[] raw) throws IOException {
    List<byte[]> out = new ArrayList<>();
    CborReader reader = new CborReader(MemorySegment.ofArray(raw));
    try {
      while (reader.hasRemaining()) {
        long start = reader.position();
        reader.readRawItem();
        out.add(reader.copyBytes(start, reader.position()));
      }
    } catch (RuntimeException malformed) {
      throw new IOException("malformed tx stream concat framing: " + malformed.getMessage(),
          malformed);
    }
    return out;
  }

  /** Encode items into {@code framed} (u32be length + CBOR per record) bytes. */
  public static byte[] encodeFramed(List<byte[]> items) throws IOException {
    long total = 0;
    for (byte[] item : items) {
      total += 4L + item.length;
      if (total > Integer.MAX_VALUE) {
        throw new IOException("tx stream too large to encode framed");
      }
    }
    ByteBuffer buf = ByteBuffer.allocate((int) total).order(ByteOrder.BIG_ENDIAN);
    for (byte[] item : items) {
      buf.putInt(item.length);
      buf.put(item);
    }
    return buf.array();
  }

  /**
   * Whether {@code item} already carries the HardFork {@code GenTx} envelope: a definite 2-element
   * array. A standalone transaction is a 3- or 4-element array, so a definite 2-array is the era
   * envelope (any other value is treated as a bare transaction and wrapped). Never throws.
   */
  public static boolean looksWrapped(byte[] item) {
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(item));
      return reader.peekMajorType() == 4 && reader.readArrayHeader() == 2;
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  /**
   * Return the submittable HardFork {@code GenTx} for {@code item}: wrapped items pass through
   * unchanged; bare items are wrapped under {@code eraOverride} (a telescope era index), or under
   * {@link GenTx#eraIndexOf} when {@code eraOverride} is negative (auto: 3-element form on a
   * Dijkstra-enabled process wraps as Dijkstra, otherwise Conway).
   *
   * @throws CborException on an unreadable item
   */
  public static byte[] toGenTx(byte[] item, int eraOverride) {
    if (looksWrapped(item)) {
      return item;
    }
    int era = eraOverride >= 0 ? eraOverride : GenTx.eraIndexOf(item);
    return GenTx.wrapInCbor(era, item);
  }

  /** Decode one byte string item (test helper): round-trips through the concat splitter. */
  static byte[] copyOf(byte[] item) {
    return MemorySegment.ofArray(item).toArray(ValueLayout.JAVA_BYTE);
  }
}

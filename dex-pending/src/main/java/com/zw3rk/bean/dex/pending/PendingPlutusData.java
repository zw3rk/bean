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
package com.zw3rk.bean.dex.pending;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Small private Plutus Data decoder for supported pending-order datums. */
sealed interface PendingPlutusData {

  record Constr(long alternative, List<PendingPlutusData> fields) implements PendingPlutusData {
    public Constr {
      fields = List.copyOf(fields);
    }
  }

  record DataMap(List<Entry> entries) implements PendingPlutusData {
    public DataMap {
      entries = List.copyOf(entries);
    }
  }

  record Entry(PendingPlutusData key, PendingPlutusData value) {}

  record DataList(List<PendingPlutusData> items) implements PendingPlutusData {
    public DataList {
      items = List.copyOf(items);
    }
  }

  record DataInt(BigInteger value) implements PendingPlutusData {}

  record DataBytes(byte[] bytes) implements PendingPlutusData {
    public DataBytes {
      bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof DataBytes dataBytes && Arrays.equals(bytes, dataBytes.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  int MAX_DEPTH = 256;

  static PendingPlutusData decode(byte[] cbor) {
    return read(new CborReader(MemorySegment.ofArray(cbor)), 0);
  }

  private static PendingPlutusData read(CborReader reader, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalStateException("Plutus Data nesting exceeds " + MAX_DEPTH);
    }
    return switch (reader.peekMajorType()) {
      case 0, 1 -> new DataInt(reader.readBigInteger());
      case 2 -> new DataBytes(reader.readByteString().toArray(ValueLayout.JAVA_BYTE));
      case 4 -> new DataList(readList(reader, depth));
      case 5 -> new DataMap(readMap(reader, depth));
      case 6 -> readTagged(reader, depth);
      default ->
          throw new IllegalStateException(
              "unsupported Plutus Data major type " + reader.peekMajorType());
    };
  }

  private static PendingPlutusData readTagged(CborReader reader, int depth) {
    long tag = reader.readTag();
    if (tag >= 121 && tag <= 127) {
      return new Constr(tag - 121, readList(reader, depth));
    }
    if (tag >= 1280 && tag <= 1400) {
      return new Constr(tag - 1280 + 7, readList(reader, depth));
    }
    if (tag == 102) {
      reader.readArrayHeader();
      long alternative = reader.readUInt();
      return new Constr(alternative, readList(reader, depth));
    }
    if (tag == 2) {
      return new DataInt(new BigInteger(1, reader.readByteString().toArray(ValueLayout.JAVA_BYTE)));
    }
    if (tag == 3) {
      BigInteger value = new BigInteger(1, reader.readByteString().toArray(ValueLayout.JAVA_BYTE));
      return new DataInt(BigInteger.valueOf(-1).subtract(value));
    }
    return read(reader, depth + 1);
  }

  private static List<PendingPlutusData> readList(CborReader reader, int depth) {
    long length = reader.readArrayHeader();
    List<PendingPlutusData> items = new ArrayList<>();
    if (length < 0) {
      while (!reader.tryReadBreak()) {
        items.add(read(reader, depth + 1));
      }
    } else {
      for (long i = 0; i < length; i++) {
        items.add(read(reader, depth + 1));
      }
    }
    return items;
  }

  private static List<Entry> readMap(CborReader reader, int depth) {
    long length = reader.readMapHeader();
    List<Entry> entries = new ArrayList<>();
    if (length < 0) {
      while (!reader.tryReadBreak()) {
        entries.add(new Entry(read(reader, depth + 1), read(reader, depth + 1)));
      }
    } else {
      for (long i = 0; i < length; i++) {
        entries.add(new Entry(read(reader, depth + 1), read(reader, depth + 1)));
      }
    }
    return entries;
  }
}

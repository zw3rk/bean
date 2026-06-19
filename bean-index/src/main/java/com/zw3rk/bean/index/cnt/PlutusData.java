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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The Plutus {@code Data} value tree (ADR-0011, Tier&nbsp;1.5/3) — what an inline datum or redeemer
 * decodes to: a constructor, a map, a list, an integer, or a byte string. bean-index keeps its own
 * read-only decoder (the plutus-uplc Builtins {@code un*Data} are CEK-internal) so it can read
 * CIP-68 reference-NFT datums and DEX/marketplace pool datums without an evaluator.
 *
 * <p>Constructor CBOR follows the Plutus encoding: tag {@code 121..127} for alternatives 0–6, {@code
 * 1280..} for 7–127, and the general {@code 102([alt, [fields]])}; lists are definite or
 * indefinite arrays; big integers use tags 2/3.
 */
public sealed interface PlutusData {

  /** A data constructor with an alternative index and ordered fields. */
  record Constr(long alternative, List<PlutusData> fields) implements PlutusData {
    public Constr {
      fields = List.copyOf(fields);
    }
  }

  /** A data map — ordered key/value pairs (Plutus permits duplicate/unsorted keys). */
  record DataMap(List<Entry> entries) implements PlutusData {
    public DataMap {
      entries = List.copyOf(entries);
    }
  }

  /** One {@link DataMap} pair. */
  record Entry(PlutusData key, PlutusData value) {}

  /** A data list. */
  record DataList(List<PlutusData> items) implements PlutusData {
    public DataList {
      items = List.copyOf(items);
    }
  }

  /** A data integer (arbitrary precision). */
  record DataInt(BigInteger value) implements PlutusData {}

  /** A data byte string. */
  record DataBytes(byte[] bytes) implements PlutusData {
    public DataBytes {
      bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof DataBytes d && Arrays.equals(bytes, d.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  int MAX_DEPTH = 256; // CBOR-DEPTH: well above any datum a size-bounded tx can carry

  /** Decode a single Plutus {@code Data} value from its CBOR. */
  static PlutusData decode(byte[] cbor) {
    return read(new CborReader(MemorySegment.ofArray(cbor)), 0);
  }

  private static PlutusData read(CborReader r, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalStateException("Plutus Data nesting exceeds " + MAX_DEPTH);
    }
    int mt = r.peekMajorType();
    return switch (mt) {
      case 0, 1 -> new DataInt(r.readBigInteger());
      case 2 -> new DataBytes(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      case 4 -> new DataList(readList(r, depth));
      case 5 -> new DataMap(readMap(r, depth));
      case 6 -> readTagged(r, depth);
      default -> throw new IllegalStateException("unsupported Plutus Data major type " + mt);
    };
  }

  private static PlutusData readTagged(CborReader r, int depth) {
    long tag = r.readTag();
    if (tag >= 121 && tag <= 127) {
      return new Constr(tag - 121, readList(r, depth));
    }
    if (tag >= 1280 && tag <= 1400) {
      return new Constr(tag - 1280 + 7, readList(r, depth));
    }
    if (tag == 102) { // general constructor: [ alt, [fields] ]
      r.readArrayHeader();
      long alt = r.readUInt();
      return new Constr(alt, readList(r, depth));
    }
    if (tag == 2) { // unsigned bignum
      return new DataInt(new BigInteger(1, r.readByteString().toArray(ValueLayout.JAVA_BYTE)));
    }
    if (tag == 3) { // negative bignum: -1 - n
      BigInteger n = new BigInteger(1, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      return new DataInt(BigInteger.valueOf(-1).subtract(n));
    }
    return read(r, depth + 1); // unknown tag: lenient, decode the inner item
  }

  private static List<PlutusData> readList(CborReader r, int depth) {
    long n = r.readArrayHeader();
    List<PlutusData> items = new ArrayList<>();
    if (n < 0) { // indefinite (the common Plutus list encoding)
      while (!r.tryReadBreak()) {
        items.add(read(r, depth + 1));
      }
    } else {
      for (long i = 0; i < n; i++) {
        items.add(read(r, depth + 1));
      }
    }
    return items;
  }

  private static List<Entry> readMap(CborReader r, int depth) {
    long n = r.readMapHeader();
    List<Entry> entries = new ArrayList<>();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entries.add(new Entry(read(r, depth + 1), read(r, depth + 1)));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entries.add(new Entry(read(r, depth + 1), read(r, depth + 1)));
      }
    }
    return entries;
  }
}

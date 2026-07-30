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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashSet;
import java.util.Set;

/**
 * Small CBOR-iteration combinators shared by the Conway codecs. The Conway wire format is full of
 * arrays and maps that may be definite- or indefinite-length; these fold the "definite count vs
 * read-until-break" branch into one place so each decoder reads as a flat {@code forEach…} over its
 * elements rather than re-implementing the length dance. Extracted from {@code ConwayTx} so the
 * transaction decoder and the {@code ConwayOutputCodec} can share one combinator library (principle
 * P4) without a class cycle.
 */
final class ConwayCbor {

  private ConwayCbor() {}

  /**
   * Materialise a {@link MemorySegment} as a {@code byte[]} (the decoders' verbatim-bytes helper).
   */
  static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  @FunctionalInterface
  interface ItemReader {
    void read();
  }

  @FunctionalInterface
  interface EntryReader {
    void read(int key);
  }

  @FunctionalInterface
  interface ByteKeyReader {
    void read(byte[] key);
  }

  /**
   * Iterate an array (definite or indefinite), invoking {@code item} positioned at each element.
   */
  static void forEachItem(CborReader r, ItemReader item) {
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.read();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.read();
      }
    }
  }

  /** Iterate a map with unsigned-int keys, invoking {@code entry} with each key at its value. */
  static void forEachMapEntry(CborReader r, EntryReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read(readIntKey(r));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read(readIntKey(r));
      }
    }
  }

  private static int readIntKey(CborReader r) {
    long key = r.readUInt();
    if (key < 0 || key > Integer.MAX_VALUE) {
      throw new IllegalStateException("unsigned map key exceeds supported integer range: " + key);
    }
    return (int) key;
  }

  /**
   * As {@link #forEachMapEntry} but rejects a repeated integer key (F3). This matches the Haskell
   * ledger's {@code SparseKeyed} decoder, whose {@code applyField} raises {@code "Duplicate key:"}
   * on a key it has already seen (cardano-ledger-binary {@code Decoding/Coders.hs}). Use it
   * <b>only</b> for the keyed wire maps the node decodes that way — the {@code transaction_body}
   * and {@code witness_set} — never for value maps (withdrawals, multiasset, cost-models,
   * governance/committee maps), where the node's decoder is not {@code SparseKeyed} and rejecting a
   * duplicate would over-strictly diverge.
   */
  static void forEachMapEntryNoDuplicateKeys(CborReader r, EntryReader entry) {
    Set<Integer> seen = new HashSet<>();
    forEachMapEntry(
        r,
        key -> {
          if (!seen.add(key)) {
            throw new IllegalStateException("duplicate key " + key + " in a keyed transaction map");
          }
          entry.read(key);
        });
  }

  /**
   * Consume the CBOR set tag, requiring it to be 258 (F5). Call <b>only</b> when a major-type-6 tag
   * is known present (the caller peeked major type 6) before a set. A Conway set may be a bare list
   * or carry the set tag 258 — the node permits but does not enforce 258 (cardano-ledger {@code
   * decodeSet}, version ≥9) — but a <em>different</em> tag is rejected ({@code decodeSetTag}/{@code
   * allowTag} errors on a non-258 tag). bean previously swallowed any major-6 tag, an over-lenient
   * divergence.
   */
  static void requireSetTag258(CborReader r) {
    long tag = r.readTag();
    if (tag != 258) {
      throw new IllegalStateException("expected set tag 258, got " + tag);
    }
  }

  /** Iterate a map whose keys are byte strings, leaving the reader at each value. */
  static void forEachByteKey(CborReader r, ByteKeyReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read(bytes(r.readByteString()));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read(bytes(r.readByteString()));
      }
    }
  }
}

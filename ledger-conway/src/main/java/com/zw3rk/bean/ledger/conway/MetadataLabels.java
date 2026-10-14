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
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Set;

/**
 * E8: the labels of a transaction's metadata, for the block path's rule that they are distinct.
 *
 * <p>A transaction's metadata is {@code Map Word64 Metadatum} (cardano-ledger {@code a8202cd7f3},
 * {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:53}; the Allegra list and the
 * Alonzo tagged map hold the same type), read with {@code decodeMap}. {@code decodeMapByKey}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:800-819}) picks
 * the reader from the decoder version: from 9, {@code decodeMapLikeEnforceNoDuplicates}, which
 * fails on a repeated key; from 2 to 8, {@code Map.fromList}, which keeps the last value. The
 * decoder version is the era's lowest protocol major, so a Conway (9) or Dijkstra (12) transaction
 * that repeats a label does not decode, and a Shelley to Babbage one does. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same reader ({@code Decoder.hs:775-794}).
 *
 * <p>Only the label map is a {@code Map}. A metadatum that is itself a map is a list of pairs
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:207-218, :240-257}) and may
 * repeat a key at every version, so this reads the labels and skips every value.
 *
 * <p>This judges nothing but a repeated label. Auxiliary data it cannot read, a label that is not
 * an unsigned integer, and every other shape are left to the rules that own them: the answer is
 * then empty.
 */
final class MetadataLabels {

  private MetadataLabels() {}

  /** The first protocol major at which the metadata map takes no repeated label. */
  static final int DISTINCT_FROM_MAJOR = 9;

  /**
   * The first label the metadata of {@code rawAuxiliaryData} repeats, as the raw bits of a {@code
   * Word64}, or empty when it repeats none (or carries no readable metadata).
   *
   * <p>The metadata is the bare map of Shelley, element 0 of the Allegra {@code [metadata,
   * scripts]} list, or key 0 of the Alonzo {@code #6.259} map.
   */
  static OptionalLong firstRepeated(byte[] rawAuxiliaryData) {
    if (rawAuxiliaryData == null) {
      return OptionalLong.empty();
    }
    try {
      CborReader r =
          new CborReader(
              MemorySegment.ofArray(
                  TxPartGrammar.normalize(rawAuxiliaryData, TxPartGrammar.Part.AUXILIARY_DATA)));
      switch (r.peekMajorType()) {
        case 5 -> {
          return repeatedIn(r);
        }
        case 4 -> {
          return r.readArrayHeader() == 0 ? OptionalLong.empty() : repeatedIn(r);
        }
        case 6 -> {
          r.readTag();
          if (r.peekMajorType() != 5) {
            return OptionalLong.empty();
          }
          long n = r.readMapHeader();
          for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
            if (r.peekMajorType() == 0) {
              if (r.readUInt() == 0) {
                return repeatedIn(r); // key 0: the metadata
              }
            } else {
              r.skipValue();
            }
            r.skipValue(); // native or Plutus scripts
          }
          return OptionalLong.empty();
        }
        default -> {
          return OptionalLong.empty();
        }
      }
    } catch (RuntimeException unreadable) {
      return OptionalLong.empty();
    }
  }

  /** The first repeated key of the label map at {@code r}'s cursor, or empty. */
  private static OptionalLong repeatedIn(CborReader r) {
    if (r.peekMajorType() != 5) {
      return OptionalLong.empty();
    }
    Set<Long> labels = new HashSet<>();
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (r.peekMajorType() == 0) {
        long label = r.readUInt();
        if (!labels.add(label)) {
          return OptionalLong.of(label);
        }
      } else {
        r.skipValue();
      }
      r.skipValue(); // the metadatum
    }
    return OptionalLong.empty();
  }
}

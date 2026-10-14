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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * J3: the metadata of auxiliary data is a map whose labels are unsigned 64-bit integers.
 *
 * <p><b>The rule</b>, cardano-ledger {@code a8202cd7f3}: the metadata is {@code Map Word64
 * Metadatum} in each form of auxiliary data ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:52-68}, {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:82}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:125, :268-270, :291}), read with {@code
 * decodeMap decCBOR decCBOR} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:473-475}), whose key
 * decoder is {@code decodeWord64} ({@code DecCBOR.hs:170-172}; {@code
 * Decoding/Decoder.hs:1680-1682}): an unsigned integer, major type 0. A text, byte-string or
 * negative label, and metadata that is not a map, fail the decode. A nested metadatum map is a
 * {@code Metadatum} and takes keys of any metadatum kind. The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Shelley/TxAuxData.hs:53-69}; {@code
 * Allegra/TxAuxData.hs:78}; {@code Alonzo/TxAuxData.hs:107, :226}; {@code DecCBOR.hs:159-161,
 * :405-407}; {@code Decoder.hs:1485}).
 *
 * <p>Before the fix the metadata rule read the labels with the metadatum switch, so a label of
 * another kind passed it and the validator applied the transaction. Hand-built inputs.
 */
final class Regression_j3_metadata_labels_are_unsigned_integers {

  /** {@code #6.259({0: metadata})}. */
  private static byte[] alonzo(byte[] metadata) {
    return cat(hex("d90103a100"), metadata);
  }

  /** The Shelley form: the metadata map itself. */
  private static byte[] shelley(byte[] metadata) {
    return metadata;
  }

  /** The Allegra form {@code [metadata, []]}. */
  private static byte[] allegra(byte[] metadata) {
    return cat(hex("82"), metadata, hex("80"));
  }

  /** Metadata whose label, or whose shape, no decoder reads as {@code Map Word64 Metadatum}. */
  private static Map<String, byte[]> notMetadata() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("a text label", hex("a1" + "6178" + "00"));
    m.put("a byte-string label", hex("a1" + "4101" + "00"));
    m.put("a negative label", hex("a1" + "20" + "00"));
    m.put("the smallest negative label", hex("a1" + "3bffffffffffffffff" + "00"));
    m.put("a text label after a good one", hex("a2" + "00" + "00" + "6178" + "00"));
    m.put("a text label in an indefinite map", hex("bf" + "6178" + "00" + "ff"));
    m.put("a list label", hex("a1" + "80" + "00"));
    m.put("a map label", hex("a1" + "a0" + "00"));
    m.put("metadata that is an integer", hex("00"));
    m.put("metadata that is a list", hex("8100"));
    m.put("metadata that is text", hex("6178"));
    return m;
  }

  @Test
  void aLabelThatIsNotAnUnsignedIntegerIsRefusedInEveryForm() {
    notMetadata()
        .forEach(
            (what, metadata) -> {
              for (byte[] aux : new byte[][] {alonzo(metadata), allegra(metadata)}) {
                assertThrows(
                    IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux), what);
              }
              if (metadata[0] == (byte) 0xa1
                  || metadata[0] == (byte) 0xa2
                  || metadata[0] == (byte) 0xbf) {
                assertThrows(
                    IllegalStateException.class,
                    () -> ConwayTx.requireValidMetadata(shelley(metadata)),
                    what + " (Shelley form)");
              }
            });
  }

  /** The rule as the validator applies it: the hash matches, and the item is still refused. */
  @Test
  void theValidatorRefusesItWhenTheHashMatches() {
    for (byte[] aux :
        new byte[][] {
          shelley(hex("a1" + "6178" + "00")),
          alonzo(hex("a1" + "4101" + "00")),
          allegra(hex("a1" + "20" + "00"))
        }) {
      byte[] body = ConwayCborDatasetWrappers.bodyWith(7, bstr(Blake2b.hash256(aux)));
      assertThrows(
          ValidationException.class, () -> LedgerValidator.requireAuxiliaryData(body, aux, 9));
    }
  }

  /** The valid neighbours: every unsigned label, and nested maps keyed by any metadatum. */
  @Test
  void unsignedLabelsAndNestedKeysOfAnyKindStillPass() {
    Map<String, byte[]> legal = new LinkedHashMap<>();
    legal.put("label 0", hex("a1" + "00" + "00"));
    legal.put("the largest label", hex("a1" + "1bffffffffffffffff" + "00"));
    legal.put("two labels", hex("a2" + "00" + "00" + "1902d1" + "6161"));
    legal.put("an indefinite map", hex("bf" + "01" + "00" + "ff"));
    legal.put("the empty map", hex("a0"));
    legal.put(
        "a nested map keyed by text, bytes and a negative integer",
        hex("a1" + "00" + "a3" + "6178" + "00" + "4101" + "00" + "20" + "00"));
    legal.put("a nested indefinite map keyed by text", hex("a1" + "00" + "bf" + "6178" + "00ff"));
    legal.put("a list of maps keyed by text", hex("a1" + "00" + "81" + "a1" + "6178" + "00"));
    legal.forEach(
        (what, metadata) -> {
          for (byte[] aux : new byte[][] {alonzo(metadata), shelley(metadata), allegra(metadata)}) {
            assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(aux), what);
            byte[] body = ConwayCborDatasetWrappers.bodyWith(7, bstr(Blake2b.hash256(aux)));
            assertDoesNotThrow(() -> LedgerValidator.requireAuxiliaryData(body, aux, 9), what);
          }
        });
  }
}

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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC7: a repeated {@code #6.259} auxiliary-data map key fails the decode at every version, on the
 * block path too.
 *
 * <p>Below decoder version 12 the map is {@code TagD 259 $ SparseKeyed "AlonzoTxAuxData"} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:258-261} at {@code a8202cd7f3}, {@code
 * :221-223} at {@code cardano-ledger-conway-1.22.1.0}), whose {@code applyField} fails a key
 * already seen with {@code duplicateKey} unconditionally ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:565-571}); from 12 it is
 * {@code decodeSparseKeyed} ("Duplicate field key", {@code Decoding/Decoder.hs:1267-1276}). The
 * version swaps the engine, not the strictness. bean refused a repeat only from protocol major 12
 * on the block path, so a Conway block repeating a key was applied (last value kept) where every
 * stock node fails it at deserialization.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_hc7_aux_data_duplicate_keys_every_version {

  /** {@code #6.259({0: {}, 0: {}})}. */
  private static final byte[] REPEATED_METADATA = hex("d90103a200a000a0");

  /** {@code #6.259({1: [], 1: []})}. */
  private static final byte[] REPEATED_SCRIPTS = hex("d90103a201800180");

  /** {@code #6.259({0: {}, 1: []})}: distinct keys. */
  private static final byte[] DISTINCT = hex("d90103a200a00180");

  private static List<byte[]> segments(byte[] aux) {
    return List.of(cat(hex("81"), MIN_BODY), hex("81a0"), cat(hex("a100"), aux), hex("80"));
  }

  private static void walk(byte[] aux, int decoderVersion) {
    TxPartGrammar.readPart(
        new CborReader(MemorySegment.ofArray(aux)),
        TxPartGrammar.Part.AUXILIARY_DATA,
        decoderVersion);
  }

  /** (-) A Conway block whose transaction repeats an auxiliary-data key is refused as a block. */
  @Test
  void aConwayBlockRepeatingAKeyIsRefused() {
    for (byte[] aux : new byte[][] {REPEATED_METADATA, REPEATED_SCRIPTS}) {
      CborException refused =
          assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments(aux)));
      assertTrue(refused.getMessage().contains("duplicate auxiliary_data"), refused.getMessage());
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decode(segments(aux), true),
          "an Alonzo/Babbage block (pre-Conway value domain) reads the same map");
      assertThrows(CborException.class, () -> walk(aux, 9), "the block walk at version 9");
    }
  }

  /** (-) The wire and the validator refuse it at every Conway major, and with no major (0). */
  @Test
  void theWireAndTheValidatorRefuseItBelowTwelve() {
    for (int major : new int[] {0, 9, 10, 11}) {
      assertThrows(
          CborException.class,
          () -> ConwayTx.requireValidMetadata(REPEATED_METADATA, major),
          "major " + major);
    }
    byte[] wire = tx(MIN_BODY, hex("a0"), REPEATED_METADATA);
    for (int major : new int[] {9, 10, 11, 12}) {
      assertThrows(
          CborException.class, () -> ConwayTx.decodeTransaction(wire, major), "major " + major);
    }
    for (int major : new int[] {5, 9, 11}) {
      assertThrows(
          ValidationException.class,
          () -> AuxiliaryDataRules.requireAuxiliaryDataKeys(REPEATED_SCRIPTS, major),
          "major " + major);
    }
  }

  /** (+) Distinct keys decode everywhere, and the any-version normalize never refuses. */
  @Test
  void distinctKeysStillDecode() {
    assertDoesNotThrow(() -> ConwayBlockBody.decode(segments(DISTINCT)));
    for (int version : new int[] {9, 12}) {
      assertDoesNotThrow(() -> walk(DISTINCT, version));
    }
    assertDoesNotThrow(
        () -> TxPartGrammar.normalize(REPEATED_METADATA, TxPartGrammar.Part.AUXILIARY_DATA));
    for (int major : new int[] {0, 9, 12}) {
      assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(DISTINCT, major));
    }
  }
}

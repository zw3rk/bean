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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E8: from protocol major 9 a block transaction whose metadata repeats a label is refused.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: a transaction's metadata is {@code Map Word64
 * Metadatum} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:53}), read with
 * {@code decodeMap}, and {@code decodeMapByKey} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:800-819}) picks the
 * reader from the decoder version: from 9, {@code decodeMapLikeEnforceNoDuplicates}, which fails on
 * a repeated key; from 2 to 8, {@code Map.fromList}, which keeps the last. The decoder version is
 * the era's lowest protocol major, so Conway (9) and Dijkstra (12) refuse such a transaction, and
 * the block that carries it, and Shelley to Babbage accept it. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same reader ({@code Decoder.hs:775-794}).
 *
 * <p>Only the label map is a {@code Map}. A metadatum that is itself a map is a list of pairs
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:207-218, :240-257}) and may
 * repeat a key at every version.
 *
 * <p>bean's block path walked the metadata for the size of its leaves only. A wire transaction was
 * already refused ({@code TxAuxDataGrammar.metadata}).
 */
final class Regression_e8_duplicate_metadata_label_from_major_nine {

  private static final byte[] SPEND_INPUT_ID = filled(32, 0x01);
  private static final byte[] COLLATERAL_INPUT_ID = filled(32, 0x02);

  /** {@code {1: h'aa', 1: h'bb'}}: label 1 twice. */
  private static byte[] repeatedLabel() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(1)
        .writeBytes(new byte[] {(byte) 0xaa})
        .writeUInt(1)
        .writeBytes(new byte[] {(byte) 0xbb})
        .toByteArray();
  }

  /** {@code {1: h'aa', 2: h'bb'}}. */
  private static byte[] distinctLabels() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(1)
        .writeBytes(new byte[] {(byte) 0xaa})
        .writeUInt(2)
        .writeBytes(new byte[] {(byte) 0xbb})
        .toByteArray();
  }

  /** Every form of auxiliary data whose metadata repeats a label. */
  private static Map<String, byte[]> auxiliaryDataRepeatingALabel() {
    Map<String, byte[]> forms = new LinkedHashMap<>();
    forms.put("Shelley map", repeatedLabel());
    forms.put(
        "Shelley map, the repeat not adjacent",
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(7)
            .writeUInt(0)
            .writeUInt(1)
            .writeUInt(0)
            .writeUInt(7)
            .writeUInt(0)
            .toByteArray());
    // bf 01 41 aa 01 41 bb ff
    forms.put(
        "Shelley map of indefinite length",
        new byte[] {(byte) 0xbf, 0x01, 0x41, (byte) 0xaa, 0x01, 0x41, (byte) 0xbb, (byte) 0xff});
    forms.put(
        "Allegra list",
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(repeatedLabel())
            .writeArrayHeader(0)
            .toByteArray());
    forms.put(
        "Alonzo tagged map",
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeEncoded(repeatedLabel())
            .toByteArray());
    return forms;
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) The block path at the default major (11) refuses every form. */
  @Test
  void aBlockTransactionWhoseMetadataRepeatsALabelIsRefused() {
    auxiliaryDataRepeatingALabel()
        .forEach(
            (form, aux) -> {
              ConwayBlockBody.BlockTransaction bt = blockTx(aux);
              ValidationException refused =
                  assertThrows(
                      ValidationException.class, () -> validator().applyBlockTransaction(bt), form);
              assertTrue(
                  refused.getMessage().contains("duplicate metadata label"),
                  form + ": " + refused.getMessage());
            });
  }

  /** (−) From major 9 on: Conway (9, 10, 11) and Dijkstra (12). */
  @Test
  void theRuleBindsFromProtocolMajorNine() {
    byte[] aux = repeatedLabel();
    byte[] body = body(Blake2b.hash256(aux));
    for (int major : new int[] {9, 10, 11, 12}) {
      assertThrows(
          ValidationException.class,
          () -> LedgerValidator.requireAuxiliaryData(body, aux, major),
          "protocol major " + major);
    }
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Distinct labels are metadata at every version, in every form. */
  @Test
  void distinctLabelsAreAccepted() {
    byte[] bare = distinctLabels();
    byte[] tagged =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeEncoded(bare)
            .toByteArray();
    byte[] list =
        new CborWriter().writeArrayHeader(2).writeEncoded(bare).writeArrayHeader(0).toByteArray();
    for (byte[] aux : List.of(bare, tagged, list)) {
      assertDoesNotThrow(() -> validator().applyBlockTransaction(blockTx(aux)));
      for (int major = 2; major <= 12; major++) {
        int at = major;
        assertDoesNotThrow(
            () -> LedgerValidator.requireAuxiliaryData(body(Blake2b.hash256(aux)), aux, at),
            "protocol major " + major);
      }
    }
  }

  /**
   * (+) Before major 9 the reader keeps the last value of a repeated label, so a Shelley to Babbage
   * block that carries one is canonical history and keeps folding.
   */
  @Test
  void beforeProtocolMajorNineARepeatedLabelIsAccepted() {
    for (int major = 2; major <= 8; major++) {
      int at = major;
      auxiliaryDataRepeatingALabel()
          .forEach(
              (form, aux) -> {
                LedgerValidator followed = validator();
                followed.setProtocolMajor(at);
                assertDoesNotThrow(
                    () -> followed.applyBlockTransaction(blockTx(aux)),
                    form + " at protocol major " + at);
              });
    }
  }

  /**
   * (+) A metadatum that is a map is a list of pairs, not a {@code Map}: it may repeat a key at
   * every version. {@code {1: {5: 0, 5: 1}}}.
   */
  @Test
  void aRepeatedKeyInsideAMetadatumMapIsAccepted() {
    byte[] aux =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1)
            .writeMapHeader(2)
            .writeUInt(5)
            .writeUInt(0)
            .writeUInt(5)
            .writeUInt(1)
            .toByteArray();
    assertDoesNotThrow(() -> validator().applyBlockTransaction(blockTx(aux)));
    for (int major : new int[] {9, 10, 11, 12}) {
      assertDoesNotThrow(
          () -> LedgerValidator.requireAuxiliaryData(body(Blake2b.hash256(aux)), aux, major),
          "protocol major " + major);
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /**
   * A Conway {@code transaction_body}: one spend input, one output, a fee, the {@code
   * auxiliary_data_hash} (key 7) and a collateral input (key 13), so the chain-invalid apply path
   * has collateral to resolve.
   */
  private static byte[] body(byte[] declaredAuxHash) {
    CborWriter w = new CborWriter().writeMapHeader(5);
    w.writeUInt(0) // inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(SPEND_INPUT_ID)
        .writeUInt(0);
    w.writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(900_000);
    w.writeUInt(2).writeUInt(100_000); // fee
    w.writeUInt(7).writeBytes(declaredAuxHash); // auxiliary_data_hash
    w.writeUInt(13) // collateral inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_INPUT_ID)
        .writeUInt(0);
    return w.toByteArray();
  }

  /**
   * The four segments of a Conway block body carrying one chain-invalid transaction whose body
   * declares the hash of {@code aux}, decoded as the follower decodes a block.
   */
  private static ConwayBlockBody.BlockTransaction blockTx(byte[] aux) {
    byte[] bodyBytes = body(Blake2b.hash256(aux));
    byte[] witnessBytes = new CborWriter().writeMapHeader(0).toByteArray();
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(bodyBytes).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeEncoded(witnessBytes).toByteArray(),
            new CborWriter().writeMapHeader(1).writeUInt(0).writeEncoded(aux).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray()); // tx 0 is invalid
    ConwayBlockBody decoded = ConwayBlockBody.decode(segments);
    assertEquals(1, decoded.transactions().size());
    ConwayBlockBody.BlockTransaction bt = decoded.transactions().get(0);
    assertTrue(bt.decoded(), "the block decode does not look into the metadata");
    assertArrayEquals(aux, bt.auxBytes(), "aux bytes must survive the decode verbatim");
    return bt;
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(SPEND_INPUT_ID, 0), UtxoEntry.ofCoin(1_000_000));
    utxo.put(new Transaction.Input(COLLATERAL_INPUT_ID, 0), UtxoEntry.ofCoin(5_000_000));
    return new LedgerValidator(utxo);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}

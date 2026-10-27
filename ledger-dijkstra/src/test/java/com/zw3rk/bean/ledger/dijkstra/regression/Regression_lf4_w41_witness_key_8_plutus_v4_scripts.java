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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7c: witness-set key 8, {@code ? 8 : nonempty_set<plutus_v4_script>}, is read
 * as the rc-2026w41 decoder reads it.
 *
 * <p>The rule, cardano-ledger {@code 505fa722}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs}: from decoder version 12 the witness set is
 * {@code decodeSparseKeyed} ({@code :627}) and key 8 is {@code alonzoPlutusScriptDecoder SPlutusV4}
 * ({@code :664}, {@code :748-757}), that is {@code scriptDecoderV9} ({@code :759-769}): {@code
 * allowTag setTag} (an optional tag 258 and no other, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1338-1345}), then {@code
 * decodeMapLikeEnforceNoDuplicates decodeListLenOrIndef} keyed by the script hash (a definite or
 * indefinite list; two equal scripts fail, {@code Decoder.hs:824-846}), then {@code "Empty list of
 * scripts is not allowed"} ({@code TxWits.hs:767}). Each script is a {@code PlutusBinary}, read by
 * {@code decodeByteArray}, which takes the chunked form from version 12 ({@code
 * Decoding/DecCBOR.hs:428-431}, {@code Decoder.hs:1379-1385}); the Dijkstra era makes a V4 script
 * of it at every revision ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:487-492} at {@code 505fa722}).
 *
 * <p>Before rc-2026w41 key 8 is an unknown witness-set key: {@code _ -> Nothing} at the Leios
 * testnet's {@code d93c6546} and at the pin {@code a8202cd7f3} ({@code TxWits.hs:649-650}), {@code
 * invalidField} at the relays' {@code cardano-ledger-conway-1.22.1.0} ({@code TxWits.hs:652}). So
 * the w36 reading is unchanged here and every new refusal is W41's.
 *
 * <p>The single authoritative W42 witness-set decoder ({@link DijkstraPhase2.Witnesses#of}) is what
 * bean reads; the witness sets below carry a {@code script_require_guard} native arm beside key 8.
 */
final class Regression_lf4_w41_witness_key_8_plutus_v4_scripts {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code [6, [0, h'aa…']]}: a guard native script, the novelty beside key 8. */
  private static final String GUARD = "8206" + "8200581c" + "aa".repeat(28);

  /** {@code {1: [guard], 8: value}}. */
  private static byte[] withKey8(String valueHex) {
    return HEX.parseHex("a2" + "01" + "81" + GUARD + "08" + valueHex);
  }

  private static byte[] resource(String path) {
    try (var in =
        Regression_lf4_w41_witness_key_8_plutus_v4_scripts.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** (+) W41 reads a set of V4 scripts in each spelling the decoder takes. */
  @Test
  void w41ReadsKey8InEverySpellingTheDecoderTakes() {
    for (String value :
        List.of(
            "d90102" + "82" + "4101" + "4102", // #6.258([h'01', h'02'])
            "82" + "4101" + "4102", // [h'01', h'02'], no set tag
            "9f" + "4101" + "4102" + "ff", // an indefinite list
            "d90102" + "81" + "5f" + "4101" + "4102" + "ff", // a chunked script, from version 12
            "da00000102" + "81" + "4101")) { // tag 258 in a five-byte head
      assertDoesNotThrow(
          () -> DijkstraPhase2.Witnesses.of(withKey8(value), LeiosPrototype.W42), value);
    }
  }

  /** (+) Upstream's rc-2026w41 golden: both witness sets, each with key 8, are read under W41. */
  @Test
  void theUpstreamW41GoldenWitnessSetsAreRead() {
    byte[] tx = resource("/golden/dijkstra-tx-w41.cbor");
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    byte[] body = CborSegments.bytes(r.readRawItem());
    byte[] topLevel = CborSegments.bytes(r.readRawItem());
    assertDoesNotThrow(() -> DijkstraPhase2.Witnesses.of(topLevel, LeiosPrototype.W42));
    byte[] sub = subTransactionWitnessSet(body);
    assertDoesNotThrow(() -> DijkstraPhase2.Witnesses.of(sub, LeiosPrototype.W42));
  }

  /** (−) W41 refuses an empty key 8, in each spelling. */
  @Test
  void w41RefusesAnEmptyKey8() {
    for (String value : List.of("d90102" + "80", "80", "9fff")) {
      RuntimeException refused =
          assertThrows(
              RuntimeException.class,
              () -> DijkstraPhase2.Witnesses.of(withKey8(value), LeiosPrototype.W42),
              value);
      assertTrue(
          refused.getMessage().contains("Empty list of scripts is not allowed"),
          refused.getMessage());
    }
  }

  /** (−) W41 refuses the same V4 script twice, however each copy is spelled. */
  @Test
  void w41RefusesTheSameScriptTwice() {
    for (String value :
        List.of(
            "d90102" + "82" + "4101" + "4101",
            "82" + "4101" + "5f" + "4101" + "ff", // one copy chunked: the same script
            "9f" + "4102" + "4101" + "4102" + "ff")) {
      RuntimeException refused =
          assertThrows(
              RuntimeException.class,
              () -> DijkstraPhase2.Witnesses.of(withKey8(value), LeiosPrototype.W42),
              value);
      assertTrue(refused.getMessage().contains("twice"), refused.getMessage());
    }
  }

  /** (−) W41 refuses a key 8 that is not a set of byte strings. */
  @Test
  void w41RefusesAKey8ThatIsNotASetOfScripts() {
    for (String value :
        List.of(
            "d90103" + "81" + "4101", // tag 259, not 258
            "81" + "01", // an integer, not a script
            "4101", // a script, not a list of them
            "a0")) { // a map
      assertThrows(
          RuntimeException.class,
          () -> DijkstraPhase2.Witnesses.of(withKey8(value), LeiosPrototype.W42),
          value);
    }
  }

  /** (+) A witness set without key 8 is read alike by every generation, and refused alike. */
  @Test
  void everyGenerationReadsAWitnessSetWithoutKey8Alike() {
    String vkeyWitness = "82" + "5820" + "01".repeat(32) + "5840" + "02".repeat(64);
    String shortVkey = "82" + "581f" + "01".repeat(31) + "5840" + "02".repeat(64);
    byte[] good = HEX.parseHex("a2" + "00" + "81" + vkeyWitness + "01" + "81" + GUARD);
    byte[] bad = HEX.parseHex("a2" + "00" + "81" + shortVkey + "01" + "81" + GUARD);
    for (LeiosPrototype p : LeiosPrototype.values()) {
      if (p.atLeast(LeiosPrototype.W42)) {
        assertDoesNotThrow(() -> DijkstraPhase2.Witnesses.of(good, p), p.name());
        assertThrows(RuntimeException.class, () -> DijkstraPhase2.Witnesses.of(bad, p), p.name());
      } else {
        assertDoesNotThrow(
            () -> ConwayTx.decodeWitnessSet(good, TxEnvelope.DIJKSTRA_DECODER_VERSION), p.name());
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeWitnessSet(bad, TxEnvelope.DIJKSTRA_DECODER_VERSION),
            p.name());
      }
    }
  }

  /** The witness set of the body's one sub-transaction (body key 23). */
  private static byte[] subTransactionWitnessSet(byte[] body) {
    CborReader b = new CborReader(MemorySegment.ofArray(body));
    long n = b.readMapHeader();
    for (long i = 0; i < n; i++) {
      long key = b.readUInt();
      if (key != 23) {
        b.skipValue();
        continue;
      }
      if (b.peekMajorType() == 6) {
        b.readTag();
      }
      b.readArrayHeader();
      b.readArrayHeader();
      b.skipValue();
      return CborSegments.bytes(b.readRawItem());
    }
    throw new AssertionError("no sub-transaction in a body of " + body.length + " bytes");
  }
}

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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.StrictTxArityCheck;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * V11 of reports/ENV-SECURITY.md (WS73, owner decision 2026-10-01: fix now). The auxiliary-data
 * slot of a standalone transaction accepts exactly what cardano-ledger's decoder accepts, in every
 * bean reader.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}; identical at the Leios pin {@code d93c6546}):
 * {@code decodeTxAuxDataByTokenType} dispatches a map to Shelley metadata, a list to the {@code
 * [metadata, native scripts]} record and a tag to the tag-259 sparse map, and fails on anything
 * else ({@code Alonzo/TxAuxData.hs:302-313}; branches {@code :217-300}). Metadata is {@code Map
 * Word64 Metadatum} without duplicate keys ({@code Decoder.hs:805-811}); a metadatum is an int,
 * bytes or text of at most 64 bytes, a list or a map ({@code Metadata.hs:154-219}). Native scripts
 * are the era's record-sum ({@code Allegra/Scripts.hs:235-245}; Dijkstra adds tag 6, {@code
 * Dijkstra/Scripts.hs:291-315} at {@code d93c6546}). Plutus scripts are lists of byte strings,
 * gated by {@code guardPlutus} ({@code Language.hs:643-651}: V4 needs version 12).
 *
 * <p>The decoder version is the era's ({@code eraDecoder = toPlainDecoder Nothing
 * (eraProtVerLow @era)}, {@code Core/Era.hs:259-260}): 9 for a Conway tx, 12 for Dijkstra. Version
 * 12 also accepts indefinite byte strings ({@code Decoder.hs:358-363, :1379-1385}), native-script
 * tag 6, plutus key 5, and an indefinite {@code [metadata, scripts]} record. Era-neutral readers
 * use the version-12 grammar; the Conway admission path (mempool decode at a Conway major) uses
 * version 9.
 *
 * <p>Before the fix every reader accepted any non-simple item in the aux slot (a uint, a byte
 * string, any tag, any array), so bean admitted and relayed transactions no stock node can decode.
 */
final class Regression_d_env_aux_slot_upstream_grammar {

  private static final HexFormat HEX = HexFormat.of();

  // {0: [[txid#1, 0]], 1: [], 2: 0} and an empty witness set — the ENV-SECURITY probe's parts.
  private static final String B =
      "a30081825820000000000000000000000000000000000000000000000000000000000000000100018002" + "00";
  private static final String W = "a0";

  private static final String H28 = "581c" + "11".repeat(28);

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  /** {@code 84 B W true <aux>} — the canonical Conway envelope with {@code aux} in the slot. */
  private static byte[] tx(String aux) {
    return cat("84", B, W, "f5", aux);
  }

  private static final Method TX_ID_OF;

  static {
    try {
      TX_ID_OF = TxSubmission2Server.class.getDeclaredMethod("txIdOf", byte[].class);
      TX_ID_OF.setAccessible(true);
    } catch (NoSuchMethodException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static byte[] txIdOf(byte[] tx) {
    try {
      return (byte[]) TX_ID_OF.invoke(null, (Object) tx);
    } catch (InvocationTargetException e) {
      throw (RuntimeException) e.getCause();
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The era-neutral readers and the Dijkstra-era readers: decoder version 12. */
  private static Map<String, Function<byte[], Object>> version12Readers() {
    Map<String, Function<byte[], Object>> readers = new LinkedHashMap<>();
    readers.put("ConwayTx.decodeTransaction", ConwayTx::decodeTransaction);
    readers.put("DijkstraTx.decodeTransaction", DijkstraTx::decodeTransaction);
    readers.put("StandaloneTxEnvelope.open", StandaloneTxEnvelope::open);
    readers.put("TxSubmission2Server.txIdOf", Regression_d_env_aux_slot_upstream_grammar::txIdOf);
    readers.put(
        "StrictTxArityCheck.inspect",
        b -> {
          StrictTxArityCheck.inspect(b);
          return b;
        });
    readers.put("Mempool.Tx.decode at major 12", b -> Mempool.Tx.decode(b, 12));
    return readers;
  }

  /** The Conway admission reader: decoder version 9 (mempool decode at a Conway major). */
  private static Map<String, Function<byte[], Object>> conwayReaders() {
    Map<String, Function<byte[], Object>> readers = new LinkedHashMap<>();
    readers.put("Mempool.Tx.decode at major 10", b -> Mempool.Tx.decode(b, 10));
    return readers;
  }

  private static Map<String, Function<byte[], Object>> everyReader() {
    Map<String, Function<byte[], Object>> readers = new LinkedHashMap<>(version12Readers());
    readers.putAll(conwayReaders());
    return readers;
  }

  private static List<String> accepting(Map<String, Function<byte[], Object>> readers, byte[] tx) {
    List<String> accepted = new ArrayList<>();
    for (Map.Entry<String, Function<byte[], Object>> r : readers.entrySet()) {
      try {
        r.getValue().apply(tx);
        accepted.add(r.getKey());
      } catch (RuntimeException expected) {
        // refused
      }
    }
    return accepted;
  }

  private static List<String> refusing(Map<String, Function<byte[], Object>> readers, byte[] tx) {
    List<String> refused = new ArrayList<>();
    for (Map.Entry<String, Function<byte[], Object>> r : readers.entrySet()) {
      try {
        r.getValue().apply(tx);
      } catch (RuntimeException e) {
        refused.add(r.getKey() + " (" + e.getMessage() + ")");
      }
    }
    return refused;
  }

  private static Named<String> aux(String name, String hex) {
    return Named.of(name, hex);
  }

  // ---- (-) refused by every reader, at every decoder version --------------------------------

  static Stream<Named<String>> refusedEverywhere() {
    return Stream.of(
        aux("uint", "00"),
        aux("negative int", "20"),
        aux("byte string", "4100"),
        aux("text string", "6161"),
        aux("tag 258 over a map", "d90102a0"),
        aux("tag 24 (CBOR-in-CBOR)", "d8184100"),
        aux("tag 259 over an array", "d9010380"),
        aux("tag 259 over a map with unknown key 6", "d90103a10680"),
        aux("tag 259 with a duplicate key", "d90103a200a000a0"),
        aux("tag 259 key 2 not a list", "d90103a1024100"),
        aux("tag 259 plutus list holding an int", "d90103a1028100"),
        aux("array of one", "81a0"),
        aux("array of three", "83a08080"),
        aux("[array, array]", "828080"),
        aux("[map, map]", "82a0a0"),
        aux("metadata with a negative label", "a12000"),
        aux("metadata with a text label", "a1616100"),
        aux("metadata with a duplicate label", "a201000100"),
        aux("metadatum bignum tag", "a101c24101"),
        aux("metadatum bool", "a101f5"),
        aux("metadatum null", "a101f6"),
        aux("metadatum float", "a101f90000"),
        aux("metadatum bytes of 65", "a1015841" + "00".repeat(65)),
        aux("metadatum text of 65", "a1017841" + "61".repeat(65)),
        aux("metadatum invalid UTF-8", "a10162c328"),
        aux(
            "metadatum indefinite bytes of 65",
            "a1015f5821" + "00".repeat(33) + "5820" + "00".repeat(32) + "ff"),
        aux("metadatum text chunk split inside a code point", "a1017f61c36128ff"),
        aux("metadatum indefinite map with a dangling key", "a101bf01ff"),
        aux("native script tag 7", "82a081820700"),
        aux("native script hash of 27 bytes", "82a0818200581b" + "11".repeat(27)),
        aux("native script [0, hash] declared 3", "82a0818300" + H28),
        aux("native script [4] without a slot", "82a0818104"),
        aux("native script m-of-n with a byte string", "82a08183034100" + "80"),
        aux("native script negative slot", "82a081820420"),
        aux("indefinite [metadata, scripts] with an excess term", "9fa08080ff"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedEverywhere")
  void everyReaderRefuses(String aux) {
    List<String> accepted = accepting(everyReader(), tx(aux));
    if (!accepted.isEmpty()) {
      fail("aux " + aux + " must be refused by every reader, but accepted by " + accepted);
    }
  }

  // ---- (+) accepted by every reader, at every decoder version -------------------------------

  static Stream<Named<String>> acceptedEverywhere() {
    return Stream.of(
        aux("empty metadata", "a0"),
        aux("metadata {674: \"bean\"}", "a11902a2646265616e"),
        aux("indefinite metadata map", "bf0100ff"),
        aux("[metadata, scripts] empty", "82a080"),
        aux("tag 259 empty", "d90103a0"),
        aux("tag 259 indefinite map", "d90103bf00a0ff"),
        aux(
            "tag 259 with metadata, a native script and V1-V3 plutus",
            "d90103a5" + "00a10102" + "018182" + "00" + H28 + "02814100" + "0380" + "04814101"),
        aux(
            "metadatum limits and nesting",
            "a101"
                + "88" // {1: [8 metadata]}
                + "1bffffffffffffffff" // 2^64-1
                + "3bffffffffffffffff" // -2^64
                + "5840"
                + "00".repeat(64) // 64 bytes
                + "7840"
                + "61".repeat(64) // 64 bytes of text
                + "7f6161626262ff" // indefinite text "a" "bb"
                + "5f41004101ff" // indefinite bytes
                + "a2616101"
                + "80a0" // {"a": 1, []: {}}
                + "bf019f01ffff"), // indefinite {1: [_ 1]}
        aux(
            "native scripts of tags 1-5, nested",
            "82a081" // [{}, [script]]
                + "820181" // [1, [
                + "820281" // [2, [
                + "83030182" // [3, 1, [
                + "8204180a" // [4, 10]
                + "82051814"), // [5, 20]]]]]]]
        aux("indefinite native-script list and record", "82a09f9f00" + H28 + "ffff"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("acceptedEverywhere")
  void everyReaderAccepts(String aux) {
    List<String> refused = refusing(everyReader(), tx(aux));
    if (!refused.isEmpty()) {
      fail("aux " + aux + " must be accepted by every reader, but refused by " + refused);
    }
  }

  // ---- version 12 only: Dijkstra and the era-neutral readers accept, Conway refuses --------

  static Stream<Named<String>> version12Only() {
    return Stream.of(
        aux("plutus V4 (key 5)", "d90103a1058141" + "00"),
        aux("native script tag 6 (require guard)", "82a08182068200" + H28),
        aux("indefinite plutus byte string", "d90103a102815f4100ff"),
        aux("indefinite key-hash byte string", "82a08182005f" + H28 + "ff"),
        aux("indefinite [metadata, scripts]", "9fa080ff"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("version12Only")
  void version12AcceptsAndConwayRefuses(String aux) {
    byte[] tx = tx(aux);
    List<String> refusedAt12 = refusing(version12Readers(), tx);
    List<String> acceptedAt9 = accepting(conwayReaders(), tx);
    assertTrue(
        refusedAt12.isEmpty() && acceptedAt9.isEmpty(),
        "aux "
            + aux
            + ": version-12 readers must accept (refused by "
            + refusedAt12
            + ") and the Conway reader must refuse (accepted by "
            + acceptedAt9
            + ")");
  }

  // ---- version 9 only: the Conway reader accepts, Dijkstra and the version-12 readers refuse --

  /**
   * Before version 12 the list form is {@code RecD}, which matches an indefinite header and its
   * break before the fields ({@code Decoding/Coders.hs:482}), so {@code 9f ff <metadata> <scripts>}
   * decodes there with the fields outside the array; version 12 refuses it. Owner decision
   * 2026-10-01 (WS75): replicate upstream exactly, per version.
   */
  static Stream<Named<String>> version9Only() {
    return Stream.of(aux("version-9 RecD record: 9f ff then the fields", "9fffa080"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("version9Only")
  void conwayAcceptsAndVersion12Refuses(String aux) {
    byte[] tx = tx(aux);
    List<String> acceptedAt12 = accepting(version12Readers(), tx);
    List<String> refusedAt9 = refusing(conwayReaders(), tx);
    assertTrue(
        acceptedAt12.isEmpty() && refusedAt9.isEmpty(),
        "aux "
            + aux
            + ": the Conway reader must accept (refused by "
            + refusedAt9
            + ") and the version-12 readers must refuse (accepted by "
            + acceptedAt12
            + ")");
  }

  // ---- depth: the grammar walks iteratively ---------------------------------------------------

  @Test
  void aDeeplyNestedMetadatumIsAcceptedWithoutExhaustingTheStack() {
    int depth = 100_000;
    String aux = "a101" + "81".repeat(depth) + "00";
    List<String> refused = refusing(everyReader(), tx(aux));
    assertTrue(refused.isEmpty(), "refused by " + refused);
  }

  @Test
  void aDeeplyNestedNativeScriptIsAcceptedWithoutExhaustingTheStack() {
    int depth = 50_000;
    String aux = "82a081" + "820181".repeat(depth) + "8200" + H28;
    List<String> refused = refusing(everyReader(), tx(aux));
    assertTrue(refused.isEmpty(), "refused by " + refused);
  }

  @Test
  void theAcceptedAuxBytesAreKeptVerbatim() {
    String aux = "d90103bf00a0ff";
    byte[] rawAux = ConwayTx.decodeTransaction(tx(aux)).rawAuxiliaryData();
    assertTrue(Arrays.equals(HEX.parseHex(aux), rawAux), "got " + hex(rawAux));
  }
}

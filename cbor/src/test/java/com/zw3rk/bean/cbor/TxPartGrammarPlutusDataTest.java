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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Every Plutus {@code Data} position of a transaction part must hold one {@code Data} value as
 * plutus-core's {@code decodeData} reads it (cardano-ledger {@code a8202cd7f3}, {@code
 * Plutus/Data.hs:99-103}; {@code PlutusCore/Data.hs:208-307}), and an inline datum must be {@code
 * #6.24(bytes)} whose content is exactly one such value ({@code Plutus/Data.hs:220-239}). The rule
 * has no decoder-version gate; it is checked at 9 (Conway) and 12 (Dijkstra) alike, and {@link
 * TxPartGrammar#normalize} never refuses. All inputs are hand-built from the rule's shape. The
 * dataset samples a case mirrors are named in its comment.
 */
final class TxPartGrammarPlutusDataTest {

  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;
  private static final String ADDR = "4100";
  private static final String EX_UNITS = "820000";

  private static String rep(String byteHex, int n) {
    return byteHex.repeat(n);
  }

  /** The CBOR byte string holding {@code contentHex}, in the shortest definite form. */
  private static String bytes(String contentHex) {
    int n = contentHex.length() / 2;
    String head =
        n < 24
            ? String.format("%02x", 0x40 + n)
            : n < 256 ? String.format("58%02x", n) : String.format("59%04x", n);
    return head + contentHex;
  }

  /** A position: how a {@code Data} item sits in a part. */
  private record Pos(String name, Part part, Function<String, String> build) {}

  private static final List<Pos> POSITIONS =
      List.of(
          new Pos("witness datum", Part.WITNESS_SET, d -> "a10481" + d),
          new Pos("witness datum, set tag", Part.WITNESS_SET, d -> "a104d9010281" + d),
          new Pos(
              "redeemer data, map form",
              Part.WITNESS_SET,
              d -> "a105a1" + "820000" + "82" + d + EX_UNITS),
          new Pos(
              "redeemer data, list form",
              Part.WITNESS_SET,
              d -> "a10581" + "84" + "00" + "00" + d + EX_UNITS),
          new Pos(
              "inline datum content",
              Part.BODY,
              d -> "a10181a3" + "00" + ADDR + "0101" + "0282" + "01" + "d818" + bytes(d)),
          new Pos(
              "inline datum content, wide wrapper tag",
              Part.BODY,
              d -> "a10181a3" + "00" + ADDR + "0101" + "0282" + "01" + "d90018" + bytes(d)),
          new Pos(
              "collateral return inline datum",
              Part.BODY,
              d -> "a110a3" + "00" + ADDR + "0101" + "0282" + "01" + "d818" + bytes(d)),
          // Dijkstra sub-transaction [body, witness set, null]: body key 23 at version 12.
          new Pos(
              "sub-transaction witness datum",
              Part.BODY,
              d -> "a117" + "81" + "83" + "a0" + "a10481" + d + "f6"),
          new Pos(
              "sub-transaction output inline datum",
              Part.BODY,
              d ->
                  "a117"
                      + "81"
                      + "83"
                      + "a10181a3"
                      + "00"
                      + ADDR
                      + "0101"
                      + "0282"
                      + "01"
                      + "d818"
                      + bytes(d)
                      + "a0"
                      + "f6"));

  private static boolean subTransaction(Pos p) {
    return p.name().startsWith("sub-transaction");
  }

  /** Values the grammar refuses; the comment names the dataset sample whose rule it mirrors. */
  private static final Map<String, String> REFUSED = new LinkedHashMap<>();

  /** Values the grammar accepts. */
  private static final Map<String, String> ACCEPTED = new LinkedHashMap<>();

  static {
    String b65 = rep("ab", 65);
    String b64 = rep("ab", 64);
    // conway:plutus_data/invalid-zap-1/00001-b8605f98285c1057 (a chunk longer than 64 bytes)
    REFUSED.put("definite bytes of 65", "5841" + b65);
    REFUSED.put("chunk of 65", "5f5841" + b65 + "ff");
    REFUSED.put("chunk that is text", "5f6161ff");
    REFUSED.put("chunk that is chunked", "5f5f4101ffff");
    // conway:plutus_data/invalid-zap-2/00019-6b83f211e373c717 (a bignum over a long string)
    REFUSED.put("bignum over bytes of 65", "c25841" + b65);
    REFUSED.put("bignum over a chunk of 65", "c25f5841" + b65 + "ff");
    REFUSED.put("bignum over an integer", "c200");
    REFUSED.put("tag 2 in a two-byte head", "d80241ab");
    REFUSED.put("tag 3 in a two-byte head", "d80341ab");
    REFUSED.put("tag 2 in a three-byte head", "d9000241ab");
    // conway:plutus_data/invalid-zap-1/00003-b5126965865ec381 (a tag that is no constructor)
    REFUSED.put("tag 100", "d86400");
    REFUSED.put("tag 120", "d87880");
    REFUSED.put("tag 128", "d88080");
    REFUSED.put("tag 1279", "d904ff80");
    REFUSED.put("tag 1401", "d9057980");
    REFUSED.put("tag 24", "d81841ab");
    REFUSED.put("tag 258", "d9010280");
    REFUSED.put("constructor over an integer", "d87900");
    REFUSED.put("constructor over a map", "d879a0");
    REFUSED.put("tag 102 with one element", "d8668100");
    REFUSED.put("tag 102 with three elements", "d86683008000");
    REFUSED.put("tag 102 with a negative index", "d8668220" + "80");
    REFUSED.put("tag 102 with a bignum index", "d86682c24101" + "80");
    REFUSED.put("tag 102 with fields that are no list", "d866820000");
    REFUSED.put("tag 102 indefinite with a third element", "d8669f008000ff");
    REFUSED.put("tag 102 over a map", "d866a0");
    // conway:plutus_data/invalid-zap-1/00009-9bee63d52a6b2b82 (a text string)
    REFUSED.put("text", "6161");
    // conway:plutus_data/invalid-zap-1/00017-7dac514523f19b30 (a float)
    REFUSED.put("float", "f90000");
    REFUSED.put("true", "f5");
    REFUSED.put("null", "f6");
    REFUSED.put("undefined", "f7");
    // conway:plutus_data/invalid-zap-1/00007-2017ff3461395672 (a simple value)
    REFUSED.put("simple value", "f820");
    REFUSED.put("a break", "ff");
    REFUSED.put("text in a list", "816161");
    REFUSED.put("text as a map key", "a1616100");
    REFUSED.put("text as a map value", "a10061" + "61");
    REFUSED.put("text in constructor fields", "d879816161");
    REFUSED.put("bytes of 65 in an indefinite list", "9f5841" + b65 + "ff");
    REFUSED.put("a break in a definite list", "81ff");
    REFUSED.put("a break as a map value", "bf00ffff");

    ACCEPTED.put("integer 0", "00");
    ACCEPTED.put("uint64 max", "1bffffffffffffffff");
    ACCEPTED.put("nint64 min", "3bffffffffffffffff");
    ACCEPTED.put("non-minimal integer", "190001");
    ACCEPTED.put("empty bytes", "40");
    ACCEPTED.put("bytes of 64", "5840" + b64);
    ACCEPTED.put("bytes of 64, two-byte head", "590040" + b64);
    ACCEPTED.put("empty chunked bytes", "5fff");
    // The shape of Preview transaction 29fba2ab..., slot 114401367: chunks of 64 and 6.
    ACCEPTED.put("chunks of 64 and 6", "5f5840" + b64 + "46" + rep("cd", 6) + "ff");
    ACCEPTED.put("chunk of 64, two-byte head", "5f590040" + b64 + "ff");
    ACCEPTED.put("bignum", "c24101");
    ACCEPTED.put("negative bignum", "c34101");
    ACCEPTED.put("bignum over bytes of 64", "c25840" + b64);
    ACCEPTED.put("bignum over chunks of 64 and 1", "c25f5840" + b64 + "41ab" + "ff");
    ACCEPTED.put("empty list", "80");
    ACCEPTED.put("empty indefinite list", "9fff");
    ACCEPTED.put("indefinite list", "9f0001ff");
    ACCEPTED.put("list with an eight-byte length head", "9b000000000000000100");
    ACCEPTED.put("empty map", "a0");
    ACCEPTED.put("empty indefinite map", "bfff");
    ACCEPTED.put("indefinite map", "bf0001ff");
    ACCEPTED.put("map with a duplicate key", "a2000100" + "02");
    ACCEPTED.put("constructor 121", "d87980");
    ACCEPTED.put("constructor 127", "d87f80");
    ACCEPTED.put("constructor 1280", "d9050080");
    ACCEPTED.put("constructor 1400", "d9057880");
    ACCEPTED.put("constructor, eight-byte tag head", "db000000000000007980");
    ACCEPTED.put("constructor over an indefinite list", "d8799f00ff");
    ACCEPTED.put("constructor with fields", "d8798200" + "4101");
    ACCEPTED.put("tag 102", "d8668200" + "80");
    ACCEPTED.put("tag 102, indefinite", "d8669f0080ff");
    ACCEPTED.put("tag 102, index uint64 max", "d866821bffffffffffffffff80");
    ACCEPTED.put("nested list and map", "82a1" + "4100" + "d87980" + "9f" + "40" + "ff");
    ACCEPTED.put("a list nested 20000 deep", rep("81", 20_000) + "00");
  }

  private static void check(String hex, Part part, int version) {
    TxPartGrammar.check(java.util.HexFormat.of().parseHex(hex), part, version);
  }

  private static boolean applicable(Pos p, int version) {
    // A sub-transaction exists from the Dijkstra decoder version; the list form of a redeemer is
    // the one this module walks at 9 (it is refused from 12 by the typed decoder, not by the walk).
    return !subTransaction(p) || version >= DIJKSTRA;
  }

  /** The minus cases: red before the gate. */
  @Test
  void everyDataViolationIsRefusedInEveryPositionAtEveryVersion() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (Pos p : POSITIONS) {
        if (!applicable(p, version)) {
          continue;
        }
        for (Map.Entry<String, String> v : REFUSED.entrySet()) {
          String hex = p.build().apply(v.getValue());
          assertThrows(
              CborException.class,
              () -> check(hex, p.part(), version),
              p.name() + " / " + v.getKey() + " / version " + version);
        }
      }
    }
  }

  /** The plus cases: green before the gate and after it. */
  @Test
  void everyDataValueIsAcceptedInEveryPositionAtEveryVersion() {
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (Pos p : POSITIONS) {
        if (!applicable(p, version)) {
          continue;
        }
        for (Map.Entry<String, String> v : ACCEPTED.entrySet()) {
          String hex = p.build().apply(v.getValue());
          assertDoesNotThrow(
              () -> check(hex, p.part(), version),
              p.name() + " / " + v.getKey() + " / version " + version);
        }
      }
    }
  }

  /** normalize never refuses (it reads bytes already accepted), whatever the Data holds. */
  @Test
  void normalizeNeverRefusesAnythingTheDataGrammarRefuses() {
    for (Pos p : POSITIONS) {
      for (Map.Entry<String, String> v : REFUSED.entrySet()) {
        byte[] part = java.util.HexFormat.of().parseHex(p.build().apply(v.getValue()));
        // A text, a float and the rest are well-formed CBOR; a lone break is not and never was.
        if (v.getKey().startsWith("a break") || v.getKey().contains("break")) {
          continue;
        }
        assertDoesNotThrow(
            () -> TxPartGrammar.normalize(part, p.part()), p.name() + " / " + v.getKey());
      }
    }
  }

  /** Only the three Data positions are gated: the same bytes elsewhere stay items. */
  @Test
  void aNotDataItemOutsideTheDataPositionsIsNotThisGatesBusiness() {
    // Key 3 (native scripts) of a witness set and key 2 of a legacy output are not Data.
    assertDoesNotThrow(() -> check("a10381" + "6161", Part.WITNESS_SET, CONWAY));
    assertDoesNotThrow(() -> check("a1018182" + ADDR + "01", Part.BODY, CONWAY));
  }

  // ---- the #6.24 wrapper of an inline datum -------------------------------------------------

  private static String inlineDatum(String optionHex) {
    return "a10181a3" + "00" + ADDR + "0101" + "02" + optionHex;
  }

  /** conway:datum_option/invalid-zap-1/00073-baefd23a28650a01 (no #6.24 tag). */
  @Test
  void theInlineDatumMustBeTag24OverBytesHoldingExactlyOneDataValue() {
    List<String> refused =
        List.of(
            "82014101", // [1, h'01']: no tag
            "820100", // [1, 0]
            "820183010203", // [1, [1, 2, 3]]
            "8201d81842" + "0000", // #6.24 over two Data items
            "8201d818" + "40", // #6.24 over an empty string
            "8201d818" + "4182", // truncated item
            "8201d818" + "41ff", // not CBOR
            "8201d819" + "4100", // tag 25
            "8201d818" + "00", // tag 24 over an integer
            "8201d818" + "4161"); // content is a text string
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (String option : refused) {
        assertThrows(
            CborException.class,
            () -> check(inlineDatum(option), Part.BODY, version),
            option + " / version " + version);
      }
    }
  }

  @Test
  void theNeighbouringInlineDatumFormsStayAccepted() {
    List<String> accepted =
        List.of(
            "8201d818" + "4100", // [1, #6.24(h'00')]
            "8201d818" + "4180", // an empty list as content
            "8201d90018" + "4100", // wide tag head
            "82" + "00" + "5820" + "ab".repeat(32), // [0, hash]: not an inline datum
            "9f01d8184100ff"); // indefinite option
    for (int version : new int[] {CONWAY, DIJKSTRA}) {
      for (String option : accepted) {
        assertDoesNotThrow(
            () -> check(inlineDatum(option), Part.BODY, version), option + " / version " + version);
      }
    }
  }

  /** The wrapper string is a typed string: definite below 12, either form from 12. */
  @Test
  void aChunkedWrapperIsRefusedBelow12AndItsContentCheckedFrom12() {
    // Content bytes 00 80 are two Data items: refused by the content check from 12.
    String twoItems = "8201d818" + "5f410041" + "80ff";
    String chunkedOneItem = "8201d818" + "5f4181" + "4100" + "ff"; // content 81 00: a list [0]
    assertThrows(CborException.class, () -> check(inlineDatum(chunkedOneItem), Part.BODY, CONWAY));
    assertDoesNotThrow(() -> check(inlineDatum(chunkedOneItem), Part.BODY, DIJKSTRA));
    assertThrows(CborException.class, () -> check(inlineDatum(twoItems), Part.BODY, DIJKSTRA));
    String chunkedBad = "8201d818" + "5f41ff" + "ff"; // content ff
    assertThrows(CborException.class, () -> check(inlineDatum(chunkedBad), Part.BODY, DIJKSTRA));
  }

  /** The stored form is not gated: only the walk is, and {@link TxPartGrammar#normalize} skips. */
  @Test
  void normalizeOutputNeverRefusesAnInlineDatum() {
    for (String option : List.of("82014101", "820100", "8201d818" + "4161")) {
      byte[] out = java.util.HexFormat.of().parseHex("a3" + "00" + ADDR + "0101" + "02" + option);
      assertDoesNotThrow(() -> TxPartGrammar.normalizeOutput(out), option);
    }
  }
}

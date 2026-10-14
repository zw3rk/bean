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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step E1 (J4): Plutus Core 1.2.0 is a version plutus 1.71.0.0 lets PlutusV1, V2 and V3
 * declare from protocol version 12, and plutus 1.68.0.0 never.
 *
 * <p><b>The rule.</b> plutus 1.71.0.0 ({@code 261766ad}) {@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:362-385}: {@code
 * plcVersionsIntroducedIn} gives PlutusV1, V2 and V3 the entry {@code (dijkstraPV, Set.fromList
 * [plcVersion120])}, with {@code dijkstraPV = 12} ({@code Common/ProtocolVersions.hs:90-91}) and
 * {@code plcVersion120 = Version 1 2 0} ({@code plutus-core/src/PlutusCore/Version.hs:71-72},
 * {@code knownVersions} {@code :80-81}); {@code mkTermToEvaluate} refuses a version outside {@code
 * plcVersionsAvailableIn ll pv} with {@code PlutusCoreLanguageNotAvailableError} ({@code
 * Common/Eval.hs:124-128}), a phase-2 failure (Note at {@code :326-331}). plutus 1.68.0.0 ({@code
 * 0768946c}), the live Leios testnet's, has the same V1-V3 rows without 1.2.0 ({@code
 * Versions.hs:362-382}) and does not know the version ({@code PlutusCore/Version.hs:75-76}). The
 * ledger hands plutus its own protocol version: cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:521-577}, {@code :476-532} in the
 * relays' cardano-ledger-conway-1.22.1.0 tree; neither links a plutus that knows 1.2.0.
 */
final class PlcVersion120AvailabilityTest {

  private static final List<UplcAst.Version> OTHER_VERSIONS =
      List.of(
          new UplcAst.Version(0, 0, 0),
          new UplcAst.Version(1, 0, 1),
          new UplcAst.Version(1, 1, 1),
          new UplcAst.Version(1, 2, 1),
          new UplcAst.Version(1, 3, 0),
          new UplcAst.Version(2, 0, 0),
          new UplcAst.Version(2, 2, 0));

  /**
   * cardano-ledger {@code 505fa722} {@code
   * libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs:102-106}: the PlutusV4
   * {@code alwaysSucceedsNoDatum} script, compiled by upstream, whose program header is 1.2.0. Its
   * {@code ScriptHash} comment ({@code :88}) is the second route to these bytes.
   */
  private static final String UPSTREAM_V4_ALWAYS_SUCCEEDS_NO_DATUM =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  private static final String UPSTREAM_V4_ALWAYS_SUCCEEDS_NO_DATUM_HASH =
      "df3c23786bd8473dcf099b4b34b9d04944701b65d369a53052a2819c";

  /** {@code (program M.m.p (con unit ()))}: only the header matters. */
  private static byte[] unitProgram(UplcAst.Version version) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(version, new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
  }

  /**
   * (−) plutus 1.71 lets every language bean evaluates declare 1.2.0 from protocol version 12, and
   * the gated decode accepts it there.
   */
  @Test
  void plutus171LetsEveryLanguageDeclare120FromProtocolVersion12() {
    byte[] bytes = unitProgram(UplcAst.Version.V1_2_0);
    for (PlutusLanguage language : PlutusLanguage.values()) {
      assertEquals(
          12,
          PlcVersionAvailability.introducedIn(
              UplcAst.Version.V1_2_0, language, PlutusRules.DIJKSTRA_1_71),
          language + " introduces 1.2.0 at dijkstraPV");
      for (int pv : new int[] {12, 13}) {
        assertTrue(
            PlcVersionAvailability.isAvailable(
                UplcAst.Version.V1_2_0, language, pv, PlutusRules.DIJKSTRA_1_71),
            language + " 1.2.0 at PV " + pv);
      }
      assertEquals(
          UplcAst.Version.V1_2_0,
          UplcFlatDecoder.decode(bytes, language, 12, PlutusRules.DIJKSTRA_1_71).version(),
          language + " decodes a 1.2.0 program at PV 12 under 1.71");
    }
  }

  /** (+) Under plutus 1.71 a 1.2.0 program is refused at every protocol version below 12. */
  @Test
  void plutus171Refuses120BeforeProtocolVersion12() {
    byte[] bytes = unitProgram(UplcAst.Version.V1_2_0);
    for (PlutusLanguage language : PlutusLanguage.values()) {
      for (int pv = 0; pv <= 11; pv++) {
        int at = pv;
        assertFalse(
            PlcVersionAvailability.isAvailable(
                UplcAst.Version.V1_2_0, language, at, PlutusRules.DIJKSTRA_1_71),
            language + " 1.2.0 at PV " + at);
        assertRefused(
            () -> UplcFlatDecoder.decode(bytes, language, at, PlutusRules.DIJKSTRA_1_71),
            language + " at PV " + at);
      }
    }
  }

  /**
   * (+) plutus 1.68 knows no 1.2.0: it is refused at every protocol version, through the explicit
   * release and through the entries that name none.
   */
  @Test
  void plutus168NeverLets120Through() {
    byte[] bytes = unitProgram(UplcAst.Version.V1_2_0);
    for (PlutusLanguage language : PlutusLanguage.values()) {
      assertEquals(
          PlcVersionAvailability.NEVER,
          PlcVersionAvailability.introducedIn(
              UplcAst.Version.V1_2_0, language, PlutusRules.LEGACY_1_68));
      assertEquals(
          PlcVersionAvailability.NEVER,
          PlcVersionAvailability.introducedIn(UplcAst.Version.V1_2_0, language));
      for (int pv : new int[] {5, 9, 11, 12, 13, 99}) {
        assertFalse(
            PlcVersionAvailability.isAvailable(
                UplcAst.Version.V1_2_0, language, pv, PlutusRules.LEGACY_1_68));
        assertFalse(PlcVersionAvailability.isAvailable(UplcAst.Version.V1_2_0, language, pv));
        assertRefused(
            () -> UplcFlatDecoder.decode(bytes, language, pv, PlutusRules.LEGACY_1_68),
            language + " at PV " + pv + " under 1.68");
        assertRefused(
            () -> UplcFlatDecoder.decode(bytes, language, pv),
            language + " at PV " + pv + " without a release");
      }
    }
  }

  /**
   * (+) The 1.0.0 and 1.1.0 rows are the same in both releases at every protocol version, and the
   * entries without a release read them unchanged (V1: 5 and 11, V2: 7 and 11, V3: 9 and 9).
   */
  @Test
  void the100And110RowsAreTheSameInBothReleases() {
    int[][] introduced = {{5, 11}, {7, 11}, {9, 9}};
    for (PlutusLanguage language : PlutusLanguage.values()) {
      int[] expected = introduced[language.ordinal()];
      List<UplcAst.Version> versions = List.of(UplcAst.Version.V1_0_0, UplcAst.Version.V1_1_0);
      for (int i = 0; i < versions.size(); i++) {
        UplcAst.Version version = versions.get(i);
        assertEquals(expected[i], PlcVersionAvailability.introducedIn(version, language));
        for (PlutusRules rules : PlutusRules.values()) {
          assertEquals(expected[i], PlcVersionAvailability.introducedIn(version, language, rules));
        }
        for (int pv = 0; pv <= 20; pv++) {
          boolean legacy = PlcVersionAvailability.isAvailable(version, language, pv);
          assertEquals(
              legacy,
              PlcVersionAvailability.isAvailable(version, language, pv, PlutusRules.LEGACY_1_68));
          assertEquals(
              legacy,
              PlcVersionAvailability.isAvailable(version, language, pv, PlutusRules.DIJKSTRA_1_71),
              language + " " + version + " at PV " + pv);
        }
      }
    }
  }

  /** (+) No other version is known to either release, at protocol version 12 or above. */
  @Test
  void noOtherVersionIsKnownToEitherRelease() {
    for (UplcAst.Version version : OTHER_VERSIONS) {
      byte[] bytes = unitProgram(version);
      for (PlutusLanguage language : PlutusLanguage.values()) {
        for (PlutusRules rules : PlutusRules.values()) {
          assertEquals(
              PlcVersionAvailability.NEVER,
              PlcVersionAvailability.introducedIn(version, language, rules));
          for (int pv : new int[] {12, 99}) {
            assertRefused(
                () -> UplcFlatDecoder.decode(bytes, language, pv, rules),
                language + " " + version + " at PV " + pv + " under " + rules);
          }
        }
      }
    }
  }

  /**
   * (+) The flat format of 1.2.0 is 1.1.0's: the same sums-of-products program differs only in the
   * header's minor component ({@code 01 01 00} against {@code 01 02 00}) and decodes to the same
   * term (plutus {@code UntypedPlutusCore/Core/Instance/Flat.hs:168, 182} check only {@code version
   * >= plcVersion110}).
   */
  @Test
  void the120FlatFormatIs110s() {
    String body = " (case (constr 1 (con integer 7)) (lam x x) (lam y y)))";
    byte[] v110 =
        UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0" + body)));
    byte[] v120 =
        UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse("(program 1.2.0" + body)));
    assertArrayEquals(new byte[] {0x01, 0x01, 0x00}, Arrays.copyOf(v110, 3));
    assertArrayEquals(new byte[] {0x01, 0x02, 0x00}, Arrays.copyOf(v120, 3));
    assertArrayEquals(
        Arrays.copyOfRange(v110, 3, v110.length), Arrays.copyOfRange(v120, 3, v120.length));
    for (PlutusLanguage language : PlutusLanguage.values()) {
      assertEquals(
          UplcFlatDecoder.decode(v110, language, 12, PlutusRules.DIJKSTRA_1_71).term(),
          UplcFlatDecoder.decode(v120, language, 12, PlutusRules.DIJKSTRA_1_71).term(),
          language.toString());
    }
  }

  /**
   * (+) A 1.2.0 script compiled by upstream decodes as the ledger runs it (PlutusV4 through
   * PlutusV3's deserialiser, cardano-ledger {@code 505fa722} {@code Plutus/Language.hs:586-588})
   * under plutus 1.71 at protocol version 12, and is refused under 1.68 and below 12. The bytes are
   * the ones whose hash the upstream comment names: Blake2b-224 of {@code 0x04} and the script
   * ({@code Language.hs:202-205, 586}).
   */
  @Test
  void anUpstream120ScriptDecodesUnder171AtProtocolVersion12() {
    byte[] script = HexFormat.of().parseHex(UPSTREAM_V4_ALWAYS_SUCCEEDS_NO_DATUM);
    byte[] prefixed = new byte[script.length + 1];
    prefixed[0] = 0x04;
    System.arraycopy(script, 0, prefixed, 1, script.length);
    assertEquals(
        UPSTREAM_V4_ALWAYS_SUCCEEDS_NO_DATUM_HASH,
        HexFormat.of().formatHex(Blake2b.hash224(prefixed)));
    // One CBOR byte string (major type 2, one-byte length) around the flat program.
    assertEquals(0x58, script[0] & 0xff);
    assertEquals(script.length - 2, script[1] & 0xff);
    byte[] flat = Arrays.copyOfRange(script, 2, script.length);

    UplcAst.Program program =
        UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, 12, PlutusRules.DIJKSTRA_1_71);
    assertEquals(UplcAst.Version.V1_2_0, program.version());
    assertRefused(
        () -> UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, 11, PlutusRules.DIJKSTRA_1_71),
        "1.71 at PV 11");
    assertRefused(
        () -> UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, 12, PlutusRules.LEGACY_1_68),
        "1.68 at PV 12");
    assertRefused(
        () ->
            UplcFlatDecoder.decode(
                flat,
                PlutusLanguage.PLUTUS_V3,
                PlutusRules.LEGACY_1_68.protocolVersion(12),
                PlutusRules.LEGACY_1_68),
        "1.68 at the ledger's PV 12, as phase 2 reads it");
  }

  private static void assertRefused(
      org.junit.jupiter.api.function.Executable decode, String where) {
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, decode, where);
    assertTrue(
        e.getMessage().contains("Plutus Core language version"),
        () -> where + ": the version gate refuses it, got: " + e.getMessage());
  }
}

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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * AR2-05 — a script's declared <b>Plutus Core language version</b> must be one the ledger language
 * enables at the protocol version, exactly as upstream's {@code plcVersionsAvailableIn} check.
 *
 * <p>Before the fix {@code UplcFlatDecoder.decodeProgram} read the version triple and used it
 * <em>only</em> for the Constr/Case sums-of-products gate. A script declaring {@code 2.0.0}, {@code
 * 0.0.0} or {@code 999.0.0} — which upstream refuses at every protocol version — decoded and
 * evaluated in bean, so bean could report a transaction VALID that the network fails; and a
 * PlutusV1/V2 script declaring {@code 1.1.0} on a pre-vanRossem chain was additionally granted
 * Constr/Case.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4},
 * {@code plutus-ledger-api/src/PlutusLedgerApi/Common/Eval.hs:118-121} and the table at
 * {@code Common/Versions.hs:341-362} (V1: 1.0.0@5, 1.1.0@11; V2: 1.0.0@7, 1.1.0@11; V3: 1.0.0 and
 * 1.1.0 both @9). See {@code PlcVersionAvailability} for the pinned quotation.
 */
final class Regression_ar2_05_plc_version_availability_gate {

  private static final int ALONZO = 5;
  private static final int VASIL = 7;
  private static final int VALENTINE = 8;
  private static final int CHANG = 9;
  private static final int PLOMIN = 10;
  private static final int VAN_ROSSEM = 11;

  /** {@code (program M.m.p (con unit ()))} — the term is irrelevant, only the header matters. */
  private static byte[] script(int major, int minor, int patch) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(major, minor, patch),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
  }

  // ── the over-accept direction: versions upstream never admits ────────────────────────────────

  @Test
  void anUnknownPlcVersionIsRejectedForEveryLanguageAtEveryProtocolVersion() {
    int[][] unknown = {{2, 0, 0}, {0, 0, 0}, {999, 0, 0}, {1, 0, 1}, {1, 2, 0}};
    for (int[] v : unknown) {
      byte[] bytes = script(v[0], v[1], v[2]);
      for (PlutusLanguage language : PlutusLanguage.values()) {
        for (int pv : new int[] {ALONZO, VASIL, VALENTINE, CHANG, PLOMIN, VAN_ROSSEM, 99}) {
          IllegalArgumentException e =
              assertThrows(
                  IllegalArgumentException.class,
                  () -> UplcFlatDecoder.decode(bytes, language, pv),
                  "version "
                      + v[0]
                      + "."
                      + v[1]
                      + "."
                      + v[2]
                      + " is in no plcVersionsIntroducedIn entry, so it is available nowhere ("
                      + language
                      + " @ PV"
                      + pv
                      + ")");
          org.junit.jupiter.api.Assertions.assertTrue(
              e.getMessage().contains("Plutus Core language version"),
              "the failure must name the version gate, got: " + e.getMessage());
        }
      }
    }
  }

  @Test
  void version110IsRejectedInV1AndV2BeforeVanRossem() {
    byte[] bytes = script(1, 1, 0);
    for (int pv : new int[] {ALONZO, VASIL, VALENTINE, CHANG, PLOMIN}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V1, pv),
          "PlutusV1 gets 1.1.0 only at van Rossem (PV11)");
      assertThrows(
          IllegalArgumentException.class,
          () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V2, pv),
          "PlutusV2 gets 1.1.0 only at van Rossem (PV11)");
    }
  }

  @Test
  void version100IsRejectedBeforeItsLanguageIntroducingProtocolVersion() {
    byte[] bytes = script(1, 0, 0);
    // PlutusV1 enters at Alonzo (5), V2 at Vasil (7), V3 at Chang (9).
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V1, 4));
    for (int pv : new int[] {ALONZO, 6}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V2, pv));
    }
    for (int pv : new int[] {ALONZO, VASIL, VALENTINE}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, pv));
    }
  }

  // ── the over-reject direction: everything upstream DOES admit must still decode ──────────────

  @Test
  void everyAvailableVersionStillDecodes() {
    byte[] v100 = script(1, 0, 0);
    byte[] v110 = script(1, 1, 0);
    for (int pv : new int[] {ALONZO, VASIL, VALENTINE, CHANG, PLOMIN, VAN_ROSSEM}) {
      assertDoesNotThrow(() -> UplcFlatDecoder.decode(v100, PlutusLanguage.PLUTUS_V1, pv));
    }
    for (int pv : new int[] {VASIL, VALENTINE, CHANG, PLOMIN, VAN_ROSSEM}) {
      assertDoesNotThrow(() -> UplcFlatDecoder.decode(v100, PlutusLanguage.PLUTUS_V2, pv));
    }
    for (int pv : new int[] {CHANG, PLOMIN, VAN_ROSSEM}) {
      assertDoesNotThrow(() -> UplcFlatDecoder.decode(v100, PlutusLanguage.PLUTUS_V3, pv));
      // V3 gets BOTH 1.0.0 and 1.1.0 at Chang — a single map entry upstream.
      assertDoesNotThrow(() -> UplcFlatDecoder.decode(v110, PlutusLanguage.PLUTUS_V3, pv));
    }
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(v110, PlutusLanguage.PLUTUS_V1, VAN_ROSSEM));
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(v110, PlutusLanguage.PLUTUS_V2, VAN_ROSSEM));
  }

  @Test
  void theUngatedToolingPathIsUnaffected() {
    // decode(byte[]) is documented as the language-agnostic tooling entry point (it also skips the
    // builtin-availability gate); the version gate must stay off there too.
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(script(2, 0, 0)));
    assertEquals(
        new UplcAst.Version(2, 0, 0), UplcFlatDecoder.decode(script(2, 0, 0)).version());
  }

  // ── the (int) narrowing: a wrapped component must not become an available version ────────────

  @Test
  void aVersionComponentAboveIntMaxIsRejectedRatherThanWrapped() {
    // major = 2^32 + 1 narrows to 1 under `(int)`, so `4294967297.1.0` presented itself as 1.1.0 —
    // both flipping the Constr/Case gate open and (with the new gate) satisfying availability for a
    // version upstream rejects. Upstream's Version carries three unbounded Naturals
    // (PlutusCore/Version.hs:44-45), so there is no wrap there to imitate.
    byte[] wrapping = handWrittenVersionScript(4_294_967_297L, 1, 0);
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(wrapping, PlutusLanguage.PLUTUS_V3, VAN_ROSSEM),
        "a version component above Integer.MAX_VALUE must not narrow into an available version");
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(wrapping),
        "…and the ungated tooling path must not silently produce a wrong version either");
  }

  /** {@code (program <major>.<minor>.<patch> (con unit ()))} written bit by bit. */
  private static byte[] handWrittenVersionScript(long major, long minor, long patch) {
    W w = new W();
    w.natural(major);
    w.natural(minor);
    w.natural(patch);
    w.bits(4, 4); // CONST term
    w.bit(1);
    w.bits(3, 4); // constant type list: [unit]
    w.bit(0);
    w.filler();
    return w.done();
  }

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur;
    int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
    }

    void filler() {
      while (n != 7) {
        bit(0);
      }
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = out.get(i);
      }
      return a;
    }
  }
}

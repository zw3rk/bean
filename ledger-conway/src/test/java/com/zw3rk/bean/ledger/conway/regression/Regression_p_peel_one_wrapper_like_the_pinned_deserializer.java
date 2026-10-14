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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * P-PEEL: phase-2 must unwrap a script exactly as the pinned deserializer does.
 *
 * <p>plutus {@code 252301cb}, {@code PlutusLedgerApi/Common/SerialisedScript.hs deserialiseScript}:
 *
 * <pre>{@code
 * (remderBS, dScript) <- CBOR.deserialiseFromBytes (scriptCBORDecoder ll pv) sScript
 * when (ll /= PlutusV1 && ll /= PlutusV2 && remderBS /= mempty) $ throwing RemainderError remderBS
 * }</pre>
 *
 * {@code scriptCBORDecoder} is {@code decodeViaFlatWith}: one {@code CBOR.decodeBytes} (cborg
 * accepts only the definite heads {@code 0x40..0x5b}), then a flat decode of its content. So:
 * exactly one wrapper, a trailing remainder tolerated for V1/V2 and refused for V3, and no wrapper
 * at all refused. bean peeled every wrapper and refused any remainder.
 *
 * <p>The last point is enforced too, by owner decision (2026-09-26): raw flat, not a byte string at
 * all, is refused. The existing tests that built scripts as raw flat were repaired to wrap them.
 *
 * <p>Evidence the change keeps real scripts: all 752 witness scripts (94 V1, 235 V2, 423 V3) of
 * 3,450 real mainnet/preprod/preview transactions carry exactly one wrapper and no remainder.
 * {@code Phase2Validator.peelToFlat} stays as the tooling helper it is for diagnostics.
 */
final class Regression_p_peel_one_wrapper_like_the_pinned_deserializer {

  /**
   * The languages this regression evaluates: V1 to V3. PlutusV4 (rc-2026w41) unwraps as V3 does
   * ({@code Phase2Validator.scriptFlat}), but it has no script context before Plutus V4 steps L2
   * to L4, so it cannot be evaluated here yet.
   */
  private static final List<Language> LEGACY_LANGUAGES =
      List.of(Language.V1, Language.V2, Language.V3);

  /** A trivial validator that ignores its arguments and succeeds. */
  private static byte[] flat(Language lang) {
    UplcAst.Term body = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
    int arity = lang == Language.V3 ? 1 : 2;
    for (int i = 0; i < arity; i++) {
      body = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
    }
    UplcAst.Version v =
        lang == Language.V3 ? new UplcAst.Version(1, 1, 0) : new UplcAst.Version(1, 0, 0);
    return UplcFlatEncoder.encode(new UplcAst.Program(v, body));
  }

  private static byte[] wrap(byte[] content) {
    return new CborWriter().writeBytes(content).toByteArray();
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /** Run one MINT redeemer against {@code scriptBytes} (the witness-set script content). */
  private static Phase2Validator.Result mint(Language lang, byte[] scriptBytes) {
    WitnessSet.PlutusScript script = new WitnessSet.PlutusScript(lang, scriptBytes);
    MultiAsset minted =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'t'}), BigInteger.ONE));
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            minted,
            List.of(),
            0,
            -1,
            List.of(),
            List.of());
    List<WitnessSet.PlutusScript> v1 = lang == Language.V1 ? List.of(script) : List.of();
    List<WitnessSet.PlutusScript> v2 = lang == Language.V2 ? List.of(script) : List.of();
    List<WitnessSet.PlutusScript> v3 = lang == Language.V3 ? List.of(script) : List.of();
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            v1,
            v2,
            v3,
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.MINT,
                    0,
                    null,
                    new byte[] {0x00},
                    10_000_000,
                    10_000_000)));
    return Phase2Validator.evaluateScripts(tx, ws, null, Map.of());
  }

  private static void assertRuns(Phase2Validator.Result r) {
    assertTrue(r.valid(), "must evaluate: " + r.errors());
  }

  private static void assertRefused(Phase2Validator.Result r) {
    assertFalse(r.valid(), "the pinned deserializer refuses this script");
    assertEquals(1, r.failedRedeemers().cardinality());
  }

  @Test
  void oneWrapperRunsForEveryLanguage() {
    for (Language lang : LEGACY_LANGUAGES) {
      assertRuns(mint(lang, wrap(flat(lang))));
    }
  }

  @Test
  void twoWrappersAreRefused() {
    for (Language lang : LEGACY_LANGUAGES) {
      assertRefused(mint(lang, wrap(wrap(flat(lang)))));
    }
  }

  @Test
  void rawFlatWithNoWrapperIsRefused() {
    for (Language lang : LEGACY_LANGUAGES) {
      assertRefused(mint(lang, flat(lang)));
    }
  }

  @Test
  void aV1OrV2RemainderAfterTheWrapperIsTolerated() {
    for (Language lang : List.of(Language.V1, Language.V2)) {
      assertRuns(mint(lang, concat(wrap(flat(lang)), new byte[] {0x00, 0x01})));
    }
  }

  @Test
  void aV3RemainderAfterTheWrapperIsRefused() {
    assertRefused(mint(Language.V3, concat(wrap(flat(Language.V3)), new byte[] {0x00})));
  }

  @Test
  void anIndefiniteLengthWrapperIsRefused() {
    // cborg's decodeBytes has no case for 0x5f; the chunks would otherwise concatenate to flat.
    byte[] f = flat(Language.V2);
    byte[] indefinite = concat(concat(new byte[] {0x5f}, wrap(f)), new byte[] {(byte) 0xff});
    assertRefused(mint(Language.V2, indefinite));
  }

  @Test
  void aTruncatedWrapperIsRefused() {
    byte[] w = wrap(flat(Language.V3));
    byte[] truncated = java.util.Arrays.copyOf(w, w.length - 1);
    assertRefused(mint(Language.V3, truncated));
  }
}

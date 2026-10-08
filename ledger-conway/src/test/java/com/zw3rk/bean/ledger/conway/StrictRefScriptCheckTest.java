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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Unit +/- proofs for {@link StrictRefScriptCheck} (review workstream B4 / CBOR-04).
 *
 * <p><b>Positive</b>: a valid reference script of each {@code type} (native, PlutusV1/V2/V3), an
 * output with no {@code script_ref}, a legacy array output, and a {@code collateral_return} output
 * all pass the strict check without throwing — so the monitor is not an all-reject.
 *
 * <p><b>Negative</b>: each malformed / unknown-type {@code script_ref} the node's {@code decodeCIC
 * "Script"} would reject (arity &ne; 2, {@code type} &notin; 0..3, truncated inner, unparsable
 * native, trailing bytes) makes the strict check throw — <em>and</em> the lenient {@link
 * ConwayTx#decodeBody} <b>accepts</b> the same body (bean swallows the script to {@code
 * RefScript.NONE} / a zero fee size). That dual assertion is the crux: the check fires exactly
 * where bean fails open, so a "zero over settled history" is a real gate.
 */
final class StrictRefScriptCheckTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final String ZERO32 = "00".repeat(32); // an input tx-id
  private static final String K28 = "11".repeat(28); // a 28-byte credential / key hash

  // ── valid script_refs: #6.24(bstr .cbor [type, content]) ──
  // native (0): [0, [0, h'<28-byte keyhash>']] — a signature timelock, 34 inner bytes
  private static final String VALID_NATIVE = "d8185822" + "82008200581c" + K28;
  // PlutusV1 (1): [1, h'<14-byte flat program>'] — 17 inner bytes
  private static final String VALID_V1 = "d8185811" + "82014e" + "4d01000033222220051200120011";
  // PlutusV2 (2): [2, h'<10-byte flat program>'] — 13 inner bytes
  private static final String VALID_V2 = "d818580d" + "82024a" + "49480100002221200101";
  // PlutusV3 (3): [3, h'<6-byte flat program>'] — 9 inner bytes
  private static final String VALID_V3 = "d8185809" + "820346" + "010000220011";

  // ── malformed script_refs bean's lenient decode swallows but the node rejects ──
  // unknown type 4: [4, h'00'] — bean maps it to lang=null and returns a hash-only ref script
  private static final String BAD_UNKNOWN_TYPE = "d8185804" + "8204" + "4100";
  // arity 3: [0, [0, h'<28>'], 0] — bean reads the header but ignores the extra element
  private static final String BAD_ARITY3 = "d8185823" + "8300" + "8200581c" + K28 + "00";
  // truncated inner: [1, <byte string claiming 32 bytes but only 4 present>]
  private static final String BAD_TRUNCATED = "d8185808" + "8201" + "5820" + "11223344";
  // unparsable native: [0, 5] — bean reads the int as a raw item and hashes it
  private static final String BAD_UNPARSABLE_NATIVE = "d8185803" + "8200" + "05";
  // trailing bytes: [1, h'00'] followed by an extra 00 inside the tag-24 wrapper
  private static final String BAD_TRAILING = "d8185805" + "8201" + "4100" + "00";

  // ────────────────────────── positive: valid ref scripts pass ──────────────────────────

  @Test
  void validNativeReferenceScriptPasses() {
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutputRef(VALID_NATIVE)));
  }

  @Test
  void validPlutusV1V2V3ReferenceScriptsPass() {
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutputRef(VALID_V1)));
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutputRef(VALID_V2)));
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutputRef(VALID_V3)));
  }

  @Test
  void outputWithoutAReferenceScriptPasses() {
    // a plain post-alonzo map output {0: addr, 1: value} — no key 3
    String output = "a2" + "00581d60" + K28 + "011a000f4240";
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutput(output)));
  }

  @Test
  void legacyArrayOutputPasses() {
    // legacy [addr, value] array output — there is no script_ref field to inspect
    String output = "82" + "581d60" + K28 + "1a000f4240";
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithOutput(output)));
  }

  @Test
  void collateralReturnReferenceScriptIsInspected() {
    // a valid ref script in the collateral_return (key 16) output passes ...
    assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(bodyWithCollateralReturnRef(VALID_V2)));
    // ... and a malformed one there fires too (collateral_return is decoded like any output)
    assertThrows(
        RuntimeException.class,
        () -> StrictRefScriptCheck.inspect(bodyWithCollateralReturnRef(BAD_UNKNOWN_TYPE)));
  }

  // ────────────────────────── negative: the shapes the node rejects fire ─────────────────

  @Test
  void unknownScriptTypeFiresButLenientAccepts() {
    assertFiresWhereLenientAccepts(BAD_UNKNOWN_TYPE);
  }

  @Test
  void wrongArityFiresAndTheDecoderRefuses() {
    assertFiresAndTheDecoderRefuses(BAD_ARITY3);
  }

  @Test
  void truncatedInnerFiresAndTheDecoderRefuses() {
    assertFiresAndTheDecoderRefuses(BAD_TRUNCATED);
  }

  @Test
  void unparsableNativeFiresAndTheDecoderRefuses() {
    assertFiresAndTheDecoderRefuses(BAD_UNPARSABLE_NATIVE);
  }

  @Test
  void trailingBytesFireAndTheDecoderRefuses() {
    assertFiresAndTheDecoderRefuses(BAD_TRAILING);
  }

  // ────────────────────────── helpers ──────────────────────────

  /**
   * Assert the crux property: {@link StrictRefScriptCheck} throws on {@code scriptRefHex}, while
   * the production lenient {@link ConwayTx#decodeBody} accepts the very same body (fail-open). Only
   * a body the lenient path accepts is a genuine accept-vs-reject divergence.
   */
  private static void assertFiresWhereLenientAccepts(String scriptRefHex) {
    byte[] body = bodyWithOutputRef(scriptRefHex);
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(body, false),
        "the lenient decoder must accept the body (bean swallows the malformed script_ref)");
    assertThrows(
        RuntimeException.class,
        () -> StrictRefScriptCheck.inspect(body),
        "the strict check must reject the script_ref the node would reject");
  }

  /**
   * The typed decoder no longer swallows a malformed {@code script_ref} to "no script": it refuses
   * the body, as does the check (which now delegates to the transaction-part grammar).
   */
  private static void assertFiresAndTheDecoderRefuses(String scriptRefHex) {
    byte[] body = bodyWithOutputRef(scriptRefHex);
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body, false));
    assertThrows(RuntimeException.class, () -> StrictRefScriptCheck.inspect(body));
  }

  /** {0:inputs}: one input [tx-id, 0]. */
  private static final String INPUTS = "00 81 82 5820 " + ZERO32 + " 00";

  /** {2:fee}: 100000 lovelace. */
  private static final String FEE = "02 1a000186a0";

  /** A minimal Conway transaction_body {0:inputs, 1:[output], 2:fee} carrying one map output. */
  private static byte[] bodyWithOutput(String outputHex) {
    return hex("a3" + INPUTS + "0181" + outputHex + FEE);
  }

  /** As {@link #bodyWithOutput} but the single output carries a {@code script_ref} at key 3. */
  private static byte[] bodyWithOutputRef(String scriptRefHex) {
    return bodyWithOutput(mapOutputWithRef(scriptRefHex));
  }

  /**
   * A body {0:inputs, 1:[output], 2:fee, 16:collateral_return} whose collateral_return output
   * carries the {@code script_ref}; the ordinary output has none.
   */
  private static byte[] bodyWithCollateralReturnRef(String scriptRefHex) {
    String plainOutput = "a2" + "00581d60" + K28 + "011a000f4240";
    return hex("a4" + INPUTS + "0181" + plainOutput + FEE + "10" + mapOutputWithRef(scriptRefHex));
  }

  /** A post-alonzo map output {0: addr, 1: value(ada), 3: script_ref}. */
  private static String mapOutputWithRef(String scriptRefHex) {
    return "a3" + "00581d60" + K28 + "011a000f4240" + "03" + scriptRefHex;
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }
}

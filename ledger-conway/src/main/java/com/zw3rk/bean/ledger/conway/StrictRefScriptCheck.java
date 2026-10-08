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

import static com.zw3rk.bean.cbor.StrictCborReader.forEachItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A strict-decode check for a Conway {@code TxOut} {@code script_ref}: it fires on exactly the
 * reference scripts that cardano-ledger's {@code decodeCIC "Script"} refuses (review workstream B4
 * / CBOR-04). {@link StrictWireValidation} composes it at live admission/follow behind its explicit
 * default-off owner gate.
 *
 * <p>The rule is the transaction-part grammar's. Since the reference-script gate ({@link
 * TxPartGrammar}, {@code script_ref} of every output and collateral return) every wire, block and
 * forge path refuses such a body before any typed decoder runs, and {@link ConwayOutputCodec}
 * itself throws on a script it cannot read, so this check no longer observes a fail-open: it
 * re-asserts the grammar. It delegates to {@link TxPartGrammar#checkScriptRefContent} at the Conway
 * decoder version, so it cannot disagree with the gate. It replaces an earlier hand-written strict
 * reader that refused valid scripts (an indefinite {@code [type, script]} record, Plutus V4) and
 * passed malformed ones (a key hash that is not 28 bytes, a chunked key hash).
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}): {@code Babbage/TxOut.hs:640, :657-660, :769-776}
 * ({@code decodeCIC}), {@code Binary/Decoding.hs:120-126} (leftover bytes), {@code
 * Alonzo/Scripts.hs:695-702, :728-759} (the script record-sum), {@code Allegra/Scripts.hs:235-245}
 * (the native script).
 */
public final class StrictRefScriptCheck {

  private StrictRefScriptCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B4-refscript-strict";

  /** {@code transaction_body} key for {@code outputs = [* transaction_output]} (conway.cddl). */
  private static final int OUTPUTS_KEY = 1;

  /** {@code transaction_body} key for the single {@code collateral_return} output. */
  private static final int COLLATERAL_RETURN_KEY = 16;

  /** post-alonzo {@code TxOut} key for {@code script_ref = #6.24(bstr .cbor script)}. */
  private static final int SCRIPT_REF_KEY = 3;

  /**
   * Inspect a raw Conway {@code transaction_body} for a strict {@code script_ref} grammar. Returns
   * normally when every reference script in the body's outputs is a well-formed {@code [type,
   * content]} the node would accept (agreeing with the lenient decoder). Throws {@link
   * com.zw3rk.bean.cbor.CborException} (or another {@link RuntimeException}) when a {@code
   * script_ref} is one the node's {@code decodeCIC "Script"} would reject — i.e. when the strict
   * grammar would reject a body the lenient path accepted (by swallowing the script to {@code
   * RefScript.NONE} / a zero fee size). The harness records the throw; the default-off {@link
   * StrictWireValidation} gate may propagate it when explicitly enabled.
   *
   * @param conwayTxBody the verbatim {@code transaction_body} bytes (as {@link
   *     ConwayBlockBody.BlockTransaction#bodyBytes()} preserves them)
   */
  public static void inspect(byte[] conwayTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(conwayTxBody, TxPartGrammar.Part.BODY)));
    forEachMapEntry(
        r,
        key -> {
          switch (key) {
            // outputs = [* transaction_output] — inspect the script_ref of each
            case OUTPUTS_KEY -> forEachItem(r, () -> inspectOutput(r));
            // collateral_return is a single transaction_output decoded the same way
            case COLLATERAL_RETURN_KEY -> inspectOutput(r);
            default -> r.skipValue(); // every other field is navigated but not domain-checked here
          }
        });
  }

  /**
   * Inspect one {@code transaction_output}. A post-alonzo map output (major type 5) may carry a
   * {@code script_ref} at key 3; a legacy array output never does, so it is skipped whole. Consumes
   * exactly one output either way, keeping the enclosing array/field aligned.
   */
  private static void inspectOutput(CborReader r) {
    if (r.peekMajorType() != 5) {
      r.skipValue(); // legacy array output: there is no script_ref field
      return;
    }
    forEachMapEntry(
        r,
        key -> {
          if (key == SCRIPT_REF_KEY) {
            inspectReferenceScript(r);
          } else {
            r.skipValue();
          }
        });
  }

  /**
   * Re-check a {@code script_ref = #6.24(bstr .cbor script)}. The wrapper is peeled (always
   * consumed, so the enclosing output map stays aligned) and its content is handed to the grammar.
   */
  private static void inspectReferenceScript(CborReader r) {
    byte[] content = r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
    TxPartGrammar.checkScriptRefContent(content, TxEnvelope.CONWAY_DECODER_VERSION);
  }
}

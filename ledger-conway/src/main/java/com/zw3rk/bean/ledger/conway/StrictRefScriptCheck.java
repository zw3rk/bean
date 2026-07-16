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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;

/**
 * A <b>monitor-mode</b> strict-decode check for a Conway {@code TxOut} {@code script_ref} (review
 * workstream B4 / CBOR-04). Like {@link StrictMintQuantityCheck} it is <em>not</em> wired into any
 * live accept/reject path — it runs <em>alongside</em> the lenient {@link ConwayTx#decodeBody} in
 * the reject-differential harness so a would-be reject can be measured against settled history
 * <b>before</b> a later phase ever flips it to enforce. Nothing here changes what bean admits,
 * diffuses or fees today; the live {@link ConwayOutputCodec} stays fail-open until an owner-gated
 * monitor→enforce flip.
 *
 * <h2>The gap this observes — a fail-<em>open</em>, not just over-acceptance</h2>
 *
 * Unlike the other B-checks (which observe an over-<em>lenient</em> integer domain), this one
 * observes bean <b>silently discarding</b> a malformed / unknown-type reference script. {@link
 * ConwayOutputCodec#decodeReferenceScript} wraps the {@code [type, content]} decode in {@code catch
 * (RuntimeException) -> RefScript.NONE}, and treats a {@code type} outside {@code {1,2,3}} as
 * {@code lang = null} (no phase-2 script); {@link ConwayOutputCodec#referenceScriptSize} likewise
 * catches and returns {@code 0}. So a {@code script_ref} bean cannot parse is turned into
 *
 * <ul>
 *   <li>a <b>dropped phase-2 script</b> (the reference script is invisible to script resolution),
 *       and
 *   <li>a <b>zero contribution</b> to the CIP-0069 reference-script min-fee surcharge (TX-3) — a
 *       fee <em>under</em>-count.
 * </ul>
 *
 * <p><b>The node does the opposite — it rejects the whole transaction.</b> Verified against the
 * primary source (cardano-ledger):
 *
 * <ul>
 *   <li>{@code Cardano.Ledger.Babbage.TxOut.decodeTxOut} decodes the {@code script_ref} field
 *       (key&nbsp;3) <b>eagerly</b> via {@code bodyFields 3 = ofield ... (D $ decodeCIC "Script")}
 *       ({@code TxOut.hs:582-585});
 *   <li>{@code decodeCIC} ({@code TxOut.hs:711-718}) unwraps the tag-24 nested CBOR ({@code
 *       decodeNestedCborBytes}) and runs {@code decodeFullAnnotator ... decCBOR} over it — which
 *       <b>fails</b> ({@code Left e -> fail}) on any inner decode error <em>or on trailing
 *       bytes</em>;
 *   <li>{@code DecCBOR (Annotator (AlonzoScript era))} = {@code Summands "Alonzo Script"
 *       decodeScript} ({@code Alonzo/Scripts.hs:734-747}) dispatches {@code 0 -> Timelock}, {@code
 *       1/2/3 -> Plutus V1/V2/V3}, and {@code n -> Invalid n} — an <b>unknown tag is a decoder
 *       error</b>; {@code Summands} reads the {@code [tag, content]} sum-encoding as a fixed-arity
 *       list, so a <b>wrong arity</b> fails too. The {@code 0} arm runs {@code From} = {@code
 *       decCBOR @(Timelock era)} (a full native-script parse); the {@code 1/2/3} arms decode a
 *       {@code BinaryPlutus} byte string;
 *   <li>{@code SafeToHash (AlonzoScript era)} ({@code Alonzo/Scripts.hs:198-200}) takes the fee
 *       size from the <b>decoded</b> script's {@code originalBytes}, and the surcharge ({@code
 *       Conway getMinFeeTx = alonzoMinFeeTx}) sums those — so a malformed script, which never
 *       decodes, can never reduce the fee: the transaction is rejected first.
 * </ul>
 *
 * Because a node-rejected transaction can never appear on settled history, a strict {@code
 * script_ref} reader must fire <b>zero</b> times over the settled chain (any firing is a
 * false-reject) while catching every shape bean swallows on a crafted vector. That makes a strict
 * reject <b>sound</b> here — the node genuinely does not fail-open (contrast the input-index {@code
 * uint16} case, where the node tolerated the wider domain and a strict reject would have been
 * unsound).
 *
 * <h2>What the strict decode rejects (the shapes bean's lenient path accepts)</h2>
 *
 * <ul>
 *   <li><b>arity &ne; 2</b> — {@link StrictCborReader#readArrayHeaderExact(long)} requires exactly
 *       {@code [type, content]} (bean reads the header but ignores the count, so it accepts a 3-arm
 *       array by dropping the extra element);
 *   <li><b>type &notin; 0..3</b> — {@link StrictCborReader#readSmallTag(int)} rejects an unknown
 *       tag (bean maps it to {@code lang=null} and still returns a hash-carrying ref script);
 *   <li><b>truncated inner</b> — a Plutus byte string / native item that claims more bytes than
 *       present throws (bean catches it &rarr; {@code NONE});
 *   <li><b>unparsable native</b> — {@link NativeScript#decode(CborReader)} validates the real
 *       {@code native_script} grammar, where bean's {@code readRawItem} accepts <em>any</em> CBOR
 *       item as the "native script" and hashes its bytes;
 *   <li><b>trailing bytes</b> — {@link StrictCborReader#requireFullyConsumed()} mirrors {@code
 *       decodeFullAnnotator}: any byte after {@code [type, content]} inside the tag-24 wrapper is a
 *       reject (bean discards the inner reader, so trailing bytes are ignored).
 * </ul>
 *
 * <h2>Faithful navigation</h2>
 *
 * The check walks the {@code transaction_body} map and its outputs with the very same {@link
 * ConwayCbor} combinators the production decoder uses ({@link ConwayCbor#forEachMapEntry}, {@link
 * ConwayCbor#forEachItem}), inspecting the {@code script_ref} at the two places the production
 * decoder reaches {@link ConwayOutputCodec#decodeReferenceScript}: every {@code outputs}
 * (key&nbsp;1) entry and the single {@code collateral_return} (key&nbsp;16) output. Every other
 * byte is navigated identically, so a body the lenient decoder accepts is navigated here without
 * incident — the sole point at which this check can throw is a {@code script_ref} the node would
 * reject.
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
   * The largest valid script {@code type}: 0 native, 1/2/3 = PlutusV1/V2/V3 (Alonzo/Scripts.hs).
   */
  private static final int MAX_SCRIPT_TYPE = 3;

  /**
   * Inspect a raw Conway {@code transaction_body} for a strict {@code script_ref} grammar. Returns
   * normally when every reference script in the body's outputs is a well-formed {@code [type,
   * content]} the node would accept (agreeing with the lenient decoder). Throws {@link
   * com.zw3rk.bean.cbor.CborException} (or another {@link RuntimeException}) when a {@code
   * script_ref} is one the node's {@code decodeCIC "Script"} would reject — i.e. when the strict
   * grammar would reject a body the lenient path accepted (by swallowing the script to {@code
   * RefScript.NONE} / a zero fee size). In monitor mode the harness catches that throw and records
   * it as a divergence; it is never propagated into a live accept/reject decision.
   *
   * @param conwayTxBody the verbatim {@code transaction_body} bytes (as {@link
   *     ConwayBlockBody.BlockTransaction#bodyBytes()} preserves them)
   */
  public static void inspect(byte[] conwayTxBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(conwayTxBody));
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
   * Strictly re-decode a {@code script_ref = #6.24(bstr .cbor script)}, throwing where the node's
   * {@code decodeCIC "Script"} would. Peels the tag-24 wrapper (always consumed, so the enclosing
   * output map stays aligned — exactly as {@link ConwayOutputCodec#decodeReferenceScript} does),
   * then requires {@code script = [type, content]} with arity exactly 2, {@code type} in 0..3, a
   * fully-parsed native script (type 0) or a byte string (type 1/2/3), and no trailing bytes inside
   * the wrapper.
   */
  private static void inspectReferenceScript(CborReader r) {
    StrictCborReader inner = new StrictCborReader(r.readCborInCbor());
    inner.readArrayHeaderExact(2); // script = [type, content] — Summands sum-encoding, arity 2
    int type = inner.readSmallTag(MAX_SCRIPT_TYPE); // 0..3; an unknown tag is `Invalid n` (reject)
    if (type == 0) {
      // native (timelock): the content IS the native_script CBOR — parse the full grammar. bean's
      // lenient path only reads it as a raw item, accepting any CBOR value as the "native script".
      NativeScript.decode(inner.reader());
    } else {
      // plutus_vN: the content is a BinaryPlutus byte string. Reading it requires a byte string of
      // the declared length to be present (a truncated one throws).
      inner.readByteString();
    }
    // decodeFullAnnotator consumes the whole nested-CBOR byte string; any trailing byte is a
    // reject.
    inner.requireFullyConsumed();
  }
}

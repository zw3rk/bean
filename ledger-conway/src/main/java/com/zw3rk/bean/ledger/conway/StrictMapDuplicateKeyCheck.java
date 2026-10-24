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

import static com.zw3rk.bean.cbor.CborSegments.bytes;
import static com.zw3rk.bean.cbor.StrictCborReader.forEachItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;

/**
 * A strict-decode check for the Conway <b>multiasset</b> map grammar (review workstream B3 /
 * CBOR-03 — strict map grammar, duplicate keys). The reject-differential harness runs it in monitor
 * mode; {@link StrictWireValidation} composes the same check at live admission/follow only behind
 * its explicit default-off owner gate.
 *
 * <h2>The gap this observes — verified against cardano-ledger, not assumed</h2>
 *
 * A Conway {@code multiasset} is {@code { policy_id => { asset_name => amount } }}. The node
 * decodes every one with {@code decodeMultiAssetMaps = decodeMap decCBOR (decodeMap decCBOR
 * decodeAmount)} (cardano-ledger {@code Cardano.Ledger.Mary.Value}). {@code decodeMap} → {@code
 * decodeMapByKey} selects {@code decodeMapEnforceNoDuplicates} at <b>decoder version ≥ 9</b>
 * (cardano-ledger {@code Cardano.Ledger.Binary.Decoding.Decoder}), which {@code fail}s with
 * "Duplicate key detected in the Map" on a repeated key — for <em>both</em> the outer policy-id map
 * and each inner asset-name map. Conway's {@code ProtVerLow = 9} ({@code
 * Cardano.Ledger.Conway.Era}) and the decoder version equals the protocol major, so <b>Conway
 * rejects</b> a duplicate policy-id or asset-name key. This is pinned upstream by {@code
 * prop_shouldFailMapWithDupKeys} ("map duplicates are not allowed starting v9", cardano-ledger
 * {@code Test.Cardano.Ledger.Binary.Failure}) and by the changelog ("Starting in version 9,
 * duplicate keys in CBOR sets are no longer allowed", cardano-ledger-binary CHANGELOG).
 *
 * <p>Before v9 the same decoder took the {@code decodeIsListByKey} → {@code fromListN} = {@code
 * Map.fromList} path — a silent <em>last-wins</em> merge — which is exactly what bean's lenient
 * {@link ConwayOutputCodec#decodeMultiAsset} still does ({@code quantities.merge(...,
 * BigInteger::add)}). So bean <b>merges</b> a duplicate the Conway network <b>rejects</b> at
 * deserialization: a would-be double-counted asset the node drops but bean would admit and diffuse.
 * A strict duplicate-key reader over the multiasset maps must therefore fire <b>zero</b> times over
 * settled history (a network-accepted body never carried a duplicate) while catching a crafted
 * duplicate that the lenient path silently folds.
 *
 * <h2>Scope — only the maps the node genuinely rejects, and where bean diverges</h2>
 *
 * The multiasset map is the sound target because the node rejects a duplicate <em>and</em> bean's
 * lenient path merges it (an observable divergence). It appears in two places in a {@code
 * transaction_body}, both covered here: the {@code mint} field (key 9) and every output's value
 * (key 1 → {@code [coin, multiasset]}). The top-level {@code transaction_body} / {@code
 * witness_set} keyed maps are <em>also</em> dup-rejecting in the node ({@code SparseKeyed}), but
 * bean's lenient decoder <b>already</b> rejects a duplicate there ({@code
 * ConwayCbor.forEachMapEntryNoDuplicateKeys}) — both reject, so there is no divergence to monitor
 * and they are deliberately out of scope (a check there could never fire on a lenient-accepted
 * body). See {@code lode/research} / the workstream-B handoff.
 *
 * <h2>Faithful navigation</h2>
 *
 * The check walks the {@code transaction_body} and the outputs with the very same {@link
 * ConwayCbor} combinators the production decoder uses, and reaches each multiasset value exactly as
 * {@link ConwayOutputCodec} does — the only substitution is that the byte-key map walk uses {@link
 * StrictCborReader#forEachByteKey} with {@link DuplicateKeyPolicy#REJECT} instead of the lenient
 * merge. Every non-multiasset byte is navigated identically, and the amount leaf is skipped (its
 * domain is B2's concern, not this check's), so a body the lenient decoder accepts is navigated
 * here without incident — the sole point at which this check can throw is a genuinely duplicated
 * policy-id or asset-name key. Because the harness only ever hands this check a body the lenient
 * path already accepted, the output structure is guaranteed navigable; the only <em>new</em> reject
 * this introduces is the duplicate-key one.
 */
public final class StrictMapDuplicateKeyCheck {

  private StrictMapDuplicateKeyCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B3-multiasset-dupkeys";

  /** The {@code transaction_body} map key for the output set (conway.cddl). */
  private static final int OUTPUTS_KEY = 1;

  /** The {@code transaction_body} map key for {@code mint} (conway.cddl). */
  private static final int MINT_KEY = 9;

  /** The post-alonzo {@code transaction_output} map key for the {@code value} (conway.cddl). */
  private static final int OUTPUT_VALUE_KEY = 1;

  /**
   * Inspect a raw Conway {@code transaction_body} for the strict multiasset map grammar. Returns
   * normally when every multiasset map (in the mint and in every output value) has no repeated
   * policy-id or asset-name key (the strict grammar accepts — agreeing with the lenient decoder).
   * Throws {@link com.zw3rk.bean.cbor.CborException} when a multiasset map repeats a key —
   * i.e. when the strict grammar would reject a body the lenient path accepted (by merging). In
   * monitor mode the harness records the throw; the default-off {@link StrictWireValidation} gate
   * may propagate it when explicitly enabled.
   *
   * @param conwayTxBody the verbatim {@code transaction_body} bytes (as {@link
   *     ConwayBlockBody.BlockTransaction#bodyBytes()} preserves them)
   */
  public static void inspect(byte[] conwayTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(conwayTxBody, TxPartGrammar.Part.BODY)));
    StrictCborReader strict = new StrictCborReader(r); // shares r's cursor
    forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case OUTPUTS_KEY ->
                // outputs = [* transaction_output]; each output's value may carry a multiasset.
                forEachItem(r, () -> inspectOutput(r));
            case MINT_KEY ->
                // mint = { policy_id => { asset_name => nonZeroInt64 } } — the map is the value.
                inspectMultiAsset(strict);
            default -> r.skipValue(); // every other field is navigated but not domain-checked here
          }
        });
  }

  /**
   * Navigate one {@code transaction_output} exactly as {@link ConwayOutputCodec} does — the
   * post-alonzo map form ({@code {0: address, 1: value, ..}}) or the legacy array form ({@code
   * [address, value, ?datum_hash, ..]}) — extracting the value's verbatim bytes with {@code
   * readRawItem} (which keeps the outer cursor aligned regardless of the value's internal shape),
   * then dup-checking the multiasset the value may carry.
   */
  private static void inspectOutput(CborReader r) {
    if (r.peekMajorType() == 5) { // post-alonzo map form
      forEachMapEntry(
          r,
          key -> {
            if (key == OUTPUT_VALUE_KEY) {
              inspectValue(bytes(r.readRawItem()));
            } else {
              r.skipValue();
            }
          });
      return;
    }
    // legacy array form: [address, value, ?datum_hash, ..]
    long len = r.readArrayHeader();
    r.skipValue(); // address (element 0)
    inspectValue(bytes(r.readRawItem())); // value (element 1)
    if (len < 0) {
      // Indefinite: consume the trailing elements and the break (StrictTxOutWireCheck), or the
      // unread break desynchronizes the outer transaction-body walk.
      while (!r.tryReadBreak()) {
        r.skipValue(); // optional datum hash and any trailing elements
      }
    } else {
      for (long i = 2; i < len; i++) {
        r.skipValue(); // optional datum hash and any trailing elements
      }
    }
  }

  /**
   * A {@code value} is either a bare {@code coin} (major type 0 — no multiasset) or the pair {@code
   * [coin, multiasset]}. Mirrors {@link ConwayOutputCodec}'s {@code decodeValue} navigation, then
   * dup-checks the multiasset map. Runs on the value's sliced bytes so a malformed inner shape can
   * never desync the outer body walk.
   */
  private static void inspectValue(byte[] valueBytes) {
    CborReader vr = new CborReader(MemorySegment.ofArray(valueBytes));
    if (vr.peekMajorType() == 0) {
      return; // ada-only value — no multiasset map to inspect
    }
    vr.readArrayHeader(); // [coin, multiasset]
    vr.skipValue(); // coin
    inspectMultiAsset(new StrictCborReader(vr));
  }

  /**
   * Walk a multiasset map {@code { policy_id => { asset_name => amount } }} with duplicate-key
   * rejection at <em>both</em> levels — the outer policy-id map and each inner asset-name map —
   * matching the node's {@code decodeMap} → {@code decodeMapEnforceNoDuplicates} (v≥9). The amount
   * leaf is skipped (its domain is checked by the B2 mint / value-conservation paths, not here).
   * Throws {@link com.zw3rk.bean.cbor.CborException} on the first repeated key.
   */
  private static void inspectMultiAsset(StrictCborReader s) {
    s.forEachByteKey(
        DuplicateKeyPolicy.REJECT,
        (policyReader, policyId) ->
            policyReader.forEachByteKey(
                DuplicateKeyPolicy.REJECT,
                (assetReader, assetName) -> assetReader.skipValue())); // skip the amount
  }
}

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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;

/**
 * A strict-decode check for the Conway {@code transaction_body} <em>treasury donation</em> domain
 * (review workstream B2 / CBOR-02, numeric/enum domain). The reject-differential harness runs it in
 * monitor mode; {@link StrictWireValidation} composes the same check at live admission/follow only
 * behind its explicit default-off owner gate.
 *
 * <h2>The gap this observes</h2>
 *
 * The Conway {@code transaction_body} decoder in cardano-ledger reads key 22 (treasury donation)
 * with {@code decodePositiveCoin} — <em>not</em> a plain {@code Coin} — and <b>fails on zero</b>:
 *
 * <pre>{@code
 * -- eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs
 * bodyFields 22 =
 *   ofield (\x tx -> tx {ctbrTreasuryDonation = fromSMaybe zero x})
 *          (D (decodePositiveCoin $ emptyFailure "Treasury Donation" "non-zero"))
 *
 * -- libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs
 * decodePositiveCoin errorMessage = do
 *   n <- decodeWord64
 *   if n == 0 then fail (errorMessage ++ ": Expected a positive Coin. Got 0 (zero).")
 *             else pure (Coin (toInteger n))
 * }</pre>
 *
 * So the CDDL {@code donation : positive_coin} domain (1 .. 2^64-1) is enforced: a donation of
 * {@code 0} (header {@code 16 00}, i.e. key 22 value 0) is <b>rejected by the node</b>. bean's
 * lenient {@link ConwayTx#decodeBody} reads key 22 with a plain {@code readUInt} ({@code case 22 ->
 * donation[0] = r.readUInt()}), which <b>accepts</b> a zero donation — the classic
 * "accept-what-the-network-rejects" divergence. Because a node-rejected transaction can never
 * appear on settled history, a strict {@code positive_coin} reader must fire <b>zero</b> times over
 * the settled chain (any firing is a false-reject) while catching the zero donation on a crafted
 * vector.
 *
 * <p>(The node <em>encodes</em> a zero donation with {@code Omit (== mempty)}, so a settled body
 * never even carries {@code 16 00} on the wire — reinforcing that the strict reader can only fire
 * on a synthetic body, never on real history.)
 *
 * <h2>Faithful navigation</h2>
 *
 * The check walks the {@code transaction_body} map with the same {@link ConwayCbor#forEachMapEntry}
 * combinator the production decoder uses, swapping <em>only</em> the key-22 leaf read from the
 * lenient {@code readUInt} to {@link StrictCborReader#readPositiveCoin()}. Every other field is
 * navigated by {@code skipValue} and never domain-checked here, so a body the lenient decoder
 * accepts is navigated without incident — the sole point at which this check can throw is the
 * donation domain. That focus is the {@link StrictMintQuantityCheck} template: a single strict
 * domain layered on the lenient navigation, so its zero-false-reject property can be soaked in
 * isolation.
 */
public final class StrictDonationCheck {

  private StrictDonationCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B2-donation-positiveCoin";

  /** The {@code transaction_body} map key for the treasury {@code donation} (conway.cddl). */
  private static final int DONATION_KEY = 22;

  /**
   * Inspect a raw Conway {@code transaction_body} for the strict {@code donation} coin domain.
   * Returns normally when a present donation is a valid {@code positive_coin} (≥ 1) — agreeing with
   * the lenient decoder — or when no donation is present. Throws {@link
   * com.zw3rk.bean.cbor.CborException} when the donation is {@code 0} — i.e. when the strict
   * grammar would reject a body the lenient path accepted. The harness records the throw; the
   * default-off {@link StrictWireValidation} gate may propagate it when explicitly enabled.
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
          if (key == DONATION_KEY) {
            // STRICT: the node decodes key 22 with decodePositiveCoin (Conway/TxBody.hs), which
            // fails on 0; the lenient path reads it with a plain readUInt and would over-accept a
            // zero donation.
            strict.readPositiveCoin();
          } else {
            r.skipValue(); // every non-donation field is navigated but not domain-checked here
          }
        });
  }
}

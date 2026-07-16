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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachByteKey;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;

/**
 * A <b>monitor-mode</b> strict-decode check for the Conway {@code mint} quantity domain (review
 * workstream B2 / DEEP&nbsp;LED-4). It is <em>not</em> wired into any live accept/reject path — it
 * runs <em>alongside</em> the lenient {@link ConwayTx#decodeBody} in the reject-differential
 * harness so a would-be reject can be measured against settled history <b>before</b> a later phase
 * ever flips it to enforce. Nothing here changes what bean admits or diffuses today.
 *
 * <h2>The gap this observes</h2>
 *
 * The node decodes each {@code mint} amount with cardano-ledger's {@code decodeIntegerBounded64}
 * ({@code Cardano.Ledger.Mary.Value}: {@code decodeMultiAssetMint = decodeMultiAssetMaps
 * decodeIntegerBounded64}), which rejects any value outside the <b>signed 64-bit</b> range [{@code
 * -2^63}, {@code 2^63-1}] — the CDDL {@code mint = multiasset<nonZeroInt64>} domain. bean's lenient
 * {@link ConwayOutputCodec#decodeMultiAsset} reads the amount with {@link
 * CborReader#readBigInteger()}, which accepts the <em>full unsigned 64-bit range and beyond</em>,
 * so a mint amount of {@code 2^63} (header {@code 1b 8000000000000000}) is <b>accepted by bean but
 * rejected by the node</b> — the classic "accept-what-the-network-rejects" divergence. Because a
 * node-rejected transaction can never appear on settled history, a strict {@code nonZeroInt64}
 * reader must fire <b>zero</b> times over the settled chain (any firing is a false-reject) while
 * catching the out-of-range amount on a crafted vector.
 *
 * <h2>Zero handling — deliberately consistent with the lenient path</h2>
 *
 * {@link StrictCborReader#readNonZeroInt64()} also rejects a {@code 0} amount; so does bean's
 * lenient {@code requireAmountDomain} (it throws {@code "mint amount must be non-zero"}). The two
 * therefore <em>agree</em> on zero: a zero-mint transaction is rejected by the lenient path too, so
 * it never enters the harness's "lenient accepted" set and this check introduces <b>no</b> spurious
 * divergence from the zero rule. The only divergences it can produce versus the lenient path are
 * the genuinely out-of-{@code Int64} amounts.
 *
 * <h2>Faithful navigation</h2>
 *
 * The check walks the {@code transaction_body} map and the {@code mint} sub-maps with the very same
 * {@link ConwayCbor} combinators the production decoder uses ({@link ConwayCbor#forEachMapEntry},
 * {@link ConwayCbor#forEachByteKey}), swapping <em>only</em> the leaf amount read from {@code
 * readBigInteger} to {@link StrictCborReader#readNonZeroInt64()}. Every other byte is navigated
 * identically, so a body the lenient decoder accepts is navigated here without incident — the sole
 * point at which this check can throw is the mint amount domain. That focus is the template every
 * other B-check follows: a single strict domain layered on the lenient navigation, so its
 * zero-false-reject property can be soaked in isolation.
 */
public final class StrictMintQuantityCheck {

  private StrictMintQuantityCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B2-mint-nonZeroInt64";

  /** The {@code transaction_body} map key for {@code mint} (conway.cddl). */
  private static final int MINT_KEY = 9;

  /**
   * Inspect a raw Conway {@code transaction_body} for the strict {@code mint} quantity grammar.
   * Returns normally when every mint amount is a valid non-zero signed {@code Int64} (the strict
   * grammar accepts — agreeing with the lenient decoder). Throws {@link
   * com.zw3rk.bean.cbor.CborException} when a mint amount is outside the {@code nonZeroInt64}
   * domain — i.e. when the strict grammar would reject a body the lenient path accepted. In monitor
   * mode the harness catches that throw and records it as a divergence; it is never propagated into
   * a live accept/reject decision.
   *
   * @param conwayTxBody the verbatim {@code transaction_body} bytes (as {@link
   *     ConwayBlockBody.BlockTransaction#bodyBytes()} preserves them)
   */
  public static void inspect(byte[] conwayTxBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(conwayTxBody));
    StrictCborReader strict = new StrictCborReader(r); // shares r's cursor
    forEachMapEntry(
        r,
        key -> {
          if (key == MINT_KEY) {
            // mint = { policy_id => { asset_name => nonZeroInt64 } }
            forEachByteKey(
                r,
                policyId ->
                    forEachByteKey(
                        r,
                        assetName ->
                            // STRICT: the node bounds this to signed Int64
                            // (decodeIntegerBounded64);
                            // the lenient path reads it with readBigInteger and would over-accept.
                            strict.readNonZeroInt64()));
          } else {
            r.skipValue(); // every non-mint field is navigated but not domain-checked here
          }
        });
  }
}

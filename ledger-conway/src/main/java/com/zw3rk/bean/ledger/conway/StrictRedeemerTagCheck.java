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
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachSetItem;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;

/**
 * A strict-decode check for the Conway {@code redeemer_tag} enum domain (review workstream B2 /
 * CBOR-02, numeric/enum domain). The reject-differential harness runs it in monitor mode; {@link
 * StrictWireValidation} composes the same check at live admission/follow only behind its explicit
 * default-off owner gate.
 *
 * <h2>The gap this observes</h2>
 *
 * A redeemer's {@code tag} is a <b>closed enumeration</b>, not an open integer. cardano-ledger
 * decodes it through a {@code Word8} enum decoder that fails on any value outside the enum:
 *
 * <pre>{@code
 * -- eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs
 * instance DecCBORGroup RdmrPtr where
 *   decCBORGroup = RdmrPtr <$> decCBOR <*> decCBOR   -- first decCBOR :: Decoder s Tag
 *
 * -- eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs
 * instance DecCBOR Tag where
 *   decCBOR = word8ToTag <$> decCBOR >>= \case        -- decCBOR :: Decoder s Word8
 *     Nothing -> cborError $ DecoderErrorCustom "Tag" "Unknown redeemer tag"
 *     Just n  -> pure n
 * word8ToTag e
 *   | fromEnum e > fromEnum (maxBound :: Tag) = Nothing
 *   | fromEnum e < fromEnum (minBound :: Tag) = Nothing
 *   | otherwise = Just (toEnum (fromEnum e))
 * }</pre>
 *
 * and the Conway CDDL states the closed set explicitly: {@code redeemer_tag = 0 / 1 / 2 / 3 / 4 /
 * 5} (Spend, Mint, Cert, Reward, and Conway's Voting / Proposing) — while {@code index : uint}
 * beside it is a plain unbounded {@code Word64}, deliberately <em>not</em> narrowed here.
 *
 * <p>bean's lenient {@link ConwayTx} redeemer decoder used to read the tag as {@code (int)
 * r.readUInt()} and map it with a {@code switch (0..5)}. That {@code (int)} cast <b>truncated the
 * full unsigned argument to its low 32 bits before the switch</b>, so a tag of {@code 2^32} (header
 * {@code 1b 0000000100000000}) truncated to {@code 0} and was admitted as {@code Spend}, whereas
 * the node's {@code Word8} decoder <b>rejects</b> it (a value ≥ 256, let alone ≥ 2^32, overflows
 * {@code Word8}). This is the alias-a-tag-from-a-uint's-low-bits class the {@code
 * StrictCborReader} was built for: for tags in {@code [6, 2^32)} bean's switch and the node both
 * reject, so the <em>only</em> accept-vs-reject split is a tag {@code ≥ 2^32} whose low 32 bits
 * land in {@code
 * {0..5}} — accepted by bean, rejected by the node. Because a node-rejected transaction can never
 * appear on settled history, {@link StrictCborReader#readSmallTag(int)} (which validates the
 * <em>full</em> 64-bit argument against {@code [0, 5]} before narrowing) must fire <b>zero</b>
 * times over the settled chain while catching the aliased tag on a crafted vector.
 *
 * <p><b>Since the C-CRIT-01 fix the hot path self-guards:</b> {@code ConwayTx.decodeRedeemers}
 * itself reads the tag via {@link StrictCborReader#readSmallTag(int)} with {@code max = 5}, so an
 * aliased tag is now a <em>both-reject</em> (lenient and strict agree). This check stays as the
 * independent reject-differential monitor for the domain and must observe <b>zero</b> divergences
 * on any input, settled or crafted — a non-zero here means the two readers have drifted apart.
 *
 * <h2>Faithful navigation</h2>
 *
 * The check walks the {@code witness_set} map and both redeemer wire shapes — the Conway map {@code
 * { [tag, index] => [data, ex_units] }} and the legacy Alonzo list {@code [ [tag, index, data,
 * ex_units], ... ]} (optionally set-tagged 258) — with the identical control flow of {@link
 * ConwayTx}'s {@code decodeRedeemers}, swapping <em>only</em> the tag read from {@code (int)
 * readUInt} to {@link StrictCborReader#readSmallTag(int)} with {@code max = 5}. The {@code index},
 * {@code data} and {@code ex_units} are navigated but never domain-checked here (the index is a
 * {@code Word64}; ExUnits are {@code Word64}s — both would be unsound to narrow), so a witness set
 * the lenient decoder accepts is navigated without incident and the sole point at which this check
 * can throw is the tag enum domain.
 */
public final class StrictRedeemerTagCheck {

  private StrictRedeemerTagCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B2-redeemer-tag-enum";

  /** The {@code witness_set} map key for {@code redeemers} (conway.cddl). */
  private static final int REDEEMERS_KEY = 5;

  /**
   * The maximum valid {@code redeemer_tag}: Conway's enum is {@code {Spend=0, Mint=1, Cert=2,
   * Reward=3, Voting=4, Proposing=5}} (cardano-ledger; bean's own {@code ConwayTx.redeemer} switch
   * 0..5). The node's {@code Word8}-bounded enum decoder rejects anything above this.
   */
  private static final int REDEEMER_TAG_MAX = 5;

  /**
   * Inspect a raw Conway {@code witness_set} for the strict {@code redeemer_tag} enum domain.
   * Returns normally when every redeemer tag is in {@code [0, 5]} (agreeing with the lenient
   * decoder) or when the witness set carries no redeemers. Throws {@link
   * com.zw3rk.bean.cbor.CborException} when a tag is outside the enum — i.e. when the strict
   * grammar would reject a witness set the lenient path accepted (the aliased {@code ≥ 2^32} tag).
   * The harness records the throw; the default-off {@link StrictWireValidation} gate may propagate
   * it when explicitly enabled.
   *
   * @param witnessSetBytes the verbatim {@code witness_set} bytes (as {@link
   *     ConwayBlockBody.BlockTransaction#witnessBytes()} preserves them)
   */
  public static void inspect(byte[] witnessSetBytes) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(
                TxPartGrammar.normalize(witnessSetBytes, TxPartGrammar.Part.WITNESS_SET)));
    StrictCborReader strict = new StrictCborReader(r); // shares r's cursor
    forEachMapEntry(
        r,
        key -> {
          if (key == REDEEMERS_KEY) {
            inspectRedeemers(r, strict);
          } else {
            r.skipValue(); // every non-redeemer witness field is navigated but not checked here
          }
        });
  }

  /**
   * Navigate the redeemers structure exactly as {@link ConwayTx}'s {@code decodeRedeemers} does —
   * both the Conway map form and the legacy array form — reading the tag strictly.
   */
  private static void inspectRedeemers(CborReader r, StrictCborReader strict) {
    if (r.peekMajorType() == 5) { // Conway map form: { [tag, index] => [data, ex_units] }
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        r.readArrayHeader(); // key: [tag, index]
        // STRICT: the node decodes the tag as a Word8 enum (Alonzo/Scripts.hs word8ToTag), which
        // fails outside {0..5}; the lenient path's (int) readUInt cast aliases a large uint to a
        // valid tag. readSmallTag(5) validates the full 64-bit argument before narrowing.
        strict.readSmallTag(REDEEMER_TAG_MAX);
        r.readUInt(); // index (Word64 — deliberately unbounded)
        r.skipValue(); // value: [data, ex_units]
      }
    } else { // legacy Alonzo array form: [ [tag, index, data, ex_units], ... ]
      forEachSetItem(
          r,
          () -> {
            r.readArrayHeader(); // [tag, index, data, ex_units]
            strict.readSmallTag(REDEEMER_TAG_MAX); // STRICT tag (see the map-form branch above)
            r.readUInt(); // index (Word64 — deliberately unbounded)
            r.skipValue(); // data
            r.skipValue(); // ex_units
          });
    }
  }
}

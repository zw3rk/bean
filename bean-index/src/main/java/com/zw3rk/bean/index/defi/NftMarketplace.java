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
package com.zw3rk.bean.index.defi;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * NFT-marketplace analytics (ADR-0011, Tier&nbsp;3) — the collection floor price. A listing is a
 * UTxO at a marketplace script address holding the NFT, with a datum encoding the ask (seller +
 * payouts). The floor is the minimum total ask among the <em>currently-unspent</em> listings of a
 * collection's policy at the marketplace address(es). Listing datum decode is per-marketplace
 * ({@link ListingDecoder}); {@link #firstIntDatumDecoder} is the worked shape (jpg.store V3's
 * payout amount is a plain lovelace integer in the datum). Production decoders read the live script
 * addresses + datum schema from each marketplace's contracts.
 */
public final class NftMarketplace {

  /**
   * jpg.store V3 ask/listing validator ({@code ask.spend}) script hash — where mainnet listing
   * UTxOs sit (source: {@code jpg-store/contracts-v3} {@code lib/jpg/constants.ak} / {@code
   * plutus.json}).
   */
  public static final String JPGSTORE_V3_ASK_SCRIPT_HASH =
      "c727443d77df6cff95dca383994f4c3024d03ff56b02ecc22b0f3f65";

  private NftMarketplace() {}

  /** Decode a listing UTxO's total ask, in lovelace. */
  @FunctionalInterface
  public interface ListingDecoder {
    OptionalLong askLovelace(Match listingUtxo);
  }

  /**
   * The collection floor: the minimum ask among unspent listings holding {@code policyId} at one of
   * {@code marketplaceAddressesHex}, or empty if none are listed.
   */
  public static OptionalLong floor(
      InMemoryIndex index,
      byte[] policyId,
      Set<String> marketplaceAddressesHex,
      ListingDecoder decoder) {
    Objects.requireNonNull(decoder, "decoder");
    long best = Long.MAX_VALUE;
    boolean found = false;
    for (Match m : index.matchesByPolicy(policyId)) {
      if (!m.isUnspent() || !marketplaceAddressesHex.contains(m.addressHex())) {
        continue;
      }
      OptionalLong ask = decoder.askLovelace(m);
      if (ask.isPresent()) {
        best = Math.min(best, ask.getAsLong());
        found = true;
      }
    }
    return found ? OptionalLong.of(best) : OptionalLong.empty();
  }

  /**
   * The collection floor, matching listings by <em>payment credential</em> rather than full
   * address. A marketplace deploys one payment-script credential but its listing UTxOs carry many
   * staking parts; this is the robust filter (and the one to use with {@link
   * #JPGSTORE_V3_ASK_SCRIPT_HASH}).
   */
  public static OptionalLong floorByPaymentCredential(
      InMemoryIndex index, byte[] policyId, Set<String> paymentCredHexes, ListingDecoder decoder) {
    Objects.requireNonNull(decoder, "decoder");
    long best = Long.MAX_VALUE;
    boolean found = false;
    for (Match m : index.matchesByPolicy(policyId)) {
      if (!m.isUnspent()) {
        continue;
      }
      Optional<String> cred = CardanoAddress.paymentCredentialHex(m.address());
      if (cred.isEmpty() || !paymentCredHexes.contains(cred.get())) {
        continue;
      }
      OptionalLong ask = decoder.askLovelace(m);
      if (ask.isPresent()) {
        best = Math.min(best, ask.getAsLong());
        found = true;
      }
    }
    return found ? OptionalLong.of(best) : OptionalLong.empty();
  }

  /**
   * The jpg.store V3 listing decoder. The ask datum is {@code Constr(0, [ payouts, owner ])} where
   * {@code payouts} (field&nbsp;0) is a list of {@code Payout = Constr(0, [ address, lovelace ])};
   * the marketplace fee is <em>implicit</em> (not in the payouts), {@code ≈ payouts_sum / 49} (the
   * contract's {@code payouts_sum * 50 / 49 / 50}), so the buyer's total ask is {@code payouts_sum
   * + fee}. Source: {@code jpg-store/contracts-v3} {@code validators/ask.ak} + {@code
   * lib/jpg/utils.ak}.
   */
  public static ListingDecoder jpgStoreV3Decoder() {
    return utxo -> {
      if (utxo.datum().kind() != Match.DatumRef.Kind.INLINE) {
        return OptionalLong.empty();
      }
      try {
        PlutusData data = PlutusData.decode(utxo.datum().inline());
        if (!(data instanceof PlutusData.Constr c)
            || c.alternative() != 0
            || c.fields().isEmpty()
            || !(c.fields().get(0) instanceof PlutusData.DataList payouts)) {
          return OptionalLong.empty();
        }
        long payoutsSum = 0;
        for (PlutusData p : payouts.items()) {
          if (!(p instanceof PlutusData.Constr po)
              || po.fields().size() < 2
              || !(po.fields().get(1) instanceof PlutusData.DataInt amt)) {
            return OptionalLong.empty();
          }
          payoutsSum = Math.addExact(payoutsSum, amt.value().longValueExact());
        }
        if (payoutsSum <= 0) {
          return OptionalLong.empty();
        }
        long marketplaceFee = payoutsSum * 50 / 49 / 50; // ask.ak: implicit ≈2% fee
        return OptionalLong.of(Math.addExact(payoutsSum, marketplaceFee));
      } catch (RuntimeException malformed) { // bad CBOR, non-Int amount, or arithmetic overflow
        return OptionalLong.empty();
      }
    };
  }

  /**
   * A worked decoder: the ask is the first integer field of the inline datum's top-level
   * constructor.
   */
  public static ListingDecoder firstIntDatumDecoder() {
    return utxo -> {
      if (utxo.datum().kind() != Match.DatumRef.Kind.INLINE) {
        return OptionalLong.empty();
      }
      PlutusData data;
      try {
        data = PlutusData.decode(utxo.datum().inline());
      } catch (RuntimeException malformed) {
        return OptionalLong.empty();
      }
      if (data instanceof PlutusData.Constr c) {
        for (PlutusData field : c.fields()) {
          if (field instanceof PlutusData.DataInt i) {
            return OptionalLong.of(i.value().longValue());
          }
        }
      }
      return OptionalLong.empty();
    };
  }
}

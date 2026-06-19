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
import com.zw3rk.bean.index.cnt.PlutusData;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * NFT-marketplace analytics (ADR-0011, Tier&nbsp;3) — the collection floor price. A listing is a
 * UTxO at a marketplace script address holding the NFT, with a datum encoding the ask (seller +
 * payouts). The floor is the minimum total ask among the <em>currently-unspent</em> listings of a
 * collection's policy at the marketplace address(es). Listing datum decode is per-marketplace
 * ({@link ListingDecoder}); {@link #firstIntDatumDecoder} is the worked shape (jpg.store V3's payout
 * amount is a plain lovelace integer in the datum). Production decoders read the live script
 * addresses + datum schema from each marketplace's contracts.
 */
public final class NftMarketplace {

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
      InMemoryIndex index, byte[] policyId, Set<String> marketplaceAddressesHex, ListingDecoder decoder) {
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

  /** A worked decoder: the ask is the first integer field of the inline datum's top-level constructor. */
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

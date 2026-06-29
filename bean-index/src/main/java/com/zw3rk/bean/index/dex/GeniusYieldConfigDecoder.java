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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Local GeniusYield V1/V1.1 config parser for future order-book execution checks. */
final class GeniusYieldConfigDecoder {

  private static final int HASH_BYTES = 28;

  Optional<Config> decode(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr top)
          || top.alternative() != 0
          || top.fields().size() != 8) {
        return Optional.empty();
      }
      Optional<List<byte[]>> signatories = signatories(top.fields().get(0));
      Optional<BigInteger> requiredSignatories = positiveInt(top.fields().get(1));
      Optional<byte[]> nftSymbol = hashBytes(top.fields().get(2));
      Optional<FeeAddress> feeAddress = feeAddress(top.fields().get(3));
      Optional<BigInteger> makerFlatFee = nonNegativeInt(top.fields().get(4));
      Optional<Ratio> makerFeeRatio = ratio(top.fields().get(5));
      Optional<BigInteger> takerFee = nonNegativeInt(top.fields().get(6));
      Optional<BigInteger> minDeposit = positiveInt(top.fields().get(7));
      if (signatories.isEmpty()
          || requiredSignatories.isEmpty()
          || nftSymbol.isEmpty()
          || feeAddress.isEmpty()
          || makerFlatFee.isEmpty()
          || makerFeeRatio.isEmpty()
          || takerFee.isEmpty()
          || minDeposit.isEmpty()
          || requiredSignatories.get().compareTo(BigInteger.valueOf(signatories.get().size())) > 0) {
        return Optional.empty();
      }
      return Optional.of(
          new Config(
              signatories.get(),
              requiredSignatories.get(),
              nftSymbol.get(),
              feeAddress.get(),
              makerFlatFee.get(),
              makerFeeRatio.get(),
              takerFee.get(),
              minDeposit.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  Optional<Config> decode(byte[] inlineDatum, MultiAsset value, AssetId expectedRefNft) {
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(expectedRefNft, "expectedRefNft");
    Map<AssetId, BigInteger> quantities = value.quantities();
    if (quantities.size() != 1 || !BigInteger.ONE.equals(quantities.get(expectedRefNft))) {
      return Optional.empty();
    }
    return decode(inlineDatum);
  }

  private static Optional<List<byte[]>> signatories(PlutusData data) {
    if (!(data instanceof PlutusData.DataList list) || list.items().isEmpty()) {
      return Optional.empty();
    }
    List<byte[]> out = new ArrayList<>();
    for (PlutusData item : list.items()) {
      Optional<byte[]> signer = hashBytes(item);
      if (signer.isEmpty()) {
        return Optional.empty();
      }
      out.add(signer.get());
    }
    return Optional.of(out);
  }

  private static Optional<FeeAddress> feeAddress(PlutusData data) {
    if (!(data instanceof PlutusData.Constr address)
        || address.alternative() != 0
        || address.fields().size() != 2
        || !(address.fields().get(0) instanceof PlutusData.Constr payment)
        || payment.alternative() != 0
        || payment.fields().size() != 1) {
      return Optional.empty();
    }
    Optional<byte[]> paymentCredential = hashBytes(payment.fields().getFirst());
    if (paymentCredential.isEmpty()
        || !(address.fields().get(1) instanceof PlutusData.Constr stake)
        || stake.alternative() < 0
        || stake.alternative() > 2
        || !stake.fields().isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new FeeAddress(paymentCredential.get(), stake.alternative()));
  }

  private static Optional<Ratio> ratio(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c)
        || c.alternative() != 0
        || c.fields().size() != 2) {
      return Optional.empty();
    }
    Optional<BigInteger> numerator = nonNegativeInt(c.fields().get(0));
    Optional<BigInteger> denominator = positiveInt(c.fields().get(1));
    if (numerator.isEmpty() || denominator.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Ratio(numerator.get(), denominator.get()));
  }

  private static Optional<byte[]> hashBytes(PlutusData data) {
    if (!(data instanceof PlutusData.DataBytes bytes) || bytes.bytes().length != HASH_BYTES) {
      return Optional.empty();
    }
    return Optional.of(bytes.bytes());
  }

  private static Optional<BigInteger> nonNegativeInt(PlutusData data) {
    if (!(data instanceof PlutusData.DataInt i) || i.value().signum() < 0) {
      return Optional.empty();
    }
    return Optional.of(i.value());
  }

  private static Optional<BigInteger> positiveInt(PlutusData data) {
    Optional<BigInteger> value = nonNegativeInt(data);
    return value.filter(v -> v.signum() > 0);
  }

  record Config(
      List<byte[]> signatories,
      BigInteger requiredSignatories,
      byte[] nftSymbol,
      FeeAddress feeAddress,
      BigInteger makerFlatFee,
      Ratio makerFeeRatio,
      BigInteger takerFee,
      BigInteger minDeposit) {
    Config {
      signatories =
          signatories.stream()
              .map(bytes -> Arrays.copyOf(bytes, bytes.length))
              .toList();
      nftSymbol = nftSymbol.clone();
    }

    @Override
    public List<byte[]> signatories() {
      return signatories.stream().map(bytes -> Arrays.copyOf(bytes, bytes.length)).toList();
    }

    @Override
    public byte[] nftSymbol() {
      return nftSymbol.clone();
    }
  }

  record FeeAddress(byte[] paymentCredential, long stakingConstructor) {
    FeeAddress {
      paymentCredential = paymentCredential.clone();
    }

    @Override
    public byte[] paymentCredential() {
      return paymentCredential.clone();
    }
  }

  record Ratio(BigInteger numerator, BigInteger denominator) {
    Ratio {
      Objects.requireNonNull(numerator, "numerator");
      Objects.requireNonNull(denominator, "denominator");
    }
  }
}

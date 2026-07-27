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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Owner-neutral value accessors for structured Conway transaction rejections.
 *
 * <p>The rejection hierarchy remains the node's wire model. These focused accessors prevent
 * external renderers from depending on its private {@code AssetId}/{@code MultiAsset} families
 * while preserving signed, arbitrary-precision quantities and deterministic policy/name order.
 */
public final class LedgerApplyTxErrorProjection {

  private static final Comparator<LedgerTransactionProjection.Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : compareUnsigned(left.assetName(), right.assetName());
      };

  private LedgerApplyTxErrorProjection() {}

  /** The value consumed by a value-not-conserved mismatch. */
  public static LedgerTransactionProjection.Value consumed(
      ConwayApplyTxErr.ValueNotConserved error) {
    Objects.requireNonNull(error, "error");
    return value(error.consumedCoin(), error.consumed());
  }

  /** The value produced by a value-not-conserved mismatch. */
  public static LedgerTransactionProjection.Value produced(
      ConwayApplyTxErr.ValueNotConserved error) {
    Objects.requireNonNull(error, "error");
    return value(error.producedCoin(), error.produced());
  }

  /** The unsuitable non-ada collateral value. */
  public static LedgerTransactionProjection.Value collateral(
      ConwayApplyTxErr.NonAdaCollateral error) {
    Objects.requireNonNull(error, "error");
    return value(error.coin(), error.assets());
  }

  /** The address and value of an offending output. */
  public static Output output(ConwayApplyTxErr.OutputTooBig.Output output) {
    Objects.requireNonNull(output, "output");
    return new Output(output.address(), value(output.coin(), output.assets()));
  }

  private static LedgerTransactionProjection.Value value(long lovelace, MultiAsset assets) {
    List<LedgerTransactionProjection.Asset> projected =
        assets.quantities().entrySet().stream()
            .map(LedgerApplyTxErrorProjection::asset)
            .sorted(ASSET_ORDER)
            .toList();
    return new LedgerTransactionProjection.Value(lovelace, projected);
  }

  private static LedgerTransactionProjection.Asset asset(Map.Entry<AssetId, BigInteger> entry) {
    return new LedgerTransactionProjection.Asset(
        entry.getKey().policyId(), entry.getKey().assetName(), entry.getValue());
  }

  private static int compareUnsigned(byte[] left, byte[] right) {
    int common = Math.min(left.length, right.length);
    for (int i = 0; i < common; i++) {
      int compared = Integer.compare(Byte.toUnsignedInt(left[i]), Byte.toUnsignedInt(right[i]));
      if (compared != 0) {
        return compared;
      }
    }
    return Integer.compare(left.length, right.length);
  }

  /** One rejection output with an immutable address and owner-neutral value. */
  public record Output(byte[] address, LedgerTransactionProjection.Value value) {

    public Output {
      address = Objects.requireNonNull(address, "address").clone();
      Objects.requireNonNull(value, "value");
    }

    @Override
    public byte[] address() {
      return address.clone();
    }
  }
}

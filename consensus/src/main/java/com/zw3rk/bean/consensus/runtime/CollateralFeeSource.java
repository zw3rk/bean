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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.storage.CollateralFeeStore;
import java.util.OptionalLong;

/**
 * Where the σ fold reads the fee a phase-2-invalid transaction forfeited (WS44): the collateral
 * balance the UTxO sink resolved when it applied the block ({@link
 * com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder}), keyed by block hash and transaction
 * id. Empty means "not recorded": the σ fold then quarantines rather than guess.
 */
@FunctionalInterface
public interface CollateralFeeSource {

  /** The fee transaction {@code txId} of block {@code blockHash} forfeited, if recorded. */
  OptionalLong collateralFee(byte[] blockHash, byte[] txId);

  /** No records at all: every forfeited collateral is unrecorded. */
  CollateralFeeSource NONE = (blockHash, txId) -> OptionalLong.empty();

  /** Read from a {@link CollateralFeeStore}. */
  static CollateralFeeSource of(CollateralFeeStore store) {
    return store == null ? NONE : store::fee;
  }
}

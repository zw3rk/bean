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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import java.util.function.LongSupplier;

/**
 * The one public factory for {@link LiveLedger}s.
 *
 * <p>S1 fixes the signature only; S8 adds the package-private {@code LapLiveLedger} behind it.
 */
public final class LiveLedgers {

  private LiveLedgers() {}

  /**
   * A live ledger over the accounting provider {@code lap} and the UTxO sink {@code utxo}.
   *
   * @param seed the header state at the provider's starting point
   * @param k the rollback window: frames kept, equal to LAP's {@code maxRollbackDepth}
   * @param immutableTipSlot the ChainDb immutable tip slot, the durable bound of the UTxO fold (R4)
   * @throws UnsupportedOperationException until S8
   */
  public static Live overProvider(
      LedgerAccountingProvider lap,
      MultiForkUtxoSink utxo,
      HeaderState seed,
      int k,
      LongSupplier immutableTipSlot) {
    throw new UnsupportedOperationException("LiveLedgers.overProvider: implemented in S8");
  }

  /**
   * The ledger and its composite-member face. Both fields are the same object: the {@link
   * LiveLedger} is the {@link BlockSink}, so the follow path writes through the one that readers
   * read.
   */
  public record Live(LiveLedger ledger, BlockSink sink) {}
}

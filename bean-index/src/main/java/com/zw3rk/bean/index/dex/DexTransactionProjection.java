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

import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.Arrays;
import java.util.Objects;

/** Guards raw transaction context against an accidentally paired neutral value projection. */
final class DexTransactionProjection {

  private DexTransactionProjection() {}

  static void requireMatching(
      Transaction transaction, LedgerTransactionProjection.TransactionView projected) {
    Objects.requireNonNull(transaction, "transaction");
    Objects.requireNonNull(projected, "projected");
    if (!Arrays.equals(transaction.txId(), projected.txId())) {
      throw new IllegalArgumentException("raw transaction and projected transaction id disagree");
    }
    if (transaction.outputs().size() != projected.outputs().size()) {
      throw new IllegalArgumentException(
          "raw transaction and projected output cardinality disagree: "
              + transaction.outputs().size()
              + " != "
              + projected.outputs().size());
    }
  }
}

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

import com.zw3rk.bean.dex.pending.DexOrderLookup;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.dex.pending.PendingOrderDetector;
import com.zw3rk.bean.dex.pending.PendingOrderOutput;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Optional;

/**
 * Test-side Bean Index transaction adapter; the extracted contract accepts immutable outputs only.
 */
final class PendingOrderTransactionDetector {

  private final PendingOrderDetector detector;

  PendingOrderTransactionDetector() {
    detector = new PendingOrderDetector();
  }

  PendingOrderTransactionDetector(DexOrderLookup lookup) {
    detector = new PendingOrderDetector(lookup);
  }

  List<PendingDexOrder> detect(Transaction transaction, String txId) {
    return detector.detect(
        transaction.outputs().stream()
            .map(
                output ->
                    new PendingOrderOutput(
                        output.address(),
                        KalxasFixtures.fromLedger(output.value().multiAsset()),
                        output.value().coin(),
                        Optional.ofNullable(
                            output.datum() == null ? null : output.datum().inline())))
            .toList(),
        txId);
  }
}

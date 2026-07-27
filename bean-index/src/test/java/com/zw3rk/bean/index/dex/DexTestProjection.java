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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.List;

/** Builds the matching owner-neutral value view used by direct DEX decoder unit tests. */
final class DexTestProjection {

  private static final byte[] EMPTY_MAP = {(byte) 0xa0};
  private static final WitnessSet EMPTY_WITNESSES = new WitnessSet(List.of());

  private DexTestProjection() {}

  static LedgerTransactionProjection.TransactionView of(Transaction transaction) {
    ConwayBlockBody.BlockTransaction blockTransaction =
        new ConwayBlockBody.BlockTransaction(
            transaction, EMPTY_MAP, EMPTY_WITNESSES, EMPTY_MAP, null, true);
    LedgerTransactionProjection.TransactionView projected =
        LedgerIndexingProjection.fromBlockTransaction(blockTransaction).transaction();
    return new LedgerTransactionProjection.TransactionView(
        transaction.txId(),
        projected.inputs(),
        projected.outputs(),
        projected.fee(),
        projected.phase2Valid(),
        projected.components(),
        projected.standaloneCbor());
  }
}

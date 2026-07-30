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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.List;

/**
 * Matching owner-neutral views for synthetic Scan API tests that construct decoded transactions.
 */
public final class ScanTestProjection {

  private static final byte[] EMPTY_MAP = {(byte) 0xa0};
  private static final WitnessSet EMPTY_WITNESSES = new WitnessSet(List.of());

  private ScanTestProjection() {}

  public static LedgerIndexingProjection.IndexingView of(Transaction transaction, boolean valid) {
    return of(transaction, valid, EMPTY_WITNESSES, null);
  }

  public static LedgerIndexingProjection.IndexingView of(
      Transaction transaction, boolean valid, WitnessSet witnesses, byte[] scriptDataHash) {
    WitnessSet effectiveWitnesses = witnesses == null ? EMPTY_WITNESSES : witnesses;
    byte[] body =
        scriptDataHash == null
            ? EMPTY_MAP
            : new CborWriter()
                .writeMapHeader(1)
                .writeUInt(11)
                .writeBytes(scriptDataHash)
                .toByteArray();
    LedgerIndexingProjection.IndexingView projected =
        new ConwayBlockBody.BlockTransaction(
                transaction, body, effectiveWitnesses, EMPTY_MAP, null, valid)
            .indexingView();
    LedgerTransactionProjection.TransactionView view = projected.transaction();
    LedgerTransactionProjection.TransactionView matching =
        new LedgerTransactionProjection.TransactionView(
            transaction.txId(),
            view.inputs(),
            view.referenceInputs(),
            view.outputs(),
            view.fee(),
            view.phase2Valid(),
            view.components(),
            view.standaloneCbor());
    return new LedgerIndexingProjection.IndexingView(
        matching,
        projected.declared(),
        projected.effects(),
        projected.artifacts(),
        projected.bodyFacts());
  }

  public static List<LedgerIndexingProjection.IndexingView> all(List<Transaction> transactions) {
    return transactions.stream().map(transaction -> of(transaction, true)).toList();
  }
}

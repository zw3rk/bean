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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerDb;
import com.zw3rk.bean.ledger.conway.LedgerDiff;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.HashMap;
import java.util.Map;

/**
 * A {@link BlockSink} backed by a {@link LedgerDb}. Decodes each Conway block, extracts
 * spends/creates, builds a {@link LedgerDiff}, and applies it — keeping the live UTxO current for
 * queries and mempool validation.
 */
public final class LedgerDbBlockSink implements BlockSink {

  private final LedgerDb db;

  public LedgerDbBlockSink(LedgerDb db) {
    this.db = db;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isConway()) return;
    var body = ConwayBlockBody.decode(block.bodySegments());
    if (body == null || body.transactions() == null) return;

    Map<Transaction.Input, UtxoEntry> consumed = new HashMap<>();
    Map<Transaction.Input, UtxoEntry> produced = new HashMap<>();

    for (var bt : body.transactions()) {
      byte[] txId = ConwayTx.txId(bt.bodyBytes());
      // An undecodable transaction (ConwayBlockBody#pair) has no readable inputs or outputs; index
      // neither rather than index the placeholder's empty ones.
      if (bt.valid() && bt.decoded()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          UtxoEntry entry = db.get(in);
          if (entry != null) consumed.put(in, entry);
        }
        var outs = bt.tx().outputs();
        for (int i = 0; i < outs.size(); i++) {
          var out = outs.get(i);
          // The UTxO index of an output is its position in the transaction's output list.
          Transaction.Input utxoRef = new Transaction.Input(txId, i);
          produced.put(
              utxoRef,
              // Carry the phase-2 fields and the reference script's originalBytes size (TX-3) so a
              // later transaction resolving a script this output deploys charges the right min-fee
              // surcharge (mirrors ConwayTx.decodeTxOutEntry; the former coin/credential/value-only
              // entry under-charged reference scripts deployed after the snapshot).
              new UtxoEntry(
                  out.value().coin(),
                  Addresses.paymentCredentialOf(out.address()),
                  Addresses.stakeCredentialOf(out.address()),
                  out.value().multiAsset(),
                  out.referenceScript(),
                  out.referenceNativeScript(),
                  out.referenceScriptHash(),
                  out.datum(),
                  out.refScriptSize(),
                  Addresses.decodePaymentAddress(out.address())));
        }
      }
    }

    if (!consumed.isEmpty() || !produced.isEmpty()) {
      db.apply(point, new LedgerDiff(consumed, produced));
    }
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    db.rollbackTo(point);
  }

  /** The underlying LedgerDb (for shutdown persistence). */
  public LedgerDb db() {
    return db;
  }
}

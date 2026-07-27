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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Shared block→pool-state extraction used by the pool + trade trackers (ADR-0028). */
public final class Pools {

  private Pools() {}

  /**
   * The latest {@link PoolState} per DEX-local pool key produced in {@code block} — valid
   * transactions only, the last pool output (in block order) winning for a given pool. The single
   * place a block's pool UTxOs are recognised + decoded, so the trackers stay in lock-step.
   */
  public static Map<String, PoolState> latestPerPool(IngestBlock block, DexRegistry registry) {
    return latestPerPool(block, registry, null);
  }

  /**
   * Like {@link #latestPerPool(IngestBlock, DexRegistry)}, but also resolves datum-hash pool outputs
   * through {@code datumIndex} when the backend has already indexed the datum witness.
   */
  public static Map<String, PoolState> latestPerPool(
      IngestBlock block, DexRegistry registry, QueryIndex datumIndex) {
    Map<String, PoolState> out = new LinkedHashMap<>();
    long slot = block.slot();
    long blockNo = block.blockNo();
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue; // phase-2-failed txs produce only collateral
      }
      LedgerTransactionProjection.TransactionView projected =
          LedgerIndexingProjection.fromBlockTransaction(btx).transaction();
      String txId = HexFormat.of().formatHex(projected.txId());
      for (int i = 0; i < btx.tx().outputs().size(); i++) {
        Transaction.Output o = btx.tx().outputs().get(i);
        LedgerTransactionProjection.Output projectedOutput = projected.outputs().get(i);
        MultiAsset value = LedgerValueAdapter.multiAsset(projectedOutput.value());
        byte[] datum = datumBytes(o, datumIndex);
        registry
            .poolDexOf(value)
            .flatMap(
                d ->
                    d.decodePool(
                        value,
                        projectedOutput.value().lovelace(),
                        datum,
                        projectedOutput.address(),
                        slot,
                        blockNo,
                        txId))
            .ifPresent(ps -> out.put(ps.key(), ps));
      }
    }
    return out;
  }

  private static byte[] datumBytes(Transaction.Output output, QueryIndex datumIndex) {
    Transaction.Output.OutputDatum datum = output.datum();
    if (datum == null) {
      return null;
    }
    if (datum.inline() != null) {
      return datum.inline();
    }
    if (datumIndex == null || datum.hash() == null) {
      return null;
    }
    return datumIndex
        .datum(datum.hash())
        .filter(bytes -> Arrays.equals(Blake2b.hash256(bytes), datum.hash()))
        .orElse(null);
  }
}

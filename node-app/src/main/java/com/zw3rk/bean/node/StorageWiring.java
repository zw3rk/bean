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

import com.zw3rk.bean.diagnostics.internal.SnapshotUtxoStores;
import com.zw3rk.bean.diagnostics.internal.SnapshotUtxoStores.RawBaseFactory;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.node.replay.GenesisUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Off-heap live-UTxO storage wiring for {@link FullNodeMain}: builds (or reopens) the sorted mmap
 * base index over the raw Conway TxOut bytes (ADR-0010) plus the durable LSM overlay that holds the
 * post-snapshot creates/spents (ADR-0022), so the heap stays bounded to the volatile window however
 * long the node runs. Extracted verbatim from the composition root (REUSE-3, 2026-07-13 deep
 * review); the branches, print lines, and objects are exactly as they were inline. The subsequent
 * overlay resume/realign reconciliation stays in {@code main()} (it mutates the ChainDb + the
 * snapshot point), so this builder is pure construction of the store references.
 */
final class StorageWiring {
  private StorageWiring() {}

  /**
   * Build (or reuse) the off-heap live UTxO once at boot. From a snapshot: the base index is cached
   * under {@code db/<net>/utxo} and reused only when its content-addressed generation matches the
   * source, network, and base point; from a {@code shelley-genesis.json} (a create-testnet-data
   * net): the base is seeded from initialFunds; otherwise (a pure relay) both stores are null. Over
   * the base sits the durable LSM overlay, reopened only when its checkpoint names that same
   * raw-base generation, else created fresh over the base point (the snapshot's base, or genesis
   * for a snapshot-less net).
   */
  static SnapshotUtxoStores.Stores buildLiveUtxo(
      Path dbDir,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint)
      throws IOException {
    return SnapshotUtxoStores.build(
        dbDir,
        tablesFile,
        networkId,
        shelleyGenesisFile,
        basePoint,
        genesisPoint,
        new RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path tables, int id, Path utxoDir) throws IOException {
            return RawUtxoBootstrap.fromTables(tables, id, utxoDir);
          }

          @Override
          public RawUtxoStore fromGenesis(Path genesis, Path utxoDir) throws IOException {
            return RawUtxoBootstrap.fromGenesis(readShelleyGenesisSeed(genesis), utxoDir);
          }
        });
  }

  /**
   * Read a {@code shelley-genesis.json}'s {@code initialFunds} (hex address → coin) and derive the
   * genesis UTxO seed via {@link GenesisUtxo#fromShelleyInitialFunds} — the snapshot-less
   * (create-testnet-data) bootstrap fed to {@link RawUtxoBootstrap#fromGenesis}.
   */
  private static List<GenesisUtxo.ShelleyEntry> readShelleyGenesisSeed(Path shelleyGenesisFile)
      throws IOException {
    Object root = DiagnosticsJson.parse(Files.readString(shelleyGenesisFile));
    Map<String, Long> initialFunds = new LinkedHashMap<>();
    if (root instanceof Map<?, ?> m && m.get("initialFunds") instanceof Map<?, ?> funds) {
      for (Map.Entry<?, ?> e : funds.entrySet()) {
        initialFunds.put(String.valueOf(e.getKey()), ((Number) e.getValue()).longValue());
      }
    }
    return GenesisUtxo.fromShelleyInitialFunds(initialFunds);
  }
}

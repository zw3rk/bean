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

import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.RawBaseFactory;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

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
      GenesisInjectionHolder genesisInjection,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint)
      throws Exception {
    // F2 gate: seed and maintain the exact live count only when the locli trace is installed.
    // StorageStage installs before the live store is built, so the holder is final here; the
    // sampler start independently requires it. With the trace off at boot there is no seed walk
    // and no per-block counting, and liveView.size() is the pre-F2 approximate, as on master.
    boolean countLive = LocliTraceHookup.installed() != null;
    return BootTimers.global()
        .phase(
            "boot.utxo-seed",
            () ->
                SnapshotUtxoStores.build(
                    dbDir,
                    tablesFile,
                    networkId,
                    shelleyGenesisFile,
                    basePoint,
                    genesisPoint,
                    new RawBaseFactory() {
                      @Override
                      public RawUtxoStore fromTables(Path tables, int id, Path utxoDir)
                          throws IOException {
                        return RawUtxoBootstrap.fromTables(tables, id, utxoDir);
                      }

                      @Override
                      public RawUtxoStore fromGenesis(Path genesis, Path utxoDir)
                          throws IOException {
                        // The injection is parsed once per boot and shared with the tracker seed:
                        // no second read or parse of the document here. It reads both genesis
                        // layouts and throws on anything unrecognised, so an injection-layout
                        // genesis can no longer seed a silent 0-entry UTxO. Resolved inside this
                        // arm (not at the call site), so a snapshot boot — which never runs this
                        // arm — never parses. Fail-closed: this arm only runs for a genesis boot,
                        // which always carries the injection.
                        // The seeded content is the holder's earlier read of the document, while
                        // the store generation is keyed to the file bytes (SnapshotGeneration):
                        // an operator edit of the genesis between the two seeds key-new with
                        // content-old. Genesis inputs are static in practice, so this stays a
                        // documented gap, not a check.
                        return RawUtxoBootstrap.fromGenesis(
                            readShelleyGenesisSeed(
                                genesisInjection
                                    .get()
                                    .orElseThrow(
                                        () ->
                                            new IllegalStateException(
                                                "from-genesis UTxO seed without a genesis"
                                                    + " injection")),
                                genesis),
                            utxoDir);
                      }
                    },
                    countLive));
  }

  /**
   * Derive the genesis UTxO seed from the already-parsed shelley {@code injection} (initial funds,
   * hex address → coin) — every Shelley initial-funds entry ({@link
   * GenesisUtxo#fromShelleyInitialFunds}, zero-coin stuffed outputs included, WB-27) prefixed with
   * the funded balances a sibling Byron genesis carries over the Byron→Shelley boundary ({@link
   * GenesisUtxo#fromByronGenesisCarryOver}) — together the reference's starting UTxO set. The
   * snapshot-less (create-testnet-data) bootstrap is fed to {@link RawUtxoBootstrap#fromGenesis}.
   *
   * <p>The injection is parsed once per boot (wbmem) and shared; {@link ShelleyGenesisInjection}
   * reads both genesis layouts and throws on anything it does not recognise.
   *
   * <p>A Byron sibling that is absent is a real configuration (a fund-less or Byron-free net) and
   * seeds Shelley funds alone; a sibling that exists but does not parse throws — a corrupt Byron
   * genesis seeding silently without its carry-over would break starting-state parity with no
   * signal.
   */
  private static List<GenesisUtxo.ShelleyEntry> readShelleyGenesisSeed(
      ShelleyGenesisInjection injection, Path shelleyGenesisFile) throws IOException {
    List<GenesisUtxo.ShelleyEntry> seed =
        new ArrayList<>(GenesisUtxo.fromShelleyInitialFunds(injection.initialFunds()));
    ByronGenesis byron = readSiblingByronGenesis(shelleyGenesisFile);
    if (byron != null) {
      // Upstream carries the Byron UTxO under the Shelley funds (existing UTxO first, then the
      // injection); a head-insert keeps that order with one array move.
      seed.addAll(0, GenesisUtxo.fromByronGenesisCarryOver(byron));
    }
    return seed;
  }

  /**
   * The Byron genesis beside a {@code shelley-genesis.json}, or {@code null} when neither naming
   * convention is present. Links are followed (like {@code ConwayGenesis.readSibling}); a sibling
   * that exists but does not parse throws — a corrupt Byron genesis seeding silently without its
   * carry-over would break starting-state parity with no signal.
   */
  private static ByronGenesis readSiblingByronGenesis(Path shelleyGenesisFile) throws IOException {
    Optional<Path> sibling = SnapshotUtxoStores.byronGenesisSibling(shelleyGenesisFile);
    if (sibling.isEmpty()) {
      return null;
    }
    return ByronGenesis.parse(Files.readString(sibling.get()));
  }
}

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

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.node.replay.GenesisUtxo;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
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
   * The live-UTxO store references. {@code rawUtxo}/{@code snapshotUtxo} are null on a pure relay
   * (no snapshot, no shelley-genesis). {@code overlayResumed} records whether the durable LSM
   * overlay runs were reopened from a prior run's checkpoint (drives the snapshot-less
   * stale-overlay reset in {@code main()}); false when there is no overlay.
   */
  record LiveUtxoStores(RawUtxoStore rawUtxo, LiveUtxo snapshotUtxo, boolean overlayResumed) {}

  /**
   * Build (or reuse) the off-heap live UTxO once at boot. From a snapshot: the base index is cached
   * under {@code db/<net>/utxo} and rebuilt only when the snapshot's tables file is newer; from a
   * {@code shelley-genesis.json} (a create-testnet-data net): the base is seeded from initialFunds;
   * otherwise (a pure relay) both stores are null. Over the base sits the durable LSM overlay,
   * reopened from its checkpoint when a prior run left one, else created fresh over the base point
   * (the snapshot's base, or genesis for a snapshot-less net).
   */
  static LiveUtxoStores buildLiveUtxo(
      Path dbDir,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint)
      throws IOException {
    // Build (or reuse) the off-heap UTxO from the snapshot table once: a sorted mmap index over the
    // raw Conway TxOut bytes (ADR-0010). It backs both full validation and query utxo without
    // materialising the millions-strong UTxO on the heap — the M6a footprint differentiator. Cached
    // under db/<net>/utxo; rebuilt only when the snapshot's tables file is newer than the index.
    final RawUtxoStore rawUtxo;
    Path utxoDir = dbDir.resolve("utxo");
    if (tablesFile != null) {
      Path idxFile = utxoDir.resolve("utxo.idx");
      boolean fresh =
          Files.isRegularFile(idxFile)
              && Files.getLastModifiedTime(idxFile).compareTo(Files.getLastModifiedTime(tablesFile))
                  >= 0;
      rawUtxo =
          fresh
              ? RawUtxoStore.open(utxoDir)
              : RawUtxoBootstrap.fromTables(tablesFile, networkId, utxoDir);
      System.out.printf(
          "%s off-heap UTxO: %d entries (%s)%n",
          fresh ? "opened" : "built", rawUtxo.size(), utxoDir);
    } else if (shelleyGenesisFile != null) {
      // Snapshot-less net (create-testnet-data, e.g. the magic-164 Leios testnet): seed the
      // off-heap
      // UTxO from the shelley-genesis initialFunds rather than a Mithril snapshot. The off-heap-LSM
      // successor (ADR-0022) to the retired heap SnapshotUtxo.fromGenesis. Rebuilt each boot — the
      // genesis set is small and the follow loop re-advances the overlay from genesis.
      rawUtxo = RawUtxoBootstrap.fromGenesis(readShelleyGenesisSeed(shelleyGenesisFile), utxoDir);
      System.out.printf(
          "🌱 seeded off-heap UTxO from shelley-genesis: %d initialFunds output(s)%n",
          rawUtxo.size());
    } else {
      rawUtxo = null;
    }
    // The node's live UTxO: the snapshot's table kept current by the blocks we follow (the follow
    // loop applies each block into its overlay). The overlay (post-snapshot creates/spents) is
    // checkpointed to db/<net>/utxo-overlay, so a restart resumes near the tip rather than
    // re-following from the snapshot. Serve query tip from the followed chain; with a snapshot, its
    // real pparams + (kept-current) UTxO.
    final LiveUtxo snapshotUtxo;
    // Whether the durable LSM overlay runs were reopened from a prior run's checkpoint (vs created
    // fresh). Drives the snapshot-less stale-overlay reset below. False when there is no overlay.
    boolean overlayResumed = false;
    if (rawUtxo == null) {
      snapshotUtxo = null;
    } else {
      // Off-heap live UTxO (ADR-0022) — the sole path since the heap fallback was retired: post-
      // snapshot creates/spents live in an LSM overlay whose memtable is flushed to disk, so the
      // heap stays bounded to the volatile window however long the node runs. Resume the overlay
      // when a prior run left its checkpoint (the point file), else start it fresh over the base.
      Path overlayDir = dbDir.resolve("utxo-overlay-lsm");
      Path lsmPointFile = dbDir.resolve("utxo-overlay-lsm-point");
      // Reopen the durable overlay runs when a prior run left its checkpoint (the point file). This
      // flag — distinct from the (post-load) currentPoint — is what tells the resume reconciliation
      // below that pre-existing durable runs are in play: a from-genesis "resume @0" over stale
      // runs
      // must reset them, not re-follow on top (see the snapshot-less reset branch).
      overlayResumed = Files.isRegularFile(lsmPointFile);
      LsmUtxoStore lsmOverlay =
          overlayResumed
              ? LsmUtxoStore.open(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY)
              : LsmUtxoStore.create(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY);
      // The LSM base point is the snapshot's base, or genesis (origin) for a snapshot-less net so
      // the overlay tracks from slot 0. (basePoint stays null without a snapshot — the
      // snapshot-only
      // resume/rebuild branch below is guarded on basePoint != null; the from-genesis case has its
      // own reset branch.)
      LedgerPoint lsmBase = tablesFile != null ? basePoint : genesisPoint;
      snapshotUtxo =
          new SnapshotUtxoLsm(tablesFile, networkId, rawUtxo, lsmOverlay, lsmBase, lsmPointFile);
      System.out.println(
          "live UTxO: off-heap LSM (ADR-0022)" + (tablesFile == null ? " from genesis" : ""));
    }
    if (snapshotUtxo != null && rawUtxo != null) {
      // Serve query utxo's by-txin lookups from the off-heap index (O(log n)) instead of a scan.
      snapshotUtxo.attachBaseStore(rawUtxo);
    }
    return new LiveUtxoStores(rawUtxo, snapshotUtxo, overlayResumed);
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

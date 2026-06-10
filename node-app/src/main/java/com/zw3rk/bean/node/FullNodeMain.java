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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotUtxo;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * cardano-bean as a <b>full node</b>: connect to the network, follow the chain into the ChainDb,
 * <b>diffuse our mempool</b> to peers (N2N TxSubmission2 provider), and serve the Node-to-Client
 * socket — so a local {@code cardano-cli} can submit a transaction through us and it reaches the
 * network, and follow our chain (LocalChainSync). The single composition root that turns the
 * separate pieces (follow loop, mempool, N2N tx-diffusion, N2C server) into one node.
 *
 * <p>Usage: {@code FullNodeMain [--network preview|preprod|mainnet] [--socket <path>]} (defaults
 * Preview, {@code db/<network>/node.socket}). The mempool is relaxed (witness-only) until a ledger
 * snapshot is loaded; LocalChainSync serves the real followed chain. The shared {@link Mempool} is
 * the hub: N2C {@code transaction submit} → admit → N2N TxSubmission2 → the network.
 */
public final class FullNodeMain {

  private FullNodeMain() {}

  /** The security parameter k — the maximum rollback depth (Praos). */
  private static final int SECURITY_PARAM_K = 2160;

  /** Default mempool byte budget (4 MiB), matching cardano-node's default. */
  private static final long DEFAULT_MEMPOOL_BYTES = 4L << 20;

  public static void main(String[] args) throws Exception {
    String network = "preview";
    Path socket = null;
    Path snapshotState = null; // optional Conway snapshot `state` file → real pparams over N2C
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--socket" -> socket = Path.of(args[++i]);
        case "--snapshot" -> snapshotState = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }

    NetworkTarget target = NetworkTarget.resolve(network);
    Path dbDir = Path.of("db", network);
    Path snapshotFile = dbDir.resolve("snapshot");
    Files.createDirectories(dbDir);
    if (socket == null) {
      socket = dbDir.resolve("node.socket");
    }
    if (socket.getParent() != null) {
      Files.createDirectories(socket.getParent());
    }

    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), SECURITY_PARAM_K);
    // Relaxed mempool (witness-only) — admits a self-contained signed tx with no ledger loaded, so
    // a
    // client can submit and have us diffuse it; full Conway phase-1 follows a loaded snapshot.
    Mempool mempool = Mempool.witnessesValid(DEFAULT_MEMPOOL_BYTES);
    ChainDbChainReader reader = new ChainDbChainReader(chainDb);
    // A snapshot may be given as its directory (containing state + tables) or the state file. Load
    // the ledger state (for real pparams over N2C) and its chain point — the place to start
    // following so we catch up from the snapshot, not from genesis.
    byte[] snapshotStateBytes = null;
    Point snapshotPoint = null;
    Path tablesFile = null;
    LedgerPoint basePoint = null;
    if (snapshotState != null) {
      boolean dir = Files.isDirectory(snapshotState);
      Path stateFile = dir ? snapshotState.resolve("state") : snapshotState;
      snapshotStateBytes = Files.readAllBytes(stateFile);
      Path siblingTables =
          (dir ? snapshotState : snapshotState.getParent()) == null
              ? null
              : (dir ? snapshotState : snapshotState.getParent()).resolve("tables");
      if (siblingTables != null
          && (Files.isRegularFile(siblingTables) || Files.isDirectory(siblingTables))) {
        tablesFile = siblingTables;
      }
      basePoint = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
    } else if (Files.isRegularFile(snapshotFile)) {
      // Phase 3 Stage 2: load persisted full UTxO snapshot from previous run
      byte[] persisted = Files.readAllBytes(snapshotFile);
      var loaded = com.zw3rk.bean.ledger.conway.LedgerSnapshot.decode(persisted);
      snapshotStateBytes = persisted;
      basePoint = loaded.tip();
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
      System.out.println("loaded persisted UTxO snapshot from " + snapshotFile
          + " (slot " + basePoint.slot() + ")");
      // Use the loaded UTxO directly — no Mithril tables needed
    }
    int networkId = target.magic() == 764824073L ? 1 : 0; // mainnet = 1, testnets = 0
    // After a snapshot is loaded, upgrade the mempool from relaxed (witness-only) to full Conway
    // phase-1 validation so admitted transactions are checked against the real ledger state.
    if (snapshotStateBytes != null && tablesFile != null) {
      ProtocolParams pparams = SnapshotLoader.loadProtocolParams(snapshotStateBytes);
      Map<Transaction.Input, UtxoEntry> tipUtxo = SnapshotLoader.loadUtxo(tablesFile);
      mempool.setFullValidation(tipUtxo, pparams, networkId);
    } else if (snapshotStateBytes != null && Files.isRegularFile(snapshotFile)) {
      // Persisted snapshot: use the loaded UTxO directly (no Mithril tables)
      var loaded = com.zw3rk.bean.ledger.conway.LedgerSnapshot.decode(snapshotStateBytes);
      mempool.setFullValidation(loaded.utxo(), null, networkId);
    }
    // The node's live UTxO: the snapshot's table kept current by the blocks we follow (shared with
    // the follow loop, which applies each block into it). Its overlay (post-snapshot
    // creates/spents)
    // is checkpointed to db/<net>/utxo-overlay, so a restart resumes near the tip rather than
    // re-following from the snapshot. Serve query tip from the followed chain; with a snapshot, its
    // real pparams + (kept-current) UTxO.
    Path overlayFile = dbDir.resolve("utxo-overlay");
    SnapshotUtxo snapshotUtxo =
        tablesFile != null ? new SnapshotUtxo(tablesFile, networkId, overlayFile, basePoint) : null;
    // A reloaded overlay may put us past the snapshot: resume from its point and align the ChainDb
    // to it; if the ChainDb can't be aligned, discard the overlay and rebuild from the snapshot.
    if (snapshotUtxo != null
        && basePoint != null
        && snapshotUtxo.currentPoint() != null
        && snapshotUtxo.currentPoint().slot() > basePoint.slot()
        && !snapshotUtxo.currentPoint().equals(basePoint)) { // full point comparison (slot + hash)
      LedgerPoint resume = snapshotUtxo.currentPoint();
      var tip = chainDb.tip();
      boolean aligned =
          tip.isEmpty()
              || Arrays.equals(tip.get().hash(), resume.hash())
              || chainDb.rollbackTo(resume.hash());
      if (aligned) {
        snapshotPoint = Point.at(resume.slot(), resume.hash());
        System.out.printf("↻ resuming the live UTxO from slot %d (checkpoint)%n", resume.slot());
      } else {
        snapshotUtxo.reset(
            basePoint); // ChainDb lacks the checkpoint's block → rebuild from snapshot
      }
    }
    NodeQueryState queryState =
        snapshotStateBytes != null
            ? new SnapshotNodeQueryState(snapshotStateBytes, snapshotUtxo, reader)
            : new ChainNodeQueryState(reader);
    LocalStateQueryDispatcher queries = new LocalStateQueryDispatcher(target.magic(), queryState);

    AtomicBoolean running = new AtomicBoolean(true);
    try (NodeToClientServer localClient =
        new NodeToClientServer(socket, target.magic(), mempool, queries, reader)) {
      localClient.start();
      Path servedSocket = socket;
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    running.set(false);
                    if (snapshotUtxo != null) {
                      snapshotUtxo.persist();
                      // Phase 3 Stage 2: write full UTxO snapshot so next start
                      // does not need a Mithril snapshot.
                      try {
                        Files.write(snapshotFile, snapshotUtxo.toLedgerSnapshot());
                        System.out.println("persisted full UTxO snapshot to " + snapshotFile);
                      } catch (Exception e) {
                        System.err.println("failed to persist full snapshot: " + e);
                      }
                    }
                    chainDb.close();
                  },
                  "node-shutdown"));
      System.out.printf(
          "🫘 cardano-bean full node: following %s (%s:%d)%s, diffusing the mempool over N2N, "
              + "serving N2C on %s — point `cardano-cli ... --socket-path %s` here%n",
          network,
          target.host(),
          target.port(),
          snapshotPoint != null ? " from snapshot slot " + snapshotPoint.slotNo() : " from genesis",
          servedSocket.toAbsolutePath(),
          servedSocket);

      // The follow loop blocks the main thread until shutdown; the N2C server + tx-diffusion run on
      // virtual threads. The shared mempool links a client submit to N2N diffusion. With a snapshot
      // we catch up from its chain point rather than re-syncing the whole chain from genesis.
      NodeFollower.follow(
          target.host(),
          target.port(),
          target.magic(),
          chainDb,
          running::get,
          5_000,
          mempool,
          snapshotPoint,
          snapshotUtxo);
    }
  }
}

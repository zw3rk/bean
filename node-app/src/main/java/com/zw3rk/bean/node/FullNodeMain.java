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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotUtxo;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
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
      // The UTxO table sits beside the state file (UTxO-HD `tables`) — serve query utxo from it.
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
    }
    int networkId = target.magic() == 764824073L ? 1 : 0; // mainnet = 1, testnets = 0
    // Build (or reuse) the off-heap UTxO from the snapshot table once: a sorted mmap index over the
    // raw Conway TxOut bytes (ADR-0010). It backs both full validation and query utxo without
    // materialising the millions-strong UTxO on the heap — the M6a footprint differentiator. Cached
    // under db/<net>/utxo; rebuilt only when the snapshot's tables file is newer than the index.
    final RawUtxoStore rawUtxo;
    if (tablesFile != null) {
      Path utxoDir = dbDir.resolve("utxo");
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
    } else {
      rawUtxo = null;
    }
    // The node's live UTxO: the snapshot's table kept current by the blocks we follow (the follow
    // loop applies each block into its overlay). The overlay (post-snapshot creates/spents) is
    // checkpointed to db/<net>/utxo-overlay, so a restart resumes near the tip rather than
    // re-following from the snapshot. Serve query tip from the followed chain; with a snapshot, its
    // real pparams + (kept-current) UTxO.
    Path overlayFile = dbDir.resolve("utxo-overlay");
    SnapshotUtxo snapshotUtxo =
        tablesFile != null ? new SnapshotUtxo(tablesFile, networkId, overlayFile, basePoint) : null;
    if (snapshotUtxo != null && rawUtxo != null) {
      // Serve query utxo's by-txin lookups from the off-heap index (O(log n)) instead of a scan.
      snapshotUtxo.attachBaseStore(rawUtxo);
    }
    // After a snapshot is loaded, upgrade the mempool from relaxed (witness-only) to full Conway
    // phase-1 validation. Validate against the SAME live view query-utxo serves — the snapshot UTxO
    // PLUS the follow loop's post-snapshot overlay — so a transaction spending a post-snapshot UTxO
    // is accepted, not rejected "input not found". (The submit and query UTxO views must not
    // diverge; validating against the bare snapshot froze submit at the snapshot point — every
    // post-snapshot UTxO was unspendable.)
    if (snapshotStateBytes != null && snapshotUtxo != null && rawUtxo != null) {
      ProtocolParams pparams = SnapshotLoader.loadProtocolParams(snapshotStateBytes);
      mempool.setFullValidation(snapshotUtxo.liveView(), pparams, networkId);
    }

    // Phase 3: optional mmap-backed LedgerDb for off-heap UTxO
    Path mmapFile = dbDir.resolve("utxo.mmap");
    // Single assignment on every path → effectively final, so the shutdown-hook lambda can capture
    // it.
    final LedgerDbBlockSink mmapSink;
    if (snapshotUtxo != null && Files.exists(mmapFile)) {
      var mmapDb =
          com.zw3rk.bean.storage.MmappedUtxo.createLedgerDb(
              mmapFile, 10_000_000L, basePoint, SECURITY_PARAM_K);
      mmapSink = new LedgerDbBlockSink(mmapDb);
      System.out.println("using mmap-backed UTxO (" + mmapFile + ")");
    } else {
      mmapSink = null;
    }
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
    SnapshotNodeQueryState snapshotQueryState =
        snapshotStateBytes != null
            ? new SnapshotNodeQueryState(snapshotStateBytes, snapshotUtxo, reader)
            : null;
    NodeQueryState queryState =
        snapshotQueryState != null ? snapshotQueryState : new ChainNodeQueryState(reader);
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
                      snapshotUtxo.persist(); // checkpoint the live UTxO so the next start resumes
                    }
                    // Phase 3: persist mmap-backed LedgerDb as full snapshot
                    if (mmapSink != null) {
                      try {
                        var snapshot = dbDir.resolve("snapshot");
                        Files.write(snapshot, mmapSink.db().writeSnapshot());
                      } catch (Exception e) {
                        System.err.println("failed to persist mmap snapshot: " + e);
                      }
                    }
                    if (rawUtxo != null) {
                      rawUtxo.close(); // release the mmap'd off-heap UTxO segments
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

      // Decode the snapshot's governance seed (tabled proposals + votes, committee, prev-action
      // roots, and the pulser's pre-computed DRep/SPO stake distributions). Defensive: a decode
      // failure disables governance enactment but never stops the node following.
      GovernanceSeed govSeed =
          snapshotStateBytes != null && snapshotQueryState != null
              ? decodeGovernanceSeed(snapshotStateBytes, snapshotQueryState, network, basePoint)
              : null;

      // Keep the on-chain governance state current with the followed chain — the live inputs for
      // the RATIFY/ENACT engine (increment 6a). Seeded from the snapshot's ConwayGovState so the
      // proposals + votes that predate the bootstrap are present (the DRep-vote-delegation state is
      // not needed here — the DRep stake distribution comes from the pulser snapshot, not from
      // re-deriving delegations). The follow path folds later votes on top. Defensive (never throws
      // out, so it cannot stall the follow loop); no precise rollback undo yet — see its Javadoc.
      GovernanceTracker governanceTracker =
          snapshotUtxo != null
              ? (govSeed != null
                  ? new GovernanceTracker(govSeed.seed().govState(), VoteDelegationState.EMPTY)
                  : new GovernanceTracker())
              : null;

      // Keep the served pparams' protocol version current with the followed chain (increment 6
      // step 3): when a followed Conway header's protocol version differs from the served one,
      // enact
      // the bump into the served pparams — exact, no vote tally. Only with a served snapshot state.
      ProtocolVersionEnactor pvEnactor =
          snapshotQueryState != null
              ? new ProtocolVersionEnactor(
                  snapshotQueryState::protocolParametersCbor, snapshotQueryState::enact)
              : null;

      // Drive RATIFY/ENACT at the first epoch boundary (increment 6 step 5/the epoch trigger): run
      // the full vote tally over the live gov-state + the snapshot's distributions and write any
      // enacted pparams (incl. a ratified ParameterChange's cost model) to the served state.
      // Engaged
      // only when the per-network epoch schedule self-checks against the snapshot; composes with
      // the
      // header-driven pvEnactor (both write the served pparams). See GovernanceEnactor.
      GovernanceEnactor govEnactor =
          govSeed != null && governanceTracker != null
              ? new GovernanceEnactor(
                  govSeed.epochs(),
                  govSeed.bootstrapEpoch(),
                  govSeed.seed(),
                  govSeed.committeeHotAuthorizations(),
                  govSeed.committeeMinSize(),
                  governanceTracker::govState,
                  snapshotQueryState::protocolParametersCbor,
                  snapshotQueryState::enact)
              : null;
      if (govSeed != null) {
        System.out.printf(
            "⚖️  governance enactment armed for the epoch %d boundary (committee %d members,"
                + " %d DReps, %d pools in the ratification distributions)%n",
            govSeed.bootstrapEpoch() + 1,
            govSeed.seed().committeeMembers().size(),
            govSeed.seed().dRepDistribution().perDRep().size(),
            govSeed.seed().poolStakes().size());
      }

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
          composeFollowSink(snapshotUtxo, mmapSink, governanceTracker, pvEnactor, govEnactor));
    }
  }

  /**
   * The decoded snapshot governance seed + the network epoch schedule, assembled once at bootstrap
   * for {@link GovernanceEnactor}. {@code null} if the snapshot's governance state cannot be
   * decoded or the epoch schedule does not match the snapshot (in which case enactment is disabled
   * and the protocol version is still kept current by {@link ProtocolVersionEnactor}).
   */
  private record GovernanceSeed(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      EpochSchedule epochs,
      long bootstrapEpoch,
      long committeeMinSize) {}

  /** Decode the governance seed, returning {@code null} (and logging) if anything is off. */
  private static GovernanceSeed decodeGovernanceSeed(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint) {
    try {
      SnapshotGovState seed =
          SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      Map<Credential, Optional<Credential>> committeeHotAuthorizations =
          SnapshotGovStateLoader.decodeCommitteeAuthorizations(
              SnapshotLoader.rawVState(snapshotStateBytes));
      long bootstrapEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      long committeeMinSize =
          SnapshotLoader.loadCommitteeMinSize(snapshotQueryState.protocolParametersCbor());
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      // Self-check the slot→epoch arithmetic against the snapshot; only engage if it matches.
      if (basePoint == null || !epochs.agreesWith(basePoint.slot(), bootstrapEpoch)) {
        System.err.printf(
            "governance enactment disabled: epoch schedule for %s does not match the snapshot"
                + " (slot %s -> epoch %d, expected %d)%n",
            network,
            basePoint == null ? "?" : basePoint.slot(),
            basePoint == null ? -1 : epochs.epochOf(basePoint.slot()),
            bootstrapEpoch);
        return null;
      }
      return new GovernanceSeed(
          seed, committeeHotAuthorizations, epochs, bootstrapEpoch, committeeMinSize);
    } catch (RuntimeException e) {
      System.err.println("governance enactment disabled: failed to decode the snapshot seed: " + e);
      return null;
    }
  }

  /**
   * Compose the {@link BlockSink} the follow loop feeds: the live UTxO ({@code SnapshotUtxo}), the
   * mmap-backed LedgerDb (when present), the governance tracker (increment 6a), the
   * protocol-version enactor (step 3), and the epoch-boundary governance enactor (the trigger).
   * Returns {@code null} in the M1 persist-only mode (no snapshot UTxO), preserving the prior
   * behaviour.
   *
   * <p>Sink order matters: the governance tracker folds a block's votes <em>before</em> the enactor
   * runs at a boundary, and the enactor's full enactment precedes the protocol-version enactor's
   * redundant version bump (both idempotent on the protocol-version field).
   */
  private static BlockSink composeFollowSink(
      SnapshotUtxo utxo,
      LedgerDbBlockSink mmap,
      GovernanceTracker governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor) {
    if (utxo == null) {
      return null; // persist-only: no stateful sink
    }
    java.util.List<BlockSink> sinks = new java.util.ArrayList<>();
    sinks.add(utxo);
    if (mmap != null) {
      sinks.add(mmap);
    }
    if (governance != null) {
      sinks.add(governance);
    }
    if (govEnactor != null) {
      sinks.add(govEnactor);
    }
    if (pvEnactor != null) {
      sinks.add(pvEnactor);
    }
    return sinks.size() == 1 ? sinks.get(0) : new CompositeBlockSink(sinks);
  }
}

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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.n2n.PeerDiscovery;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import com.zw3rk.bean.node.replay.DalekBatchVerifier;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.Pruner;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Drive {@link FromGenesisSync} — the trustless from-genesis N2N sync (M8-net). Builds a validated
 * {@link ImmutableDb} from a peer with no Mithril snapshot.
 *
 * <pre>
 *   --host &lt;h&gt; --port &lt;p&gt; --magic &lt;m&gt;   peer + network (default mainnet backbone)
 *   --db &lt;file&gt;                        the ImmutableDb to build (resumable)
 *   --max &lt;n&gt;                          stop after n blocks (default: all, to the peer's tip)
 *   --window &lt;w&gt;                       ChainSync pipeline / BlockFetch range size (default 1000)
 *   --byron-slots-per-epoch &lt;n&gt;        default 21600 (mainnet/Preprod)
 * </pre>
 */
public final class FromGenesisSyncMain {

  private static final System.Logger LOG =
      System.getLogger(FromGenesisSyncMain.class.getName());

  private FromGenesisSyncMain() {}

  public static void main(String[] args) throws Exception {
    String peersArg =
        "backbone.cardano.iog.io:3001,backbone.mainnet.cardanofoundation.org:3001,"
            + "backbone.mainnet.emurgornd.com:3001";
    long magic = 764824073L; // mainnet
    long byronSlotsPerEpoch = 21600;
    long max = Long.MAX_VALUE;
    int unit = 1000; // BlockFetch range per unit (built from ChainSync pipeline rounds)
    int fetchConns = 4; // parallel BlockFetch connections
    int discover = 0; // if >0, PeerShare this many relays per seed before syncing (fan-out)
    Path dbPath = Path.of("from-genesis.immutabledb");
    // ADR-0020: bound the on-disk store as we catch up. --history-retention <spec> GCs settled
    // segments older than the window (null ⇒ archival, the full history). --immutable-chunk sets
    // the
    // segment size (null ⇒ 512MB byte budget; the store spans eras with different epoch lengths so
    // we
    // do not epoch-align by default). The engine builds its ledger forward from the live stream and
    // never re-reads stored blocks, and the tip (active segment) is never pruned, so pruning behind
    // the frontier is safe — bean reaches the tip in near-constant disk instead of storing all of
    // history.
    String historyRetention = null;
    String immutableChunk = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--peers" -> peersArg = args[++i]; // comma-separated host:port[,host:port...]
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--db" -> dbPath = Path.of(args[++i]);
        case "--max" -> max = Long.parseLong(args[++i]);
        case "--unit" -> unit = Integer.parseInt(args[++i]);
        case "--fetch-conns" -> fetchConns = Integer.parseInt(args[++i]);
        case "--discover" -> discover = Integer.parseInt(args[++i]);
        case "--byron-slots-per-epoch" -> byronSlotsPerEpoch = Long.parseLong(args[++i]);
        case "--history-retention" -> historyRetention = args[++i];
        case "--immutable-chunk" -> immutableChunk = args[++i];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    SealPolicy sealPolicy =
        immutableChunk == null
            ? new SealPolicy(
                SealPolicy.DEFAULT_BYTE_BUDGET, 0, 0) // byte-only (epoch length varies)
            : SealPolicy.parse(immutableChunk, byronSlotsPerEpoch);
    // Retention resolves epochs/time via the network's Shelley-era epoch length + 1 s slots (recent
    // history is Shelley-onward; the Byron tail is far below any sane horizon).
    long retentionEpochLen = (magic == 764824073L || magic == 1L) ? 432_000L : 86_400L;
    RetentionPolicy retention =
        historyRetention == null
            ? RetentionPolicy.none()
            : RetentionPolicy.parse(
                historyRetention, retentionEpochLen, java.time.Duration.ofSeconds(1));
    List<FromGenesisSync.Peer> peers = new ArrayList<>();
    for (String p : peersArg.split(",")) {
      String[] hp = p.trim().split(":");
      peers.add(new FromGenesisSync.Peer(hp[0], Integer.parseInt(hp[1])));
    }
    if (discover > 0) {
      // Grow the peer pool to ~`discover` relays via transitive PeerSharing BFS (the fan-out
      // source).
      List<FromGenesisSync.Peer> pool =
          PeerDiscovery.discoverTransitive(
                  peers.stream().map(p -> new PeerEndpoint(p.host(), p.port())).toList(),
                  magic,
                  30,
                  discover,
                  5_000)
              .stream()
              .map(p -> new FromGenesisSync.Peer(p.host(), p.port()))
              .toList();
      System.out.printf(
          "[from-genesis] discovered %d peers via transitive PeerSharing (from %d seeds)%n",
          pool.size(), peers.size());
      peers = pool;
    }

    NativeCrypto.installLibsodiumEd25519(); // segwit witness verify (settled history; CRY-1)
    NativeCrypto.installLibsodiumBlake2b();

    System.out.printf(
        "[from-genesis] peers=%s magic=%d unit=%d fetchConns=%d db=%s max=%s%n",
        peers, magic, unit, fetchConns, dbPath, max == Long.MAX_VALUE ? "all" : max);
    long start = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath, sealPolicy)) {
      // Prune behind the frontier as we catch up (ADR-0020): a background thread GCs settled
      // segments older than the retention window so a from-genesis sync to the tip stays in
      // near-constant disk. No checkpoint floor — the engine never re-reads stored blocks and never
      // prunes the active (tip) segment. Archival ⇒ no pruner.
      java.util.concurrent.atomic.AtomicBoolean pruning =
          new java.util.concurrent.atomic.AtomicBoolean(true);
      Thread prunerThread = null;
      if (!retention.archival()) {
        prunerThread =
            new Pruner(
                    retention,
                    () -> db.tip().map(ImmutableDb.StoredBlock::slotNo).orElse(0L),
                    db::pruneBelow,
                    java.time.Duration.ofSeconds(30))
                .start(pruning::get);
        System.out.printf(
            "[from-genesis] history retention: ~%d slots — pruning settled segments behind the"
                + " frontier%n",
            retention.windowSlots().getAsLong());
      }
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 16_000_000);
      // The from-genesis sync downloads SETTLED history (torsion-free), so the cofactored
      // ed25519-dalek batch verify accepts exactly what strict per-verify does — ~2-3x faster on
      // the
      // witness-heavy eras, which is the store's dominant CPU cost (M8-net #29). Best-effort: keep
      // the safe libsodium per-verify if the native batch lib is absent (run make
      // ed25519-batch-lib).
      DalekBatchVerifier.create()
          .ifPresentOrElse(
              bv -> {
                replay.useBatchVerifier(bv);
                LOG.log(
                    System.Logger.Level.INFO,
                    "[from-genesis] UTXOW witness: ed25519-dalek batch (settled-history)");
              },
              () ->
                  LOG.log(
                      System.Logger.Level.INFO,
                      "[from-genesis] UTXOW witness: per-verify (dalek batch lib unavailable; run"
                          + " make ed25519-batch-lib)"));
      ChainStore store = new ChainStore(replay, db, byronSlotsPerEpoch);
      FromGenesisSync sync =
          new FromGenesisSync(peers, magic, byronSlotsPerEpoch, store, unit, fetchConns);
      FromGenesisSync.Result r;
      try {
        r = sync.run(max);
      } finally {
        // Stop the pruner before the db closes, on every path (success or throw).
        if (prunerThread != null) {
          pruning.set(false);
          prunerThread.interrupt();
          prunerThread.join();
        }
      }
      double secs = (System.nanoTime() - start) / 1e9;
      System.out.printf(
          "[from-genesis] done: stored=%d in %.1fs (%.0f blk/s) chainLinkViol=%d witnessViol=%d"
              + " storeTip=%d%n",
          r.blocksStored(),
          secs,
          r.blocksStored() / Math.max(secs, 1e-9),
          r.chainLinkViolations(),
          r.witnessViolations(),
          db.size());
      if (r.chainLinkViolations() != 0 || r.witnessViolations() != 0) {
        LOG.log(System.Logger.Level.WARNING, "[from-genesis] FAILED — validation violations");
        System.exit(1);
      }
      LOG.log(System.Logger.Level.INFO, "[from-genesis] OK");
    }
  }
}

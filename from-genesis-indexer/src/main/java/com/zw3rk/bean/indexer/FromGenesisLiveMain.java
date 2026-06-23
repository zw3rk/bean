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
package com.zw3rk.bean.indexer;

import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.replay.DalekBatchVerifier;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.node.sync.ChainStore;
import com.zw3rk.bean.node.sync.FromGenesisSync;
import com.zw3rk.bean.node.sync.PeerDiscovery;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.Pruner;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fold-during-sync (#143): build the off-heap index <b>as</b> a from-genesis sync writes the {@link
 * ImmutableDb}, in <b>one process</b>. A writer thread runs {@link FromGenesisSync} (validating +
 * appending, optionally truncating behind the frontier via {@code --history-retention}) while the
 * main thread runs {@link ImmutableDbBackfill#runLive} over the <em>same</em> ImmutableDb instance,
 * folding each settled block into an {@link OffHeapIndex} ahead of the prune horizon. So the whole
 * chain need never land on disk at once — only the retention window + the index.
 *
 * <p>The {@link ImmutableDb} is the shared seam, and it is built for exactly this: {@code append} /
 * {@code pruneBelow} are synchronized (writer + pruner) while {@code atNumber}/{@code tip}/{@code
 * size} are lock-free reads (the fold). The concurrency is unit-tested in {@code
 * ImmutableDbBackfillTest.liveFollowFoldsBlocksFromAConcurrentWriter}.
 *
 * <p>This is the one module that joins {@code node-app} (the sync) and {@code bean-index} (the
 * index) — it sits <em>above</em> both, so ADR-0011 (the node never depends on the indexer) holds.
 *
 * <pre>
 *   --db &lt;file&gt;             the ImmutableDb to build (shared by the writer + the fold)
 *   --off-heap-dir &lt;dir&gt;    the off-heap index target — put it on SSD (random access; #144)
 *   --off-heap-capacity &lt;n&gt; expected match count (mainnet ≈ 600000000)
 *   --peers / --magic / --discover / --history-retention / --immutable-chunk / --unit / --fetch-conns
 *   --poll-millis &lt;ms&gt;      reader idle poll when caught up but still syncing (default 200)
 * </pre>
 */
public final class FromGenesisLiveMain {

  private FromGenesisLiveMain() {}

  public static void main(String[] args) throws Exception {
    String peersArg = "backbone.cardano.iog.io:3001,backbone.mainnet.cardanofoundation.org:3001";
    long magic = 764824073L; // mainnet
    long byronSlotsPerEpoch = 21600;
    long max = Long.MAX_VALUE;
    int unit = 1000;
    int fetchConns = 4;
    int discover = 0;
    long pollMillis = 200;
    long capacity = 20_000_000L;
    Path dbPath = Path.of("from-genesis.immutabledb");
    Path offHeapDir = null;
    String historyRetention = null;
    String immutableChunk = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--peers" -> peersArg = args[++i];
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--db" -> dbPath = Path.of(args[++i]);
        case "--off-heap-dir" -> offHeapDir = Path.of(args[++i]);
        case "--off-heap-capacity" -> capacity = Long.parseLong(args[++i]);
        case "--max" -> max = Long.parseLong(args[++i]);
        case "--unit" -> unit = Integer.parseInt(args[++i]);
        case "--fetch-conns" -> fetchConns = Integer.parseInt(args[++i]);
        case "--discover" -> discover = Integer.parseInt(args[++i]);
        case "--byron-slots-per-epoch" -> byronSlotsPerEpoch = Long.parseLong(args[++i]);
        case "--history-retention" -> historyRetention = args[++i];
        case "--immutable-chunk" -> immutableChunk = args[++i];
        case "--poll-millis" -> pollMillis = Long.parseLong(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (offHeapDir == null) {
      throw new IllegalArgumentException("--off-heap-dir is required (the fold target)");
    }

    SealPolicy sealPolicy =
        immutableChunk == null
            ? new SealPolicy(SealPolicy.DEFAULT_BYTE_BUDGET, 0, 0)
            : SealPolicy.parse(immutableChunk, byronSlotsPerEpoch);
    long retentionEpochLen = (magic == 764824073L || magic == 1L) ? 432_000L : 86_400L;
    RetentionPolicy retention =
        historyRetention == null
            ? RetentionPolicy.none()
            : RetentionPolicy.parse(historyRetention, retentionEpochLen, Duration.ofSeconds(1));
    List<FromGenesisSync.Peer> seeds = new ArrayList<>();
    for (String p : peersArg.split(",")) {
      String[] hp = p.trim().split(":");
      seeds.add(new FromGenesisSync.Peer(hp[0], Integer.parseInt(hp[1])));
    }
    final List<FromGenesisSync.Peer> peers =
        discover > 0 ? PeerDiscovery.discoverTransitive(seeds, magic, 30, discover, 5_000) : seeds;
    System.out.printf(
        "[fg-live] peers=%d magic=%d db=%s off-heap=%s retention=%s%n",
        peers.size(),
        magic,
        dbPath,
        offHeapDir,
        historyRetention == null ? "archival" : historyRetention);

    NativeCrypto.installLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    final long fMax = max;
    final long fMagic = magic;
    final long fByron = byronSlotsPerEpoch;
    final int fUnit = unit;
    final int fFetch = fetchConns;
    long startNanos = System.nanoTime();
    try (ImmutableDb db = new ImmutableDb(dbPath, sealPolicy);
        OffHeapIndex index = new OffHeapIndex(offHeapDir, capacity)) {
      AtomicBoolean pruning = new AtomicBoolean(true);
      Thread prunerThread =
          retention.archival()
              ? null
              : new Pruner(
                      retention,
                      () -> db.tip().map(ImmutableDb.StoredBlock::slotNo).orElse(0L),
                      db::pruneBelow,
                      Duration.ofSeconds(30))
                  .start(pruning::get);

      AtomicBoolean syncing = new AtomicBoolean(true);
      Throwable[] writerError = {null};
      Thread writer =
          new Thread(
              () -> {
                try {
                  MultiEraReplay replay = new MultiEraReplay(2_000_000L, 16_000_000);
                  DalekBatchVerifier.create().ifPresent(replay::useBatchVerifier);
                  ChainStore store = new ChainStore(replay, db, fByron);
                  new FromGenesisSync(peers, fMagic, fByron, store, fUnit, fFetch).run(fMax);
                } catch (Throwable t) {
                  writerError[0] = t;
                } finally {
                  syncing.set(false); // signals the fold to finish once it catches the frontier
                }
              },
              "fg-sync-writer");
      writer.start();

      // Main thread: fold the growing db into the off-heap index, ahead of the prune horizon.
      long applied =
          ImmutableDbBackfill.runLive(
              db, index::apply, MultiEraBlockDecoder.allEras(), syncing::get, pollMillis);
      writer.join();
      pruning.set(false);
      if (prunerThread != null) {
        prunerThread.interrupt();
        prunerThread.join();
      }
      if (writerError[0] != null) {
        throw new RuntimeException("from-genesis sync failed", writerError[0]);
      }

      double secs = (System.nanoTime() - startNanos) / 1e9;
      System.out.printf(
          "[fg-live] folded %d blocks during sync in %.1fs (%.0f blk/s) · db tip=%d%n",
          applied, secs, applied / Math.max(secs, 1e-9), db.size());
      System.out.println(index.memoryReport().format());
      System.out.println("[fg-live] OK — off-heap index built fold-during-sync");
    }
  }
}

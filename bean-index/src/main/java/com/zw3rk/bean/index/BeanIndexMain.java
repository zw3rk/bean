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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.anchor.AnchorArchiveJob;
import com.zw3rk.bean.index.anchor.AnchorMetadataParser;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.ClickHouseAnchorSink;
import com.zw3rk.bean.index.anchor.FsBlobStore;
import com.zw3rk.bean.index.anchor.JsonlAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataAnchorSink;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.http.DexApi;
import com.zw3rk.bean.index.http.KupoHttpServer;
import com.zw3rk.bean.index.http.OgmiosServer;
import com.zw3rk.bean.index.http.OgmiosWebSocketServer;
import com.zw3rk.bean.index.http.RichHttpServer;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.index.ingest.N2nBlockSource;
import com.zw3rk.bean.index.node.N2cClient;
import com.zw3rk.bean.index.node.TxSubmitter;
import com.zw3rk.bean.index.utxorpc.UtxoRpcServer;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * The {@code bean-index} entrypoint (ADR-0011): build the index, optionally <b>bootstrap</b> it
 * from a node ledger snapshot ({@code --snapshot}, the fast path — no from-genesis fold),
 * optionally backfill it from a co-located node's settled block store ({@code --immutabledb}) —
 * Conway-tail by default, or <b>every era from genesis</b> with {@code --from-genesis} (the all-era
 * decoder, for a complete UTxO + full provenance with no snapshot) — optionally <b>live-follow</b>
 * a relay over N2N ({@code --relay-host}), and serve every interop surface — Kupo HTTP, the Ogmios
 * JSON-RPC bridge (HTTP) + the Ogmios WebSocket firehose, the UtxoRPC endpoint (Connect-JSON +
 * binary protobuf), and the rich entity API.
 *
 * <p>{@code --snapshot=<dir>} loads a Conway snapshot's whole UTxO set straight into the index (see
 * {@link SnapshotBootstrap}) so it serves immediately; the {@code --immutabledb} backfill and the
 * live follow then resume from the seeded tip, folding only the post-snapshot tail. When {@code
 * --immutabledb} is given the settled blocks back the UtxoRPC sync RPCs + the Ogmios firehose; when
 * {@code --n2c-socket} is given an {@link N2cClient} proxies {@code submitTransaction} to the
 * node's LocalTxSubmission. Glue only; the tested logic lives in the index, servers, ingest
 * pipeline, the snapshot bootstrap, and the N2C client. The wiring itself is exercised by {@code
 * BeanIndexRunnerTest}.
 */
public final class BeanIndexMain {

  private BeanIndexMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);

    // --off-heap-dir: a genesis-scale fold backed off-heap (#115). The whole settled store folds
    // into an OffHeapIndex (mmap'd, bounded heap), then every interop surface serves from it. A
    // distinct path from the default on-heap index (no live rollback — the from-genesis backfill is
    // settled-only).
    if (opts.get("--off-heap-dir") != null) {
      runOffHeapFromGenesis(opts);
      return;
    }

    // --off-heap-serve: reopen an ALREADY-BUILT off-heap index and serve it — no fold, no rebuild
    // (#157). Pair with --immutabledb (for block queries) and distinct --kupo-port/etc. if
    // production
    // indexers are co-resident.
    if (opts.get("--off-heap-serve") != null) {
      runOffHeapServe(opts);
      return;
    }

    InMemoryIndex index = new InMemoryIndex();
    ChainEventBus archiveBus = new ChainEventBus();
    IndexIngestor ingestor = new IndexIngestor(index, archiveBus);
    String network = opts.getOrDefault("--network", "preview");

    // Historical $handle→address index (Workstream F): always-on, fed off the same bus as the index
    // so it tracks handle moves across the --immutabledb backfill + the live follow
    // (rollback-aware). Recognises both ADA Handle policies (original + DeMi); both are
    // network-agnostic (same id on preview/preprod/mainnet), so this works on every network.
    HandleIndex handleIndex = new HandleIndex();
    archiveBus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> handleIndex.apply(f.block());
            case ChainEvent.RollBackward b -> handleIndex.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> handleIndex.rollbackToOrigin();
          }
        });

    DexRegistry dexRegistry = DexRegistry.forNetwork(network);
    DexPoolTracker dexPools = new DexPoolTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker dexTrades =
        new DexTradeTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    dexPools.subscribe(archiveBus);
    dexTrades.subscribe(archiveBus);

    // Bootstrap from a node ledger snapshot (ADR-0011): load the whole snapshot UTxO set straight
    // in,
    // so the index serves the full current UTxO/address/asset surface immediately — no from-genesis
    // fold. The backfill below and the live follower then resume from the seeded tip.
    String snapshotDir = opts.get("--snapshot");
    int networkId = networkId(opts.getOrDefault("--network", "preview"));
    IndexPoint snapshotTip = null;
    if (snapshotDir != null) {
      SnapshotBootstrap.Result r = SnapshotBootstrap.run(index, Path.of(snapshotDir), networkId);
      snapshotTip = r.tip();
      // Seed the historical handle index from the snapshot UTxO so $handle resolution isn't blind
      // to
      // pre-snapshot handles until they next move (asset supply is seeded inside
      // SnapshotBootstrap).
      // The snapshot's handle-bearing outputs are the index's matches under each handle policy.
      handleIndex.seedFromSnapshot(
          handleIndex.policies().stream().flatMap(p -> index.matchesByPolicy(p).stream()).toList(),
          r.tip());
      System.out.println(
          "[bean-index] bootstrapped "
              + r.entries()
              + " UTxOs from snapshot; tip="
              + r.tip()
              + "; handles seeded");
    }

    // Off-chain metadata archive (Workstream E): when an --anchor-archive-* sink is configured,
    // fold
    // the followed blocks into a LedgerProjection and archive each new pool/DRep/governance anchor
    // (fetch + fail-closed verify + content-addressed blob + a metadata_anchor row). Wired off the
    // same ChainEventBus the index folds, so it covers the --immutabledb backfill tail + the live
    // follow. Pre-snapshot pools' metadata anchors ARE seeded from the snapshot's ledger state
    // below (so the archive isn't blind to them); seeding DRep/governance anchors from the
    // snapshot's VState/ConwayGovState is the next increment (they're Conway-native, so a
    // from-genesis fold already sees them). The deploy points --anchor-archive-clickhouse at Box
    // A's
    // ClickHouse over the private vSwitch.
    MetadataAnchorSink anchorSink = anchorSink(opts);
    if (anchorSink != null) {
      LedgerProjection projection = new LedgerProjection();
      if (snapshotDir != null && snapshotTip != null) {
        // Seed pre-snapshot pools' SMASH metadata anchors from the snapshot's PState so the archive
        // covers them, not just pools that re-register after the snapshot point.
        byte[] snapState = Files.readAllBytes(Path.of(snapshotDir).resolve("state"));
        projection.seedPoolMetadata(SnapshotLoader.loadStakePoolMetadata(snapState), snapshotTip);
        System.out.println(
            "[bean-index] seeded "
                + projection.poolAnchors().size()
                + " pool metadata anchors from snapshot");
      }
      Path blobDir = Path.of(opts.getOrDefault("--anchor-blob-dir", "anchor-blobs"));
      AnchorArchiveJob archiveJob =
          new AnchorArchiveJob(
              new AnchorResolver(),
              new FsBlobStore(blobDir),
              anchorSink,
              AnchorMetadataParser.standard());
      // Periodic reconcile (default hourly): ClickHouse is a write-only downstream copy that never
      // pulls back, so a lost INSERT only heals on a re-push. A timer flags a reconcile; the
      // chain-event thread actually runs it (so it sees a consistent projection — no cross-thread
      // race), re-pushing the full anchor set so CH converges without needing a restart.
      long reconcileSec =
          Long.parseLong(opts.getOrDefault("--anchor-reconcile-interval-sec", "3600"));
      java.util.concurrent.atomic.AtomicBoolean reconcileDue =
          new java.util.concurrent.atomic.AtomicBoolean(false);
      if (reconcileSec > 0) {
        Thread.ofVirtual()
            .name("anchor-reconcile-timer")
            .start(
                () -> {
                  while (true) {
                    try {
                      Thread.sleep(reconcileSec * 1000L);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                    reconcileDue.set(true);
                  }
                });
      }
      archiveBus.subscribe(
          event -> {
            switch (event) {
              case ChainEvent.RollForward f -> {
                projection.apply(f.block());
                // A sink (ClickHouse) outage must NOT kill the follow loop: the sink retains its
                // batch and the next block — or the periodic reconcile — re-sends it.
                try {
                  long now = Instant.now().getEpochSecond();
                  archiveJob.run(projection, network, now);
                  if (reconcileDue.compareAndSet(true, false)) {
                    archiveJob.reconcile(projection, network, now);
                  }
                } catch (RuntimeException e) {
                  System.err.println(
                      "[bean-index] anchor archive push failed (retained, will retry): "
                          + e.getMessage());
                }
              }
              case ChainEvent.RollBackward b -> projection.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> projection.rollbackToOrigin();
            }
          });
      System.out.println(
          "[bean-index] anchor archive on ("
              + network
              + ") → "
              + anchorSink.getClass().getSimpleName());
    }

    // Keep the ImmutableDb open for the process lifetime: it both backfills and backs the
    // BlockStore.
    ImmutableDb db = null;
    BlockStore blockStore = null;
    String dbPath = opts.get("--immutabledb");
    boolean fullDexReplay = dbPath != null && opts.containsKey("--from-genesis") && snapshotDir == null;
    if (dbPath != null) {
      db = new ImmutableDb(Path.of(dbPath));
      // --from-genesis folds EVERY era (Byron→Conway) with the all-era decoder, for complete UTxO +
      // full provenance (real created_at / first-mint slot) with no snapshot; the default Conway
      // decoder folds only the post-snapshot Conway tail. Fold after the seeded tip (the snapshot
      // prefix is already loaded); a fresh index has an empty tip → resumeAfter null → fold from
      // the
      // first settled block.
      ImmutableDbBackfill.BlockDecoder decoder =
          opts.containsKey("--from-genesis")
              ? MultiEraBlockDecoder.allEras()
              : ImmutableDbBackfill.conway();
      long applied = ImmutableDbBackfill.run(db, ingestor, decoder, index.tip().orElse(null));
      blockStore = new ImmutableDbBlockStore(db);
      System.out.println("[bean-index] backfilled " + applied + " blocks; tip=" + index.tip());
      if (opts.containsKey("--mem-report")) {
        System.out.print(index.memoryReport().format()); // per-component heap breakdown (ADR-0021)
      }
    } else if (snapshotDir == null) {
      System.out.println("[bean-index] no --snapshot/--immutabledb given; serving an empty index");
    }

    // With no settled block store (no --immutabledb) but a live relay, retain a bounded window of
    // followed blocks in memory so the Ogmios firehose can stream the tip (nextBlock serves whole
    // blocks). Full-history streaming still needs --immutabledb.
    InMemoryBlockStore tipBlocks = null;
    if (blockStore == null && opts.get("--relay-host") != null) {
      tipBlocks = new InMemoryBlockStore(10_000);
      blockStore = tipBlocks;
    }

    TxSubmitter submitter = submitterFor(opts);
    DexApi dexApi = fullDexReplay ? new DexApi(dexPools, dexTrades) : null;
    if (!fullDexReplay) {
      System.out.println(
          "[bean-index] rich /dex/* disabled; use --immutabledb + --from-genesis without"
              + " --snapshot, or run :bean-index:cntDexExport for authoritative CNT/DEX rows");
    }

    Servers servers =
        Servers.start(
            index,
            blockStore,
            submitter,
            new Ports(
                port(opts, "--kupo-port", 1442),
                port(opts, "--ogmios-port", 1337),
                port(opts, "--ogmios-ws-port", 1338),
                port(opts, "--utxorpc-port", 50051),
                port(opts, "--rich-port", 1443)),
            handleIndex,
            dexApi);

    Thread follow = liveFollow(opts, ingestor, tipBlocks);

    ImmutableDb dbToClose = db;
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  if (follow != null) {
                    follow.interrupt();
                  }
                  servers.close();
                  if (dbToClose != null) {
                    try {
                      dbToClose.close();
                    } catch (Exception ignored) {
                      // shutting down
                    }
                  }
                }));

    System.out.println("[bean-index] " + servers.describe());
    System.out.println(
        "[bean-index] submitTransaction "
            + (submitter == null
                ? "disabled (set --n2c-socket=… to enable)"
                : "→ N2C LocalTxSubmission")
            + "; live N2N follow "
            + (follow == null ? "off (set --relay-host=… to enable)" : "on"));
    Thread.currentThread().join(); // serve until interrupted
  }

  /** A per-submit N2C connection (the client is single-use per worker; submits are infrequent). */
  private static TxSubmitter submitterFor(Map<String, String> opts) {
    String socket = opts.get("--n2c-socket");
    if (socket == null) {
      return null;
    }
    long magic = (long) port(opts, "--n2c-magic", 2); // Preview magic by default
    Path path = Path.of(socket);
    return genTx -> {
      try (N2cClient client = N2cClient.connect(path, magic)) {
        return client.submitTx(genTx);
      } catch (IOException e) {
        throw new IllegalStateException(
            "N2C submit to " + socket + " failed: " + e.getMessage(), e);
      }
    };
  }

  /**
   * Build the configured metadata-anchor sink, or null if no {@code --anchor-archive-*} is set:
   * {@code --anchor-archive-clickhouse=<url>} (live, to Box A's ClickHouse) takes precedence over
   * {@code --anchor-archive-jsonl=<file>} (load.sh backfill).
   */
  private static MetadataAnchorSink anchorSink(Map<String, String> opts) {
    String clickhouse = opts.get("--anchor-archive-clickhouse");
    if (clickhouse != null) {
      return new ClickHouseAnchorSink(
          clickhouse,
          opts.getOrDefault("--anchor-archive-db", "sentry"),
          opts.getOrDefault("--anchor-archive-user", ""),
          opts.getOrDefault("--anchor-archive-password", ""));
    }
    String jsonl = opts.get("--anchor-archive-jsonl");
    return jsonl == null ? null : new JsonlAnchorSink(Path.of(jsonl));
  }

  /**
   * The {@code --off-heap-dir} path (#115): fold the whole {@code --immutabledb} from genesis into
   * a memory-mapped {@link OffHeapIndex} (bounded heap, all eras via {@link MultiEraBlockDecoder}),
   * then serve every interop surface from it. No live follow / rollback — the settled store is the
   * source, so this is the genesis-scale historical/analytics index. {@code --off-heap-capacity}
   * sizes the (sparse) maps for the expected output count.
   */
  private static void runOffHeapFromGenesis(Map<String, String> opts) throws Exception {
    String dbPath = opts.get("--immutabledb");
    if (dbPath == null) {
      System.out.println(
          "[bean-index] --off-heap-dir needs --immutabledb (the settled store to fold from"
              + " genesis)");
      return;
    }
    String dir = opts.get("--off-heap-dir");
    long capacity = Long.parseLong(opts.getOrDefault("--off-heap-capacity", "20000000"));
    ImmutableDb db = new ImmutableDb(Path.of(dbPath));
    OffHeapIndex index = new OffHeapIndex(Path.of(dir), capacity);
    System.out.println(
        "[bean-index] off-heap from-genesis fold → " + dir + " (capacity " + capacity + ")");
    long applied = ImmutableDbBackfill.run(db, index::apply, MultiEraBlockDecoder.allEras(), null);
    System.out.println("[bean-index] backfill done (" + applied + " blocks); compacting LSM runs…");
    long compactStart = System.nanoTime();
    index.compact(); // collapse each map's runs to one sorted run for fast serving (ADR-0025)
    System.out.printf(
        "[bean-index] compaction done in %.1f min%n", (System.nanoTime() - compactStart) / 60e9);
    System.out.println(
        "[bean-index] folded "
            + applied
            + " blocks off-heap; matches="
            + index.matchCount()
            + "; tip="
            + index.tip());
    System.out.print(index.memoryReport().format()); // the from-genesis profiling data (ADR-0021)

    serveOffHeap(index, db, opts);
  }

  /** Reopen an already-built off-heap index (#157) and serve it — no fold, no rebuild. */
  private static void runOffHeapServe(Map<String, String> opts) throws Exception {
    String dir = opts.get("--off-heap-serve");
    String dbPath = opts.get("--immutabledb");
    if (dbPath == null) {
      System.out.println("[bean-index] --off-heap-serve needs --immutabledb (for block queries)");
      return;
    }
    ImmutableDb db = new ImmutableDb(Path.of(dbPath));
    OffHeapIndex index = OffHeapIndex.openExisting(Path.of(dir));
    System.out.println(
        "[bean-index] reopened off-heap index "
            + dir
            + "; matches="
            + index.matchCount()
            + "; tip="
            + index.tip());
    serveOffHeap(index, db, opts);
  }

  /** Serve every interop surface (Kupo/Ogmios/UtxoRPC/Rich) from an off-heap index until killed. */
  private static void serveOffHeap(OffHeapIndex index, ImmutableDb db, Map<String, String> opts)
      throws Exception {
    BlockStore blockStore = new ImmutableDbBlockStore(db);
    Servers servers =
        Servers.start(
            index,
            blockStore,
            submitterFor(opts),
            new Ports(
                port(opts, "--kupo-port", 1442),
                port(opts, "--ogmios-port", 1337),
                port(opts, "--ogmios-ws-port", 1338),
                port(opts, "--utxorpc-port", 50051),
                port(opts, "--rich-port", 1443)),
            null);
    System.out.println("[bean-index] serving off-heap index (Kupo/Ogmios/UtxoRPC/Rich)");
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  try {
                    servers.close();
                    index.close();
                    db.close();
                  } catch (Exception ignored) {
                    // best-effort shutdown
                  }
                }));
    new java.util.concurrent.CountDownLatch(1).await(); // serve until interrupted
  }

  /**
   * Start a long-running live-follow thread (reconnect with backoff), or null if no relay
   * configured.
   */
  private static Thread liveFollow(
      Map<String, String> opts, IndexIngestor ingestor, InMemoryBlockStore tipBlocks) {
    String host = opts.get("--relay-host");
    if (host == null) {
      return null;
    }
    int relayPort = port(opts, "--relay-port", 3001);
    long magic = (long) port(opts, "--relay-magic", 2);
    Thread t =
        Thread.ofVirtual()
            .name("bean-index-follow")
            .start(
                () -> {
                  while (!Thread.currentThread().isInterrupted()) {
                    try {
                      // A large bound per pass; runOnce returns at end-of-batch, then we reconnect.
                      // tipBlocks (nullable) retains followed blocks for the Ogmios firehose.
                      new ChainSyncFollower(
                              ingestor,
                              new N2nBlockSource(host, relayPort, magic, 100_000, tipBlocks))
                          .runOnce();
                    } catch (Exception e) {
                      System.out.println("[bean-index] follow error (retrying): " + e.getMessage());
                    }
                    try {
                      Thread.sleep(2_000); // backoff between passes / after an error
                    } catch (InterruptedException ie) {
                      Thread.currentThread().interrupt();
                    }
                  }
                });
    System.out.println(
        "[bean-index] following " + host + ":" + relayPort + " (magic " + magic + ")");
    return t;
  }

  /**
   * The started interop servers — a single {@link AutoCloseable} holder for the entrypoint + tests.
   */
  public record Servers(
      KupoHttpServer kupo,
      OgmiosServer ogmios,
      OgmiosWebSocketServer ogmiosWs,
      UtxoRpcServer utxorpc,
      RichHttpServer rich,
      int kupoPort,
      int ogmiosPort,
      int ogmiosWsPort,
      int utxorpcPort,
      int richPort)
      implements AutoCloseable {

    /** Wire + start all surfaces; ports may be 0 for ephemeral (tests). */
    public static Servers start(
        QueryIndex index, BlockStore blockStore, TxSubmitter submitter, Ports ports)
        throws IOException {
      return start(index, blockStore, submitter, ports, null);
    }

    /**
     * As above, with a historical {@link HandleIndex} for the rich API's {@code /handle?at_slot}.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex)
        throws IOException {
      return start(index, blockStore, submitter, ports, handleIndex, null);
    }

    /**
     * As above, with optional confirmed DEX trackers for the rich API's {@code /dex/*} routes.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        DexApi dexApi)
        throws IOException {
      KupoHttpServer kupo = new KupoHttpServer(index);
      OgmiosServer ogmios = new OgmiosServer(index, null, submitter);
      OgmiosWebSocketServer ogmiosWs =
          new OgmiosWebSocketServer(index, null, submitter, blockStore);
      UtxoRpcServer utxorpc = new UtxoRpcServer(index, blockStore);
      RichHttpServer rich = new RichHttpServer(index, handleIndex, dexApi);
      return new Servers(
          kupo,
          ogmios,
          ogmiosWs,
          utxorpc,
          rich,
          kupo.start(ports.kupo()),
          ogmios.start(ports.ogmios()),
          ogmiosWs.start(ports.ogmiosWs()),
          utxorpc.start(ports.utxorpc()),
          rich.start(ports.rich()));
    }

    public String describe() {
      return "serving Kupo http://127.0.0.1:"
          + kupoPort
          + ", Ogmios JSON-RPC :"
          + ogmiosPort
          + " (+ WebSocket firehose :"
          + ogmiosWsPort
          + "), UtxoRPC (Connect JSON+proto) :"
          + utxorpcPort
          + ", rich entity API http://127.0.0.1:"
          + richPort;
    }

    @Override
    public void close() {
      kupo.close();
      ogmios.close();
      ogmiosWs.close();
      utxorpc.close();
      rich.close();
    }
  }

  /** The five surface ports (0 = ephemeral). */
  public record Ports(int kupo, int ogmios, int ogmiosWs, int utxorpc, int rich) {}

  private static Map<String, String> parse(String[] args) {
    Map<String, String> opts = new HashMap<>();
    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (eq > 0) {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else {
        opts.put(arg, "");
      }
    }
    return opts;
  }

  private static int port(Map<String, String> opts, String key, int dflt) {
    String v = opts.get(key);
    return v == null || v.isEmpty() ? dflt : Integer.parseInt(v);
  }

  /** Address network id for the compact ada-only snapshot addresses: 1 for mainnet, else 0. */
  private static int networkId(String network) {
    return "mainnet".equalsIgnoreCase(network) ? 1 : 0; // preview / preprod / testnet
  }
}

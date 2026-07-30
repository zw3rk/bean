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
import com.zw3rk.bean.index.anchor.AnchorFeed;
import com.zw3rk.bean.index.anchor.AnchorMetadataParser;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.AnchorRetryJob;
import com.zw3rk.bean.index.anchor.ClickHouseAnchorSink;
import com.zw3rk.bean.index.anchor.ClickHouseFailedAnchorSource;
import com.zw3rk.bean.index.anchor.FsBlobStore;
import com.zw3rk.bean.index.anchor.JsonlAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import com.zw3rk.bean.index.backend.BackendFactory;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.LsmBackendFactory;
import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.ProjectionSeed;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.backend.SnapshotBackendFactory;
import com.zw3rk.bean.index.backfill.ClickHouseClient;
import com.zw3rk.bean.index.cnt.Cip26TokenRegistrySource;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.http.CardanoscanHttpServer;
import com.zw3rk.bean.index.http.DexApi;
import com.zw3rk.bean.index.http.HttpReply;
import com.zw3rk.bean.index.http.JdkHttpTransport;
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
import com.zw3rk.bean.index.leios.InMemoryLeiosIndex;
import com.zw3rk.bean.index.leios.LeiosChainProjector;
import com.zw3rk.bean.index.leios.LeiosEbFollower;
import com.zw3rk.bean.index.leios.LeiosFollower;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.index.leios.RocksDbLeiosIndex;
import com.zw3rk.bean.index.node.N2cClient;
import com.zw3rk.bean.index.node.TxSubmitter;
import com.zw3rk.bean.index.utxorpc.UtxoRpcServer;
import com.zw3rk.bean.ledger.conway.api.LedgerRegistrySnapshotProjection;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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

  /**
   * The network max lovelace supply (Preview / Preprod / Mainnet) — the circulation denominator.
   */
  private static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  public static void main(String[] args) throws Exception {
    long startupStarted = System.nanoTime();
    Map<String, String> opts = parse(args);
    normalizeBackendOptions(opts);

    if ("lsm".equals(opts.get("--backend")) && opts.containsKey("--build")) {
      runLsmBuild(opts);
      return;
    }
    if ("rocksdb".equals(opts.get("--backend"))
        && opts.containsKey("--rocksdb-repair-projections")) {
      runRocksDbProjectionRepair(opts);
      return;
    }

    String network = opts.getOrDefault("--network", "preview");
    BackendFactory backendFactory = backendFactory(opts.get("--backend"));
    ChainEventBus archiveBus = new ChainEventBus();
    long backendOpenStarted = System.nanoTime();
    try (IndexBackend backend = backendFactory.open(opts);
        RuntimeLeios leios = assembleRuntimeLeios(opts, archiveBus)) {
      System.out.printf(
          Locale.ROOT,
          "[bean-index] backend open complete in %.1fms%n",
          elapsedMillis(backendOpenStarted));
      LiveIndex index = backend.liveIndex();
      ProjectionSeed projectionSeed = backend.projections();
      IndexIngestor ingestor = new IndexIngestor(index, archiveBus);

      long projectionAssemblyStarted = System.nanoTime();
      RuntimeProjections projections =
          assembleRuntimeProjections(opts, archiveBus, index, network, projectionSeed);
      System.out.printf(
          Locale.ROOT,
          "[bean-index] runtime projection assembly complete in %.1fms%n",
          elapsedMillis(projectionAssemblyStarted));
      System.out.println("[bean-index] " + leios.describe());

      String dbPath = opts.get("--immutabledb");
      withSettledReader(
          dbPath,
          db -> {
            BlockStore blockStore = backend.blockStore();
            if (db != null) {
              // Bootstrap accounting catch-up (§W2c): a persisted index already at tip T is ahead
              // of the
              // freshly genesis/snapshot-seeded accounting projection. Fold the settled store into
              // the
              // accounting projection from its seed point up to T, then checkpoint at T — BEFORE
              // the main
              // backfill (which resumes after index.tip()==T and carries accounting past T via the
              // bus).
              // Paid once: the next restart restores the checkpoint instead of re-folding.
              catchUpAccounting(opts, db, index, projections);
              ImmutableDbBackfill.BlockDecoder decoder =
                  opts.containsKey("--from-genesis")
                      ? MultiEraBlockDecoder.allEras()
                      : ImmutableDbBackfill.conway();
              long backfillStarted = System.nanoTime();
              long applied =
                  ImmutableDbBackfill.run(db, ingestor, decoder, index.tip().orElse(null));
              ingestor.finishBackfill();
              blockStore = new ImmutableDbBlockStore(db);
              System.out.printf(
                  Locale.ROOT,
                  "[bean-index] backfilled %d blocks in %.1fms; tip=%s%n",
                  applied,
                  elapsedMillis(backfillStarted),
                  index.tip());
              persistRuntimeProjections(opts, index, network, projections);
              projections.enableAnchorArchive();
              if (opts.containsKey("--mem-report") && index instanceof InMemoryIndex memoryIndex) {
                System.out.print(memoryIndex.memoryReport().format());
              }
            } else if (index.tip().isEmpty()) {
              System.out.println(
                  "[bean-index] no backend seed/--immutabledb given; serving an empty index");
            }

            InMemoryBlockStore tipBlocks = null;
            AutoCloseable tipBlockRollbackSubscription = null;
            if (opts.get("--relay-host") != null) {
              tipBlocks = new InMemoryBlockStore(10_000);
              tipBlockRollbackSubscription = subscribeTipBlockRollback(archiveBus, tipBlocks);
              blockStore =
                  blockStore == null ? tipBlocks : new CompositeBlockStore(blockStore, tipBlocks);
            }

            TxSubmitter submitter = submitterFor(opts);
            // Opt-in off-chain CIP-26 token-registry enrichment (task #79):
            // --token-registry=<mirror-dir|url>
            // wires a signature-verifying source for the asset metadata's ticker/decimals/logo/url;
            // absent,
            // the build stays deterministic + network-free (NONE). A mirror-dir keeps lookups
            // egress-free
            // (the host syncs the registry clone out of band); a URL uses an SSRF-guarded metadata
            // server.
            OffChainTokenMetadataSource offChain = OffChainTokenMetadataSource.NONE;
            String tokenRegistry = opts.get("--token-registry");
            if (tokenRegistry != null && !tokenRegistry.isBlank()) {
              offChain = Cip26TokenRegistrySource.fromConfig(tokenRegistry);
              System.out.printf(
                  Locale.ROOT, "[bean-index] off-chain CIP-26 token registry: %s%n", tokenRegistry);
            }
            long serverStarted = System.nanoTime();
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
                        port(opts, "--rich-port", 1443),
                        port(opts, "--cardanoscan-port", 1444),
                        opts.getOrDefault("--bind-host", ""),
                        opts.containsKey("--legacy-http"),
                        opts.containsKey("--public-bind")),
                    projections.handleIndex(),
                    projections.ledgerProjection(),
                    projections.dexApi(),
                    "mainnet".equalsIgnoreCase(network) ? 1 : 0,
                    EpochSlots.forNetwork(network),
                    projections.accounting(),
                    projections.accountingHistory(),
                    leios.index(),
                    projections::projectionApisReady,
                    projections.txMetadata(),
                    projections.assetMetadata(),
                    offChain);
            System.out.printf(
                Locale.ROOT,
                "[bean-index] API serving ready in %.1fms; startup total %.1fms%n",
                elapsedMillis(serverStarted),
                elapsedMillis(startupStarted));
            AutoCloseable projectionCheckpointSubscription =
                subscribeRuntimeProjectionCheckpoints(
                    opts, archiveBus, index, network, projections);
            leios.startFollower();

            Thread follow = liveFollow(opts, ingestor, tipBlocks);
            // ADR-0036: the bounded, non-destructive UNFETCHABLE/MISMATCH re-resolution pass(es) —
            // a one-shot recovery trigger and/or a periodic low-cadence self-heal. Reads the failed
            // set
            // from ClickHouse (not the projection) and re-archives through the same sink. No-op
            // unless a
            // retry flag is set.
            startAnchorRetry(opts, network);
            // ADR-0039 §5.2: the node-side RocksDB checkpoint trigger (off by default). Only bound
            // when
            // --backend=rocksdb (index is a RocksDbIndex) and --rocksdb-checkpoint-admin-port is
            // set — it
            // lets the offline export freeze a tip-aligned snapshot to diff byte-for-byte against
            // the
            // LSM.
            AutoCloseable checkpointAdmin = maybeStartCheckpointAdmin(opts, index);
            SettledBlockReader dbToClose = db;
            AutoCloseable tipBlockRollbackSubscriptionToClose = tipBlockRollbackSubscription;
            AutoCloseable projectionCheckpointSubscriptionToClose =
                projectionCheckpointSubscription;
            AutoCloseable checkpointAdminToClose = checkpointAdmin;
            Runtime.getRuntime()
                .addShutdownHook(
                    new Thread(
                        () -> {
                          stopIngest(follow, ingestor);
                          if (checkpointAdminToClose != null) {
                            try {
                              checkpointAdminToClose.close();
                            } catch (Exception ignored) {
                              // shutting down
                            }
                          }
                          if (projectionCheckpointSubscriptionToClose != null) {
                            try {
                              projectionCheckpointSubscriptionToClose.close();
                            } catch (Exception e) {
                              System.err.println(
                                  "[bean-index] WARNING: failed to close projection checkpointing: "
                                      + e.getMessage());
                            }
                          }
                          if (tipBlockRollbackSubscriptionToClose != null) {
                            try {
                              tipBlockRollbackSubscriptionToClose.close();
                            } catch (Exception ignored) {
                              // shutting down
                            }
                          }
                          servers.close();
                          try {
                            persistRuntimeProjections(opts, index, network, projections);
                          } catch (Exception e) {
                            System.err.println(
                                "[bean-index] WARNING: failed to persist projection bundle: "
                                    + e.getMessage());
                          }
                          try {
                            leios.close();
                          } catch (Exception ignored) {
                            // shutting down
                          }
                          if (dbToClose != null) {
                            try {
                              dbToClose.close();
                            } catch (Exception ignored) {
                              // shutting down
                            }
                          }
                          try {
                            backend.close();
                          } catch (Exception ignored) {
                            // shutting down
                          }
                        }));

            System.out.println(
                "[bean-index] backend="
                    + backend.capabilities().name()
                    + "; settledTip="
                    + backend.settledTip()
                    + "; projections="
                    + (backend.projections().complete() ? "seeded" : "empty/degraded"));
            System.out.println("[bean-index] " + servers.describe());
            System.out.println(
                "[bean-index] submitTransaction "
                    + (submitter == null
                        ? "disabled (set --n2c-socket=… to enable)"
                        : "→ N2C LocalTxSubmission")
                    + "; live N2N follow "
                    + (follow == null ? "off (set --relay-host=… to enable)" : "on"));
            Thread.currentThread().join();
          });
    }
  }

  @FunctionalInterface
  interface SettledReaderRuntime {
    void run(SettledBlockReader reader) throws Exception;
  }

  static void withSettledReader(String path, SettledReaderRuntime runtime) throws Exception {
    if (path == null) {
      runtime.run(null);
      return;
    }
    try (SettledBlockReader reader = SettledBlockReader.open(Path.of(path))) {
      runtime.run(reader);
    }
  }

  /**
   * Optionally bind the node-side RocksDB checkpoint admin (ADR-0039 §5.2). It is bound <b>only</b>
   * when the live index is a {@link RocksDbIndex} <em>and</em> {@code
   * --rocksdb-checkpoint-admin-port=<port>} is set — off by default. The snapshot base dir is
   * {@code --rocksdb-checkpoint-dir} (else a temp subdir). Returns an {@link AutoCloseable} that
   * stops the transport, or {@code null} when unbound.
   */
  private static AutoCloseable maybeStartCheckpointAdmin(
      Map<String, String> opts, LiveIndex index) {
    if (!opts.containsKey("--rocksdb-checkpoint-admin-port")
        || !(index instanceof RocksDbIndex rocks)) {
      return null;
    }
    int adminPort = port(opts, "--rocksdb-checkpoint-admin-port", 0);
    Path baseDir =
        Path.of(
            opts.getOrDefault(
                "--rocksdb-checkpoint-dir",
                System.getProperty("java.io.tmpdir") + "/bean-index-checkpoints"));
    RocksDbCheckpointAdmin admin = new RocksDbCheckpointAdmin(rocks, baseDir);
    JdkHttpTransport transport = new JdkHttpTransport();
    // INDEX-4: the checkpoint admin creates on-disk snapshots and returns their FS path (a
    // disk-fill primitive), so it must never land on the wildcard bind by default — resolve it to
    // loopback unless the operator explicitly opts in with --public-bind.
    String adminBind =
        resolveBindHost(opts.getOrDefault("--bind-host", ""), opts.containsKey("--public-bind"));
    int bound =
        transport.start(
            adminPort,
            adminBind,
            admin.route(),
            t -> HttpReply.json(500, "{\"error\":\"checkpoint admin failure\"}"));
    System.out.println(
        "[bean-index] RocksDB checkpoint admin on "
            + adminBind
            + ":"
            + bound
            + " (POST "
            + RocksDbCheckpointAdmin.PATH
            + "; snapshots → "
            + baseDir
            + ")");
    return transport;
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

  static void normalizeBackendOptions(Map<String, String> opts) {
    if (opts.containsKey("--off-heap-serve")) {
      System.out.println(
          "[bean-index] WARNING: --off-heap-serve is deprecated; use"
              + " --backend=lsm --lsm-dir=<dir>");
      opts.putIfAbsent("--backend", "lsm");
      opts.putIfAbsent("--lsm-dir", opts.get("--off-heap-serve"));
      opts.putIfAbsent("--allow-missing-projections", "");
    }
    if (opts.containsKey("--off-heap-dir")) {
      System.out.println(
          "[bean-index] WARNING: --off-heap-dir is deprecated; use"
              + " --backend=lsm --build --lsm-dir=<dir>");
      opts.putIfAbsent("--backend", "lsm");
      opts.putIfAbsent("--lsm-dir", opts.get("--off-heap-dir"));
      opts.putIfAbsent("--build", "");
    }
    if (opts.containsKey("--snapshot") && !opts.containsKey("--backend")) {
      System.out.println(
          "[bean-index] WARNING: --snapshot now selects --backend=snapshot implicitly");
      opts.put("--backend", "snapshot");
    }
    opts.putIfAbsent("--backend", "snapshot");
  }

  static BackendFactory backendFactory(String backend) {
    return switch (backend) {
      case "snapshot" -> new SnapshotBackendFactory();
      case "lsm" -> new LsmBackendFactory();
      case "rocksdb" -> new RocksDbBackendFactory();
      default -> throw new IllegalArgumentException("unsupported --backend=" + backend);
    };
  }

  public record RuntimeProjections(
      HandleIndex handleIndex,
      DexPoolTracker dexPools,
      DexTradeTracker dexTrades,
      LedgerProjection ledgerProjection,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory accountingHistory,
      DexApi dexApi,
      AnchorArchiveRuntime anchorArchive,
      // Per-tx auxiliary-data (metadata) index backing the cardanoscan transaction.metadata field.
      // Also not persisted (re-folded from the tail on start), so not part of the snapshot bundle.
      TxMetadataProjection txMetadata,
      // Per-asset on-chain CIP-25 metadata index backing the cardanoscan asset.metadata field.
      // Also not persisted (re-folded from the tail on start), so not part of the snapshot bundle.
      AssetMetadataProjection assetMetadata,
      // Bootstrap catch-up plan (§W2c): fold the accounting projection over the settled store up to
      // the persisted index tip when it was seeded ahead-of-index. NONE for the non-persistent /
      // checkpoint-restored / unseeded cases. Consumed once, before the main backfill, in main().
      AccountingCatchupPlan accountingCatchup,
      // Mutable readiness flag for the projection-backed APIs (DEX, ledger, historical handle):
      // starts per the backend seed and can be flipped closed at runtime on projection rollback
      // drift, so the servers (holding a BooleanSupplier view of it) fail closed with 503.
      AtomicBoolean projectionApisReadyFlag) {
    ProjectionBundleStore.Bundle snapshotBundle() {
      return new ProjectionBundleStore.Bundle(
          handleIndex.snapshot(),
          dexPools.snapshot(),
          dexTrades.snapshot(),
          ledgerProjection.snapshot());
    }

    void enableAnchorArchive() {
      anchorArchive.enable();
    }

    public boolean projectionApisReady() {
      return projectionApisReadyFlag.get();
    }

    void markProjectionApisNotReady() {
      projectionApisReadyFlag.set(false);
    }

    void markProjectionApisReady() {
      projectionApisReadyFlag.set(true);
    }

    void restore(ProjectionBundleStore.Bundle bundle) {
      handleIndex.restore(bundle.handles());
      dexPools.restore(bundle.dexPools());
      dexTrades.restore(bundle.dexTrades());
      ledgerProjection.restore(bundle.ledger());
    }
  }

  record RuntimeLeios(
      LeiosIndex index,
      String storeBackend,
      Path storeDir,
      long retentionSlots,
      String relayHost,
      int relayPort,
      long relayMagic,
      LeiosFollower follower,
      AutoCloseable chainProjection,
      AtomicBoolean closed)
      implements AutoCloseable {

    RuntimeLeios(
        LeiosIndex index,
        String storeBackend,
        Path storeDir,
        long retentionSlots,
        String relayHost,
        int relayPort,
        long relayMagic,
        LeiosFollower follower,
        AutoCloseable chainProjection) {
      this(
          index,
          storeBackend,
          storeDir,
          retentionSlots,
          relayHost,
          relayPort,
          relayMagic,
          follower,
          chainProjection,
          new AtomicBoolean());
    }

    static RuntimeLeios disabled() {
      return new RuntimeLeios(null, "disabled", null, 0, null, 0, 0, null, null);
    }

    boolean enabled() {
      return index != null;
    }

    boolean followerConfigured() {
      return follower != null;
    }

    String describe() {
      if (!enabled()) {
        return "Leios disabled (set --leios to enable APIs/store)";
      }
      String store =
          storeDir == null ? storeBackend : storeBackend + " dir=" + storeDir.toAbsolutePath();
      String follower =
          followerConfigured()
              ? "configured " + relayHost + ":" + relayPort + " magic=" + relayMagic
              : "off";
      return "Leios enabled; store="
          + store
          + "; retentionSlots="
          + retentionSlots
          + "; follower="
          + follower
          + "; APIs=on";
    }

    void startFollower() {
      if (follower != null) {
        follower.start();
        System.out.println(
            "[bean-index] Leios follower started "
                + relayHost
                + ":"
                + relayPort
                + " (magic "
                + relayMagic
                + ")");
      }
    }

    @Override
    public void close() throws Exception {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      if (follower != null) {
        follower.close();
      }
      if (chainProjection != null) {
        chainProjection.close();
      }
      if (index != null) {
        index.close();
      }
    }
  }

  static RuntimeLeios assembleRuntimeLeios(Map<String, String> opts) throws IOException {
    return assembleRuntimeLeios(opts, null);
  }

  static RuntimeLeios assembleRuntimeLeios(Map<String, String> opts, ChainEventBus archiveBus)
      throws IOException {
    if (!opts.containsKey("--leios")) {
      return RuntimeLeios.disabled();
    }
    long retentionSlots = longOption(opts, "--leios-retention-slots", 0);
    if (retentionSlots < 0) {
      throw new IllegalArgumentException(
          "--leios-retention-slots must be non-negative: " + retentionSlots);
    }
    String relayHost = opts.get("--leios-relay-host");
    int relayPort = port(opts, "--leios-relay-port", 3001);
    long relayMagic = longOption(opts, "--leios-relay-magic", 2);
    String store = opts.getOrDefault("--leios-store", "rocksdb");
    LeiosIndex index;
    Path storeDir;
    String storeBackend;
    // This assembly wires the CIP-wire follower (LeiosEbFollower over the standardized Leios wire).
    // The unwired demo-wire bridge/follower prototype was retired; any future demo observation path
    // must consume the supported LeiosObservationSession instead of private demo-wire records.
    LeiosEbFollower follower;
    return switch (store) {
      case "memory" -> {
        index = new InMemoryLeiosIndex();
        storeDir = null;
        storeBackend = "memory";
        follower =
            relayHost == null
                ? null
                : new LeiosEbFollower(index, relayHost, relayPort, relayMagic, retentionSlots);
        yield new RuntimeLeios(
            index,
            storeBackend,
            storeDir,
            retentionSlots,
            relayHost,
            relayPort,
            relayMagic,
            follower,
            subscribeLeiosProjection(archiveBus, index));
      }
      case "rocksdb" -> {
        String dir = opts.get("--leios-dir");
        if (dir == null || dir.isBlank()) {
          throw new IllegalArgumentException("--leios-store=rocksdb requires --leios-dir=<dir>");
        }
        storeDir = Path.of(dir);
        index = RocksDbLeiosIndex.open(storeDir);
        storeBackend = "rocksdb(schema=" + RocksDbLeiosIndex.SCHEMA_VERSION + ")";
        follower =
            relayHost == null
                ? null
                : new LeiosEbFollower(index, relayHost, relayPort, relayMagic, retentionSlots);
        yield new RuntimeLeios(
            index,
            storeBackend,
            storeDir,
            retentionSlots,
            relayHost,
            relayPort,
            relayMagic,
            follower,
            subscribeLeiosProjection(archiveBus, index));
      }
      default -> throw new IllegalArgumentException("unsupported --leios-store=" + store);
    };
  }

  private static AutoCloseable subscribeLeiosProjection(
      ChainEventBus archiveBus, LeiosIndex index) {
    return archiveBus == null ? null : LeiosChainProjector.subscribe(archiveBus, index);
  }

  public static RuntimeProjections assembleRuntimeProjections(
      Map<String, String> opts,
      ChainEventBus archiveBus,
      LiveIndex index,
      String network,
      ProjectionSeed projectionSeed)
      throws IOException {
    HandleIndex handleIndex = new HandleIndex();
    projectionSeed.bundle().ifPresent(bundle -> handleIndex.restore(bundle.handles()));
    subscribeHandleIndex(archiveBus, handleIndex);
    seedHandleIndexFromSnapshot(opts, handleIndex, index);

    DexRegistry dexRegistry = DexRegistry.forNetwork(network);
    DexPoolTracker dexPools =
        new DexPoolTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index);
    List<DexTransactionContextTradeDecoder> contextTradeDecoders = contextTradeDecoders(opts);
    DexTradeTracker dexTrades =
        new DexTradeTracker(
            dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index, contextTradeDecoders);
    projectionSeed
        .bundle()
        .ifPresent(
            bundle -> {
              dexPools.restore(bundle.dexPools());
              dexTrades.restore(bundle.dexTrades());
            });
    dexPools.subscribe(archiveBus);
    dexTrades.subscribe(archiveBus);

    LedgerProjection ledgerProjection = new LedgerProjection();
    projectionSeed.bundle().ifPresent(bundle -> ledgerProjection.restore(bundle.ledger()));
    AnchorArchiveRuntime anchorArchive =
        wireLedgerAndAnchorProjection(opts, archiveBus, ledgerProjection, index, network);

    // The provider is the one accounting fold. The index wrapper owns only history, withdrawals,
    // and owner-neutral HTTP reshaping.
    AccountingWiring accounting = wireAccountingProjection(opts, archiveBus, network, index);

    // The per-tx auxiliary-data (metadata) index backing the cardanoscan transaction.metadata
    // field.
    // bean-index otherwise knows only a tx's metadata labels by slot; this folds the whole label
    // map
    // per txId off the same bus (rollback-aware). Not persisted — it re-folds the tail on start.
    TxMetadataProjection txMetadata = wireTxMetadataProjection(archiveBus);

    // The per-asset on-chain CIP-25 metadata index backing the cardanoscan asset.metadata field. It
    // folds the label-721 metadata of minting txs off the same bus (rollback-aware). Not persisted.
    AssetMetadataProjection assetMetadata = wireAssetMetadataProjection(archiveBus);

    return new RuntimeProjections(
        handleIndex,
        dexPools,
        dexTrades,
        ledgerProjection,
        accounting.projection(),
        accounting.history(),
        new DexApi(dexPools, dexTrades),
        anchorArchive,
        txMetadata,
        assetMetadata,
        accounting.catchup(),
        new AtomicBoolean(projectionApisReady(opts, projectionSeed, index)));
  }

  /**
   * Build the governance vote-delegation tracker and subscribe it to the ingest bus (both the
   * live-follow and backfill paths publish there), mirroring the ledger projection's rollback
   * handling. A fold/rollback error disables it rather than crashing ingest (the DRep voting-power
   * field then falls back to its null stub).
   */
  private static TxMetadataProjection wireTxMetadataProjection(ChainEventBus bus) {
    TxMetadataProjection projection = new TxMetadataProjection();
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward f -> projection.apply(f.block());
              case ChainEvent.RollBackward b -> projection.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> projection.rollbackToOrigin();
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println("[bean-index] per-tx metadata index disabled: " + e);
          }
        });
    return projection;
  }

  /**
   * Build the per-asset on-chain CIP-25 metadata index and subscribe it to the ingest bus (both the
   * live-follow and backfill paths publish there), mirroring the ledger projection's rollback
   * handling. A fold/rollback error disables it rather than crashing ingest (the asset {@code
   * metadata} field then falls back to the live CIP-68 datum path / null).
   */
  private static AssetMetadataProjection wireAssetMetadataProjection(ChainEventBus bus) {
    AssetMetadataProjection projection = new AssetMetadataProjection();
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward f -> projection.apply(f.block());
              case ChainEvent.RollBackward b -> projection.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> projection.rollbackToOrigin();
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println("[bean-index] per-asset CIP-25 metadata index disabled: " + e);
          }
        });
    return projection;
  }

  /**
   * The wired accounting projection, its per-epoch history-retention store, the snapshot's
   * optimal-pool-count (k) for saturation, and the bootstrap catch-up plan (§W2c) — whether the
   * freshly-seeded projection must be folded forward to a persisted index tip and, if so, from
   * which seed point.
   */
  private record AccountingWiring(
      LedgerAccountingProjection projection,
      LedgerAccountingHistory history,
      AccountingCatchupPlan catchup) {}

  /**
   * Whether a seeded/restored accounting projection needs the bootstrap catch-up (plan §W2c) and,
   * if so, the point to fold from ({@code resumeAfter == null} = origin, the genesis seed; a
   * snapshot point for a snapshot seed; or the provider checkpoint tip for a lagging restore).
   * {@link #NONE} means no catch-up: accounting is unavailable, a seed already matches the index,
   * or a provider checkpoint already sits at the index tip. Provider checkpoints are opaque and
   * complete; no bean-index completeness flags or stake-rebuild modes survive this boundary.
   */
  public record AccountingCatchupPlan(boolean needed, IndexPoint resumeAfter) {
    static final AccountingCatchupPlan NONE = new AccountingCatchupPlan(false, null);
  }

  private static AccountingWiring wireAccountingProjection(
      Map<String, String> options, ChainEventBus bus, String network, LiveIndex index)
      throws IOException {
    int historyEpochs =
        Integer.parseInt(
            options.getOrDefault(
                "--history-epochs", Integer.toString(LedgerAccountingHistory.DEFAULT_MAX_EPOCHS)));
    int rewardEpochs =
        Integer.parseInt(
            options.getOrDefault(
                "--history-reward-epochs",
                Integer.toString(LedgerAccountingHistory.DEFAULT_MAX_REWARD_EPOCHS)));
    LedgerAccountingHistory history = new LedgerAccountingHistory(historyEpochs, rewardEpochs);
    WithdrawalTracker withdrawals = new WithdrawalTracker();

    Optional<AccountingGenesisContext> loadedContext =
        AccountingGenesisContext.load(options, network, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    if (loadedContext.isEmpty()) {
      System.err.println(
          "[bean-index] ledger accounting unavailable: supply all four genesis documents");
      return new AccountingWiring(
          LedgerAccountingProjection.unavailable()
              .retainHistoryIn(history)
              .withWithdrawalTracker(withdrawals),
          history,
          AccountingCatchupPlan.NONE);
    }

    AccountingGenesisContext context = loadedContext.orElseThrow();
    AccountingProviderBootstrap.Result bootstrap =
        AccountingProviderBootstrap.choose(
            options, network, index, context, accountingCheckpointDir(options));
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
                bootstrap.provider(), context::epochOf, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH)
            .retainHistoryIn(history)
            .withWithdrawalTracker(withdrawals)
            .withEpochTime(context.epochTime());
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward forward -> accounting.apply(forward.block());
              case ChainEvent.RollBackward backward -> accounting.rollbackTo(backward.target());
              case ChainEvent.RollBackwardToOrigin ignored -> accounting.rollbackToOrigin();
            }
          } catch (RuntimeException failure) {
            healthy.set(false);
            accounting.markDegraded("accounting bus fold failed: " + failure);
            System.err.println(
                "[bean-index] ledger accounting disabled after provider fold failure: " + failure);
          }
        });
    System.out.println("[bean-index] ledger accounting bootstrap: " + bootstrap.source());
    AccountingCatchupPlan catchup =
        bootstrap.catchupNeeded()
            ? new AccountingCatchupPlan(true, bootstrap.resumeAfter())
            : AccountingCatchupPlan.NONE;
    return new AccountingWiring(accounting, history, catchup);
  }

  private static Optional<Path> accountingCheckpointDir(Map<String, String> opts) {
    String backend = opts.get("--backend");
    if ("rocksdb".equals(backend)) {
      String dir = opts.get("--rocksdb-dir");
      return dir == null
          ? Optional.empty()
          : Optional.of(Path.of(dir).resolve(RocksDbBackendFactory.PROJECTIONS_DIR));
    }
    if ("lsm".equals(backend)) {
      String dir = opts.get("--lsm-dir");
      return dir == null
          ? Optional.empty()
          : Optional.of(Path.of(dir).resolve(LsmBackendFactory.PROJECTIONS_DIR));
    }
    return Optional.empty();
  }

  /**
   * Run the accounting bootstrap catch-up (§W2c) when the wiring flagged it: fold {@code db} into
   * the accounting projection from its seed point up to the persisted index tip {@code T}, then
   * checkpoint the settled accounting state at {@code T}. Delegates to {@link
   * AccountingBootstrapCatchup} with the all-era decoder (so the reward calc gets the block
   * issuer); a no-op when there is no plan, no persisted tip, or the projection is already caught
   * up. Logs the fold (it can be the whole history — {@link ImmutableDbBackfill} logs progress
   * within it).
   */
  private static void catchUpAccounting(
      Map<String, String> opts,
      SettledBlockReader db,
      LiveIndex index,
      RuntimeProjections projections)
      throws IOException {
    // The all-era decoder carries the block issuer the reward calc needs (like the LSM build path).
    catchUpAccounting(opts, db, index, projections, MultiEraBlockDecoder.allEras());
  }

  /**
   * As {@link #catchUpAccounting(Map, SettledBlockReader, LiveIndex, RuntimeProjections)} but with
   * an injectable {@code decoder} — the production caller passes {@code
   * MultiEraBlockDecoder.allEras()}; tests inject a synthetic decoder to drive a hand-verifiable
   * settled history. Uses the production relay source ({@link #relayGapSource}) for stage&nbsp;2.
   */
  public static void catchUpAccounting(
      Map<String, String> opts,
      SettledBlockReader db,
      LiveIndex index,
      RuntimeProjections projections,
      ImmutableDbBackfill.BlockDecoder decoder)
      throws IOException {
    catchUpAccounting(opts, db, index, projections, decoder, relayGapSource(opts));
  }

  /**
   * As the {@code decoder} overload but with an injectable relay {@code source} for stage&nbsp;2
   * (task&nbsp;#28) — the production caller builds it from {@code --relay-host} ({@link
   * #relayGapSource}); tests inject a scripted source to drive the gap fetch without a socket.
   *
   * <p><b>Stage&nbsp;1</b> folds the settled store ({@link AccountingBootstrapCatchup}) up to the
   * index tip {@code T}, checkpointing iff it reaches it. On the production rocksdb units the
   * settled store is periodically refreshed and lags the index tip, so stage&nbsp;1 lands short at
   * {@code T_imm < T}. <b>Stage&nbsp;2</b> then closes the gap {@code (T_imm, T]} from the relay
   * ({@link AccountingRelayCatchup}) and checkpoints at {@code T}. Gated so a unit without {@code
   * --immutabledb} (no {@code db}) or {@code --relay-host} ({@code source == null}) behaves exactly
   * as before: stage&nbsp;1 only, no gap fetch.
   */
  public static void catchUpAccounting(
      Map<String, String> opts,
      SettledBlockReader db,
      LiveIndex index,
      RuntimeProjections projections,
      ImmutableDbBackfill.BlockDecoder decoder,
      ChainSyncFollower.BlockSource source)
      throws IOException {
    AccountingCatchupPlan plan = projections.accountingCatchup();
    if (!plan.needed()) {
      return;
    }
    Optional<IndexPoint> indexTip = index.tip();
    if (indexTip.isEmpty()) {
      return; // an empty persisted index is not ahead of the seed; the main backfill folds it all
    }
    IndexPoint tip = indexTip.get();
    Path checkpointDir = accountingCheckpointDir(opts).orElse(null);
    LedgerAccountingProjection accounting = projections.accounting();

    // #55: the accounting bootstrap + relay catch-up fold is wrapped so that ANY exception during
    // it (a reward-calc overflow like #54, a malformed block, an I/O fault, …) DEGRADES the
    // projection honestly rather than propagating to BeanIndexMain.main() and crash-looping the
    // whole indexer. A degraded projection keeps serving its last consistent (stale) accounting
    // state alongside the #35 stale marker, and — crucially for multi-era debugging — the indexer
    // still starts and serves every non-accounting surface. The #31/#41 contiguity/truncation
    // guards still degrade for their specific causes; this is the catch-all for an arbitrary fold
    // fault. Scoped to the fold only (the plan/tip setup above is outside), so non-accounting
    // startup errors are NOT swallowed.
    try {
      // Stage 1: fold the settled store from the seed point up to T (unchanged) — checkpoints iff
      // the
      // fold reaches T (i.e. the settled store already holds T).
      System.out.println(
          "[bean-index] accounting bootstrap catch-up: folding settled store from "
              + (plan.resumeAfter() == null ? "genesis" : plan.resumeAfter())
              + " up to index tip "
              + tip
              + " (paid once, then checkpointed) …");
      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoder, tip, plan.resumeAfter(), checkpointDir);
      System.out.println(
          "[bean-index] accounting catch-up folded "
              + result.folded()
              + " settled blocks; epoch="
              + accounting.currentEpoch()
              + " tip="
              + accounting.tip().orElse(null)
              + (result.checkpoint().isPresent()
                  ? "; checkpoint written at " + tip
                  : "; settled store lags the index tip"));

      // Task #41: the settled store is truncated (--history-retention) and does NOT hold genesis,
      // but
      // the projection was genesis-seeded — stage 1 refused to mis-fold and already degraded the
      // projection. A relay gap fetch cannot fill the pre-store prefix either, so skip stage 2 and
      // surface the misconfiguration clearly (accounting stays frozen at the genesis seed, honest).
      if (result.truncatedSettledStore()) {
        System.err.println(
            "[bean-index] accounting bootstrap catch-up ABORTED: the settled store does not hold"
                + " genesis (truncated by --history-retention) but accounting was genesis-seeded."
                + " Folding it would silently skip the pre-store prefix; the projection is degraded"
                + " (serves as-of the genesis seed). Seed accounting from a snapshot at/after the"
                + " store's first retained block, or fold from a store that holds genesis.");
        return;
      }

      // Stage 2 (task #28): the settled store lagged the index tip (T_imm < T) — the gap (T_imm, T]
      // is
      // persisted nowhere, so re-fetch it from the relay and fold it, then checkpoint at T.
      // Requires
      // a
      // real folded tip (accounting.tip() present ⇒ a non-empty settled store; an empty one is not
      // a
      // gap fetch but a from-genesis sync, which is not our job).
      boolean lagsTip = accounting.tip().map(t -> t.compareTo(tip) < 0).orElse(false);
      if (!lagsTip) {
        return;
      }
      if (source == null) {
        // Stage 1 landed short and there is no relay to close the gap: FREEZE the projection
        // (BUG-1)
        // so the live follow's first (non-contiguous) block is dropped, not silently folded, and no
        // corrupt checkpoint is ever written. It keeps serving as-of the settled tip.
        accounting.markDegraded(
            "settled store tip "
                + accounting.tip().orElse(null)
                + " lags index tip "
                + tip
                + " and no --relay-host is set");
        System.out.println(
            "[bean-index] accounting settled store tip "
                + accounting.tip().orElse(null)
                + " lags index tip "
                + tip
                + " and no --relay-host is set; accounting serves as-of the settled tip"
                + " (no checkpoint — set --relay-host to close the gap once)");
        return;
      }
      System.out.println(
          "[bean-index] accounting relay catch-up: settled store tip "
              + accounting.tip().orElse(null)
              + " lags index tip "
              + tip
              + "; fetching the gap from the relay (one-time, then checkpointed) …");
      // BUG-2 (idle timeout) + task #34 (retry/resume): bound the (synchronous, pre-Servers.start)
      // relay fetch so a lagging/stuck relay whose tip is at/behind T_idx cannot block startup
      // forever
      // (idle watchdog), and RECONNECT-AND-RESUME across mid-fetch connection drops (the relay
      // drops
      // the long block-fetch connection well before ~26K gap blocks are folded). On a drop the
      // fetch
      // reconnects from the last-folded tip; on exhausting the retry bound / timing out it lands
      // short
      // (→ degraded below, no checkpoint), and the servers start.
      AccountingRelayCatchup.Result relay =
          AccountingRelayCatchup.run(
              accounting, tip, source, checkpointDir, relayCatchupRetry(opts));
      System.out.println(
          "[bean-index] accounting relay catch-up fetched "
              + relay.folded()
              + " gap blocks; outcome="
              + relay.outcome()
              + " tip="
              + accounting.tip().orElse(null)
              + (relay.checkpoint().isPresent()
                  ? "; checkpoint written at " + tip
                  : "; NO checkpoint (accounting serves as-of "
                      + accounting.tip().orElse(null)
                      + ", re-folded next start)"));
      if (!relay.reachedTip()) {
        accounting.markDegraded(
            "relay catch-up did not reach index tip " + tip + " (outcome=" + relay.outcome() + ")");
      }
    } catch (Exception e) {
      // #55: degrade honestly on any accounting-fold fault; the indexer continues to start and
      // serve (degraded accounting + the #35 stale marker). markDegraded is idempotent and freezes
      // the projection at its last consistent tip, so no corrupt checkpoint is ever written.
      accounting.markDegraded("accounting catch-up failed: " + e);
      System.err.println(
          "[bean-index] accounting catch-up FAILED — projection DEGRADED (frozen), indexer"
              + " continues to start and serve. Cause:");
      e.printStackTrace();
    }
  }

  private static java.time.Duration relayCatchupTimeout(Map<String, String> opts) {
    long sec = Long.parseLong(opts.getOrDefault("--relay-catchup-timeout-sec", "120"));
    return sec <= 0 ? java.time.Duration.ZERO : java.time.Duration.ofSeconds(sec);
  }

  /**
   * The retry/resume policy for the stage-2 relay gap fetch (task&nbsp;#34). Combines the existing
   * idle deadline ({@code --relay-catchup-timeout-sec}) with a reconnect bound so a relay that
   * drops the long block-fetch connection mid-gap is retried rather than fatally degrading the
   * projection:
   *
   * <ul>
   *   <li>{@code --relay-catchup-max-retries} (default&nbsp;20): reconnects after a drop; total
   *       {@code stream()} attempts = retries + 1. {@code 0} = the legacy single-shot fetch.
   *   <li>{@code --relay-catchup-retry-backoff-sec} (default&nbsp;2): pause between a drop and the
   *       reconnect, so a flapping relay is not hammered.
   *   <li>{@code --relay-catchup-deadline-sec} (default&nbsp;0 = unbounded): an overall wall-clock
   *       bound across all attempts; {@code maxAttempts} is otherwise the sole bound.
   * </ul>
   */
  private static AccountingRelayCatchup.RetryPolicy relayCatchupRetry(Map<String, String> opts) {
    long maxRetries = Long.parseLong(opts.getOrDefault("--relay-catchup-max-retries", "20"));
    int maxAttempts = (int) Math.max(1L, maxRetries + 1L);
    long backoffSec = Long.parseLong(opts.getOrDefault("--relay-catchup-retry-backoff-sec", "2"));
    java.time.Duration backoff =
        backoffSec <= 0 ? java.time.Duration.ZERO : java.time.Duration.ofSeconds(backoffSec);
    long deadlineSec = Long.parseLong(opts.getOrDefault("--relay-catchup-deadline-sec", "0"));
    java.time.Duration deadline =
        deadlineSec <= 0 ? java.time.Duration.ZERO : java.time.Duration.ofSeconds(deadlineSec);
    return new AccountingRelayCatchup.RetryPolicy(
        maxAttempts, relayCatchupTimeout(opts), backoff, deadline);
  }

  /**
   * The relay block source for the accounting gap fetch (task&nbsp;#28), or {@code null} when no
   * {@code --relay-host} is configured: the very {@link
   * com.zw3rk.bean.index.ingest.N2nBlockSource} seam the live follow uses (so no duplicated
   * relay machinery). Its {@code maxBlocks} is unbounded in practice — {@link
   * AccountingRelayCatchup} stops the stream itself at the index tip — and it retains no tip block
   * store (the gap fetch only folds accounting, it does not serve blocks).
   */
  private static ChainSyncFollower.BlockSource relayGapSource(Map<String, String> opts) {
    String host = opts.get("--relay-host");
    if (host == null) {
      return null;
    }
    int relayPort = port(opts, "--relay-port", 3001);
    long magic = (long) port(opts, "--relay-magic", 2);
    return new N2nBlockSource(host, relayPort, magic, Integer.MAX_VALUE);
  }

  private static boolean projectionApisReady(
      Map<String, String> opts, ProjectionSeed projectionSeed, QueryIndex index) {
    String backend = opts.get("--backend");
    if (!"rocksdb".equals(backend) && !"lsm".equals(backend)) {
      return true;
    }
    return projectionSeed.complete() || index.tip().isEmpty();
  }

  private static void runLsmBuild(Map<String, String> opts) throws Exception {
    String dbPath = opts.get("--immutabledb");
    if (dbPath == null) {
      System.out.println(
          "[bean-index] --backend=lsm --build needs --immutabledb (the settled store to fold from"
              + " genesis)");
      return;
    }
    String dir = opts.get("--lsm-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=lsm --build requires --lsm-dir=<dir>");
    }
    Path lsmDir = Path.of(dir);
    String network = opts.getOrDefault("--network", "preview");
    try (SettledBlockReader db = SettledBlockReader.open(Path.of(dbPath));
        OffHeapIndex index = new OffHeapIndex(lsmDir)) {
      HandleIndex handleIndex = new HandleIndex();
      DexRegistry dexRegistry = DexRegistry.forNetwork(network);
      DexPoolTracker dexPools =
          new DexPoolTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index);
      List<DexTransactionContextTradeDecoder> contextTradeDecoders = contextTradeDecoders(opts);
      DexTradeTracker dexTrades =
          new DexTradeTracker(
              dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index, contextTradeDecoders);
      LedgerProjection ledgerProjection = new LedgerProjection();
      // Fold the σ / rewards / pots alongside the index when a genesis config is given, so the LSM
      // build can persist a settled accounting checkpoint at the base tip (plan §W2c) — null (no
      // accounting fold, exactly as before) without --shelley-genesis.
      LedgerAccountingProjection accounting = buildLsmAccounting(opts, network);
      System.out.println("[bean-index] LSM from-genesis fold → " + lsmDir);
      long applied =
          ImmutableDbBackfill.run(
              db,
              block -> {
                index.apply(block);
                handleIndex.apply(block);
                dexPools.apply(block);
                dexTrades.apply(block);
                ledgerProjection.apply(block);
                if (accounting != null) {
                  accounting.apply(block);
                }
              },
              MultiEraBlockDecoder.allEras(),
              null);
      System.out.println(
          "[bean-index] backfill done (" + applied + " blocks); compacting LSM runs…");
      long compactStart = System.nanoTime();
      index.compact();
      System.out.printf(
          "[bean-index] compaction done in %.1f min%n", (System.nanoTime() - compactStart) / 60e9);
      LsmBuildArtifacts artifacts =
          writeLsmBuildArtifacts(
              lsmDir, network, dbPath, index, handleIndex, dexPools, dexTrades, ledgerProjection);
      if (accounting != null) {
        persistAccountingCheckpoint(
            lsmDir.resolve(LsmBackendFactory.PROJECTIONS_DIR), artifacts.tip(), accounting);
      }
      System.out.println(
          "[bean-index] folded "
              + applied
              + " blocks into LSM; matches="
              + index.matchCount()
              + "; tip="
              + artifacts.tip());
      System.out.print(index.memoryReport().format());
    }
  }

  private static LedgerAccountingProjection buildLsmAccounting(
      Map<String, String> opts, String network) throws IOException {
    Optional<AccountingGenesisContext> loaded =
        AccountingGenesisContext.load(opts, network, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    if (loaded.isEmpty()) {
      return null;
    }
    AccountingGenesisContext context = loaded.orElseThrow();
    return new LedgerAccountingProjection(
            context.fromGenesis(), context::epochOf, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH)
        .withEpochTime(context.epochTime())
        .withWithdrawalTracker(new WithdrawalTracker());
  }

  private static void runRocksDbProjectionRepair(Map<String, String> opts) throws Exception {
    if (!opts.containsKey("--immutabledb")) {
      throw new IllegalArgumentException(
          "--rocksdb-repair-projections requires --immutabledb for projection replay");
    }
    long started = System.nanoTime();
    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      System.out.println(
          "[bean-index] RocksDB projection repair complete; tip="
              + backend.liveIndex().tip()
              + "; projections="
              + (backend.projections().complete() ? "seeded" : "empty/degraded")
              + "; elapsedMs="
              + String.format(Locale.ROOT, "%.1f", elapsedMillis(started)));
    }
  }

  record LsmBuildArtifacts(IndexPoint tip, List<ProjectionSnapshot> projectionSnapshots) {}

  static List<DexTransactionContextTradeDecoder> contextTradeDecoders(Map<String, String> opts) {
    return opts.containsKey("--experimental-sundae-v3-context-trades")
        ? DexTransactionContextTradeDecoders.sundaeSwapV3()
        : DexTransactionContextTradeDecoders.none();
  }

  static LsmBuildArtifacts writeLsmBuildArtifacts(
      Path lsmDir,
      String network,
      String immutableDb,
      OffHeapIndex index,
      HandleIndex handleIndex,
      DexPoolTracker dexPools,
      DexTradeTracker dexTrades,
      LedgerProjection ledgerProjection)
      throws IOException {
    IndexPoint tip =
        index
            .tip()
            .orElseThrow(() -> new IllegalStateException("cannot write LSM manifest without tip"));
    ProjectionBundleStore.Bundle bundle =
        new ProjectionBundleStore.Bundle(
            handleIndex.snapshot(),
            dexPools.snapshot(),
            dexTrades.snapshot(),
            ledgerProjection.snapshot());
    if (!tip.equals(bundle.tip())) {
      throw new IllegalStateException(
          "cannot write LSM manifest: base tip "
              + tip
              + " does not match projection tip "
              + bundle.tip());
    }
    List<ProjectionSnapshot> snapshots =
        ProjectionBundleStore.writeBundle(
            lsmDir.resolve(LsmBackendFactory.PROJECTIONS_DIR), bundle);
    LsmBackendFactory.writeManifest(lsmDir, network, immutableDb, tip, snapshots);
    return new LsmBuildArtifacts(tip, snapshots);
  }

  static void persistRuntimeProjections(
      Map<String, String> opts, LiveIndex index, String network, RuntimeProjections projections)
      throws IOException {
    if (!"rocksdb".equals(opts.get("--backend"))) {
      return;
    }
    String dir = opts.get("--rocksdb-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=rocksdb requires --rocksdb-dir=<dir>");
    }
    var tip = index.tip();
    if (tip.isEmpty()) {
      RocksDbBackendFactory.clearProjectionBundle(Path.of(dir));
      projections.restore(RocksDbProjectionRepair.emptyBundleAt(null));
      projections.markProjectionApisReady();
      return;
    }
    long started = System.nanoTime();
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            Path.of(dir),
            network,
            opts.get("--immutabledb"),
            tip.orElseThrow(),
            projections.snapshotBundle());
    System.out.println(
        "[bean-index] persisted RocksDB projection bundle; tip="
            + tip.orElseThrow()
            + "; snapshots="
            + snapshots.size()
            + "; elapsedMs="
            + String.format(Locale.ROOT, "%.1f", elapsedMillis(started)));
    persistAccountingCheckpoint(
        Path.of(dir).resolve(RocksDbBackendFactory.PROJECTIONS_DIR),
        tip.orElseThrow(),
        projections.accounting());
  }

  /**
   * Write the settled ledger-accounting checkpoint beside the projection bundle (plan §W2c) so the
   * next restart restores it rather than re-folding from genesis. Off the hot path (persist points
   * only — the periodic checkpoint + the shutdown flush + the offline LSM build). Written only when
   * the accounting ledger is <b>seeded</b> ({@code currentEpoch ≥ 0}), <b>not degraded</b> (BUG-1:
   * a projection frozen after a short catch-up must never be checkpointed — its state is
   * stale/incomplete), and its fold tip equals {@code tip}; otherwise skipped.
   *
   * <p>The bytes are a provider-owned opaque checkpoint containing the complete continuable
   * accounting state. Bean-index only binds those bytes to the exact index tip and never rewrites
   * or classifies their internal state. Public as a test seam (like {@link #catchUpAccounting}) so
   * tests can pin the tip gate and prove that degraded accounting is never persisted.
   */
  public static void persistAccountingCheckpoint(
      Path projectionsDir, IndexPoint tip, LedgerAccountingProjection accounting)
      throws IOException {
    // BUG-1: a degraded (frozen) projection is stale/incomplete — checkpointing it would pin a
    // corrupt σ/pots state that a tip-equality gate cannot detect once the tips advance in
    // lockstep.
    if (accounting.isDegraded()) {
      System.err.println(
          "[bean-index] ledger-accounting projection degraded; skipping checkpoint at " + tip);
      return;
    }
    if (accounting.currentEpoch() < 0 || !accounting.tip().map(tip::equals).orElse(false)) {
      return;
    }
    ProjectionSnapshot checkpoint =
        AccountingCheckpointWriter.write(projectionsDir, tip, accounting);
    System.out.println(
        "[bean-index] persisted ledger-accounting checkpoint at epoch "
            + accounting.currentEpoch()
            + "; tip="
            + checkpoint.tip());
  }

  static AutoCloseable subscribeRuntimeProjectionCheckpoints(
      Map<String, String> opts,
      ChainEventBus bus,
      LiveIndex index,
      String network,
      RuntimeProjections projections) {
    if (!"rocksdb".equals(opts.get("--backend")) || opts.get("--rocksdb-dir") == null) {
      return () -> {};
    }
    long everySlots = longOption(opts, "--rocksdb-projection-checkpoint-slots", 1_000);
    long everySeconds = longOption(opts, "--rocksdb-projection-checkpoint-sec", 60);
    if (everySlots <= 0 && everySeconds <= 0) {
      System.out.println("[bean-index] RocksDB projection checkpoints disabled");
      return () -> {};
    }
    AtomicLong lastCheckpointSlot = new AtomicLong(index.tip().map(IndexPoint::slot).orElse(-1L));
    AtomicLong lastCheckpointNanos = new AtomicLong(System.nanoTime());
    Object checkpointLock = new Object();
    AutoCloseable subscription =
        bus.subscribe(
            event -> {
              switch (event) {
                case ChainEvent.RollForward f -> {
                  long slot = f.block().point().slot();
                  long elapsedNanos = System.nanoTime() - lastCheckpointNanos.get();
                  boolean slotDue = everySlots > 0 && slot - lastCheckpointSlot.get() >= everySlots;
                  boolean timeDue =
                      everySeconds > 0 && elapsedNanos >= everySeconds * 1_000_000_000L;
                  if (slotDue || timeDue) {
                    checkpointRuntimeProjections(
                        opts,
                        index,
                        network,
                        projections,
                        lastCheckpointSlot,
                        lastCheckpointNanos,
                        checkpointLock);
                  }
                }
                case ChainEvent.RollBackward ignored ->
                    checkpointRuntimeProjections(
                        opts,
                        index,
                        network,
                        projections,
                        lastCheckpointSlot,
                        lastCheckpointNanos,
                        checkpointLock);
                case ChainEvent.RollBackwardToOrigin ignored ->
                    checkpointRuntimeProjections(
                        opts,
                        index,
                        network,
                        projections,
                        lastCheckpointSlot,
                        lastCheckpointNanos,
                        checkpointLock);
              }
            });
    System.out.println(
        "[bean-index] RocksDB projection checkpoints enabled; slots="
            + everySlots
            + "; seconds="
            + everySeconds);
    return () -> {
      subscription.close();
      checkpointRuntimeProjections(
          opts,
          index,
          network,
          projections,
          lastCheckpointSlot,
          lastCheckpointNanos,
          checkpointLock);
    };
  }

  private static void checkpointRuntimeProjections(
      Map<String, String> opts,
      LiveIndex index,
      String network,
      RuntimeProjections projections,
      AtomicLong lastCheckpointSlot,
      AtomicLong lastCheckpointNanos,
      Object checkpointLock) {
    synchronized (checkpointLock) {
      try {
        persistRuntimeProjections(opts, index, network, projections);
        index.tip().ifPresent(tip -> lastCheckpointSlot.set(tip.slot()));
        lastCheckpointNanos.set(System.nanoTime());
      } catch (Exception e) {
        if (recoverRuntimeProjectionCheckpoint(
            opts, index, network, projections, lastCheckpointSlot, lastCheckpointNanos, e)) {
          return;
        }
        projections.markProjectionApisNotReady();
        System.err.println(
            "[bean-index] WARNING: failed to checkpoint RocksDB projections: " + e.getMessage());
      }
    }
  }

  private static boolean recoverRuntimeProjectionCheckpoint(
      Map<String, String> opts,
      LiveIndex index,
      String network,
      RuntimeProjections projections,
      AtomicLong lastCheckpointSlot,
      AtomicLong lastCheckpointNanos,
      Exception checkpointFailure) {
    if (!"rocksdb".equals(opts.get("--backend")) || opts.get("--rocksdb-dir") == null) {
      return false;
    }
    try {
      Path rocksDbDir = Path.of(opts.get("--rocksdb-dir"));
      ProjectionSeed repaired =
          RocksDbProjectionRepair.rebuildBundleToTip(
              opts, rocksDbDir, index, network, index.tip().orElse(null));
      repaired.bundle().ifPresent(projections::restore);
      projections.markProjectionApisReady();
      index
          .tip()
          .ifPresentOrElse(
              tip -> lastCheckpointSlot.set(tip.slot()), () -> lastCheckpointSlot.set(-1L));
      lastCheckpointNanos.set(System.nanoTime());
      System.out.println(
          "[bean-index] recovered RocksDB projection checkpoint after failure: "
              + checkpointFailure.getMessage());
      return true;
    } catch (Exception recoveryFailure) {
      checkpointFailure.addSuppressed(recoveryFailure);
      System.err.println(
          "[bean-index] WARNING: failed to recover RocksDB projection checkpoint: "
              + recoveryFailure.getMessage());
      return false;
    }
  }

  private static void stopIngest(Thread follow, IndexIngestor ingestor) {
    if (follow == null) {
      ingestor.stopAndDrain();
      return;
    }
    follow.interrupt();
    ingestor.stopAndDrain();
    try {
      follow.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (follow.isAlive()) {
      System.err.println("[bean-index] WARNING: follow thread still stopping; ingest is drained");
    }
  }

  private static double elapsedMillis(long startNanos) {
    return (System.nanoTime() - startNanos) / 1_000_000.0;
  }

  private static void subscribeHandleIndex(ChainEventBus bus, HandleIndex handleIndex) {
    bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> handleIndex.apply(f.block());
            case ChainEvent.RollBackward b -> handleIndex.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> handleIndex.rollbackToOrigin();
          }
        });
  }

  static AutoCloseable subscribeTipBlockRollback(ChainEventBus bus, InMemoryBlockStore tipBlocks) {
    return bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward ignored -> {}
            case ChainEvent.RollBackward b -> tipBlocks.rollbackToPoint(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> tipBlocks.rollbackToOrigin();
          }
        });
  }

  private static void seedHandleIndexFromSnapshot(
      Map<String, String> opts, HandleIndex handleIndex, LiveIndex index) {
    if (!"snapshot".equals(opts.get("--backend")) || opts.get("--snapshot") == null) {
      return;
    }
    if (handleIndex.tip().isPresent()) {
      return;
    }
    index
        .tip()
        .ifPresent(
            tip -> {
              handleIndex.seedFromSnapshot(
                  handleIndex.policies().stream()
                      .flatMap(p -> index.matchesByPolicy(p).stream())
                      .toList(),
                  tip);
              System.out.println("[bean-index] handles seeded from snapshot UTxO");
            });
  }

  private static AnchorArchiveRuntime wireLedgerAndAnchorProjection(
      Map<String, String> opts,
      ChainEventBus bus,
      LedgerProjection projection,
      LiveIndex index,
      String network)
      throws IOException {
    String snapshotDir = opts.get("--snapshot");
    if ("snapshot".equals(opts.get("--backend"))
        && snapshotDir != null
        && projection.tip().isEmpty()) {
      index
          .tip()
          .ifPresent(
              snapshotTip -> {
                try {
                  byte[] snapState = Files.readAllBytes(Path.of(snapshotDir).resolve("state"));
                  projection.seedPoolMetadata(
                      LedgerRegistrySnapshotProjection.poolMetadata(snapState), snapshotTip);
                  System.out.println(
                      "[bean-index] seeded "
                          + projection.poolAnchors().size()
                          + " pool metadata anchors from snapshot");
                } catch (IOException e) {
                  throw new IllegalStateException("failed to seed ledger projection", e);
                }
              });
    }

    AtomicBoolean reconcileDue = new AtomicBoolean(false);
    AtomicBoolean anchorArchiveEnabled = new AtomicBoolean(false);
    AtomicReference<AnchorArchiveState> anchorArchiveState = new AtomicReference<>();
    boolean anchorArchiveConfigured = anchorArchiveConfigured(opts);
    AnchorArchiveRuntime anchorArchive =
        new AnchorArchiveRuntime(
            () -> {
              if (!anchorArchiveConfigured || !anchorArchiveEnabled.compareAndSet(false, true)) {
                return;
              }
              try {
                AnchorArchiveState state = openAnchorArchive(opts, network, reconcileDue);
                anchorArchiveState.set(state);
                startInitialAnchorReconcile(
                    state.job(),
                    AnchorFeed.all(projection, network),
                    Instant.now().getEpochSecond());
              } catch (RuntimeException e) {
                anchorArchiveEnabled.set(false);
                throw e;
              }
            });
    bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> {
              projection.apply(f.block());
              AnchorArchiveState archiveState = anchorArchiveState.get();
              if (archiveState != null) {
                long now = Instant.now().getEpochSecond();
                archiveBlockAnchorsAsync(
                    archiveState.executor(),
                    (records, timestamp) ->
                        runAnchorArchive(
                            () -> archiveState.job().run(records, timestamp),
                            "anchor archive push failed (retained, will retry)"),
                    f.block(),
                    network,
                    now);
                if (reconcileDue.compareAndSet(true, false)) {
                  List<MetadataArchive.AnchorRecord> records = AnchorFeed.all(projection, network);
                  archiveState
                      .executor()
                      .execute(
                          () ->
                              runAnchorArchive(
                                  () -> archiveState.job().reconcile(records, now),
                                  "anchor archive reconcile failed (will retry)"));
                }
              }
            }
            case ChainEvent.RollBackward b -> projection.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> projection.rollbackToOrigin();
          }
        });
    if (opts.get("--immutabledb") == null) {
      anchorArchive.enable();
    }
    return anchorArchive;
  }

  private static boolean anchorArchiveConfigured(Map<String, String> opts) {
    return opts.containsKey("--anchor-archive-clickhouse")
        || opts.containsKey("--anchor-archive-jsonl");
  }

  private static AnchorArchiveState openAnchorArchive(
      Map<String, String> opts, String network, AtomicBoolean reconcileDue) {
    MetadataAnchorSink anchorSink = anchorSink(opts);
    if (anchorSink == null) {
      throw new IllegalStateException("anchor archive enabled without a configured sink");
    }
    Path blobDir = Path.of(opts.getOrDefault("--anchor-blob-dir", "anchor-blobs"));
    AnchorArchiveJob archiveJob =
        new AnchorArchiveJob(
            new AnchorResolver(AnchorResolver.IpfsConfig.fromOptions(opts)),
            new FsBlobStore(blobDir),
            anchorSink,
            AnchorMetadataParser.standard());
    long reconcileSec =
        Long.parseLong(opts.getOrDefault("--anchor-reconcile-interval-sec", "3600"));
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
    System.out.println(
        "[bean-index] anchor archive on ("
            + network
            + ") → "
            + anchorSink.getClass().getSimpleName());
    return new AnchorArchiveState(
        archiveJob,
        Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("anchor-archive-worker").factory()));
  }

  record AnchorArchiveState(AnchorArchiveJob job, ExecutorService executor) {}

  /**
   * Wire the ADR-0036 anchor re-resolution passes. Fires background virtual threads for the
   * requested modes and returns immediately (a no-op if neither is requested):
   *
   * <ul>
   *   <li><b>one-shot</b> — {@code --anchor-refetch-unfetchable} runs a single immediate pass on
   *       startup (the coverage-recovery trigger);
   *   <li><b>periodic</b> — {@code --anchor-retry-interval-sec=<n>} (0/absent = disabled) fires a
   *       low-cadence pass every {@code n} seconds (steady-state self-heal over a shrinking set).
   * </ul>
   *
   * <p>Both read the failed set from ClickHouse ({@code --anchor-archive-clickhouse}) — required,
   * as the retry reads the failure set from CH, not the (possibly-empty) projection (ADR-0036 §2).
   * The pass is bounded/rate-limited by {@code --anchor-retry-concurrency} (default 6) and {@code
   * --anchor-retry-jitter-ms} (default 250). By default only the node's own {@code --network} is
   * retried; {@code --anchor-retry-all-networks} widens it.
   */
  private static void startAnchorRetry(Map<String, String> opts, String network) {
    boolean oneShot = opts.containsKey("--anchor-refetch-unfetchable");
    long intervalSec = longOption(opts, "--anchor-retry-interval-sec", 0);
    if (!oneShot && intervalSec <= 0) {
      return; // nothing requested
    }
    String clickhouse = opts.get("--anchor-archive-clickhouse");
    if (clickhouse == null) {
      System.err.println(
          "[bean-index] anchor retry requires --anchor-archive-clickhouse"
              + " (it reads the failed set from ClickHouse); skipped");
      return;
    }
    MetadataAnchorSink sink = anchorSink(opts);
    Path blobDir = Path.of(opts.getOrDefault("--anchor-blob-dir", "anchor-blobs"));
    MetadataArchive archive =
        new MetadataArchive(
            new AnchorResolver(AnchorResolver.IpfsConfig.fromOptions(opts)),
            new FsBlobStore(blobDir),
            AnchorMetadataParser.standard());
    ClickHouseClient chReader =
        new ClickHouseClient(
            clickhouse,
            opts.getOrDefault("--anchor-archive-db", "sentry"),
            opts.getOrDefault("--anchor-archive-user", ""),
            opts.getOrDefault("--anchor-archive-password", ""));
    String retryNetwork = opts.containsKey("--anchor-retry-all-networks") ? "" : network;
    AnchorRetryJob.FailedAnchorSource source =
        new ClickHouseFailedAnchorSource(chReader, retryNetwork);
    int concurrency = (int) longOption(opts, "--anchor-retry-concurrency", 6);
    long jitterMs = longOption(opts, "--anchor-retry-jitter-ms", 250);
    AnchorRetryJob job = new AnchorRetryJob(source, archive, sink, concurrency, jitterMs);

    if (oneShot) {
      Thread.ofVirtual()
          .name("anchor-retry-oneshot")
          .start(
              () -> {
                System.out.println(
                    "[bean-index] anchor retry (one-shot) starting on ("
                        + (retryNetwork.isEmpty() ? "all networks" : retryNetwork)
                        + ")…");
                try {
                  AnchorRetryJob.Summary s = job.runOnce(Instant.now().getEpochSecond());
                  System.out.println("[bean-index] anchor retry (one-shot) done: " + s);
                } catch (RuntimeException e) {
                  System.err.println(
                      "[bean-index] anchor retry (one-shot) failed: " + e.getMessage());
                }
              });
    }
    if (intervalSec > 0) {
      Thread.ofVirtual()
          .name("anchor-retry-timer")
          .start(
              () -> {
                while (!Thread.currentThread().isInterrupted()) {
                  try {
                    Thread.sleep(intervalSec * 1000L);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  try {
                    AnchorRetryJob.Summary s = job.runOnce(Instant.now().getEpochSecond());
                    System.out.println("[bean-index] anchor retry (periodic) done: " + s);
                  } catch (RuntimeException e) {
                    System.err.println(
                        "[bean-index] anchor retry (periodic) failed (retry next cycle): "
                            + e.getMessage());
                  }
                }
              });
      System.out.println("[bean-index] anchor retry (periodic) every " + intervalSec + "s enabled");
    }
  }

  record AnchorArchiveRuntime(Runnable enabler) {
    void enable() {
      enabler.run();
    }
  }

  @FunctionalInterface
  interface BlockAnchorArchiver {
    void archive(List<MetadataArchive.AnchorRecord> records, long nowEpochSec);
  }

  static boolean archiveBlockAnchors(
      BlockAnchorArchiver archiver, IngestBlock block, String network, long nowEpochSec) {
    return archiveBlockAnchorsAsync(Runnable::run, archiver, block, network, nowEpochSec);
  }

  static boolean archiveBlockAnchorsAsync(
      Executor executor,
      BlockAnchorArchiver archiver,
      IngestBlock block,
      String network,
      long nowEpochSec) {
    List<MetadataArchive.AnchorRecord> records = AnchorFeed.blockAnchors(block, network);
    if (records.isEmpty()) {
      return false;
    }
    executor.execute(() -> archiver.archive(records, nowEpochSec));
    return true;
  }

  private static void runAnchorArchive(Runnable task, String label) {
    try {
      task.run();
    } catch (RuntimeException e) {
      System.err.println("[bean-index] " + label + ": " + e.getMessage());
    }
  }

  static Thread startInitialAnchorReconcile(
      AnchorArchiveJob archiveJob, LedgerProjection projection, String network) {
    return startInitialAnchorReconcile(
        archiveJob, AnchorFeed.all(projection, network), Instant.now().getEpochSecond());
  }

  static Thread startInitialAnchorReconcile(
      AnchorArchiveJob archiveJob, List<MetadataArchive.AnchorRecord> records, long nowEpochSec) {
    return Thread.ofVirtual()
        .name("anchor-initial-reconcile")
        .start(
            () -> {
              try {
                archiveJob.reconcile(records, nowEpochSec);
              } catch (RuntimeException e) {
                System.err.println(
                    "[bean-index] initial anchor archive reconcile failed (will retry): "
                        + e.getMessage());
              }
            });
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
      CardanoscanHttpServer cardanoscan,
      int kupoPort,
      int ogmiosPort,
      int ogmiosWsPort,
      int utxorpcPort,
      int richPort,
      int cardanoscanPort,
      String bindHost)
      implements AutoCloseable {

    public static Servers start(
        QueryIndex index, BlockStore blockStore, TxSubmitter submitter, Ports ports)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          null,
          null,
          null,
          1,
          null,
          null,
          null,
          null,
          () -> true,
          null,
          null,
          OffChainTokenMetadataSource.NONE);
    }

    /** Test/embedding form with only the optional Leios store. */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledger,
        DexApi dex,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LeiosIndex leios)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledger,
          dex,
          networkId,
          epochToFirstSlot,
          null,
          null,
          leios,
          () -> true,
          null,
          null,
          OffChainTokenMetadataSource.NONE);
    }

    /** Compatibility test form with accounting; pool optimality now comes from the provider. */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledger,
        DexApi dex,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long ignoredOptimalPoolCount)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledger,
          dex,
          networkId,
          epochToFirstSlot,
          accounting,
          accounting == null ? null : accounting.history().orElse(null),
          null,
          () -> true,
          null,
          null,
          OffChainTokenMetadataSource.NONE);
    }

    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledger,
        DexApi dex,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        LedgerAccountingHistory history,
        LeiosIndex leios,
        java.util.function.BooleanSupplier projectionApisReady,
        TxMetadataProjection txMetadata,
        AssetMetadataProjection assetMetadata,
        OffChainTokenMetadataSource offChain)
        throws IOException {
      KupoHttpServer kupo = new KupoHttpServer(index);
      OgmiosServer ogmios = new OgmiosServer(index, ledger, submitter, leios, projectionApisReady);
      OgmiosWebSocketServer ogmiosWs =
          new OgmiosWebSocketServer(
              index, ledger, submitter, blockStore, leios, projectionApisReady);
      UtxoRpcServer utxorpc = new UtxoRpcServer(index, blockStore);
      RichHttpServer rich =
          new RichHttpServer(
              index,
              handleIndex,
              dex,
              ledger,
              networkId,
              epochToFirstSlot,
              leios,
              projectionApisReady);
      CardanoscanHttpServer cardanoscan =
          new CardanoscanHttpServer(
              index,
              blockStore,
              ledger,
              accounting,
              history,
              handleIndex,
              networkId,
              epochToFirstSlot,
              txMetadata,
              assetMetadata,
              offChain,
              accounting);
      return new Servers(
          kupo,
          ogmios,
          ogmiosWs,
          utxorpc,
          rich,
          cardanoscan,
          kupo.start(ports.kupo(), ports.resolvedBindHost(), ports.legacyHttp()),
          ogmios.start(ports.ogmios(), ports.resolvedBindHost(), ports.legacyHttp()),
          ogmiosWs.start(ports.ogmiosWs(), ports.resolvedBindHost()),
          utxorpc.start(ports.utxorpc(), ports.resolvedBindHost(), ports.legacyHttp()),
          rich.start(ports.rich(), ports.resolvedBindHost(), ports.legacyHttp()),
          cardanoscan.start(ports.cardanoscan(), ports.resolvedBindHost(), ports.legacyHttp()),
          ports.resolvedBindHost());
    }

    public String describe() {
      return "serving Kupo http://"
          + bindHost
          + ":"
          + kupoPort
          + ", Ogmios JSON-RPC http://"
          + bindHost
          + ":"
          + ogmiosPort
          + " (+ WebSocket firehose ws://"
          + bindHost
          + ":"
          + ogmiosWsPort
          + "), UtxoRPC (Connect JSON+proto) http://"
          + bindHost
          + ":"
          + utxorpcPort
          + ", rich entity API http://"
          + bindHost
          + ":"
          + richPort
          + ", cardanoscan-compat API http://"
          + bindHost
          + ":"
          + cardanoscanPort;
    }

    @Override
    public void close() {
      kupo.close();
      ogmios.close();
      ogmiosWs.close();
      utxorpc.close();
      rich.close();
      cardanoscan.close();
    }
  }

  /** The loopback default bind host — INDEX-4: every index surface binds here unless opted out. */
  static final String LOOPBACK_BIND = "127.0.0.1";

  /** The wildcard bind host — reached only via the explicit {@code --public-bind} opt-in. */
  static final String WILDCARD_BIND = "0.0.0.0";

  /**
   * Resolve the effective bind host for an index surface (INDEX-4 / finding C5). An explicit
   * non-blank {@code bindHost} always wins; otherwise the default is <b>loopback</b> so an
   * unauthenticated index (incl. Ogmios {@code submitTransaction} and the RocksDB checkpoint admin)
   * is never exposed on every interface by accident. The wildcard address is reached only through
   * the explicit {@code --public-bind} opt-in.
   */
  static String resolveBindHost(String bindHost, boolean publicBind) {
    if (bindHost != null && !bindHost.isBlank()) {
      return bindHost;
    }
    return publicBind ? WILDCARD_BIND : LOOPBACK_BIND;
  }

  /**
   * The five surface ports (0 = ephemeral), the bind host, the transport selector, and the
   * public-bind opt-in. {@code legacyHttp} (set by {@code --legacy-http}) serves the migrated
   * surfaces on the legacy JDK server instead of the default Helidon transport (Step 3,
   * lode/plan/bean-index-100k-scaling.md). {@code publicBind} (set by {@code --public-bind}) opts
   * every surface out of the loopback default onto the wildcard address (INDEX-4).
   */
  public record Ports(
      int kupo,
      int ogmios,
      int ogmiosWs,
      int utxorpc,
      int rich,
      int cardanoscan,
      String bindHost,
      boolean legacyHttp,
      boolean publicBind) {
    public Ports(
        int kupo,
        int ogmios,
        int ogmiosWs,
        int utxorpc,
        int rich,
        int cardanoscan,
        String bindHost,
        boolean legacyHttp) {
      this(kupo, ogmios, ogmiosWs, utxorpc, rich, cardanoscan, bindHost, legacyHttp, false);
    }

    public Ports(
        int kupo,
        int ogmios,
        int ogmiosWs,
        int utxorpc,
        int rich,
        int cardanoscan,
        String bindHost) {
      this(kupo, ogmios, ogmiosWs, utxorpc, rich, cardanoscan, bindHost, false);
    }

    public Ports(int kupo, int ogmios, int ogmiosWs, int utxorpc, int rich, int cardanoscan) {
      this(kupo, ogmios, ogmiosWs, utxorpc, rich, cardanoscan, "");
    }

    /** Convenience: no explicit cardanoscan port (ephemeral / disabled at 0). */
    public Ports(int kupo, int ogmios, int ogmiosWs, int utxorpc, int rich) {
      this(kupo, ogmios, ogmiosWs, utxorpc, rich, 0);
    }

    /**
     * The effective bind host for every HTTP + WebSocket surface — loopback by default, the
     * wildcard only under {@code --public-bind}, or an explicit {@code --bind-host} verbatim.
     */
    String resolvedBindHost() {
      return resolveBindHost(bindHost, publicBind);
    }
  }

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

  private static long longOption(Map<String, String> opts, String key, long dflt) {
    String v = opts.get(key);
    return v == null || v.isEmpty() ? dflt : Long.parseLong(v);
  }

  /** Address network id for the compact ada-only snapshot addresses: 1 for mainnet, else 0. */
  private static int networkId(String network) {
    return "mainnet".equalsIgnoreCase(network) ? 1 : 0; // preview / preprod / testnet
  }
}

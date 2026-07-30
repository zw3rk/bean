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
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.api.LedgerRegistrySnapshotProjection;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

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
                    projections.optimalPoolCount(),
                    projections.accountingHistory(),
                    projections.governanceTracker(),
                    projections.withdrawalTracker(),
                    leios.index(),
                    projections::projectionApisReady,
                    projections.txMetadata(),
                    projections.assetMetadata(),
                    projections.committeeTracker(),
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
      long optimalPoolCount,
      DexApi dexApi,
      AnchorArchiveRuntime anchorArchive,
      // Governance vote-delegation graph backing the cardanoscan DRep voting-power field. Not
      // persisted (re-folded from the tail on start), so it is not part of the snapshot bundle.
      GovernanceStateTracker governanceTracker,
      // Constitutional-committee fold backing the cardanoscan /governance/committee route (task
      // #69):
      // the snapshot-seeded committee + the followed blocks'
      // auth_committee_hot/resign_committee_cold
      // certs. Not persisted (re-folded from the tail on start), so not part of the snapshot
      // bundle.
      CommitteeStateTracker committeeTracker,
      // Reward-account withdrawal ledger backing the cardanoscan rewardsWithdrawn field. Also not
      // persisted (re-folded from the tail on start), so it is not part of the snapshot bundle.
      WithdrawalTracker withdrawalTracker,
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

    // The ledger-accounting projection (reward/σ/pots) backing the cardanoscan pool-stats / network
    // /
    // epoch routes — snapshot-seeded (or checkpoint-restored on a persistent backend), then folds
    // the post-seed tail via the same bus.
    AccountingWiring accounting = wireAccountingProjection(opts, archiveBus, network, index);

    // The governance vote-delegation graph backing the cardanoscan DRep voting-power field. Neither
    // LedgerProjection nor the accounting LedgerState tracks the stake→DRep vote edge, so this
    // folds
    // it off the same bus (rollback-aware). Not persisted — it re-folds the tail on start.
    GovernanceStateTracker governanceTracker = wireGovernanceTracker(archiveBus);

    // Task #80 (COV-R4): the fold-thread bridge that carries an epoch boundary's enacted committee
    // actions from the accounting projection's RATIFY/ENACT to the committee tracker's fold of the
    // SAME block. The accounting projection subscribes to the bus BEFORE the committee tracker
    // (wireAccountingProjection above precedes wireCommitteeTracker below), so for each rolled-
    // forward block the projection's boundary computation stashes the enacted UpdateCommittee /
    // NoConfidence actions and the committee subscriber then takes + folds them for that exact
    // block
    // — the node RatifyMonitor ordering. Empty under monitor (served committee unchanged); the real
    // enacted actions under -Dcardano.bean.ratify.enact (enforce).
    CommitteeEnactmentBridge committeeEnactment = new CommitteeEnactmentBridge();

    // The constitutional-committee fold backing the cardanoscan /governance/committee route (task
    // #69): seeded from the bootstrap snapshot's committee (members + hot authorizations + quorum),
    // then folds the followed blocks' auth_committee_hot/resign_committee_cold certs off the same
    // bus (rollback-aware). Not persisted — re-folds the tail on start. ENACTMENT of a proposed
    // update_committee/no_confidence now flows in via the #80 bridge (under enforce): the enacted
    // set is applied through apply(block, enacted) so it is rollback-aware (see
    // CommitteeStateTracker).
    CommitteeStateTracker committeeTracker =
        wireCommitteeTracker(opts, archiveBus, committeeEnactment);

    // Task #75 (COV-P): install #71's epoch-boundary Conway RATIFY/ENACT source on the accounting
    // projection, so every boundary it crosses runs GovernanceEnactment.enactForEpoch over the
    // retained raw pparams array (#68 snapshot / #78 from-genesis) and logs the candidate enacted
    // pparams — the index-side counterpart of node-app's RatifyMonitor. MONITOR-ONLY by default
    // (logs the candidate; leaves the served pparams byte-exact); it enacts into the served value
    // only under -Dcardano.bean.ratify.enact=true, gated on the node-oracle soak. A clean no-op at
    // any boundary where no raw pparams array is retained (from-genesis without alonzo/conway
    // genesis). Threads the already-built gov/committee trackers + the GovState source. #80 (here)
    // also installs the enacted-committee-action sink on the projection, feeding
    // committeeEnactment.
    installRatifyEnactment(
        opts,
        accounting.projection(),
        ledgerProjection,
        governanceTracker,
        committeeTracker,
        committeeEnactment);

    // The reward-account withdrawal ledger backing the cardanoscan rewardsWithdrawn field. Neither
    // LedgerProjection nor the retained accounting history keeps a per-account withdrawn total, so
    // this folds the tx_body withdrawals off the same bus (rollback-aware). Not persisted.
    WithdrawalTracker withdrawalTracker = wireWithdrawalTracker(archiveBus);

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
        accounting.optimalPoolCount(),
        new DexApi(dexPools, dexTrades),
        anchorArchive,
        governanceTracker,
        committeeTracker,
        withdrawalTracker,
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
  private static GovernanceStateTracker wireGovernanceTracker(ChainEventBus bus) {
    GovernanceStateTracker tracker = new GovernanceStateTracker();
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward f -> tracker.apply(f.block());
              case ChainEvent.RollBackward b -> tracker.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> tracker.rollbackToOrigin();
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println("[bean-index] governance vote-delegation tracker disabled: " + e);
          }
        });
    return tracker;
  }

  /**
   * Build the constitutional-committee tracker (task #69) and subscribe it to the ingest bus,
   * mirroring the vote-delegation tracker. It is seeded from the bootstrap snapshot's committee (so
   * the served membership is real, not just post-snapshot certs), then folds the followed blocks'
   * {@code auth_committee_hot}/{@code resign_committee_cold} certificates. A fold/rollback error
   * disables it (the committee field then falls back to its null stub) rather than crashing ingest.
   */
  private static CommitteeStateTracker wireCommitteeTracker(
      Map<String, String> opts, ChainEventBus bus, CommitteeEnactmentBridge committeeEnactment) {
    CommitteeStateTracker tracker = seedCommitteeTracker(opts);
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              // #80: fold the block WITH the boundary's enacted committee actions the accounting
              // projection stashed for it (empty for a non-boundary block or under monitor). The
              // actions flow through apply(block, …) so the tracker's snapshotForUndo reverts them
              // on a reorg across the enacting boundary. The accounting subscriber ran first for
              // this same event (subscribed earlier), so the stash is ready.
              case ChainEvent.RollForward f ->
                  tracker.apply(f.block(), committeeEnactment.take(f.block().point()));
              case ChainEvent.RollBackward b -> tracker.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> tracker.rollbackToOrigin();
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println("[bean-index] constitutional-committee tracker disabled: " + e);
          }
        });
    return tracker;
  }

  /**
   * Seed the committee tracker from the bootstrap snapshot's {@code ConwayGovState} committee (cold
   * → term epoch + quorum) and its {@code VState} hot-credential authorizations — the same decoders
   * the node uses (rule&nbsp;3 reuse: {@link SnapshotGovStateLoader}). Best-effort: on any absence
   * or decode hiccup (from-genesis / checkpoint-restore, or a snapshot without a committee) it
   * returns an empty tracker, so the {@code /governance/committee} route then serves an empty
   * committee rather than failing.
   */
  private static CommitteeStateTracker seedCommitteeTracker(Map<String, String> opts) {
    String snapshotDir = opts.get("--snapshot");
    if (!"snapshot".equals(opts.get("--backend")) || snapshotDir == null) {
      return new CommitteeStateTracker(); // no snapshot committee to seed from
    }
    try {
      byte[] state = Files.readAllBytes(Path.of(snapshotDir).resolve("state"));
      SnapshotGovStateLoader.SnapshotGovState gov =
          SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));
      Map<Credential, Optional<Credential>> auths =
          SnapshotGovStateLoader.decodeCommitteeAuthorizations(SnapshotLoader.rawVState(state));
      System.out.println(
          "[bean-index] seeded constitutional committee: "
              + gov.committeeMembers().size()
              + " members");
      return new CommitteeStateTracker(
          gov.committeeMembers(),
          auths,
          gov.committeeThreshold(),
          InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    } catch (IOException | RuntimeException e) {
      System.err.println("[bean-index] committee seed unavailable (committee state empty): " + e);
      return new CommitteeStateTracker();
    }
  }

  /**
   * Task&nbsp;#75 (COV-P): install #71's {@link RatifyEnactment} on the accounting projection so it
   * runs Conway RATIFY/ENACT at each epoch boundary — the production wiring of the engine #71 built
   * and unit-tested, previously installed only in tests. The projection folds the same blocks the
   * index does, so this feeds {@link RatifyEnactment#fromIndexState} the LIVE index state: the
   * {@code govState} source ({@link LedgerProjection#governance()} — tabled proposals + votes), the
   * vote-delegation graph ({@code governanceTracker}), and the {@code set}-snapshot stake +
   * per-pool distribution ({@code accounting}). The DRep registry / expiry / committee / per-action
   * expiry are the honest best-effort inputs (as {@link BeanRatifyInputs} frames them; #80/#81
   * tighten them): the registry is a live view of {@link LedgerProjection#dreps()}, the committee a
   * snapshot of {@code committeeTracker} as-of the seed epoch, no DRep-expiry is tracked yet (never
   * expired), and tabled actions are kept eligible (never expired) so the live DRep/SPO tally
   * drives the candidate.
   *
   * <p><b>MONITOR-ONLY by default</b> — {@code enforce = }{@link
   * RatifyEnactment#enforceFromSystemProperty()}, so it logs the candidate enacted pparams and
   * leaves the served value byte-exact; it enacts into the served pparams only under {@code
   * -Dcardano.bean.ratify.enact=true}, gated on the node-oracle soak (enacting wrong pparams would
   * diverge from the network). A no-op at any boundary where no raw pparams array is retained
   * ({@link LedgerAccountingProjection#enactAtBoundary} guards {@code rawProtocolParams == null}) —
   * so the from-genesis path without an alonzo/conway genesis degrades cleanly.
   */
  private static void installRatifyEnactment(
      Map<String, String> opts,
      LedgerAccountingProjection accounting,
      LedgerProjection ledgerProjection,
      GovernanceStateTracker governanceTracker,
      CommitteeStateTracker committeeTracker,
      CommitteeEnactmentBridge committeeEnactment) {
    boolean enforce = RatifyEnactment.enforceFromSystemProperty();
    // The enacted-action chain the projection starts from: the snapshot's prevGovActionIds when
    // Conway-snapshot-seeded, else GovRelation.ROOT (from-genesis / non-snapshot).
    GovRelation initialRelation = snapshotGovRelation(opts);
    // Best-effort caller inputs (the honest-scope gaps #80/#81 later track live):
    //  * registry — a LIVE view of the ledger projection's registered DReps (re-read each
    // boundary);
    //  * committee — a snapshot of the folded committee as-of the seed epoch (fromIndexState fixes
    //    it; the tracker's own live evolution is a #69/#80 follow-up);
    //  * DRep-expiry — none tracked yet, so no DRep counts as expired;
    //  * per-action expiry — keep every tabled action eligible (never expired) so the live DRep/SPO
    //    tally drives the candidate; an over-eager action is a monitor divergence the soak
    // surfaces.
    Set<Credential> registeredDReps = liveDRepRegistry(ledgerProjection);
    Predicate<Credential> dRepExpired = credential -> false;
    CommitteeState committee =
        BeanRatifyInputs.committeeStateFrom(committeeTracker, accounting.currentEpoch());
    ToLongFunction<GovActionId> expiresAfter = actionId -> Long.MAX_VALUE;
    accounting.withRatifyEnactment(
        RatifyEnactment.fromIndexState(
            ledgerProjection::governance,
            initialRelation,
            governanceTracker,
            accounting,
            registeredDReps,
            dRepExpired,
            committee,
            expiresAfter,
            enforce));
    // #80 (COV-R4): install the enacted-committee-action sink so each boundary's enacted
    // UpdateCommittee / NoConfidence flow to the committee tracker (via the bridge) for the SAME
    // block. Installed in BOTH modes — the projection hands the sink an empty list under monitor
    // (served committee unchanged) and the real enacted actions under enforce, the same gate as the
    // pparams install. Flowing through apply(block, …) keeps the committee membership change
    // rollback-aware (CommitteeStateTracker.snapshotForUndo reverts it on a reorg).
    accounting.withEnactedActionSink(committeeEnactment);
    boolean rawPresent = accounting.rawProtocolParams().isPresent();
    System.out.printf(
        "%s recurring-RATIFY %s installed on accounting projection (#75) — %s; %s%n",
        enforce ? "⚖️" : "🔬", // ⚖️ enforce / 🔬 monitor
        enforce ? "ENACT (-Dcardano.bean.ratify.enact)" : "monitor",
        enforce
            ? "APPLYING the candidate enacted pparams to the served value each boundary"
            : "monitor-only: served pparams UNCHANGED, logs the candidate enacted pparams each"
                + " boundary for the cardano-node soak",
        rawPresent
            ? "raw pparams retained — enactment runs from the next boundary"
            : "no raw pparams array (from-genesis without alonzo/conway genesis) — no-op until"
                + " one is seeded");
  }

  /**
   * The enacted-action {@link GovRelation} the RATIFY source starts from (task&nbsp;#75): the
   * bootstrap snapshot's {@code prevGovActionIds} chain when Conway-snapshot-seeded (decoded from
   * the same {@code ConwayGovState} the committee seed reads, rule&nbsp;3 reuse: {@link
   * SnapshotGovStateLoader}), else {@link GovRelation#ROOT} for the from-genesis / non-snapshot
   * path. Best-effort: any absence or decode hiccup falls back to {@code ROOT} rather than failing
   * assembly (the enactment is monitor-only by default).
   */
  private static GovRelation snapshotGovRelation(Map<String, String> opts) {
    String snapshotDir = opts.get("--snapshot");
    if (!"snapshot".equals(opts.get("--backend")) || snapshotDir == null) {
      return GovRelation.ROOT; // from-genesis / non-snapshot: start from the root chain
    }
    try {
      byte[] state = Files.readAllBytes(Path.of(snapshotDir).resolve("state"));
      return SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state)).govRelation();
    } catch (IOException | RuntimeException e) {
      System.err.println(
          "[bean-index] gov-relation seed unavailable (RATIFY starts from ROOT): " + e);
      return GovRelation.ROOT;
    }
  }

  /**
   * A live, read-only view of the ledger projection's registered-DRep set (task&nbsp;#75) — the
   * RATIFY DRep registry. {@link RatifyEnactment#fromIndexState} captures the set by reference and
   * {@link BeanRatifyInputs#voteDelegationState} re-reads it every boundary, so a view (rather than
   * a one-shot copy taken at wiring time, which would stay empty on a fresh from-genesis start)
   * keeps the registry current as DReps register/deregister across the fold. Best-effort, exactly
   * like node-app's snapshot-seeded registry; #80/#81 replace it with a fully live DRep-lifecycle
   * source. Read on the single fold thread (the accounting + ledger projections subscribe to the
   * same bus in order), so it needs no synchronization.
   */
  private static Set<Credential> liveDRepRegistry(LedgerProjection ledgerProjection) {
    return new AbstractSet<>() {
      @Override
      public Iterator<Credential> iterator() {
        return ledgerProjection.dreps().stream()
            .map(drep -> new Credential(drep.script(), drep.hash()))
            .iterator();
      }

      @Override
      public int size() {
        return ledgerProjection.drepCount();
      }

      @Override
      public boolean contains(Object o) {
        return o instanceof Credential c
            && ledgerProjection.isRegisteredDRep(
                new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
                    c.isScript(), c.hash()));
      }
    };
  }

  /**
   * Build the reward-account withdrawal tracker and subscribe it to the ingest bus (both the
   * live-follow and backfill paths publish there), mirroring the ledger projection's rollback
   * handling. A fold/rollback error disables it rather than crashing ingest (the {@code
   * rewardsWithdrawn} field then falls back to its null stub).
   */
  private static WithdrawalTracker wireWithdrawalTracker(ChainEventBus bus) {
    WithdrawalTracker tracker = new WithdrawalTracker();
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward f -> tracker.apply(f.block());
              case ChainEvent.RollBackward b -> tracker.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> tracker.rollbackToOrigin();
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println("[bean-index] reward-account withdrawal tracker disabled: " + e);
          }
        });
    return tracker;
  }

  /**
   * Build the per-tx auxiliary-data (metadata) index and subscribe it to the ingest bus (both the
   * live-follow and backfill paths publish there), mirroring the ledger projection's rollback
   * handling. A fold/rollback error disables it rather than crashing ingest (the tx {@code
   * metadata} field then falls back to null).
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
      long optimalPoolCount,
      AccountingCatchupPlan catchup) {}

  /**
   * Whether a seeded/restored accounting projection needs the bootstrap catch-up (plan §W2c) and,
   * if so, the point to fold from ({@code resumeAfter == null} = origin, the genesis seed; a
   * snapshot point for a snapshot seed; the <em>checkpoint tip</em> for a lagging-checkpoint
   * restore — task&nbsp;#52). {@link #NONE} = no catch-up (unseeded, an in-memory/snapshot backend
   * that re-bootstraps, or a checkpoint restore that already sits at the index tip).
   *
   * <p>{@code rebuildIncrementalStake} is set only for the lagging-checkpoint restore: the restored
   * checkpoint excludes the incremental (UTxO) stake (§W2b), so the fold from the checkpoint tip
   * builds it from an <em>empty</em> base (only the gap's deltas). Once the catch-up reaches the
   * index tip, the incremental stake is re-derived from the persisted index-tip UTxO — exactly as
   * the tip-matching restore path does. A genesis/snapshot seed catch-up folds the full incremental
   * stake as it goes (from an empty genesis base, or on top of the snapshot's seeded stake), so it
   * needs no re-derivation ({@code false}).
   *
   * <p>{@code captureCompleteStake} (task&nbsp;#73) is set when the resulting fold holds the
   * COMPLETE incremental stake (a from-genesis fold, or a restore of a complete from-genesis
   * checkpoint), so the checkpoint written at the index tip carries the full state (complete
   * incremental stake + accumulators) and a next restart folds only the settled delta rather than
   * re-folding from genesis. A snapshot seed / v1-checkpoint restore leaves it {@code false}
   * (σ/pots-only checkpoint, stake re-derived from the index on restore).
   */
  public record AccountingCatchupPlan(
      boolean needed,
      IndexPoint resumeAfter,
      boolean rebuildIncrementalStake,
      boolean captureCompleteStake) {
    static final AccountingCatchupPlan NONE = new AccountingCatchupPlan(false, null, false, false);

    /** Back-compat 3-arg factory (the pre-#73 shape): captures no complete incremental stake. */
    public AccountingCatchupPlan(
        boolean needed, IndexPoint resumeAfter, boolean rebuildIncrementalStake) {
      this(needed, resumeAfter, rebuildIncrementalStake, false);
    }
  }

  /**
   * Whether an accounting projection wired with these seed/restore flags holds the COMPLETE
   * from-genesis live incremental stake (task&nbsp;#81) — the full per-output index — so a
   * checkpoint written from it (including the PERIODIC / SHUTDOWN write, {@link
   * #persistAccountingCheckpoint}) can carry the complete stake (v2) and a restart folds only the
   * settled delta rather than re-folding from genesis. True in exactly the two states {@code #73}
   * treats as complete:
   *
   * <ul>
   *   <li>a restore of a complete (v2) checkpoint ({@code checkpointRestoreComplete}) — the exact,
   *       lagging, or ahead restore all reinstate the full incremental stake; or
   *   <li>a from-genesis seed ({@code seededFromGenesisOrSnapshot} with a {@code null} resume-after
   *       ⇒ genesis) that was <em>not</em> itself restored from a (v1) checkpoint — the bootstrap
   *       fold builds the full index from origin.
   * </ul>
   *
   * <p>A snapshot seed (non-null resume-after) or a v1-checkpoint restore is <b>incomplete</b> (a
   * partial / re-derived index): it keeps the snapshot-style checkpoint and the restore re-derives
   * the incremental stake from the persisted index (the pre-#73 behaviour, unchanged). Pure and
   * side-effect-free, so the decision matrix is unit-tested directly.
   */
  static boolean holdsCompleteFromGenesisStake(
      boolean checkpointRestoreComplete,
      boolean seededFromGenesisOrSnapshot,
      IndexPoint accountingSeedResumeAfter,
      boolean restoredFromCheckpoint) {
    if (checkpointRestoreComplete) {
      return true;
    }
    return seededFromGenesisOrSnapshot
        && accountingSeedResumeAfter == null
        && !restoredFromCheckpoint;
  }

  /**
   * Build the ledger-accounting projection: seed a {@link LedgerState} from the bootstrap snapshot
   * (best-effort — unseeded ⇒ accounting-derived fields stay stubbed), wrap it, and subscribe it to
   * the ingest bus (both the live-follow and backfill paths publish there). A fold/rollback error
   * disables the projection rather than crashing ingest.
   */
  private static AccountingWiring wireAccountingProjection(
      Map<String, String> opts, ChainEventBus bus, String network, LiveIndex index) {
    LedgerState ls = new LedgerState();
    // Absolute-slot → epoch (Byron-prefix aware on mainnet); used both to construct the projection
    // below and to decide, for a lagging-checkpoint restore (task #52), whether the catch-up gap
    // stays within one epoch (safe to fold from the checkpoint tip) or crosses a boundary.
    var epochOf = EpochSlots.epochOfNetwork(network);
    long optimalPoolCount = 0;
    // Reward-evolution constants: default to the Cardano active-slot-coefficient inverse 1/f = 20 +
    // the network's Shelley epoch length, so reward balances + pots evolve across boundaries. When
    // a
    // genesis config is provided (from-genesis path) these are sourced from it instead.
    long maxLovelaceSupply = MAX_LOVELACE_SUPPLY;
    long slotCoeffInverse = 20L;
    long epochLength = "mainnet".equalsIgnoreCase(network) ? 432_000L : 86_400L;
    String snapshotDir = opts.get("--snapshot");
    String shelleyGenesis = opts.get("--shelley-genesis");
    // Bootstrap catch-up provenance (§W2c): whether the ledger was seeded (genesis/snapshot) and,
    // if so, the seed point to fold from — origin (null) for a genesis seed, the snapshot point for
    // a snapshot seed. Overridden to "no catch-up" by a checkpoint restore that already sits at the
    // index tip (below). Only consulted on a persistent backend (the fold's checkpoint lives
    // there).
    boolean seededFromGenesisOrSnapshot = false;
    IndexPoint accountingSeedResumeAfter = null;
    boolean restoredFromCheckpoint = false;
    // Task #57/#59: the deployed protocol parameters to serve /api/v1/network/protocolParams (else
    // that surface stays null-stubbed). The snapshot path decodes the FULL Conway PParams array
    // (complete); the from-genesis path seeds a PARTIAL value from the shelley-genesis (only the
    // Shelley-era fields — the later-era ones are served as documented null stubs). The
    // checkpoint-restored path leaves it null.
    ProtocolParams accountingProtocolParams = null;
    boolean accountingProtocolParamsComplete = false;
    // Task #68: the RAW positional-array Conway PParams CBOR the decoded params above came from —
    // retained (not discarded) so the governance parameter-change enactment (#71) can apply a
    // ParameterChange to it via Enact.applyParameterChange. Only the snapshot path installs it.
    byte[] accountingRawProtocolParams = null;
    // Task T5.4-F: the from-genesis pre-Conway update fold (only built on the from-genesis path
    // when
    // an alonzo + conway genesis are provided — the same inputs #78 needs) and the #78
    // launch-default
    // Conway array it logs its divergence against. Installed on the projection below.
    PreConwayUpdateFold accountingPreConwayFold = null;
    byte[] accountingPreConwayBaseline = null;
    // Task #52: the checkpoint tip a LAGGING restore resumes the catch-up from (null unless we
    // restored a checkpoint that sits strictly behind the index tip). When non-null the projection
    // is positioned at this tip and the bootstrap catch-up folds (checkpointTip, indexTip], then
    // re-derives the incremental stake from the persisted index.
    IndexPoint checkpointRestoreResumeAfter = null;
    // Task #73: a from-genesis checkpoint carries the COMPLETE incremental stake + accumulators, so
    // its restore may fold a boundary-crossing settled-store delta directly (no re-derive, no
    // genesis re-fold). These carry that state from the W2c restore decision to the projection
    // wiring
    // below: whether the restore was complete (from-genesis), whether the checkpoint sits ahead of
    // the index (edge case c — realign), and the accumulators to reinstate after the projection is
    // built.
    boolean checkpointRestoreComplete = false;
    boolean checkpointAheadOfIndex = false;
    IndexPoint checkpointRestoreAheadTip = null;
    AccountingCheckpointStore.Accumulators restoredAccumulators =
        AccountingCheckpointStore.Accumulators.EMPTY;
    if ("snapshot".equals(opts.get("--backend")) && snapshotDir != null) {
      try {
        byte[] state = Files.readAllBytes(Path.of(snapshotDir).resolve("state"));
        LedgerAccountingSeed.seedFromSnapshotState(ls, state);
        optimalPoolCount = LedgerAccountingSeed.optimalPoolCount(state);
        seededFromGenesisOrSnapshot = true;
        accountingSeedResumeAfter = index.tip().orElse(null); // the snapshot point
        // Task #57: decode the deployed protocol parameters for /network/protocolParams. Isolated
        // best-effort — a pparams decode hiccup only stubs that one surface, never the whole seed.
        // The snapshot carries the FULL Conway PParams array, so this is the complete set.
        try {
          accountingProtocolParams = SnapshotLoader.loadProtocolParams(state);
          accountingProtocolParamsComplete = true;
          // Task #68: keep the raw array too (the decoded record cannot round-trip to the wire form
          // Enact.applyParameterChange needs). Same best-effort scope — decode failure only stubs
          // it.
          accountingRawProtocolParams = SnapshotLoader.rawProtocolParams(state);
        } catch (RuntimeException ppe) {
          System.err.println(
              "[bean-index] snapshot protocol-params decode skipped (network/protocolParams"
                  + " stubbed): "
                  + ppe);
        }
        System.out.println(
            "[bean-index] seeded ledger-accounting state at epoch " + ls.currentEpoch());
      } catch (IOException | RuntimeException e) {
        System.err.println(
            "[bean-index] ledger-accounting seed unavailable (accounting fields stubbed): " + e);
      }
    } else if (shelleyGenesis != null) {
      // Genesis seed (W1a): no Conway snapshot, so seed the Byron→Shelley boundary state from the
      // network genesis JSON, and source the reward-calc constants from it too. The tick loop then
      // runs (currentEpoch 0) and σ/pots become real as the folded blocks cross boundaries. This no
      // longer requires --from-genesis: --shelley-genesis alone seeds accounting on ANY backend,
      // and
      // the bootstrap catch-up (below/§W2c) brings it up to a persisted index tip.
      try {
        GenesisAccounting.ShelleyParams shelley =
            GenesisAccounting.parseShelley(Files.readString(Path.of(shelleyGenesis)));
        // Task #40: pass the Byron funding as OptionalLong — empty when no --byron-genesis, so the
        // seed makes the reserves approximation un-missable (prominent WARN + a returned flag)
        // rather than the old easy-to-miss one-liner.
        String byronGenesis = opts.get("--byron-genesis");
        java.util.OptionalLong byronTotal =
            byronGenesis != null
                ? java.util.OptionalLong.of(
                    GenesisAccounting.parseByronTotalLovelace(
                        Files.readString(Path.of(byronGenesis))))
                : java.util.OptionalLong.empty();
        GenesisAccounting.SeedResult seedResult = GenesisAccounting.seed(ls, shelley, byronTotal);
        maxLovelaceSupply = shelley.maxLovelaceSupply();
        slotCoeffInverse = shelley.slotCoeffInverse();
        epochLength = shelley.epochLength();
        seededFromGenesisOrSnapshot = true;
        accountingSeedResumeAfter = null; // genesis seed ⇒ fold the catch-up from origin
        // Task #78/#59: seed /api/v1/network/protocolParams from the genesis files. Two modes:
        //   * COMPLETE — when the Alonzo + Conway genesis are ALSO provided, assemble the full
        //     31-field Conway PParams array from each era's LAUNCH DEFAULTS (the from-genesis
        //     equivalent of the node's cross-era translatePParams/upgradePParams), so every
        //     cardanoscan field — utxoCostPerByte/collateral/maxValueSize/priceMem/priceSteps/
        //     govActionDeposit — is served (complete=true). Install both the decoded params and the
        //     raw array (the latter lets the #71 governance parameter-change enactment re-apply a
        //     ParameterChange to it). The served value is the LAUNCH DEFAULT and may lag a later
        //     on-chain update (task #81 folds those).
        //   * PARTIAL (backward-compat) — only --shelley-genesis given: serve just the Shelley-era
        //     fields; the later-era ones stay documented null stubs (complete=false).
        // Best-effort — a parse hiccup only stubs that one surface, never the whole seed.
        String alonzoGenesis = opts.get("--alonzo-genesis");
        String conwayGenesis = opts.get("--conway-genesis");
        try {
          if (alonzoGenesis != null && conwayGenesis != null) {
            byte[] pparamsArray =
                GenesisAccounting.assembleConwayPParamsArray(
                    Files.readString(Path.of(shelleyGenesis)),
                    Files.readString(Path.of(alonzoGenesis)),
                    Files.readString(Path.of(conwayGenesis)));
            accountingProtocolParams = SnapshotLoader.protocolParamsFromArray(pparamsArray);
            accountingProtocolParamsComplete = true;
            accountingRawProtocolParams = pparamsArray;
            System.out.println(
                "[bean-index] assembled COMPLETE Conway protocol parameters from genesis"
                    + " launch defaults (later-era fields served; a governance-changed field may"
                    + " lag until the update fold — task #81)");
            // Task T5.4-F: seed the pre-Conway update fold from the SAME genesis. It walks a
            // Shelley-shape per-word array forward across each hard fork, applying the folded
            // pre-Conway `update` proposals — so a from-genesis replay reconstructs the deployed
            // pparams rather than serving only the launch defaults. Monitor-only unless
            // -Dcardano.bean.preconway.enact=true (parallel to #71's -Dcardano.bean.ratify.enact);
            // the launch-default array above is its divergence baseline.
            try {
              String shelleyJson = Files.readString(Path.of(shelleyGenesis));
              accountingPreConwayFold =
                  PreConwayUpdateFold.seed(
                      GenesisAccounting.assembleShelleyPParamsArray(shelleyJson),
                      GenesisAccounting.parsePreConwayConfig(shelleyJson),
                      GenesisAccounting.alonzoGenesisParams(
                          Files.readString(Path.of(alonzoGenesis))),
                      GenesisAccounting.conwayGenesisParams(
                          Files.readString(Path.of(conwayGenesis))),
                      EpochSlots.forNetwork(network));
              accountingPreConwayBaseline = pparamsArray;
            } catch (IOException | RuntimeException fe) {
              accountingPreConwayFold = null;
              System.err.println(
                  "[bean-index] pre-Conway update fold seed skipped (served pparams stay #78"
                      + " launch defaults): "
                      + fe);
            }
          } else {
            accountingProtocolParams =
                GenesisAccounting.parseShelleyProtocolParams(
                    Files.readString(Path.of(shelleyGenesis)));
            accountingProtocolParamsComplete = false;
          }
        } catch (IOException | RuntimeException ppe) {
          System.err.println(
              "[bean-index] genesis protocol-params seed skipped (network/protocolParams"
                  + " stubbed): "
                  + ppe);
        }
        System.out.println(
            "[bean-index] seeded ledger-accounting from genesis at epoch "
                + ls.currentEpoch()
                + " (reserves="
                + ls.pots().map(Pots::reserves).orElse(-1L)
                + (seedResult.reservesApproximate() ? ", APPROXIMATE — no --byron-genesis" : "")
                + ")");
      } catch (IOException | RuntimeException e) {
        System.err.println(
            "[bean-index] from-genesis accounting seed unavailable (accounting fields stubbed): "
                + e);
      }
    }
    // W2c restore: on a persistent backend (rocksdb / lsm) prefer a settled ledger-accounting
    // checkpoint over a fresh/genesis seed — restore the σ / rewards / pots state (avoiding a
    // re-fold from genesis) and re-derive the incremental UTxO stake from the persisted index
    // (W2b).
    //
    // Task #52: the accounting checkpoint is written periodically at the index tip, but on a
    // persisted (rocksdb) backend the index tip advances CONTINUOUSLY past it (per-block durability
    // vs a periodic checkpoint), so on restart the checkpoint routinely LAGS the index tip. The old
    // strict tip-equality gate skipped the restore in that case and re-folded σ / rewards / pots
    // from genesis on EVERY start (mainnet ≈ 45 min), never using the checkpoint it just wrote.
    // Instead: tolerate a lagging checkpoint (checkpointTip <= indexTip) — restore at the
    // checkpoint
    // tip and catch up (checkpointTip, indexTip] via the same two-stage bootstrap catch-up the
    // genesis path uses (below / §W2c), then re-derive the incremental stake. Only fall back to the
    // full genesis seed when there is NO usable checkpoint: none, or one that is genuinely unusable
    // (checkpointTip > indexTip, an empty index, a boundary-crossing gap, or corrupt/unreadable —
    // handled by loadOrEmpty).
    Optional<Path> checkpointDir = accountingCheckpointDir(opts);
    if (checkpointDir.isPresent()) {
      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.loadOrEmpty(checkpointDir.get());
      if (loaded.isPresent()) {
        IndexPoint cpTip = loaded.get().tip();
        Optional<IndexPoint> indexTip = index.tip();
        if (indexTip.isEmpty()) {
          // An empty persisted index is behind every checkpoint: the incremental stake cannot be
          // re-derived consistently, so ignore the checkpoint (the main backfill folds from the
          // seed).
          System.err.println(
              "[bean-index] accounting checkpoint tip "
                  + cpTip
                  + " but the persisted index is empty; ignoring (will re-fold the accounting"
                  + " tail)");
        } else if (cpTip.equals(indexTip.get())) {
          // Exact match: the restored state already sits at the index tip. Restore σ / rewards /
          // pots, then either restore the checkpointed incremental stake (a complete from-genesis
          // checkpoint, task #73) or re-derive it from the index-tip UTxO (a v1 / snapshot
          // checkpoint). No catch-up either way (it would re-fold what the checkpoint captured).
          ls.restore(loaded.get().snapshot());
          checkpointRestoreComplete = loaded.get().hasCompleteStake();
          String stakeSource;
          if (checkpointRestoreComplete) {
            AccountingCheckpointStore.LiveStake live = loaded.get().liveStake().orElseThrow();
            ls.restoreIncrementalStake(live.byCredential(), live.index());
            restoredAccumulators = loaded.get().accumulators();
            stakeSource =
                "restored incremental stake for " + live.byCredential().size() + " credentials";
          } else {
            int credCount = IncrementalStakeRebuild.rebuild(index, ls).size();
            stakeSource = "re-derived incremental stake for " + credCount + " credentials";
          }
          restoredFromCheckpoint = true;
          System.out.println(
              "[bean-index] restored ledger-accounting checkpoint at epoch "
                  + ls.currentEpoch()
                  + " tip="
                  + cpTip
                  + "; "
                  + stakeSource);
        } else if (cpTip.compareTo(indexTip.get()) < 0 && loaded.get().hasCompleteStake()) {
          // Lagging COMPLETE from-genesis checkpoint (task #73 — the mainnet fast-restart path):
          // restore the full state (σ / rewards / pots + the complete incremental stake +
          // accumulators) and plan a delta catch-up over (checkpointTip, indexTip] from the settled
          // store. Because the incremental stake is restored (not empty), every σ mark the delta
          // freezes is correct, so the gap MAY cross any number of epoch boundaries — no genesis
          // re-fold. No re-derive from the index (the restored stake is authoritative at cpTip).
          ls.restore(loaded.get().snapshot());
          AccountingCheckpointStore.LiveStake live = loaded.get().liveStake().orElseThrow();
          ls.restoreIncrementalStake(live.byCredential(), live.index());
          restoredAccumulators = loaded.get().accumulators();
          restoredFromCheckpoint = true;
          checkpointRestoreComplete = true;
          checkpointRestoreResumeAfter = cpTip;
          System.out.println(
              "[bean-index] restored complete ledger-accounting checkpoint at epoch "
                  + ls.currentEpoch()
                  + " tip="
                  + cpTip
                  + "; lags index tip "
                  + indexTip.get()
                  + " — folding only the settled delta (no genesis re-fold, task #73)");
        } else if (cpTip.compareTo(indexTip.get()) < 0
            && epochOf.applyAsLong(cpTip.slot()) == epochOf.applyAsLong(indexTip.get().slot())) {
          // Lagging v1 / snapshot checkpoint WITHIN the current epoch (task #52): restore σ/pots
          // and
          // plan a same-epoch catch-up over (checkpointTip, indexTip]. Since the gap stays inside
          // one epoch no σ mark is frozen mid-gap, so the empty incremental stake left by restore()
          // is harmless during the fold and is re-derived from the index once caught up.
          ls.restore(loaded.get().snapshot());
          restoredFromCheckpoint = true;
          checkpointRestoreResumeAfter = cpTip;
          System.out.println(
              "[bean-index] restored ledger-accounting checkpoint at epoch "
                  + ls.currentEpoch()
                  + " tip="
                  + cpTip
                  + "; lags index tip "
                  + indexTip.get()
                  + " within epoch "
                  + epochOf.applyAsLong(cpTip.slot())
                  + " — catching up the gap (no genesis re-fold)");
        } else if (cpTip.compareTo(indexTip.get()) > 0 && loaded.get().hasCompleteStake()) {
          // Checkpoint AHEAD of the index (task #73, edge case c): the persisted index rolled back
          // /
          // was rebuilt below where accounting was checkpointed. REALIGN, do not reset to genesis —
          // restore the full complete state at cpTip and arm the re-delivery skip so the main
          // backfill / live follow (which re-delivers the settled, immutable (indexTip, cpTip]
          // blocks the checkpoint already folded) skips them and carries the projection forward
          // from
          // cpTip. The projection is positioned ahead below.
          ls.restore(loaded.get().snapshot());
          AccountingCheckpointStore.LiveStake live = loaded.get().liveStake().orElseThrow();
          ls.restoreIncrementalStake(live.byCredential(), live.index());
          restoredAccumulators = loaded.get().accumulators();
          restoredFromCheckpoint = true;
          checkpointRestoreComplete = true;
          checkpointAheadOfIndex = true;
          checkpointRestoreAheadTip = cpTip;
          System.out.println(
              "[bean-index] restored complete ledger-accounting checkpoint at epoch "
                  + ls.currentEpoch()
                  + " tip="
                  + cpTip
                  + " AHEAD of index tip "
                  + indexTip.get()
                  + " — realigning forward via the settled re-delivery (no genesis re-fold, #73)");
        } else {
          // Unusable v1 / snapshot checkpoint: ahead of the index, or a boundary-crossing gap whose
          // (checkpoint-excluded) incremental stake cannot be re-derived at the checkpoint tip.
          // Fall
          // back to the always-correct genesis seed + re-fold.
          System.err.println(
              "[bean-index] accounting checkpoint tip "
                  + cpTip
                  + " unusable against index tip "
                  + indexTip.get()
                  + " (ahead of the index, or the gap crosses an epoch boundary without a complete"
                  + " incremental stake); ignoring (will re-fold the accounting tail from the"
                  + " seed)");
        }
      }
    }
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
            ls,
            epochOf,
            maxLovelaceSupply,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            slotCoeffInverse,
            epochLength);
    // Task #52 / #73: a lagging-checkpoint restore positions the projection at the restored
    // checkpoint tip (without folding a block), so the bootstrap catch-up's settled-store fold and
    // relay stage both resume from there and the first gap block passes the monotonic/contiguity
    // guards. An AHEAD complete checkpoint (edge case c) instead arms the re-delivery skip so the
    // main backfill realigns the projection forward from cpTip.
    if (checkpointAheadOfIndex) {
      accounting.positionAtRestoredCheckpointAheadOfIndex(checkpointRestoreAheadTip);
    } else if (checkpointRestoreResumeAfter != null) {
      accounting.positionAtRestoredCheckpoint(checkpointRestoreResumeAfter);
    }
    // Task #73: reinstate the projection-local accumulators (in-progress tx count + lifetime
    // per-pool
    // blocks/rewards) from a complete from-genesis checkpoint, so the served lifetime surfaces do
    // not
    // restart from zero. A v1 / snapshot checkpoint carries EMPTY accumulators (harmless no-op).
    if (checkpointRestoreComplete) {
      accounting.restoreAccumulators(
          restoredAccumulators.txThisEpoch(),
          restoredAccumulators.lifetimeBlocks(),
          restoredAccumulators.lifetimePoolRewards());
    }
    // Task #81: mark the projection as holding the COMPLETE from-genesis incremental stake when it
    // was genesis-seeded (folded forward) or restored from a complete (v2) checkpoint, so the
    // PERIODIC / SHUTDOWN checkpoint write (persistAccountingCheckpoint) keeps the checkpoint
    // complete instead of downgrading it to the incomplete (v1) form on every tick — which would
    // re-introduce the boundary-crossing genesis re-fold #73 fixed only for the bootstrap write.
    if (holdsCompleteFromGenesisStake(
        checkpointRestoreComplete,
        seededFromGenesisOrSnapshot,
        accountingSeedResumeAfter,
        restoredFromCheckpoint)) {
      accounting.markHoldsCompleteStake();
    }
    // Per-epoch history retention for the cardanoscan HISTORICAL pages: the projection snapshots
    // each settled epoch at the boundary tick into this bounded store. Two bounds: --history-epochs
    // for the cheap aggregate snapshots (deep) and --history-reward-epochs for the heavy
    // per-credential reward deltas (shallow — delegator-scale).
    int historyEpochs =
        Integer.parseInt(
            opts.getOrDefault(
                "--history-epochs", Integer.toString(LedgerAccountingHistory.DEFAULT_MAX_EPOCHS)));
    int historyRewardEpochs =
        Integer.parseInt(
            opts.getOrDefault(
                "--history-reward-epochs",
                Integer.toString(LedgerAccountingHistory.DEFAULT_MAX_REWARD_EPOCHS)));
    LedgerAccountingHistory history =
        new LedgerAccountingHistory(historyEpochs, historyRewardEpochs);
    accounting.retainHistoryIn(history);
    // Genesis-derived wall-clock (tasks #21/#64): when a shelley-genesis is provided the epoch
    // start/end AND block/transaction timestamps become real. The clock is era-aware — uniform-slot
    // networks use systemStart + firstSlot·slotLength; mainnet uses the Byron-prefix schedule (20s
    // slots until the Shelley hard-fork slot, 1s thereafter), so it is now installed for mainnet
    // too.
    if (shelleyGenesis != null) {
      try {
        EpochTime epochTime =
            GenesisAccounting.parseEpochTime(
                Files.readString(Path.of(shelleyGenesis)), network, EpochSlots.forNetwork(network));
        accounting.withEpochTime(epochTime);
        System.out.println(
            "[bean-index] wall-clock wired from genesis systemStart " + epochTime.systemStart());
      } catch (IOException | RuntimeException e) {
        System.err.println(
            "[bean-index] wall-clock unavailable (block/tx/epoch times stubbed): " + e);
      }
    }
    // Task #57/#59: install the decoded protocol parameters so /api/v1/network/protocolParams
    // serves the real deployed values (else that surface stays null-stubbed + documented). The
    // completeness flag distinguishes the full snapshot-decoded set from a partial from-genesis
    // Shelley seed (whose later-era fields are served as documented null stubs).
    if (accountingProtocolParams != null) {
      accounting.withProtocolParams(accountingProtocolParams, accountingProtocolParamsComplete);
    }
    // Task #68: retain the raw positional-array pparams for the governance parameter-change
    // enactment (#71 runs Enact.applyParameterChange against it). Snapshot path only.
    if (accountingRawProtocolParams != null) {
      accounting.withRawProtocolParams(accountingRawProtocolParams);
    }
    // Task T5.4-F: install the from-genesis pre-Conway update fold (built above from the same
    // genesis on the from-genesis complete-params path). MONITOR-ONLY unless the parallel flag
    // -Dcardano.bean.preconway.enact=true is set (gated on the snapshot cross-check the same way
    // #71
    // gates on -Dcardano.bean.ratify.enact): monitor computes + logs the evolved array and its
    // divergence vs the #78 launch default each boundary, leaving the served pparams byte-exact;
    // enforce installs the evolved Conway array once the fold reaches Conway shape and hands it to
    // #71, AND feeds the reward calc the on-chain decentralisation-d ramp it enacts (task #20/#42).
    // Monitor mode changes NO served surface — neither the pparams nor the reward-d — so the
    // enforce flag gates the decentralisation wiring too (the reward amounts are a served surface).
    if (accountingPreConwayFold != null) {
      boolean preConwayEnforce = Boolean.getBoolean("cardano.bean.preconway.enact");
      accounting.withPreConwayUpdateFold(
          accountingPreConwayFold, accountingPreConwayBaseline, preConwayEnforce);
      if (preConwayEnforce && accounting.decentralisationSchedule().isEmpty()) {
        accounting.withDecentralisationSchedule(
            accountingPreConwayFold.asDecentralisationSchedule());
      }
      System.out.printf(
          "🔬 pre-Conway update fold installed on accounting projection (T5.4-F) — %s%n",
          preConwayEnforce
              ? "ENFORCE (-Dcardano.bean.preconway.enact): installs the evolved Conway array +"
                  + " sources the reward decentralisation-d ramp from on-chain updates"
              : "monitor-only: served pparams + reward-d UNCHANGED, logs the evolved array +"
                  + " divergence per boundary");
    }
    AtomicBoolean healthy = new AtomicBoolean(true);
    bus.subscribe(
        event -> {
          if (!healthy.get()) {
            return;
          }
          try {
            switch (event) {
              case ChainEvent.RollForward f -> accounting.apply(f.block());
              case ChainEvent.RollBackward b -> accounting.rollbackTo(b.target());
              case ChainEvent.RollBackwardToOrigin ignored -> healthy.set(false); // below the seed
            }
          } catch (RuntimeException e) {
            healthy.set(false);
            System.err.println(
                "[bean-index] ledger-accounting projection disabled after error: " + e);
          }
        });
    // Bootstrap catch-up plan (§W2c): needed only on a persistent backend (where the fold's
    // checkpoint lives) when the projection was freshly seeded (genesis/snapshot) and was NOT just
    // restored from a checkpoint at the index tip. An in-memory / snapshot backend re-bootstraps
    // and
    // the main backfill folds the whole chain through the bus, so no separate catch-up is required.
    AccountingCatchupPlan catchup;
    if (checkpointRestoreResumeAfter != null && checkpointRestoreComplete) {
      // Lagging COMPLETE from-genesis checkpoint (task #73): fold only the settled delta
      // (checkpointTip, indexTip] — which may cross epoch boundaries, since the restored
      // incremental
      // stake keeps every σ mark correct — and DO NOT re-derive from the index (the restored stake
      // is authoritative). Re-checkpoint the full state at the new index tip
      // (captureCompleteStake).
      catchup = new AccountingCatchupPlan(true, checkpointRestoreResumeAfter, false, true);
    } else if (checkpointRestoreResumeAfter != null) {
      // Lagging v1 / snapshot checkpoint restore (task #52): fold (checkpointTip, indexTip] from
      // the
      // checkpoint tip, then re-derive the incremental stake from the persisted index once caught
      // up.
      catchup = new AccountingCatchupPlan(true, checkpointRestoreResumeAfter, true, false);
    } else if (checkpointDir.isPresent()
        && seededFromGenesisOrSnapshot
        && !restoredFromCheckpoint) {
      // Genesis/snapshot seed on a persistent backend: fold the settled tail from the seed point. A
      // GENESIS seed (resumeAfter == null) folds the whole UTxO from origin, so its checkpoint
      // captures the complete incremental stake (task #73); a snapshot seed does not.
      boolean fromGenesis = accountingSeedResumeAfter == null;
      catchup = new AccountingCatchupPlan(true, accountingSeedResumeAfter, false, fromGenesis);
    } else {
      catchup = AccountingCatchupPlan.NONE;
    }
    return new AccountingWiring(accounting, history, optimalPoolCount, catchup);
  }

  /**
   * The projections directory holding the settled ledger-accounting checkpoint for a persistent
   * backend (rocksdb / lsm), or empty for the snapshot / in-memory backend — which always
   * re-bootstraps, so a checkpoint is moot (plan §W2c). This is the guard that confines the
   * checkpoint read/write to the two persistent backends.
   */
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
              db,
              accounting,
              decoder,
              tip,
              plan.resumeAfter(),
              checkpointDir,
              plan.captureCompleteStake());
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
        // Stage 1 already reached the index tip (the settled store held the whole gap). On a
        // checkpoint-restore catch-up (task #52), re-derive the incremental stake now.
        rebuildIncrementalStakeAfterCheckpointRestore(plan, index, accounting, tip);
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
              accounting,
              tip,
              source,
              checkpointDir,
              relayCatchupRetry(opts),
              plan.captureCompleteStake());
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
      // The relay stage did not reach T_idx. Task #60: a NEAR-TIP divergence / short landing
      // (DIVERGED or INCOMPLETE with the projection within the volatile window of the index tip) is
      // a normal tip reorg — the accounting's own relay connection and the index's N2N follow saw
      // different blocks at the tip. Do NOT freeze it (a degraded projection drops every subsequent
      // bus event, so the live follow could never advance it — it stays stale one block short
      // FOREVER). Instead hand off to the live follow: it delivers the INDEX's own blocks (the
      // authoritative chain the accounting must converge to), reconciles the residual reorg via its
      // bounded rollbackTo path, carries the accounting to the index's EXACT tip, then tracks it
      // live (stale:false). Only a genuinely-unrecoverable outcome (INTERSECT_NOT_FOUND /
      // ROLLED_BACK_BELOW_FLOOR / TIMED_OUT / PEER_ERROR) or a divergence/short landing FAR below
      // the tip still FREEZES the projection (BUG-1) so the live follow cannot silently fold across
      // a large gap and pin a corrupt checkpoint at shutdown.
      if (!relay.reachedTip()) {
        if (AccountingRelayCatchup.recoverableViaLiveFollow(
            relay.outcome(), accounting.tip(), tip, accounting.maxRollbackDepth())) {
          System.out.println(
              "[bean-index] accounting relay catch-up outcome="
                  + relay.outcome()
                  + " at/near index tip "
                  + tip
                  + " (accounting tip "
                  + accounting.tip().orElse(null)
                  + "); NOT degrading — handing off to the live follow to reconcile the tip reorg"
                  + " and converge to the index tip");
          accounting.handOffToLiveFollow();
        } else {
          accounting.markDegraded(
              "relay catch-up did not reach index tip "
                  + tip
                  + " (outcome="
                  + relay.outcome()
                  + ")");
        }
      } else {
        // The relay stage closed the gap to the index tip. On a checkpoint-restore catch-up
        // (task #52), re-derive the incremental stake from the persisted index-tip UTxO.
        rebuildIncrementalStakeAfterCheckpointRestore(plan, index, accounting, tip);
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

  /**
   * After a lagging-checkpoint restore catch-up (task&nbsp;#52) reaches the index tip, re-derive
   * the incremental (UTxO) stake from the persisted index. The restored checkpoint excludes the
   * incremental stake (§W2b), so the fold from the checkpoint tip built it from an <em>empty</em>
   * base (only the gap's deltas); re-deriving it from the index-tip UTxO — exactly as the
   * tip-matching restore path does ({@link IncrementalStakeRebuild}) — makes the live σ consistent.
   * A no-op unless the plan is a checkpoint-restore catch-up ({@code rebuildIncrementalStake}) that
   * actually reached the index tip and is not degraded (a short catch-up leaves the projection
   * frozen and is never re-derived, per the BUG-1 guard).
   */
  private static void rebuildIncrementalStakeAfterCheckpointRestore(
      AccountingCatchupPlan plan,
      LiveIndex index,
      LedgerAccountingProjection accounting,
      IndexPoint indexTip) {
    if (!plan.rebuildIncrementalStake()
        || accounting.isDegraded()
        || !accounting.tip().map(indexTip::equals).orElse(false)) {
      return;
    }
    int credCount = IncrementalStakeRebuild.rebuild(index, accounting.ledger()).size();
    System.out.println(
        "[bean-index] checkpoint-restore catch-up reached "
            + indexTip
            + "; re-derived incremental stake for "
            + credCount
            + " credentials");
  }

  /**
   * The wall-clock bound on the stage-2 relay gap fetch (BUG-2), from {@code
   * --relay-catchup-timeout-sec} (default 120s). A value {@code ≤ 0} disables the watchdog (the
   * fetch runs unbounded, e.g. for a deliberately long one-off gap close). The timeout is an
   * <em>idle</em> deadline: it fires only when the relay delivers no event for this long (stuck at
   * its own tip), never mid-progress, so a large-but-advancing gap fetch is not aborted.
   */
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

  /**
   * A from-genesis-seeded accounting projection for the offline LSM build, or {@code null} when no
   * genesis config ({@code --shelley-genesis}) is given — in which case the LSM build folds no
   * accounting (exactly as before) and writes no checkpoint. Mirrors the from-genesis seed the
   * runtime serve path uses ({@link #wireAccountingProjection}): reserves come from the Byron
   * genesis funding ({@code --byron-genesis}, defaulting to max supply with a warning), the
   * reward-calc constants from the Shelley genesis.
   */
  private static LedgerAccountingProjection buildLsmAccounting(
      Map<String, String> opts, String network) throws IOException {
    String shelleyGenesis = opts.get("--shelley-genesis");
    if (shelleyGenesis == null) {
      return null;
    }
    LedgerState ls = new LedgerState();
    GenesisAccounting.ShelleyParams shelley =
        GenesisAccounting.parseShelley(Files.readString(Path.of(shelleyGenesis)));
    long byronTotal = 0L;
    String byronGenesis = opts.get("--byron-genesis");
    if (byronGenesis != null) {
      byronTotal =
          GenesisAccounting.parseByronTotalLovelace(Files.readString(Path.of(byronGenesis)));
    } else {
      System.err.println(
          "[bean-index] LSM build: no --byron-genesis; reserves default to maxLovelaceSupply"
              + " (mainnet reserves need the Byron genesis funding)");
    }
    GenesisAccounting.seed(ls, shelley, byronTotal);
    System.out.println(
        "[bean-index] LSM build folds ledger-accounting from genesis at epoch "
            + ls.currentEpoch());
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
            ls,
            EpochSlots.epochOfNetwork(network),
            shelley.maxLovelaceSupply(),
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            shelley.slotCoeffInverse(),
            shelley.epochLength());
    // Task #81: the LSM build folds the whole chain from genesis into this projection, so its
    // checkpoint (written by the caller via persistAccountingCheckpoint) must carry the complete
    // incremental stake — otherwise the first runtime restart off the LSM would re-fold from
    // genesis.
    accounting.markHoldsCompleteStake();
    return accounting;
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
   * <p><b>Task&nbsp;#81.</b> When the projection holds the complete from-genesis incremental stake
   * ({@link LedgerAccountingProjection#holdsCompleteStake()}) this writes a COMPLETE (v2)
   * checkpoint — the σ / rewards / pots snapshot <em>plus</em> the full incremental stake +
   * accumulators — so a boundary-crossing restart folds only the settled delta. Otherwise (a
   * snapshot seed / v1 restore) it writes the snapshot-style (v1) checkpoint whose incremental
   * stake the restore re-derives from the persisted UTxO (W2b). Before #81 this <em>always</em>
   * wrote v1, silently downgrading the complete checkpoint the bootstrap fold (#73) produced on
   * every periodic tick. Public as a test seam (like {@link #catchUpAccounting}), so the regression
   * coverage can pin the complete-write + that a degraded projection is not persisted.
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
    // Task #81: write a COMPLETE (v2) checkpoint when the projection holds the full from-genesis
    // incremental stake, so a next restart folds only the settled delta rather than re-folding from
    // genesis. A snapshot-seeded / v1-restored projection stays on the snapshot-style (v1) write
    // (stake re-derived from the index on restore). Routed through AccountingCheckpointWriter — the
    // single assembler the bootstrap + relay catch-up stages share — so the periodic/shutdown write
    // cannot drift from them.
    boolean complete = accounting.holdsCompleteStake();
    ProjectionSnapshot checkpoint =
        AccountingCheckpointWriter.write(projectionsDir, tip, accounting, complete);
    System.out.println(
        "[bean-index] persisted "
            + (complete ? "complete " : "")
            + "ledger-accounting checkpoint at epoch "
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

    /** As above, with optional confirmed DEX trackers for the rich API's {@code /dex/*} routes. */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        DexApi dexApi)
        throws IOException {
      return start(index, blockStore, submitter, ports, handleIndex, null, dexApi);
    }

    /** As above, with optional ledger projection and confirmed DEX trackers. */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi)
        throws IOException {
      return start(
          index, blockStore, submitter, ports, handleIndex, ledgerProjection, dexApi, 1, null);
    }

    /**
     * As above, with the network nibble + epoch→first-slot map for the epoch-scoped Rich routes.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          null,
          0);
    }

    /** As above, with only the optional Leios object store (no accounting projections). */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LeiosIndex leiosIndex)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          null,
          0,
          null,
          null,
          null,
          leiosIndex,
          () -> true,
          null);
    }

    /**
     * As above, with the ledger-accounting projection (reward/σ/pots) + optimal-pool-count that
     * back the cardanoscan-compat surface's pool stats / network state / epoch routes.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          null,
          null);
    }

    /**
     * As above, with the per-epoch {@link LedgerAccountingHistory} retention store that backs the
     * cardanoscan HISTORICAL pages (past-epoch aggregates + reward-account reward history) and the
     * governance vote-delegation tracker that backs the DRep voting-power field. Delegates with no
     * withdrawal tracker.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          null);
    }

    /**
     * As above, with the {@link WithdrawalTracker} that backs a reward account's cumulative {@code
     * rewardsWithdrawn} on the cardanoscan surface. Delegates with no Leios object store.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          withdrawalTracker,
          null);
    }

    /**
     * Fullest form: also with the optional Leios object-store APIs (staged Leios indexer readiness)
     * that back the Rich/Ogmios {@code /leios/*} surface.
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker,
        LeiosIndex leiosIndex)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          withdrawalTracker,
          leiosIndex,
          () -> true,
          null);
    }

    /**
     * The ledger-accounting projections (cardanoscan surface) + the optional Leios object store +
     * projection-backed API readiness supplied by the runtime backend. Delegates with no per-asset
     * CIP-25 metadata index (the asset {@code metadata} field then serves only the live CIP-68
     * datum path).
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker,
        LeiosIndex leiosIndex,
        java.util.function.BooleanSupplier projectionApisReady,
        TxMetadataProjection txMetadata)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          withdrawalTracker,
          leiosIndex,
          projectionApisReady,
          txMetadata,
          null);
    }

    /**
     * With the per-asset on-chain CIP-25 metadata index ({@code assetMetadata}) backing the
     * cardanoscan asset {@code metadata} field. Delegates with no constitutional-committee fold
     * (the {@code /governance/committee} route then stays null-stubbed).
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker,
        LeiosIndex leiosIndex,
        java.util.function.BooleanSupplier projectionApisReady,
        TxMetadataProjection txMetadata,
        AssetMetadataProjection assetMetadata)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          withdrawalTracker,
          leiosIndex,
          projectionApisReady,
          txMetadata,
          assetMetadata,
          null);
    }

    /**
     * Fullest form: also with the constitutional-committee fold ({@code committeeTracker}) backing
     * the cardanoscan {@code /governance/committee} route (task #69).
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker,
        LeiosIndex leiosIndex,
        java.util.function.BooleanSupplier projectionApisReady,
        TxMetadataProjection txMetadata,
        AssetMetadataProjection assetMetadata,
        CommitteeStateTracker committeeTracker)
        throws IOException {
      return start(
          index,
          blockStore,
          submitter,
          ports,
          handleIndex,
          ledgerProjection,
          dexApi,
          networkId,
          epochToFirstSlot,
          accounting,
          optimalPoolCount,
          accountingHistory,
          governanceTracker,
          withdrawalTracker,
          leiosIndex,
          projectionApisReady,
          txMetadata,
          assetMetadata,
          committeeTracker,
          OffChainTokenMetadataSource.NONE);
    }

    /**
     * Fullest form: also with the optional off-chain <b>CIP-26</b> token-registry source ({@code
     * offChain}) backing the cardanoscan asset {@code metadata} field's off-chain
     * ticker/decimals/logo/url enrichment. {@link OffChainTokenMetadataSource#NONE} keeps the
     * deterministic network-free default; {@code --token-registry} wires a real source (task #79).
     */
    public static Servers start(
        QueryIndex index,
        BlockStore blockStore,
        TxSubmitter submitter,
        Ports ports,
        HandleIndex handleIndex,
        LedgerProjection ledgerProjection,
        DexApi dexApi,
        int networkId,
        java.util.function.LongUnaryOperator epochToFirstSlot,
        LedgerAccountingProjection accounting,
        long optimalPoolCount,
        LedgerAccountingHistory accountingHistory,
        GovernanceStateTracker governanceTracker,
        WithdrawalTracker withdrawalTracker,
        LeiosIndex leiosIndex,
        java.util.function.BooleanSupplier projectionApisReady,
        TxMetadataProjection txMetadata,
        AssetMetadataProjection assetMetadata,
        CommitteeStateTracker committeeTracker,
        OffChainTokenMetadataSource offChain)
        throws IOException {
      KupoHttpServer kupo = new KupoHttpServer(index);
      OgmiosServer ogmios =
          new OgmiosServer(index, ledgerProjection, submitter, leiosIndex, projectionApisReady);
      OgmiosWebSocketServer ogmiosWs =
          new OgmiosWebSocketServer(
              index, ledgerProjection, submitter, blockStore, leiosIndex, projectionApisReady);
      UtxoRpcServer utxorpc = new UtxoRpcServer(index, blockStore);
      RichHttpServer rich =
          new RichHttpServer(
              index,
              handleIndex,
              dexApi,
              ledgerProjection,
              networkId,
              epochToFirstSlot,
              leiosIndex,
              projectionApisReady);
      // The cardanoscan.io-compatible surface (kalxas.com / kalxas.rest) — shares the same index /
      // block store / ledger + accounting projections; emits cardanoscan's JSON shapes. The
      // governance tracker backs the DRep voting-power field.
      CardanoscanHttpServer cardanoscan =
          new CardanoscanHttpServer(
              index,
              blockStore,
              ledgerProjection,
              accounting,
              accountingHistory,
              handleIndex,
              networkId,
              epochToFirstSlot,
              optimalPoolCount,
              governanceTracker,
              withdrawalTracker,
              txMetadata,
              assetMetadata,
              committeeTracker,
              offChain);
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

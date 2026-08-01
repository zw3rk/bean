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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import com.zw3rk.bean.sentry.body.BodyFetcher;
import com.zw3rk.bean.sentry.body.HttpBodyFetcher;
import com.zw3rk.bean.storage.RollbackUtxoStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entry point for the <b>deep dry-run validator</b> (ADR-0025): one process per network. It
 * assembles the built components into the quarantined service:
 *
 * <ol>
 *   <li>bootstrap {@link LiveLedgerState} from the network's Mithril snapshot (off-heap UTxO +
 *       pparams at the snapshot tip);
 *   <li>each tick, evolve the UTxO by the captured blocks ({@link BlockEvolveFeed}) — advancing the
 *       tip — then drain the captured txs ({@link CapturedTxFeed}), judge each against the tip
 *       ({@link DryRunValidator}: phase-1 + phase-2), and write the verdicts ({@link VerdictWriter}
 *       → {@code tx_validation_result.jsonl}, loaded to ClickHouse by {@code load.sh}).
 * </ol>
 *
 * <p>Quarantined: the ledger view is read-only w.r.t. the network and never admits/diffuses/forges.
 * Config is a {@code .properties} file (first arg) under {@code -Dsentry.<key>} overrides,
 * mirroring the enricher/validator mains. {@code validator.interval.millis=0} makes a single
 * backfill pass.
 */
public final class DryRunValidatorMain {

  private DryRunValidatorMain() {}

  public static void main(String[] args) throws InterruptedException, IOException {
    Properties props = loadConfig(args.length > 0 ? args[0] : "config/sentry-dryrun.properties");

    String network = props.getProperty("validator.network", "preview").trim();
    int networkId = Integer.parseInt(props.getProperty("validator.network.id", "0").trim());
    Path snapshotDir = Path.of(props.getProperty("validator.snapshot.dir", "snapshot"));
    Path lsmDir = Path.of(props.getProperty("validator.lsm.dir", "sentry-dryrun-utxo"));
    Path dataDir = Path.of(props.getProperty("validator.data.dir", "sentry-ingest-data"));
    Path outDir = Path.of(props.getProperty("validator.out.dir", "sentry-validated"));
    String nodeId = props.getProperty("validator.node.id", network + "-dryrun").trim();
    long interval = Long.parseLong(props.getProperty("validator.interval.millis", "30000").trim());
    String coordinatorUrl = props.getProperty("validator.coordinator.url", "").trim();
    if (coordinatorUrl.isEmpty()) {
      System.err.println(
          "validator.coordinator.url is required (where block + tx bodies are fetched)");
      return;
    }

    BodyFetcher fetcher = new HttpBodyFetcher(coordinatorUrl);
    System.err.printf(
        "⚖️  bean-sentry deep dry-run validator: net=%s id=%d snapshot=%s lsm=%s out=%s"
            + " interval=%dms%n",
        network, networkId, snapshotDir, lsmDir, outDir, interval);

    Path checkpointFile =
        lsmDir.resolveSibling(lsmDir.getFileName().toString() + ".resume.checkpoint");
    RollbackUtxoStore.ChainIdentity chainIdentity = LiveLedgerState.chainIdentity(network);
    try (LiveLedgerState state =
        openOrBootstrap(snapshotDir, networkId, lsmDir, checkpointFile, chainIdentity)
            .checkpointTo(checkpointFile)) {
      state.tip().ifPresent(t -> System.err.printf("UTxO current at slot %d%n", t.slot()));
      BlockEvolveFeed evolve = new BlockEvolveFeed(dataDir, fetcher, state, network);
      CapturedTxFeed txFeed = new CapturedTxFeed(dataDir, outDir, fetcher);
      DryRunValidator validator = new DryRunValidator(networkId);

      // §5c: stream verdicts straight to ClickHouse when validator.clickhouse.url is set (retires
      // the
      // batch load); otherwise write tx_validation_result.jsonl for load.sh.
      try (VerdictSink verdicts = verdictSink(props, outDir, nodeId)) {
        CapturedTxFeed.Sink sink = captured -> verdicts.write(validator.validate(captured, state));

        if (interval <= 0) {
          int blocks = evolve.evolveOnce();
          int txs = txFeed.drainOnce(sink);
          verdicts.flush();
          System.err.printf(
              "one-shot: applied %d block(s), validated %d tx(s); exiting%n", blocks, txs);
          return;
        }

        AtomicBoolean running = new AtomicBoolean(true);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> running.set(false)));
        int sincePparamsRefresh = 0;
        while (running.get()) {
          int blocks = evolve.evolveOnce(); // advance the UTxO/tip first…
          int txs = txFeed.drainOnce(sink); // …then judge captured txs against the new tip
          verdicts.flush(); // make this pass's verdicts durable
          if (blocks > 0 || txs > 0) {
            System.err.printf(
                "applied %d block(s) (tip %d), validated %d tx(s)%n",
                blocks, state.tip().map(t -> t.slot()).orElse(0L), txs);
          }
          // §3b: re-pin pparams from the node-refreshed snapshot so an enacted governance
          // ParameterChange (which the snapshot's state already reflects) is picked up — we do not
          // re-run Conway ratification here.
          if (++sincePparamsRefresh >= PPARAMS_REFRESH_PASSES) {
            refreshPparams(state, snapshotDir, networkId);
            sincePparamsRefresh = 0;
          }
          Thread.sleep(interval);
        }
      }
    }
  }

  /** ClickHouse verdict sink (§5c) when validator.clickhouse.url is set; else the JSONL writer. */
  private static VerdictSink verdictSink(Properties props, Path outDir, String nodeId) {
    String chUrl = props.getProperty("validator.clickhouse.url", "").trim();
    if (chUrl.isEmpty()) {
      return new VerdictWriter(outDir.resolve("tx_validation_result.jsonl"), nodeId);
    }
    return new ClickHouseVerdictSink(
        chUrl,
        props.getProperty("validator.clickhouse.database", "sentry"),
        props.getProperty("validator.clickhouse.table", "tx_validation_result"),
        props.getProperty("validator.clickhouse.user", ""),
        props.getProperty("validator.clickhouse.password", ""),
        nodeId);
  }

  /**
   * Passes between pparams refreshes (≈ hours at the default interval; pparams change ≤ per epoch).
   */
  private static final int PPARAMS_REFRESH_PASSES = 240;

  /** Re-pin {@code state}'s protocol parameters from the snapshot's current {@code state} file. */
  private static void refreshPparams(LiveLedgerState state, Path snapshotDir, int networkId) {
    try (LedgerSnapshotReader reader =
        LedgerSnapshotReader.open(snapshotDir, networkId, LedgerSnapshotReader.Limits.defaults())) {
      byte[] raw = reader.header().rawProtocolParametersCbor();
      String newHash =
          java.util.HexFormat.of().formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(raw));
      if (!newHash.equals(state.protocolParamsHash())) {
        state.repin(raw);
        System.err.printf("re-pinned protocol parameters (pparams hash → %s)%n", newHash);
      }
    } catch (IOException | RuntimeException e) {
      System.err.println("pparams refresh failed (keeping current): " + e.getMessage());
    }
  }

  /**
   * Durable resume (§5b): if a prior run left a checkpoint, reopen the persisted rollback store at
   * that exact durable point (no snapshot re-scan — the feed re-applies only the volatile suffix).
   * Without a checkpoint, an existing store may reopen only at the snapshot's exact base; any
   * mismatch fails closed instead of guessing a restore point.
   */
  private static LiveLedgerState openOrBootstrap(
      Path snapshotDir,
      int networkId,
      Path lsmDir,
      Path checkpointFile,
      RollbackUtxoStore.ChainIdentity chainIdentity)
      throws IOException {
    byte[] protocolParams;
    LedgerStatePoint snapshotPoint = null;
    try (LedgerSnapshotReader reader =
        LedgerSnapshotReader.open(snapshotDir, networkId, LedgerSnapshotReader.Limits.defaults())) {
      LedgerSnapshotReader.Header header = reader.header();
      protocolParams = header.rawProtocolParametersCbor();
      if (header.frontier() instanceof LedgerSnapshotReader.At at) {
        snapshotPoint = new LedgerStatePoint(at.slot(), at.hash());
      }
    }
    var resume = LiveLedgerState.readCheckpoint(checkpointFile);
    if (resume.isPresent()) {
      LiveLedgerState state =
          LiveLedgerState.reopen(lsmDir, protocolParams, resume.get(), chainIdentity);
      System.err.printf(
          "resumed from checkpoint at slot %d (no snapshot re-scan)%n", resume.get().slot());
      return state;
    }
    if (Files.exists(lsmDir)) {
      return snapshotPoint == null
          ? LiveLedgerState.reopenOrigin(lsmDir, protocolParams, chainIdentity)
          : LiveLedgerState.reopen(lsmDir, protocolParams, snapshotPoint, chainIdentity);
    }
    return LiveLedgerState.bootstrap(snapshotDir, networkId, lsmDir, chainIdentity);
  }

  /** Load the {@code .properties} file (if present) then layer {@code -Dsentry.<key>} overrides. */
  private static Properties loadConfig(String path) {
    Properties props = new Properties();
    Path configFile = Path.of(path);
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    String prefix = "sentry.";
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith(prefix) && name.length() > prefix.length()) {
        props.setProperty(name.substring(prefix.length()), System.getProperty(name));
      }
    }
    return props;
  }
}

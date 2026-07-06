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
package com.zw3rk.bean.index.anchor;

import com.zw3rk.bean.index.backfill.ClickHouseClient;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Standalone entry-point for the ADR-0036 anchor retry pass. Runs one pass of {@link
 * AnchorRetryJob} and exits — <b>no node restart, no RocksDB, no ImmutableDb required</b>.
 *
 * <p>The pass reads the failed anchor set ({@code hash_verified IN ('UNFETCHABLE','MISMATCH')})
 * from ClickHouse, re-fetches each via {@link AnchorResolver} (redirect-following), and writes a
 * superseding row back so a now-resolvable anchor flips to OK on the next
 * {@code ReplacingMergeTree} merge. This avoids the ~90-minute mainnet rebuild that a full
 * bean-index node restart would incur.
 *
 * <h3>Usage (from the deployed bundle on idx)</h3>
 *
 * <pre>{@code
 * java -cp <bundle>/lib/* \
 *   com.zw3rk.bean.index.anchor.AnchorRetryMain \
 *   --network=mainnet \
 *   --anchor-archive-clickhouse=http://localhost:8123 \
 *   --anchor-archive-db=sentry \
 *   --anchor-archive-user=default \
 *   --anchor-archive-password=<pass> \
 *   --anchor-blob-dir=/data/anchor-blobs \
 *   --anchor-retry-concurrency=6 \
 *   --anchor-retry-jitter-ms=250
 * }</pre>
 *
 * <h3>CLI flags</h3>
 *
 * <ul>
 *   <li>{@code --network=<name>} — network to scope the retry to ({@code mainnet}, {@code
 *       preview}, {@code preprod}). <b>Required.</b>
 *   <li>{@code --anchor-archive-clickhouse=<url>} — ClickHouse base URL. <b>Required.</b>
 *   <li>{@code --anchor-archive-db=<db>} — ClickHouse database name (default {@code sentry}).
 *   <li>{@code --anchor-archive-user=<user>} — ClickHouse user (default empty).
 *   <li>{@code --anchor-archive-password=<password>} — ClickHouse password (default empty).
 *   <li>{@code --anchor-blob-dir=<path>} — local blob store root for verified anchor bytes
 *       (default {@code anchor-blobs}).
 *   <li>{@code --anchor-retry-concurrency=<n>} — bounded fetch parallelism (default 6).
 *   <li>{@code --anchor-retry-jitter-ms=<ms>} — per-fetch random pre-sleep upper bound in
 *       milliseconds; spreads the pass so no single operator is hammered (default 250).
 *   <li>{@code --anchor-retry-all-networks} — when present, retry anchors across ALL networks
 *       rather than only {@code --network}.
 * </ul>
 *
 * <h3>Exit codes</h3>
 *
 * <ul>
 *   <li>0 — pass completed (even if some anchors remain UNFETCHABLE; that is not a hard failure).
 *   <li>1 — bad arguments (missing required flag).
 *   <li>2 — hard runtime failure during the pass (summary printed to stderr before exiting).
 * </ul>
 */
public final class AnchorRetryMain {

  private AnchorRetryMain() {}

  // ── Defaults (mirror BeanIndexMain.startAnchorRetry) ──────────────────────────────────────────

  private static final String DEFAULT_DB = "sentry";
  private static final int DEFAULT_CONCURRENCY = 6;
  private static final long DEFAULT_JITTER_MS = 250L;
  private static final String DEFAULT_BLOB_DIR = "anchor-blobs";

  // ── Entry point ───────────────────────────────────────────────────────────────────────────────

  /** Runs one anchor retry pass and exits. See class-level Javadoc for the full flag reference. */
  public static void main(String[] args) {
    System.exit(run(args, JobFactory.PRODUCTION));
  }

  /**
   * Core logic: parses {@code args}, builds the job via {@code factory}, runs one pass, and
   * returns an exit code. Does NOT call {@code System.exit} — called by {@link #main(String[])}
   * and by tests (which inject a stub factory to avoid live ClickHouse/network I/O).
   *
   * @return 0 on success, 1 on bad args, 2 on hard runtime failure.
   */
  static int run(String[] args, JobFactory factory) {
    Map<String, String> opts = parse(args);

    String clickhouse = opts.get("--anchor-archive-clickhouse");
    if (clickhouse == null || clickhouse.isBlank()) {
      System.err.println(
          "[AnchorRetryMain] FATAL: --anchor-archive-clickhouse is required"
              + " (e.g. http://localhost:8123)");
      return 1;
    }

    String network = opts.get("--network");
    if (network == null || network.isBlank()) {
      System.err.println("[AnchorRetryMain] FATAL: --network is required (e.g. mainnet)");
      return 1;
    }

    String db = opts.getOrDefault("--anchor-archive-db", DEFAULT_DB);
    String user = opts.getOrDefault("--anchor-archive-user", "");
    String password = opts.getOrDefault("--anchor-archive-password", "");
    Path blobDir = Path.of(opts.getOrDefault("--anchor-blob-dir", DEFAULT_BLOB_DIR));
    int concurrency = (int) longOpt(opts, "--anchor-retry-concurrency", DEFAULT_CONCURRENCY);
    long jitterMs = longOpt(opts, "--anchor-retry-jitter-ms", DEFAULT_JITTER_MS);
    // When --anchor-retry-all-networks is present, pass "" to ClickHouseFailedAnchorSource
    // so it omits the network filter and covers every network in the table.
    String retryNetwork = opts.containsKey("--anchor-retry-all-networks") ? "" : network;

    System.out.println(
        "[AnchorRetryMain] starting anchor retry pass"
            + " network="
            + (retryNetwork.isEmpty() ? "(all)" : retryNetwork)
            + " concurrency="
            + concurrency
            + " jitter="
            + jitterMs
            + "ms"
            + " blobs="
            + blobDir);

    AnchorRetryJob job =
        factory.build(clickhouse, db, user, password, blobDir, retryNetwork, concurrency, jitterMs);
    try {
      AnchorRetryJob.Summary summary = job.runOnce(Instant.now().getEpochSecond());
      System.out.println("[AnchorRetryMain] done: " + summary);
      // Exit 0 even when some anchors remain UNFETCHABLE — that is not a hard failure;
      // the by-reason breakdown lets the operator decide whether to re-run.
      return 0;
    } catch (RuntimeException e) {
      System.err.println("[AnchorRetryMain] FATAL: pass failed: " + e.getMessage());
      e.printStackTrace(System.err);
      return 2;
    }
  }

  // ── JobFactory — injectable for testing ───────────────────────────────────────────────────────

  /**
   * Constructs the wired {@link AnchorRetryJob}. The production implementation builds real
   * ClickHouse + archive + blob-store objects (mirroring {@code BeanIndexMain.startAnchorRetry});
   * tests inject a stub that avoids network I/O.
   */
  @FunctionalInterface
  interface JobFactory {

    AnchorRetryJob build(
        String clickhouse,
        String db,
        String user,
        String password,
        Path blobDir,
        String retryNetwork,
        int concurrency,
        long jitterMs);

    /**
     * Production wiring — mirrors {@code BeanIndexMain.startAnchorRetry} exactly:
     *
     * <ul>
     *   <li>{@link ClickHouseClient} reads the failed anchor set.
     *   <li>{@link MetadataArchive} fetches via {@link AnchorResolver} (redirect-following) and
     *       stores verified bytes in {@link FsBlobStore}.
     *   <li>{@link ClickHouseAnchorSink} writes the superseding rows back.
     * </ul>
     */
    JobFactory PRODUCTION =
        (clickhouse, db, user, password, blobDir, retryNetwork, concurrency, jitterMs) -> {
          ClickHouseClient chReader = new ClickHouseClient(clickhouse, db, user, password);
          AnchorRetryJob.FailedAnchorSource source =
              new ClickHouseFailedAnchorSource(chReader, retryNetwork);
          MetadataArchive archive =
              new MetadataArchive(
                  new AnchorResolver(),
                  new FsBlobStore(blobDir),
                  AnchorMetadataParser.standard());
          MetadataAnchorSink sink = new ClickHouseAnchorSink(clickhouse, db, user, password);
          return new AnchorRetryJob(source, archive, sink, concurrency, jitterMs);
        };
  }

  // ── Arg parsing (same convention as BeanIndexMain.parse) ──────────────────────────────────────

  /** Parses {@code --key=value} and bare {@code --flag} args into a map. */
  static Map<String, String> parse(String[] args) {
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

  private static long longOpt(Map<String, String> opts, String key, long dflt) {
    String v = opts.get(key);
    return v == null || v.isBlank() ? dflt : Long.parseLong(v);
  }
}

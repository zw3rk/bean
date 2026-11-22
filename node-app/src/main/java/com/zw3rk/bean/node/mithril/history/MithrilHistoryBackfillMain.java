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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.mithril.CertifiedRoots;
import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableDigestCache;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import com.zw3rk.bean.node.mithril.TxRangeRootStore;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;

/**
 * The MW4 off-box Mithril history backfill CLI (plan §5 MW4; run off-box per owner decision 2 —
 * this tool is never invoked from the live node). Downloads Mithril's own {@code cardano-database}
 * immutable archives over a requested chunk span, verifies them, and fills {@code ctx-ranges.bin} /
 * {@code cdb-digests.bin} in {@code --work-dir}; copy those two small files (plus {@code
 * backfill.cursor} if resuming later) to the node, where {@link TxRangeRootStoreFile} / {@link
 * FileImmutableDigestCache} serve them.
 *
 * <pre>
 *   --network &lt;net&gt;          mainnet|preprod|preview (default mainnet)
 *   --from-chunk &lt;n&gt;         first immutable-file number to backfill (default 0)
 *   --to-chunk &lt;n&gt;           last immutable-file number to backfill, inclusive (required)
 *   --work-dir &lt;dir&gt;         holds ctx-ranges.bin/.ckpt, cdb-digests.bin, backfill.cursor (required)
 *   --digests-file &lt;file&gt;    a local certified digests-list JSON (one of --digests-file/--digests-url)
 *   --digests-url &lt;url&gt;      fetch the certified digests list from this URL at startup
 *   --cdn-template &lt;url&gt;     the immutable-archive URL template, {immutable_file_number} placeholder
 *                            (default: MithrilCdnClient.MAINNET_URL_TEMPLATE, mainnet only)
 *   --genesis-hash &lt;hex&gt;     the configured genesis hash (default: GenesisAnchors, mainnet only);
 *                            {@code origin} for a network whose first block has no predecessor (preview)
 *   --fetch-threads &lt;n&gt;     archives fetched in parallel (default 8; 1 = one at a time, a BACKUP for diagnosis)
 *   --per-range-fsync        BACKUP, for diagnosis only: make every 15-block range durable on its
 *                            own (the pre-S3a behaviour; default: one durable commit per chunk)
 *   --fetch-retry-minutes &lt;n&gt;  keep retrying one chunk's network-class fetch failure for up to n
 *                            minutes of wall-clock time (default 30; 0 = off); a verification
 *                            failure is never retried
 *   --aggregator &lt;url&gt;       the Mithril aggregator that certifies the digest list (default: the
 *                            network's public aggregator)
 * </pre>
 *
 * <p>Set {@code -Dcardano.bean.mithril.metrics.timers.enabled=true} for per-phase timers ({@link
 * BackfillTimers}): a progress line (marginal chunks/s) every 60 s and a phase table at the end.
 * Default off.
 *
 * <p>The tool takes a single-writer lock on {@code --work-dir} ({@link WorkDirLock}); a second
 * process on the same directory is refused.
 *
 * <p>The two stores are the canonical file implementations ({@link TxRangeRootStoreFile}, {@link
 * FileImmutableDigestCache}); the files written here open unchanged on the node.
 */
public final class MithrilHistoryBackfillMain {

  private MithrilHistoryBackfillMain() {}

  private static final Duration DIGEST_FETCH_TIMEOUT = Duration.ofMinutes(2);
  private static final int MAX_DIGESTS_BYTES = 64 * 1024 * 1024; // the full mainnet list is ~3.2 MB

  record Args(
      String network,
      long fromChunk,
      long toChunk,
      Path workDir,
      Path digestsFile,
      String digestsUrl,
      String cdnTemplate,
      String genesisHashHex,
      String aggregator,
      int fetchThreads,
      boolean perRangeFsync,
      Duration fetchRetryWindow) {}

  /** Default of {@code --fetch-retry-minutes}: how long one chunk's fetch keeps being retried. */
  static final Duration DEFAULT_FETCH_RETRY_WINDOW = Duration.ofMinutes(30);

  /** Default and upper bound of {@code --fetch-threads}. */
  static final int DEFAULT_FETCH_THREADS = 8;

  static final int MAX_FETCH_THREADS = 64;

  /** Soft bound on fetched-but-unprocessed bytes held by the prefetch window. */
  static final long PREFETCH_BUFFER_BYTES = 512L * 1024 * 1024;

  private static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException(args[i - 1] + " requires a value");
    }
    return args[i];
  }

  static Args parseArgs(String[] args) {
    String network = "mainnet";
    long fromChunk = 0;
    Long toChunk = null;
    Path workDir = null;
    Path digestsFile = null;
    String digestsUrl = null;
    String cdnTemplate = null;
    String genesisHashHex = null;
    String aggregator = null;
    int fetchThreads = DEFAULT_FETCH_THREADS;
    boolean perRangeFsync = false;
    Duration fetchRetryWindow = DEFAULT_FETCH_RETRY_WINDOW;

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = value(args, ++i);
        case "--from-chunk" -> fromChunk = Long.parseLong(value(args, ++i));
        case "--to-chunk" -> toChunk = Long.parseLong(value(args, ++i));
        case "--work-dir" -> workDir = Path.of(value(args, ++i));
        case "--digests-file" -> digestsFile = Path.of(value(args, ++i));
        case "--digests-url" -> digestsUrl = value(args, ++i);
        case "--cdn-template" -> cdnTemplate = value(args, ++i);
        case "--genesis-hash" -> genesisHashHex = value(args, ++i);
        case "--aggregator" -> aggregator = value(args, ++i);
        case "--per-range-fsync" -> perRangeFsync = true;
        case "--fetch-threads" -> fetchThreads = parseFetchThreads(value(args, ++i));
        case "--fetch-retry-minutes" -> fetchRetryWindow = parseRetryMinutes(value(args, ++i));
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (toChunk == null) {
      throw new IllegalArgumentException("--to-chunk is required");
    }
    if (workDir == null) {
      throw new IllegalArgumentException("--work-dir is required");
    }
    if (digestsFile == null && digestsUrl == null) {
      throw new IllegalArgumentException("one of --digests-file or --digests-url is required");
    }
    return new Args(
        network,
        fromChunk,
        toChunk,
        workDir,
        digestsFile,
        digestsUrl,
        cdnTemplate,
        genesisHashHex,
        aggregator,
        fetchThreads,
        perRangeFsync,
        fetchRetryWindow);
  }

  private static Duration parseRetryMinutes(String text) {
    try {
      long n = Long.parseLong(text);
      if (n >= 0 && n <= 24 * 60) {
        return Duration.ofMinutes(n);
      }
    } catch (NumberFormatException e) {
      // falls through to the message below
    }
    throw new IllegalArgumentException(
        "--fetch-retry-minutes must be a number from 0 (off) to 1440: " + text);
  }

  private static int parseFetchThreads(String text) {
    int n;
    try {
      n = Integer.parseInt(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--fetch-threads must be a number: " + text);
    }
    if (n < 1 || n > MAX_FETCH_THREADS) {
      throw new IllegalArgumentException(
          "--fetch-threads must be between 1 and " + MAX_FETCH_THREADS + ": " + n);
    }
    return n;
  }

  /**
   * The {@code prevHash} the first block of chunk 0 must carry: the configured genesis hash ({@code
   * --genesis-hash <hex>}, or {@link GenesisAnchors} for mainnet), or none at all for {@code
   * --genesis-hash origin}: a network with no Byron blocks (preview) starts with a block whose
   * {@code prev_hash} is CBOR nil, which the decoder reads as an empty array.
   */
  static byte[] expectedFirstPrevHash(String network, String genesisHashHex) {
    if ("origin".equals(genesisHashHex)) {
      return new byte[0];
    }
    return genesisHashHex != null
        ? HexFormat.of().parseHex(genesisHashHex)
        : GenesisAnchors.forNetwork(network)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "no configured genesis hash for network '"
                            + network
                            + "' — pass --genesis-hash explicitly"));
  }

  public static void main(String[] args) throws Exception {
    run(args, null);
  }

  /**
   * {@link #main} with an optional certifier replacing the live aggregator check (tests only; the
   * production path passes {@code null}). The check runs before the first archive is requested, so
   * an offline test needs this seam to reach the archive path.
   */
  static void run(String[] args, CertifiedDigestsSource.Certifier certifierOverride)
      throws Exception {
    Args a = parseArgs(args);
    // One backfill per work directory: the cursor and the stores are single-writer state.
    try (WorkDirLock ignored = WorkDirLock.acquire(a.workDir())) {
      runLocked(a, certifierOverride);
    }
  }

  private static void runLocked(Args a, CertifiedDigestsSource.Certifier certifierOverride)
      throws Exception {
    ImmutableChunkInfo chunkInfo = ImmutableChunkInfo.forNetwork(a.network());
    int networkMagic = (int) NetworkTarget.resolve(a.network()).magic();

    byte[] genesisHash = expectedFirstPrevHash(a.network(), a.genesisHashHex());

    String cdnTemplate =
        a.cdnTemplate() != null
            ? a.cdnTemplate()
            : "mainnet".equals(a.network())
                ? MithrilCdnClient.MAINNET_URL_TEMPLATE
                : requireExplicit("--cdn-template", a.network());

    byte[] digestsJson =
        a.digestsFile() != null
            ? Files.readAllBytes(a.digestsFile())
            : fetchDigests(a.digestsUrl());
    Map<String, String> digests = DigestList.parse(digestsJson);
    // The list is trusted only once it equals a chain-verified certified root
    // (CertifiedDigestsSource).
    CertifiedRoots certifiedRoots = CertifiedRoots.forNetwork(a.network(), a.aggregator());

    System.out.println(
        "MithrilHistoryBackfillMain: network="
            + a.network()
            + " chunks=["
            + a.fromChunk()
            + ","
            + a.toChunk()
            + "] workDir="
            + a.workDir()
            + " digests="
            + digests.size()
            + " entries");

    BackfillTimers timers = BackfillTimers.fromProperties();
    try (MithrilCdnClient cdn = new MithrilCdnClient(cdnTemplate);
        TxRangeRootStoreFile rangeStore =
            a.perRangeFsync()
                ? TxRangeRootStoreFile.open(a.workDir(), networkMagic)
                : TxRangeRootStoreFile.openBatched(a.workDir(), networkMagic);
        FileImmutableDigestCache digestCache =
            FileImmutableDigestCache.open(a.workDir(), networkMagic)) {
      // Certify first, then fetch: the gate sits UNDER the prefetch window so that no fetch thread
      // requests an archive before the list is certified.
      ImmutableChunkSource gated =
          new CertifiedDigestsSource(
              RetryingChunkSource.wrap(
                  timers.timed(cdn), a.fetchRetryWindow(), System.err::println),
              digestsJson,
              certifierOverride != null
                  ? certifierOverride
                  : liveCertifier(certifiedRoots, timers));
      // The prefetch window (null for --fetch-threads 1) is closed with the try: it stops its
      // threads and drops what it holds before the stores close.
      try (PrefetchingChunkSource prefetch =
          a.fetchThreads() > 1
              ? new PrefetchingChunkSource(
                  gated, a.fetchThreads(), 2 * a.fetchThreads(), PREFETCH_BUFFER_BYTES, a.toChunk())
              : null) {
        HistoryBackfillRunner runner =
            new HistoryBackfillRunner(
                    prefetch != null ? prefetch : gated,
                    digests,
                    rangeStore,
                    digestCache,
                    a.workDir().resolve("backfill.cursor"),
                    genesisHash,
                    chunkInfo)
                .withFetchSlots(a.fetchThreads())
                .withDurableCommit(rangeStore::commit)
                .withTimers(timers, System.out::println, rangeStore::durabilityNanos);

        HistoryBackfillRunner.Result result = runner.run(a.fromChunk(), a.toChunk());
        report(result, rangeStore, digestCache);
        System.out.print(timers.summary());
      }
    } catch (IllegalStateException | IOException | MithrilVerificationException e) {
      // An invariant this tool enforces (digest mismatch, store contradiction) or an I/O failure
      // (CDN, hash-chain break, reconstruction) surfaces here: report it plainly, since a human
      // must act on it.
      System.err.println("backfill stopped: " + e.getMessage());
      throw e;
    }
  }

  /**
   * The production certifier: the digest list must equal a chain-verified certified root. Shared
   * with the history decode scan and the two import tools, which trust the list on exactly the same
   * terms.
   */
  public static CertifiedDigestsSource.Certifier liveCertifier(
      CertifiedRoots certifiedRoots, BackfillTimers timers) {
    return list -> {
      long certifyMark = timers.start();
      CertifiedRoots.Certified c = certifiedRoots.requireDigestListCertified(list);
      timers.stop(BackfillTimers.Phase.CERTIFY, certifyMark);
      System.out.println(
          "digest list certified: root "
              + c.rootHex()
              + " = certificate "
              + c.certificateHash()
              + " (immutable file "
              + c.number()
              + ", chain of "
              + c.chainLength()
              + " certificates verified to the genesis key)");
    };
  }

  private static void report(
      HistoryBackfillRunner.Result result,
      TxRangeRootStore rangeStore,
      ImmutableDigestCache digestCache) {
    System.out.printf(
        "chunksProcessed=%d blocksProcessed=%d txHashesExtracted=%d bytesProcessed=%d elapsed=%s%n",
        result.chunksProcessed(),
        result.blocksProcessed(),
        result.txHashesExtracted(),
        result.bytesProcessed(),
        result.elapsed());
    System.out.printf(
        "throughput: %.1f blocks/s, %.2f MB/s%n",
        result.blocksPerSecond(), result.megabytesPerSecond());
    System.out.println(
        "rangeStore.settledEnd()="
            + rangeStore.settledEnd()
            + " digestCache.contiguousFrom0()="
            + digestCache.contiguousFrom0());
  }

  private static String requireExplicit(String flag, String network) {
    throw new IllegalArgumentException(
        flag + " is required for network '" + network + "' (only mainnet has a built-in default)");
  }

  /**
   * A small, bounded GET — the digests list is ~3.2 MB on mainnet today (draft data, 2026-10-04).
   */
  public static byte[] fetchDigests(String url) throws IOException, InterruptedException {
    return fetchDigests(url, MithrilCdnClient.BODY_IDLE_TIMEOUT);
  }

  /** {@link #fetchDigests(String)} with an explicit body idle deadline (ZD94 policy). */
  static byte[] fetchDigests(String url, Duration bodyIdle)
      throws IOException, InterruptedException {
    HttpClient http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url)).timeout(DIGEST_FETCH_TIMEOUT).GET().build();
    HttpResponse<java.io.InputStream> response =
        http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    try (java.io.InputStream in = response.body()) {
      if (response.statusCode() != 200) {
        throw new IOException("digests URL " + url + " -> HTTP " + response.statusCode());
      }
      // ZD96: read at most the cap plus one byte, so a hostile host cannot make the tool buffer
      // more than the cap before the size check fires.
      byte[] body = MithrilCdnClient.readBounded(in, MAX_DIGESTS_BYTES + 1, bodyIdle);
      if (body.length > MAX_DIGESTS_BYTES) {
        throw new IOException(
            "digests response exceeds " + MAX_DIGESTS_BYTES + " bytes — refusing");
      }
      return body;
    }
  }
}

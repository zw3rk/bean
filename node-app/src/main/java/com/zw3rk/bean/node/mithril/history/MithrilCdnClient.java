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

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The live {@link ImmutableChunkSource}: downloads one Mithril {@code cardano-database/immutable}
 * chunk archive ({@code NNNNN.tar.zst}) from a CDN and extracts it with {@link
 * MithrilArchive#extractTarZst} (BOOT-01 resource bounds already enforced there).
 *
 * <p>The URL is a template carrying the literal {@code {immutable_file_number}} placeholder — the
 * same shape the aggregator's own {@code immutables.locations[].uri.Template} field uses (plan §4
 * Option A; a real example, saved 2026-10-04: {@code
 * https://storage.googleapis.com/cdn.aggregator.release-mainnet.api.mithril.network/
 * cardano-database/immutable/{immutable_file_number}.tar.zst}). {@link #MAINNET_URL_TEMPLATE} is
 * that exact mainnet value, a convenience default only — the operator-configured value from a fresh
 * {@code GET /artifact/cardano-database/{beacon}} response is authoritative.
 *
 * <p>Streams the HTTP response body straight into extraction (never buffers a whole archive in
 * memory) and deletes its scratch directory in a {@code finally}, so a long backfill run's disk
 * footprint stays at "one archive at a time" (plan §5 MW4) regardless of how many chunks it has
 * already processed.
 */
public final class MithrilCdnClient implements ImmutableChunkSource, AutoCloseable {

  /**
   * mainnet's immutable-archive CDN URL template, verified against a live {@code cardano-database}
   * artifact 2026-10-04.
   */
  public static final String MAINNET_URL_TEMPLATE =
      "https://storage.googleapis.com/cdn.aggregator.release-mainnet.api.mithril.network"
          + "/cardano-database/immutable/{immutable_file_number}.tar.zst";

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

  /** Attempts per chunk for a transient 5xx. */
  static final int MAX_ATTEMPTS = 3;

  /**
   * Default per-entry budget for CDN chunk archives (STO2-2): one immutable {@code .chunk} is a few
   * MiB on mainnet, so 256 MiB clears any legitimate chunk/index file while keeping an extracted
   * entry allocatable as a {@code byte[]} — the 16 GiB generic default cannot be held in memory and
   * {@code Files.readAllBytes} on it dies with {@code OutOfMemoryError} instead of a clean {@code
   * IOException}.
   */
  public static final long CDN_MAX_ENTRY_BYTES = 256L * 1024 * 1024;

  /**
   * ZD94: the longest the response body may go without delivering a byte. {@code
   * HttpRequest.timeout} covers only the wait for the response headers, so a body that stalls
   * afterwards would otherwise block the reader (and the whole backfill) forever.
   */
  static final Duration BODY_IDLE_TIMEOUT = Duration.ofMinutes(2);

  private static final System.Logger LOG = System.getLogger(MithrilCdnClient.class.getName());

  private static final ScheduledExecutorService WATCHDOG =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform()
              .daemon()
              .name("mithril-cdn-body-watchdog")
              // Tool thread (the history CLIs): a scheduled task's failure is captured in its
              // future, so this only fires on an Error; say so rather than die silently.
              .uncaughtExceptionHandler(
                  (t, e) ->
                      LOG.log(System.Logger.Level.ERROR, "mithril-cdn-body-watchdog died", e))
              .factory());

  private final Duration bodyIdleTimeout;
  private final Duration retryBackoff;
  private final String urlTemplate;
  private final HttpClient http;
  private final MithrilArchive.ExtractLimits limits;

  /**
   * Default limits for CDN chunk-archive extraction: {@link
   * MithrilArchive.ExtractLimits#defaults()} with the per-entry budget capped at {@link
   * #CDN_MAX_ENTRY_BYTES} (an explicit operator override below the cap is honoured).
   */
  static MithrilArchive.ExtractLimits cdnDefaults() {
    MithrilArchive.ExtractLimits defaults = MithrilArchive.ExtractLimits.defaults();
    if (defaults.maxEntryBytes() <= CDN_MAX_ENTRY_BYTES) {
      return defaults;
    }
    return new MithrilArchive.ExtractLimits(
        defaults.maxTotalBytes(),
        CDN_MAX_ENTRY_BYTES,
        defaults.maxEntries(),
        defaults.maxRatio(),
        defaults.ratioFloorBytes());
  }

  public MithrilCdnClient(String urlTemplate) {
    this(urlTemplate, cdnDefaults());
  }

  public MithrilCdnClient(String urlTemplate, MithrilArchive.ExtractLimits limits) {
    this(urlTemplate, limits, Duration.ofSeconds(2));
  }

  /** {@code retryBackoff} is the first wait; each further attempt doubles it. */
  MithrilCdnClient(String urlTemplate, MithrilArchive.ExtractLimits limits, Duration retryBackoff) {
    this(urlTemplate, limits, retryBackoff, BODY_IDLE_TIMEOUT);
  }

  MithrilCdnClient(
      String urlTemplate,
      MithrilArchive.ExtractLimits limits,
      Duration retryBackoff,
      Duration bodyIdleTimeout) {
    this.bodyIdleTimeout = bodyIdleTimeout;
    this.retryBackoff = retryBackoff;
    this.urlTemplate = urlTemplate;
    this.limits = limits;
    // Never follow a redirect: an operator-configured CDN base is a fixed endpoint (same reasoning
    // as HttpSignerAggregatorClient, BEAN-AR-20260818-31).
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
  }

  /** Substitute {@code chunkNo} (zero-padded to 5 digits) into {@code template}'s placeholder. */
  static String urlFor(String template, long chunkNo) {
    if (chunkNo < 0) {
      throw new IllegalArgumentException("chunkNo must be non-negative: " + chunkNo);
    }
    return template.replace(
        "{immutable_file_number}", String.format(java.util.Locale.ROOT, "%05d", chunkNo));
  }

  /** Creates the per-fetch scratch directory; a seam so a temp-dir failure is testable (AD62). */
  @FunctionalInterface
  interface ScratchFactory {
    Path create(String prefix) throws IOException;
  }

  volatile ScratchFactory scratchFactory = Files::createTempDirectory;

  @Override
  public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
    String url = urlFor(urlTemplate, chunkNo);
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET().build();
    HttpResponse<InputStream> response = sendWithRetry(request, chunkNo, url);
    // AD62: the body is closed even when the scratch directory cannot be created.
    try (InputStream raw = response.body()) {
      Path scratch = scratchFactory.create("mithril-backfill-chunk-" + chunkNo + "-");
      try {
        return readTrio(raw, scratch, chunkNo, url);
      } finally {
        deleteRecursively(scratch);
      }
    }
  }

  private ImmutableFileReconstructor.Trio readTrio(
      InputStream raw, Path scratch, long chunkNo, String url) throws IOException {
    IdleGuardInputStream body = new IdleGuardInputStream(raw, bodyIdleTimeout);
    long tickMillis = Math.max(5L, Math.min(5_000L, bodyIdleTimeout.toMillis() / 4));
    ScheduledFuture<?> watch =
        WATCHDOG.scheduleAtFixedRate(body::check, tickMillis, tickMillis, TimeUnit.MILLISECONDS);
    try {
      List<String> entries = MithrilArchive.extractTarZst(body, scratch, limits);
      return new ImmutableFileReconstructor.Trio(
          readBySuffix(scratch, entries, ".chunk"),
          readBySuffix(scratch, entries, ".primary"),
          readBySuffix(scratch, entries, ".secondary"));
    } catch (IOException e) {
      if (body.timedOut) {
        // A network-class failure: RetryingChunkSource retries it inside its window.
        HttpTimeoutException timeout =
            new HttpTimeoutException(
                "chunk " + chunkNo + " (" + url + ") body stalled: no bytes for "
                    + bodyIdleTimeout.toSeconds() + " s");
        timeout.addSuppressed(e);
        throw timeout;
      }
      throw e;
    } finally {
      watch.cancel(false);
    }
  }

  /**
   * Reads at most {@code max} bytes of {@code raw}, aborting a read that delivers no byte for
   * {@code idle} (ZD94 policy, shared with the digests fetch). Returns up to {@code max} bytes;
   * the caller decides whether a full read means "too big".
   *
   * @throws HttpTimeoutException if the body stalled
   */
  static byte[] readBounded(InputStream raw, int max, Duration idle) throws IOException {
    IdleGuardInputStream body = new IdleGuardInputStream(raw, idle);
    long tickMillis = Math.max(5L, Math.min(5_000L, idle.toMillis() / 4));
    ScheduledFuture<?> watch =
        WATCHDOG.scheduleAtFixedRate(body::check, tickMillis, tickMillis, TimeUnit.MILLISECONDS);
    try {
      return body.readNBytes(max);
    } catch (IOException e) {
      if (body.timedOut) {
        HttpTimeoutException timeout =
            new HttpTimeoutException("body stalled: no bytes for " + idle.toMillis() + " ms");
        timeout.addSuppressed(e);
        throw timeout;
      }
      throw e;
    } finally {
      watch.cancel(false);
    }
  }

  /**
   * Passes reads through and lets {@link #check} abort a read that has been blocked for longer than
   * {@code idle} by closing the underlying body (ZD94).
   *
   * <p>Only time spent INSIDE a read counts. The consumer (the tar extractor writes each entry to
   * disk between reads) may pause for longer than the budget on a loaded host, and a body nobody
   * is reading is not stalled: timing from the last completed read closed healthy bodies.
   * Package-private for its regression test.
   */
  static final class IdleGuardInputStream extends java.io.FilterInputStream {
    private final long idleNanos;
    /** When the read in progress started or last delivered; meaningful while {@link #reading}. */
    private volatile long lastActivity = System.nanoTime();
    private volatile boolean reading;
    volatile boolean timedOut;

    IdleGuardInputStream(InputStream in, Duration idle) {
      super(in);
      this.idleNanos = idle.toNanos();
    }

    void check() {
      // `reading` is read before `lastActivity`, and a read publishes them in the opposite order,
      // so a true `reading` always pairs with a start time no older than that read.
      if (!timedOut && reading && System.nanoTime() - lastActivity > idleNanos) {
        timedOut = true;
        try {
          in.close();
        } catch (IOException ignored) {
          // the blocked read fails either way
        }
      }
    }

    private void enter() {
      lastActivity = System.nanoTime();
      reading = true;
    }

    private void exit() {
      reading = false;
      lastActivity = System.nanoTime();
    }

    @Override
    public int read() throws IOException {
      enter();
      try {
        return super.read();
      } finally {
        exit();
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      enter();
      try {
        return super.read(b, off, len);
      } finally {
        exit();
      }
    }

    @Override
    public long skip(long n) throws IOException {
      enter();
      try {
        return super.skip(n);
      } finally {
        exit();
      }
    }
  }

  /**
   * Sends {@code request}, retrying a transient failure (HTTP 5xx, or an I/O error such as a
   * timeout) up to {@link #MAX_ATTEMPTS} times with doubling backoff. Never retried: a 4xx other
   * than 408/425/429, an interruption, or anything after the response started to stream (a digest
   * mismatch is raised later by the runner). Every non-200 body is closed.
   */
  private HttpResponse<InputStream> sendWithRetry(HttpRequest request, long chunkNo, String url)
      throws IOException {
    Duration wait = retryBackoff;
    for (int attempt = 1; ; attempt++) {
      HttpResponse<InputStream> response = null;
      IOException failure = null;
      try {
        response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      } catch (IOException e) {
        failure = e; // connect/read timeout or reset: transient
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted downloading chunk " + chunkNo, e);
      }
      if (response != null) {
        if (response.statusCode() == 200) {
          return response;
        }
        try (InputStream ignored = response.body()) {
          // closed: an unread body would hold the connection
        }
        failure =
            new IOException("chunk " + chunkNo + " (" + url + ") -> HTTP " + response.statusCode());
        if (!isTransientStatus(response.statusCode())) {
          throw failure; // a 4xx is the CDN's answer, not a transient fault
        }
      }
      if (attempt >= MAX_ATTEMPTS) {
        throw failure;
      }
      sleep(wait, chunkNo);
      wait = wait.multipliedBy(2);
    }
  }

  /**
   * A status worth retrying: any 5xx, plus the 4xx statuses that name a transient condition (ZD95):
   * 408 Request Timeout, 425 Too Early and 429 Too Many Requests.
   */
  static boolean isTransientStatus(int status) {
    return status >= 500 || status == 408 || status == 425 || status == 429;
  }

  private static void sleep(Duration wait, long chunkNo) throws IOException {
    try {
      Thread.sleep(wait.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted downloading chunk " + chunkNo, e);
    }
  }

  /**
   * Find the one extracted entry ending in {@code suffix} and read it. The on-disk size is checked
   * against the per-entry budget before {@code readAllBytes} (STO2-2): without the check an
   * oversized entry dies with {@code OutOfMemoryError} inside the allocation instead of failing
   * cleanly with an {@code IOException}.
   */
  byte[] readBySuffix(Path scratch, List<String> entries, String suffix) throws IOException {
    List<String> matches = entries.stream().filter(e -> e.endsWith(suffix)).toList();
    if (matches.size() != 1) {
      throw new IOException(
          "archive must contain exactly one *"
              + suffix
              + " entry, found "
              + matches.size()
              + ": "
              + matches);
    }
    Path p = scratch.resolve(matches.get(0));
    long size = Files.size(p);
    if (size > limits.maxEntryBytes()) {
      throw new IOException(
          "extracted *"
              + suffix
              + " entry exceeds the per-entry budget ("
              + limits.maxEntryBytes()
              + " bytes): "
              + size
              + " bytes on disk: "
              + p);
    }
    return Files.readAllBytes(p);
  }

  private static void deleteRecursively(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // Best-effort scratch cleanup; a leftover temp dir is not a correctness issue.
                }
              });
    } catch (IOException ignored) {
      // Same: best-effort.
    }
  }

  @Override
  public void close() {
    // HttpClient has no explicit close in this JDK version's API surface used elsewhere in this
    // package (HttpSignerAggregatorClient does not close its client either); present for
    // try-with-resources symmetry with the other ImmutableChunkSource implementations.
  }
}

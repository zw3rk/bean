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

import com.zw3rk.bean.node.mithril.CertifiedRoots;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A bounded, verified, on-disk window over the Mithril CDN's immutable chunks, for tools that
 * replay the chain from genesis on a host that cannot hold the whole ImmutableDB (the mainnet one
 * is ~214 GB). The consumer ({@code GenesisReplayMain --mithril-stream}) asks for chunks {@code 0,
 * 1, 2, ...} in order and gets exactly the bytes of the {@code NNNNN.chunk} file an ImmutableDB
 * directory would hold.
 *
 * <p>Pipeline, bottom to top (the same trust stack as {@link MithrilHistoryDecodeScanMain}):
 *
 * <ol>
 *   <li>{@link MithrilCdnClient}: download and unpack one {@code NNNNN.tar.zst};
 *   <li>{@link RetryingChunkSource}: a network-class failure is retried with a doubling backoff for
 *       a wall-clock window; a verification failure never is;
 *   <li>{@link CertifiedDigestsSource}: nothing is requested before the digest list equals a
 *       chain-verified certified Merkle root;
 *   <li>this class: every one of the chunk's three files ({@code .chunk}, {@code .primary}, {@code
 *       .secondary}) is checked against the certified digest list ({@link DigestList#verify}, a
 *       missing entry is as fatal as a mismatch), then the verified {@code .chunk} is spooled into
 *       the work directory;
 *   <li>{@link PrefetchingChunkSource}: {@code threads} fetch threads work on the chunks in the
 *       window ahead of the consumer.
 * </ol>
 *
 * <p><b>Window and disk.</b> At most {@code window} chunks are in flight or spooled ahead of the
 * consumer; the consumer deletes a chunk's spool file as soon as it has read it. The disk footprint
 * is therefore up to {@code window} times the largest {@code .chunk} in the span: Byron-era chunks
 * are a few MB, recent mainnet chunks run to ~128 MiB unpacked (see {@link
 * PrefetchingChunkSource}), so {@code --window 64} over mainnet Conway means up to ~8 GB of spool
 * in the work directory, plus one archive being unpacked per fetch thread in {@code java.io.tmpdir}
 * (another ~128 MiB each on those chunks). Size the work directory for the worst case, not the
 * average. The heap holds about three copies of a chunk per fetch thread while it is verified (the
 * client's read, the trio's defensive copy and the accessor's copy, plus the smaller index files)
 * and one for the consumer; the window itself lives on disk, not in the heap.
 *
 * <p><b>Failure.</b> A chunk that fails verification ends the stream with a {@link
 * VerificationFailure} naming the chunk (never retried, never skipped, never passed on); the
 * consumer still receives every chunk before it. A fetch that still fails after the retry window
 * ends it with a plain {@link IOException}. {@link #close()} stops the threads and removes every
 * spool file; a worker that is still inside a non-interruptible download when the bounded join
 * gives up finishes later without spooling (the spool is marked closed before the join).
 *
 * <p>One window per work directory (a {@link WorkDirLock}); the directory must hold nothing but
 * this class's spool files. {@link #open} deletes stale {@code NNNNN.chunk} files there, so it
 * refuses (and deletes nothing) a directory that holds a {@code NNNNN.primary} or {@code
 * NNNNN.secondary}, the mark of an ImmutableDB.
 */
public final class StreamedChunkWindow implements AutoCloseable {

  /** A chunk whose files do not match the certified digest list, or the list is not certified. */
  public static final class VerificationFailure extends IOException {
    private static final long serialVersionUID = 1L;

    VerificationFailure(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Spool files are exactly {@code NNNNN.chunk}, or {@code NNNNN.chunk.part} while written. */
  private static final Pattern SPOOL_FILE = Pattern.compile("\\d{5,}\\.chunk(\\.part)?");

  /** An ImmutableDB index file; the spool never writes these. */
  private static final Pattern IMMUTABLE_INDEX_FILE =
      Pattern.compile("\\d{5,}\\.(primary|secondary)");

  private static final Pattern DIGEST_CHUNK_NAME = Pattern.compile("(\\d{5,})\\.chunk");

  private static final ImmutableFileReconstructor.Trio EMPTY =
      new ImmutableFileReconstructor.Trio(new byte[0], new byte[0], new byte[0]);

  private final Path dir;
  private final long lastChunk;
  private final WorkDirLock lock;
  private final VerifyingSpool spool;
  private final PrefetchingChunkSource prefetch;
  private final AutoCloseable[] resources;
  private long next;

  private StreamedChunkWindow(
      Path dir,
      long lastChunk,
      WorkDirLock lock,
      VerifyingSpool spool,
      PrefetchingChunkSource prefetch,
      AutoCloseable... resources) {
    this.dir = dir;
    this.lastChunk = lastChunk;
    this.lock = lock;
    this.spool = spool;
    this.prefetch = prefetch;
    this.resources = resources;
  }

  /**
   * Open a window over {@code source} (the unverified chunk fetcher, already certified-gated and
   * retrying when it is the live stack; a local fake in tests).
   *
   * @param digests the certified digest list (see {@link DigestList#parse})
   * @param workDir where verified chunks are spooled (created; locked; stale spool files removed)
   * @param threads fetch threads
   * @param window chunks in flight or spooled ahead of the consumer (at least {@code threads})
   * @param lastChunk the last chunk ever requested, inclusive
   */
  public static StreamedChunkWindow open(
      ImmutableChunkSource source,
      Map<String, String> digests,
      Path workDir,
      int threads,
      int window,
      long lastChunk)
      throws IOException {
    return open(source, digests, workDir, threads, window, lastChunk, new AutoCloseable[0]);
  }

  /** As above; {@code resources} are closed with the window (the live CDN client). */
  private static StreamedChunkWindow open(
      ImmutableChunkSource source,
      Map<String, String> digests,
      Path workDir,
      int threads,
      int window,
      long lastChunk,
      AutoCloseable... resources)
      throws IOException {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(digests, "digests");
    if (threads < 1) {
      throw new IllegalArgumentException("--fetch-threads must be at least 1: " + threads);
    }
    if (window < threads) {
      throw new IllegalArgumentException(
          "--window (" + window + ") must be at least --fetch-threads (" + threads + ")");
    }
    if (lastChunk < 0) {
      throw new IllegalArgumentException("last chunk must be non-negative: " + lastChunk);
    }
    WorkDirLock lock = WorkDirLock.acquire(workDir);
    try {
      refuseImmutableDb(workDir);
      removeSpoolFiles(workDir);
      VerifyingSpool spool = new VerifyingSpool(source, digests, workDir);
      PrefetchingChunkSource prefetch =
          new PrefetchingChunkSource(spool, threads, window, Long.MAX_VALUE, lastChunk);
      return new StreamedChunkWindow(workDir, lastChunk, lock, spool, prefetch, resources);
    } catch (IOException | RuntimeException e) {
      lock.close();
      throw e;
    }
  }

  /** The last chunk this window will deliver, inclusive. */
  public long lastChunk() {
    return lastChunk;
  }

  /**
   * The bytes of chunk {@code chunkNo}, identical to {@code Files.readAllBytes} of the ImmutableDB
   * file, or {@code null} past {@link #lastChunk()}. Chunks must be asked for in order, starting
   * with the first one asked for (0 for a from-genesis replay). The spool file is deleted before
   * this returns.
   *
   * @throws VerificationFailure when the chunk or the digest list failed verification
   * @throws IOException when the chunk could not be fetched within the retry window
   */
  public byte[] take(long chunkNo) throws IOException {
    if (chunkNo > lastChunk) {
      return null;
    }
    try {
      prefetch.fetch(chunkNo);
    } catch (IOException e) {
      throw classify(chunkNo, e);
    }
    Path file = dir.resolve(spoolName(chunkNo));
    try {
      return Files.readAllBytes(file);
    } finally {
      Files.deleteIfExists(file);
      next = chunkNo + 1;
    }
  }

  /** The next chunk number the consumer has not yet taken (diagnostics, tests). */
  long nextChunk() {
    return next;
  }

  @Override
  public void close() throws IOException {
    try {
      spool.close(); // before the join: a worker that outlives it must not spool any more
      prefetch.close();
      for (AutoCloseable r : resources) {
        try {
          r.close();
        } catch (Exception ignored) {
          // best effort: a client without resources to release
        }
      }
      removeSpoolFiles(dir);
    } finally {
      lock.close();
    }
  }

  private static IOException classify(long chunkNo, IOException e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof VerificationFailure vf) {
        return vf;
      }
      if (t instanceof MithrilVerificationException) {
        return new VerificationFailure(
            "chunk " + chunkNo + " is not trusted: " + t.getMessage() + " (" + e.getMessage() + ")",
            e);
      }
      if (t == t.getCause()) {
        break;
      }
    }
    return e;
  }

  static String spoolName(long chunkNo) {
    return "%05d.chunk".formatted(chunkNo);
  }

  /**
   * Refuse a directory that looks like an ImmutableDB: opening and closing delete every {@code
   * NNNNN.chunk}, so a {@code NNNNN.primary} or {@code NNNNN.secondary} (which the spool never
   * writes) means the caller pointed {@code --stream-work-dir} at real chain data. Nothing is
   * deleted.
   */
  private static void refuseImmutableDb(Path dir) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      for (Path p : (Iterable<Path>) files::iterator) {
        if (IMMUTABLE_INDEX_FILE.matcher(p.getFileName().toString()).matches()) {
          throw new IOException(
              "work directory "
                  + dir
                  + " holds "
                  + p.getFileName()
                  + ": it looks like an ImmutableDB, not a spool directory; refusing to delete"
                  + " its chunk files (use an empty directory for --stream-work-dir)");
        }
      }
    }
  }

  private static void removeSpoolFiles(Path dir) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      for (Path p : (Iterable<Path>) files::iterator) {
        if (SPOOL_FILE.matcher(p.getFileName().toString()).matches()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  /** The highest chunk number the certified digest list covers with a {@code .chunk} entry. */
  public static long lastChunkInDigests(Map<String, String> digests) {
    long last = -1;
    for (String name : digests.keySet()) {
      Matcher m = DIGEST_CHUNK_NAME.matcher(name);
      if (m.matches()) {
        last = Math.max(last, Long.parseLong(m.group(1)));
      }
    }
    if (last < 0) {
      throw new IllegalArgumentException("the digest list names no NNNNN.chunk file");
    }
    return last;
  }

  /**
   * The verifying, spooling layer: check all three files against the digest list in the fetch
   * thread (so the SHA-256 work parallelises), write the verified {@code .chunk} to the work
   * directory (rename into place, so a reader never sees a partial file), and hand the prefetch
   * window an empty trio: the window then bounds the chunk count, and the bytes stay on disk.
   */
  private static final class VerifyingSpool implements ImmutableChunkSource {
    private final ImmutableChunkSource source;
    private final Map<String, String> digests;
    private final Path dir;

    /**
     * Set by {@link StreamedChunkWindow#close()} before the fetch threads are joined. A worker that
     * is still inside a non-interruptible download when the bounded join gives up would otherwise
     * finish later and drop a spool file into the cleaned, unlocked directory.
     */
    private volatile boolean closed;

    VerifyingSpool(ImmutableChunkSource source, Map<String, String> digests, Path dir) {
      this.source = source;
      this.digests = digests;
      this.dir = dir;
    }

    void close() {
      closed = true;
    }

    @Override
    public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
      ImmutableFileReconstructor.Trio downloaded = source.fetch(chunkNo);
      if (closed) {
        return EMPTY; // nobody will read it; the prefetch window is shutting down too
      }
      String padded = "%05d".formatted(chunkNo);
      byte[] chunk = downloaded.chunk();
      verify(chunkNo, padded + ".chunk", chunk);
      verify(chunkNo, padded + ".primary", downloaded.primary());
      verify(chunkNo, padded + ".secondary", downloaded.secondary());
      Path target = dir.resolve(spoolName(chunkNo));
      Path part = dir.resolve(spoolName(chunkNo) + ".part");
      Files.write(part, chunk);
      Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      if (closed) {
        // close() ran between the check above and the move: its cleanup may already be past this
        // file, so take it back out ourselves.
        Files.deleteIfExists(target);
      }
      return EMPTY;
    }

    private void verify(long chunkNo, String fileName, byte[] bytes) throws VerificationFailure {
      try {
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
        DigestList.verify(digests, fileName, HexFormat.of().formatHex(sha));
      } catch (IllegalStateException e) {
        throw new VerificationFailure(
            "chunk " + chunkNo + " failed Mithril verification: " + e.getMessage(), e);
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 must be available on every supported JVM", e);
      }
    }
  }

  // ── live wiring ────────────────────────────────────────────────────────────────────────────

  /**
   * The settings of a live (Mithril CDN) window.
   *
   * @param network mainnet|preprod|preview
   * @param digestsFile a local certified digest list, or {@code null} to fetch {@code digestsUrl}
   * @param digestsUrl the digest list URL, or {@code null} for the network's public aggregator
   * @param cdnTemplate archive URL template, {@code {immutable_file_number}} placeholder, or {@code
   *     null} for the network's public CDN
   * @param aggregator aggregator base URL that certifies the list, or {@code null} for the
   *     network's public one
   * @param retryWindow wall-clock window over which one chunk's network failure is retried; zero =
   *     off
   * @param toChunk last chunk, inclusive, or {@code -1} for the digest list's last
   * @param chunkCap never go past chunk {@code chunkCap - 1} (the replay's {@code --chunks});
   *     {@link Long#MAX_VALUE} for no cap
   */
  public record LiveOptions(
      String network,
      Path digestsFile,
      String digestsUrl,
      String cdnTemplate,
      String aggregator,
      Duration retryWindow,
      int threads,
      int window,
      long toChunk,
      long chunkCap,
      Path workDir) {}

  /** The Mithril aggregator's name for {@code network}, as used in its public host names. */
  static String aggregatorHostLabel(String network) {
    return switch (network) {
      case "mainnet" -> "release-mainnet";
      case "preprod" -> "release-preprod";
      case "preview" -> "pre-release-preview";
      default ->
          throw new IllegalArgumentException(
              "no public Mithril CDN for network '" + network + "' - pass --cdn-template");
    };
  }

  /** The public CDN's archive template for {@code network}. */
  public static String defaultCdnTemplate(String network) {
    return "https://storage.googleapis.com/cdn.aggregator."
        + aggregatorHostLabel(network)
        + ".api.mithril.network/cardano-database/immutable/{immutable_file_number}.tar.zst";
  }

  /** Open the live window: certified digests, retrying CDN client, bounded on-disk window. */
  public static StreamedChunkWindow openLive(LiveOptions o, PrintStream out)
      throws IOException, InterruptedException {
    return openLive(o, null, out);
  }

  /** As {@link #openLive(LiveOptions, PrintStream)} with a certifier replacing the live check. */
  static StreamedChunkWindow openLive(
      LiveOptions o, CertifiedDigestsSource.Certifier certifierOverride, PrintStream out)
      throws IOException, InterruptedException {
    String aggregator =
        o.aggregator() != null ? o.aggregator() : CertifiedRoots.defaultAggregator(o.network());
    byte[] digestsJson =
        o.digestsFile() != null
            ? Files.readAllBytes(o.digestsFile())
            : MithrilHistoryBackfillMain.fetchDigests(
                o.digestsUrl() != null
                    ? o.digestsUrl()
                    : aggregator + "/artifact/cardano-database/digests");
    Map<String, String> digests = DigestList.parse(digestsJson);
    long digestsLast = lastChunkInDigests(digests);
    long last = o.toChunk() >= 0 ? o.toChunk() : digestsLast;
    if (last > digestsLast) {
      throw new IllegalArgumentException(
          "--to-chunk " + last + " is past the certified digest list's last chunk " + digestsLast);
    }
    last = Math.min(last, o.chunkCap() - 1);
    String template = o.cdnTemplate() != null ? o.cdnTemplate() : defaultCdnTemplate(o.network());
    CertifiedDigestsSource.Certifier certifier =
        certifierOverride != null
            ? certifierOverride
            : MithrilHistoryBackfillMain.liveCertifier(
                CertifiedRoots.forNetwork(o.network(), o.aggregator()), BackfillTimers.disabled());
    MithrilCdnClient cdn = new MithrilCdnClient(template);
    try {
      ImmutableChunkSource gated =
          new CertifiedDigestsSource(
              RetryingChunkSource.wrap(cdn, o.retryWindow(), out::println), digestsJson, certifier);
      StreamedChunkWindow w = open(gated, digests, o.workDir(), o.threads(), o.window(), last, cdn);
      out.println(
          "mithril-stream: network="
              + o.network()
              + " chunks=[0,"
              + last
              + "] digests="
              + digests.size()
              + " entries window="
              + o.window()
              + " fetchThreads="
              + o.threads()
              + " retryWindow="
              + o.retryWindow()
              + " workDir="
              + o.workDir());
      return w;
    } catch (IOException | RuntimeException e) {
      cdn.close();
      throw e;
    }
  }
}

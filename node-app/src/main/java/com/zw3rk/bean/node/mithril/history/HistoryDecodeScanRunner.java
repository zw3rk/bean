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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * The history <b>decode scan</b>: the deploy gate that replays stored history against the current
 * decoders ("a decoder that newly refuses bytes the chain already holds wedges a node"). For each
 * chunk in a span it fetches the archive (an {@link ImmutableChunkSource}, so the same CDN client,
 * prefetch window and certified-digest gate as the backfill), checks the three files against the
 * certified digest list, checks the blocks hash-chain-link, and decodes every block with {@link
 * HistoryBlockDecode} (containment off for counting). It keeps <b>no block data</b>: only counts
 * and one line per finding.
 *
 * <p>Files in the work directory (all written append-only; the cursor is the commit point):
 *
 * <ul>
 *   <li>{@code scan-chunks.tsv}: {@code chunk, era, blocks, txs, findings} per chunk and era;
 *   <li>{@code scan-findings.tsv}: {@code chunk, slot, blockHash, txIndex, exception, message,
 *       firstBeanFrame} per finding ({@code txIndex} is {@code block} for a refused block);
 *   <li>{@code scan.cursor}: the last finished chunk, its last block hash and the two files'
 *       lengths; a resumed run truncates both files to those lengths first, so a crash between a
 *       file write and the cursor save repeats the chunk instead of duplicating its lines;
 *   <li>{@code scan-summary.json}: the totals and per-era counts of the whole work directory.
 * </ul>
 */
public final class HistoryDecodeScanRunner {

  static final String CHUNKS_FILE = "scan-chunks.tsv";
  static final String FINDINGS_FILE = "scan-findings.tsv";
  static final String CURSOR_FILE = "scan.cursor";
  static final String SUMMARY_FILE = "scan-summary.json";
  private static final int MAX_MESSAGE_CHARS = 400;

  /** Counts for one era (Byron is its own era here, counted apart from the segwit eras). */
  public record EraTotals(long firstChunk, long lastChunk, long blocks, long txs, long findings) {}

  /**
   * The outcome of a {@link #run}; totals cover the whole work directory, resumed chunks too. The
   * two phase times are this run's: waiting for the source (fetch, unpack, SHA-256 check) and
   * framing plus decoding.
   */
  public record Result(
      long fromChunk,
      long toChunk,
      long chunksThisRun,
      long blocksThisRun,
      Duration elapsed,
      Duration fetchAndVerify,
      Duration decode,
      Map<String, EraTotals> byEra) {

    public long blocks() {
      return byEra.values().stream().mapToLong(EraTotals::blocks).sum();
    }

    public long txs() {
      return byEra.values().stream().mapToLong(EraTotals::txs).sum();
    }

    public long findings() {
      return byEra.values().stream().mapToLong(EraTotals::findings).sum();
    }

    /** The process exit code: 0 only when there are no findings. */
    public int exitCode() {
      return findings() == 0 ? 0 : 1;
    }
  }

  private record Cursor(
      String network,
      long fromChunk,
      long lastChunk,
      byte[] lastBlockHash,
      long chunksLen,
      long findingsLen) {}

  private final ImmutableChunkSource source;
  private final Map<String, String> digestList;
  private final Path workDir;
  private final String network;
  private final byte[] firstPrevHash;
  private final ImmutableChunkInfo chunkInfo;

  /** NDC-A17: the enacted majors the well-formedness scan judges at (read once, fail fast). */
  private final EnactedMajors enactedMajors =
      Boolean.getBoolean(HistoryBlockDecode.SCRIPT_WELL_FORMED_PROP)
          ? EnactedMajors.fromProperty()
          : EnactedMajors.unknown();

  private Consumer<String> progressSink = line -> {};
  private long progressIntervalNanos = 60_000_000_000L;

  /**
   * @param firstPrevHash the hash the span's first block must link to, or {@code null} when it is
   *     not known (a span that does not start at chunk 0 and has no explicit anchor): the first
   *     block's link is then not checked; every later one is
   */
  public HistoryDecodeScanRunner(
      ImmutableChunkSource source,
      Map<String, String> digestList,
      Path workDir,
      String network,
      byte[] firstPrevHash,
      ImmutableChunkInfo chunkInfo) {
    this.source = source;
    this.digestList = digestList;
    this.workDir = workDir;
    this.network = network;
    this.firstPrevHash = firstPrevHash == null ? null : firstPrevHash.clone();
    this.chunkInfo = chunkInfo;
  }

  /** Progress lines (chunk, running counts, marginal blocks/s) at most every {@code interval}. */
  public HistoryDecodeScanRunner withProgress(Consumer<String> sink, Duration interval) {
    this.progressSink = sink;
    this.progressIntervalNanos = interval.toNanos();
    return this;
  }

  /**
   * Scan {@code [fromChunk, toChunkInclusive]}, or resume after the cursor.
   *
   * @throws IOException on a trust failure (digest mismatch, hash-chain break, a cursor of another
   *     network or span) or an I/O error; a decoder refusal is a finding, never an exception
   */
  public Result run(long fromChunk, long toChunkInclusive) throws IOException {
    Instant started = Instant.now();
    Files.createDirectories(workDir);
    Path chunksFile = workDir.resolve(CHUNKS_FILE);
    Path findingsFile = workDir.resolve(FINDINGS_FILE);
    Optional<Cursor> cursor = loadCursor();
    byte[] expectedPrev = firstPrevHash;
    long startChunk = fromChunk;
    if (cursor.isPresent()) {
      Cursor c = cursor.get();
      if (!c.network().equals(network) || c.fromChunk() != fromChunk) {
        throw new IOException(
            "scan.cursor in "
                + workDir
                + " belongs to network "
                + c.network()
                + " from chunk "
                + c.fromChunk()
                + ", not "
                + network
                + " from chunk "
                + fromChunk
                + " - use a fresh work directory for a different span");
      }
      startChunk = c.lastChunk() + 1;
      expectedPrev = c.lastBlockHash().length == 0 ? null : c.lastBlockHash();
      truncate(chunksFile, c.chunksLen());
      truncate(findingsFile, c.findingsLen());
    } else {
      truncate(chunksFile, 0);
      truncate(findingsFile, 0);
    }

    long blocksThisRun = 0;
    long fetchNanos = 0;
    long decodeNanos = 0;
    long chunksThisRun = 0;
    long lastProgressNanos = System.nanoTime();
    long blocksAtLastProgress = 0;
    long totalChunks = toChunkInclusive - startChunk + 1;
    for (long chunkNo = startChunk; chunkNo <= toChunkInclusive; chunkNo++) {
      long phase = System.nanoTime();
      ImmutableFileReconstructor.Trio downloaded = source.fetch(chunkNo);
      String padded = "%05d".formatted(chunkNo);
      byte[] chunkBytes = downloaded.chunk();
      verifyDigest(padded + ".chunk", chunkBytes);
      verifyDigest(padded + ".primary", downloaded.primary());
      verifyDigest(padded + ".secondary", downloaded.secondary());

      fetchNanos += System.nanoTime() - phase;
      phase = System.nanoTime();
      Map<String, long[]> counts = new TreeMap<>(); // era -> blocks, txs, findings
      StringBuilder findingLines = new StringBuilder();
      for (RawBlock raw : frame(chunkBytes)) {
        boolean unframeable = raw.bytes().length == 0 && raw.framingRefusal() != null;
        // An item that could not be framed at all has nothing to decode: report the framing
        // refusal itself, not the decoder's "unexpected end of input" on an empty item.
        HistoryBlockDecode.Outcome o =
            unframeable
                ? new HistoryBlockDecode.Outcome(
                    -1, false, -1, new byte[0], new byte[0], 0, List.of())
                : HistoryBlockDecode.decode(raw.bytes(), chunkInfo, enactedMajors);
        List<HistoryBlockDecode.Finding> findings = new ArrayList<>(o.findings());
        if ((findings.isEmpty() || unframeable) && raw.framingRefusal() != null) {
          findings.add(
              new HistoryBlockDecode.Finding(
                  HistoryBlockDecode.Finding.BLOCK, raw.framingRefusal()));
        }
        if (o.identityKnown()
            && expectedPrev != null
            && !Arrays.equals(o.prevHash(), expectedPrev)) {
          throw new IOException(
              "hash-chain break at chunk "
                  + chunkNo
                  + " slot "
                  + o.slot()
                  + ": prevHash does not link to the previous block");
        }
        expectedPrev = o.identityKnown() ? o.hash() : null;
        long[] c = counts.computeIfAbsent(HistoryBlockDecode.eraName(o.eraTag()), k -> new long[3]);
        c[0]++;
        c[1] += o.txCount();
        c[2] += findings.size();
        blocksThisRun++;
        for (HistoryBlockDecode.Finding f : findings) {
          findingLines.append(findingLine(chunkNo, o, f));
        }
      }

      decodeNanos += System.nanoTime() - phase;
      StringBuilder chunkLines = new StringBuilder();
      final long thisChunk = chunkNo;
      counts.forEach(
          (era, c) ->
              chunkLines
                  .append(thisChunk)
                  .append('\t')
                  .append(era)
                  .append('\t')
                  .append(c[0])
                  .append('\t')
                  .append(c[1])
                  .append('\t')
                  .append(c[2])
                  .append('\n'));
      append(findingsFile, findingLines);
      append(chunksFile, chunkLines);
      saveCursor(
          new Cursor(
              network,
              fromChunk,
              chunkNo,
              expectedPrev == null ? new byte[0] : expectedPrev,
              Files.size(chunksFile),
              Files.size(findingsFile)));
      chunksThisRun++;

      long now = System.nanoTime();
      if (now - lastProgressNanos >= progressIntervalNanos) {
        double seconds = Math.max(1e-9, (now - lastProgressNanos) / 1e9);
        progressSink.accept(
            "scan: chunk %d (%d/%d) blocks=%d marginal=%.1f blocks/s"
                .formatted(
                    chunkNo,
                    chunksThisRun,
                    totalChunks,
                    blocksThisRun,
                    (blocksThisRun - blocksAtLastProgress) / seconds));
        lastProgressNanos = now;
        blocksAtLastProgress = blocksThisRun;
      }
    }

    Result result =
        new Result(
            fromChunk,
            toChunkInclusive,
            chunksThisRun,
            blocksThisRun,
            Duration.between(started, Instant.now()),
            Duration.ofNanos(fetchNanos),
            Duration.ofNanos(decodeNanos),
            readTotals(chunksFile));
    writeSummary(result, chunksFile);
    return result;
  }

  // ── framing ────────────────────────────────────────────────────────────────────────────────

  /** One chunk item, plus the refusal that framing it raised, if any. */
  private record RawBlock(byte[] bytes, RuntimeException framingRefusal) {}

  /**
   * Split the chunk into blocks. The node's framing ({@link ImmutableChunk#blocks}) refuses a chunk
   * holding a block whose transaction part the grammar refuses; the scan must still report that
   * block and go on, so on a refusal it re-frames item by item, handing the refused block's
   * structural item to the decoder for the real diagnostic. Only a chunk that cannot be framed even
   * structurally ends early, with one finding on the chunk's remainder.
   */
  private static List<RawBlock> frame(byte[] chunk) {
    List<RawBlock> out = new ArrayList<>();
    try {
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(chunk)) {
        out.add(new RawBlock(b.raw(), null));
      }
      return out;
    } catch (RuntimeException refused) {
      out.clear();
    }
    MemorySegment all = MemorySegment.ofArray(chunk);
    long offset = 0;
    while (offset < chunk.length) {
      MemorySegment rest = all.asSlice(offset);
      RuntimeException refusal = null;
      long length;
      try {
        CborReader r = new CborReader(rest);
        TxPartGrammar.skipEraBlock(r);
        length = r.position();
      } catch (RuntimeException e) {
        refusal = e;
        try {
          CborReader r = new CborReader(rest);
          r.skipValue();
          length = r.position();
        } catch (RuntimeException unframeable) {
          IllegalStateException cannotFrame =
              new IllegalStateException(
                  "chunk remainder cannot be framed at byte "
                      + offset
                      + " (the grammar refused it: "
                      + e
                      + ")",
                  e);
          cannotFrame.addSuppressed(unframeable);
          out.add(new RawBlock(new byte[0], cannotFrame));
          return out;
        }
      }
      out.add(
          new RawBlock(Arrays.copyOfRange(chunk, (int) offset, (int) (offset + length)), refusal));
      offset += length;
    }
    return out;
  }

  // ── files ──────────────────────────────────────────────────────────────────────────────────

  private static String findingLine(
      long chunkNo, HistoryBlockDecode.Outcome o, HistoryBlockDecode.Finding f) {
    Throwable wrapper = f.cause();
    // The decoders wrap the refusal (SegwitBlock, PraosHeader): report the root cause so findings
    // from different rules stay distinguishable.
    Throwable t = wrapper;
    for (int depth = 0; t.getCause() != null && t.getCause() != t && depth < 16; depth++) {
      t = t.getCause();
    }
    String message = String.valueOf(wrapper.getMessage());
    if (t != wrapper) {
      message += " <- " + t.getMessage();
    }
    message = message.replaceAll("[\\t\\r\\n]+", " ");
    if (message.length() > MAX_MESSAGE_CHARS) {
      message = message.substring(0, MAX_MESSAGE_CHARS) + "...";
    }
    return chunkNo
        + "\t"
        + (o.identityKnown() ? o.slot() : "-")
        + "\t"
        + (o.identityKnown() ? HexFormat.of().formatHex(o.hash()) : "-")
        + "\t"
        + (f.txIndex() == HistoryBlockDecode.Finding.BLOCK ? "block" : String.valueOf(f.txIndex()))
        + "\t"
        + t.getClass().getName()
        + "\t"
        + message
        + "\t"
        + HistoryBlockDecode.firstBeanFrame(t)
        + "\n";
  }

  private static void append(Path file, CharSequence text) throws IOException {
    Files.writeString(
        file,
        text,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.APPEND);
  }

  private static void truncate(Path file, long length) throws IOException {
    if (!Files.exists(file)) {
      if (length != 0) {
        throw new IOException(
            "scan.cursor expects " + file + " (" + length + " bytes) but it is missing");
      }
      return;
    }
    if (Files.size(file) < length) {
      throw new IOException("scan.cursor is ahead of " + file + ": the file was shortened");
    }
    try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
      raf.setLength(length);
    }
  }

  private Optional<Cursor> loadCursor() throws IOException {
    Path path = workDir.resolve(CURSOR_FILE);
    if (!Files.exists(path)) {
      return Optional.empty();
    }
    Map<String, String> kv = new TreeMap<>();
    for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
      int eq = line.indexOf('=');
      if (eq > 0) {
        kv.put(line.substring(0, eq), line.substring(eq + 1));
      }
    }
    try {
      return Optional.of(
          new Cursor(
              kv.get("network"),
              Long.parseLong(kv.get("fromChunk")),
              Long.parseLong(kv.get("lastChunk")),
              HexFormat.of().parseHex(kv.get("lastBlockHash")),
              Long.parseLong(kv.get("chunksLen")),
              Long.parseLong(kv.get("findingsLen"))));
    } catch (RuntimeException e) {
      throw new IOException("scan.cursor in " + workDir + " is unreadable: " + e, e);
    }
  }

  private void saveCursor(Cursor c) throws IOException {
    String text =
        "network=%s%nfromChunk=%d%nlastChunk=%d%nlastBlockHash=%s%nchunksLen=%d%nfindingsLen=%d%n"
            .formatted(
                c.network(),
                c.fromChunk(),
                c.lastChunk(),
                HexFormat.of().formatHex(c.lastBlockHash()),
                c.chunksLen(),
                c.findingsLen());
    Path tmp = workDir.resolve(CURSOR_FILE + ".tmp");
    Files.writeString(tmp, text, StandardCharsets.UTF_8);
    Files.move(
        tmp,
        workDir.resolve(CURSOR_FILE),
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  private static Map<String, EraTotals> readTotals(Path chunksFile) throws IOException {
    Map<String, EraTotals> out = new TreeMap<>();
    for (String line : Files.readAllLines(chunksFile, StandardCharsets.UTF_8)) {
      String[] f = line.split("\t");
      long chunk = Long.parseLong(f[0]);
      EraTotals old = out.get(f[1]);
      out.put(
          f[1],
          new EraTotals(
              old == null ? chunk : old.firstChunk(),
              chunk,
              (old == null ? 0 : old.blocks()) + Long.parseLong(f[2]),
              (old == null ? 0 : old.txs()) + Long.parseLong(f[3]),
              (old == null ? 0 : old.findings()) + Long.parseLong(f[4])));
    }
    return out;
  }

  private void writeSummary(Result r, Path chunksFile) throws IOException {
    StringBuilder j = new StringBuilder();
    j.append("{\n  \"network\": \"").append(network).append("\",\n");
    j.append("  \"fromChunk\": ").append(r.fromChunk()).append(",\n");
    j.append("  \"toChunk\": ").append(r.toChunk()).append(",\n");
    j.append("  \"blocks\": ").append(r.blocks()).append(",\n");
    j.append("  \"transactions\": ").append(r.txs()).append(",\n");
    j.append("  \"findings\": ").append(r.findings()).append(",\n");
    j.append("  \"exitCode\": ").append(r.exitCode()).append(",\n");
    j.append("  \"eras\": {");
    String sep = "\n";
    for (Map.Entry<String, EraTotals> e : r.byEra().entrySet()) {
      EraTotals t = e.getValue();
      j.append(sep)
          .append(
              "    \"%s\": {\"firstChunk\": %d, \"lastChunk\": %d, \"blocks\": %d, \"transactions\": %d, \"findings\": %d}"
                  .formatted(
                      e.getKey(),
                      t.firstChunk(),
                      t.lastChunk(),
                      t.blocks(),
                      t.txs(),
                      t.findings()));
      sep = ",\n";
    }
    j.append("\n  },\n  \"chunks\": [");
    sep = "\n";
    for (String line : Files.readAllLines(chunksFile, StandardCharsets.UTF_8)) {
      String[] f = line.split("\t");
      j.append(sep)
          .append(
              "    {\"chunk\": %s, \"era\": \"%s\", \"blocks\": %s, \"transactions\": %s, \"findings\": %s}"
                  .formatted(f[0], f[1], f[2], f[3], f[4]));
      sep = ",\n";
    }
    j.append("\n  ]\n}\n");
    Path tmp = workDir.resolve(SUMMARY_FILE + ".tmp");
    Files.writeString(tmp, j, StandardCharsets.UTF_8);
    Files.move(
        tmp,
        workDir.resolve(SUMMARY_FILE),
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  private void verifyDigest(String fileName, byte[] bytes) {
    try {
      byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
      DigestList.verify(digestList, fileName, HexFormat.of().formatHex(sha));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 must be available on every supported JVM", e);
    }
  }
}

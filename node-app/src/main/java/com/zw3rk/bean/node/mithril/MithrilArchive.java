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
package com.zw3rk.bean.node.mithril;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;

/**
 * Extracts a Mithril {@code .tar.zst} archive (the certified ledger-state ancillary, or an
 * immutable range) into a directory (ADR-0014). Streams HTTP → zstd → tar → disk so a
 * hundreds-of-MB ancillary is never buffered whole.
 *
 * <p>The archive content is untrusted plumbing — bean re-verifies the extracted files fail-closed
 * (the IOG-signed ancillary manifest + the stake-certified cardano-database Merkle root). But that
 * verification runs <b>after</b> extraction, so this class must first bound the resources a hostile
 * archive can consume <i>during</i> extraction (BOOT-01): it rejects
 *
 * <ul>
 *   <li>path-traversal entry names (a {@code ../}-escape writing outside the target),
 *   <li>an entry name longer than {@link #MAX_ENTRY_NAME_CHARS} characters,
 *   <li>a total decompressed size, per-entry size or entry count above {@link ExtractLimits} (every
 *       entry's tar/PAX header metadata is charged toward the total and ratio budgets, so zero-byte
 *       and directory entries cannot slip past them),
 *   <li>a decompression ratio (decompressed:compressed) above {@link ExtractLimits} — a
 *       decompression-bomb guard that fires long before the absolute caps.
 * </ul>
 *
 * The checks are streaming and fail fast: a bomb throws {@link IOException} after a bounded amount
 * of work, never after exhausting disk or heap.
 */
public final class MithrilArchive {

  private MithrilArchive() {}

  /**
   * Resource budgets for extraction. Defaults ({@link #defaults()}) are generous enough for any
   * legitimate Mithril ancillary yet bound a hostile archive; each is overridable with a {@code
   * -Dcardano.bean.mithril.extract.*} system property so an operator can raise a cap without a code
   * change.
   *
   * @param maxTotalBytes total decompressed bytes across all entries
   * @param maxEntryBytes decompressed bytes for any single entry
   * @param maxEntries number of tar entries (regular files + directories)
   * @param maxRatio maximum decompressed:compressed ratio once past {@code ratioFloorBytes}
   * @param ratioFloorBytes decompressed-byte floor below which the ratio guard is not applied (so a
   *     small archive with a tiny header is not falsely flagged)
   */
  public record ExtractLimits(
      long maxTotalBytes,
      long maxEntryBytes,
      long maxEntries,
      long maxRatio,
      long ratioFloorBytes) {

    public ExtractLimits {
      if (maxTotalBytes <= 0
          || maxEntryBytes <= 0
          || maxEntries <= 0
          || maxRatio <= 0
          || ratioFloorBytes < 0) {
        throw new IllegalArgumentException("extract limits must be positive: " + this);
      }
    }

    // Defaults: sized to clear the largest legitimate mainnet ancillary while still bounding a
    // bomb. The ratio + per-entry guards do the heavy lifting; the absolute totals are a backstop.
    private static final long DEFAULT_MAX_TOTAL_BYTES = 256L * 1024 * 1024 * 1024; // 256 GiB
    private static final long DEFAULT_MAX_ENTRY_BYTES = 16L * 1024 * 1024 * 1024; //  16 GiB
    private static final long DEFAULT_MAX_ENTRIES = 5_000_000L;
    private static final long DEFAULT_MAX_RATIO = 100L; // real ledger data zstd-compresses ~2–5×
    private static final long DEFAULT_RATIO_FLOOR_BYTES = 64L * 1024 * 1024; // 64 MiB

    /** The default budgets, with per-field {@code -Dcardano.bean.mithril.extract.*} overrides. */
    public static ExtractLimits defaults() {
      return new ExtractLimits(
          longProp("cardano.bean.mithril.extract.maxTotalBytes", DEFAULT_MAX_TOTAL_BYTES),
          longProp("cardano.bean.mithril.extract.maxEntryBytes", DEFAULT_MAX_ENTRY_BYTES),
          longProp("cardano.bean.mithril.extract.maxEntries", DEFAULT_MAX_ENTRIES),
          longProp("cardano.bean.mithril.extract.maxRatio", DEFAULT_MAX_RATIO),
          longProp("cardano.bean.mithril.extract.ratioFloorBytes", DEFAULT_RATIO_FLOOR_BYTES));
    }

    private static long longProp(String key, long fallback) {
      String v = System.getProperty(key);
      if (v == null || v.isBlank()) {
        return fallback;
      }
      try {
        return Long.parseLong(v.trim());
      } catch (NumberFormatException e) {
        // CN188: refuse a malformed operator override (cardano-node's `auto @Word32` parser does),
        // never silently keep the default; the budget stays in force because startup stops.
        throw new IllegalArgumentException(
            "malformed numeric override -D" + key + "=" + v + " (expected a decimal integer)", e);
      }
    }
  }

  /**
   * Extract a {@code .tar.zst} stream into {@code targetDir} (created if absent), returning the
   * archive-relative paths of the regular files written, in archive order. The stream is fully
   * consumed; the caller owns closing {@code tarZst}. Uses {@link ExtractLimits#defaults()}.
   */
  public static List<String> extractTarZst(InputStream tarZst, Path targetDir) throws IOException {
    return extractTarZst(tarZst, targetDir, ExtractLimits.defaults());
  }

  /**
   * Extract a {@code .tar.zst} stream into {@code targetDir} under explicit {@code limits}, failing
   * fast (before exhausting disk/heap) if the archive breaches any budget. See {@link
   * ExtractLimits}.
   */
  public static List<String> extractTarZst(InputStream tarZst, Path targetDir, ExtractLimits limits)
      throws IOException {
    return extractTarZst(tarZst, targetDir, limits, MAX_TOTAL_NAME_CHARS);
  }

  /** As {@link #extractTarZst(InputStream, Path, ExtractLimits)} with an explicit name budget. */
  static List<String> extractTarZst(
      InputStream tarZst, Path targetDir, ExtractLimits limits, long maxTotalNameChars)
      throws IOException {
    Path base = targetDir.toAbsolutePath().normalize();
    Files.createDirectories(base);
    List<String> written = new ArrayList<>();
    // Count the *compressed* bytes actually consumed from the wire so we can bound the ratio.
    CountingInputStream counting = new CountingInputStream(tarZst);
    long totalOut = 0;
    long entryCount = 0;
    long nameChars = 0;
    try (ZstdCompressorInputStream zstd = new ZstdCompressorInputStream(counting);
        CountingInputStream metered = new CountingInputStream(zstd);
        TarArchiveInputStream tar = new TarArchiveInputStream(metered)) {
      TarArchiveEntry entry;
      long payloadEnd = 0;
      while ((entry = nextEntryBounded(tar, metered)) != null) {
        if (++entryCount > limits.maxEntries()) {
          throw new IOException(
              "archive exceeds the entry-count budget (" + limits.maxEntries() + ")");
        }
        String entryName = entry.getName();
        // ZD86: the returned list retains every regular-file name; bound the aggregate.
        nameChars += entryName.length();
        if (nameChars > maxTotalNameChars) {
          throw new IOException(
              "archive entry names exceed the aggregate name budget (" + maxTotalNameChars + ")");
        }
        if (entryName.length() > MAX_ENTRY_NAME_CHARS) {
          throw new IOException(
              "archive entry name exceeds the entry-name budget ("
                  + MAX_ENTRY_NAME_CHARS
                  + " characters): "
                  + entryName.length()
                  + " characters");
        }
        // STO2-1: every entry carries tar/PAX header metadata (a 512-byte header block plus the
        // name bytes, which for long names ride in PAX extended-header records), yet directories
        // and zero-byte files stream no payload through boundedCopy below. Without this charge a
        // hostile archive of millions of empty entries never moves totalOut toward the ratio
        // floor or the total cap.
        // ZD20: charge the larger of that estimate and the decompressed bytes the tar reader
        // really consumed for this entry's header (PAX / long-name records are attacker-sized).
        totalOut =
            chargeEntryMetadata(
                entryName, metered.count() - payloadEnd, totalOut, counting, limits);
        Path out = resolveWithinBase(base, entryName);
        if (entry.isDirectory()) {
          Files.createDirectories(out);
          payloadEnd = metered.count();
          continue;
        }
        Path parent = out.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        // L-17: a tar entry name is traversal-checked above, but the RESOLVED target may itself
        // be (or sit under) a pre-planted symlink; a plain newOutputStream would follow it and
        // write
        // outside the extraction root. Refuse to write through a symlink, and remove any existing
        // one so the create lands on a fresh regular file we control.
        if (Files.isSymbolicLink(out)) {
          throw new IOException("refusing to extract " + entryName + " over a symlink at " + out);
        }
        Files.deleteIfExists(out);
        try (var os =
            Files.newOutputStream(out, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
          totalOut = boundedCopy(tar, os, entryName, totalOut, counting, limits);
        }
        payloadEnd = metered.count();
        written.add(entryName);
      }
    }
    return written;
  }

  /**
   * Maximum accepted tar entry-name length, in chars (STO2-1). Entry names arrive on the wire and
   * are retained in the returned list, so an unbounded name is a heap-exhaustion vector on its own;
   * long names additionally ride in PAX extended-header records whose bytes {@link #boundedCopy}
   * never sees.
   */
  public static final int MAX_ENTRY_NAME_CHARS = 1024;

  /** Default cap (64 MiB) for {@link #extractSingleTarZst(InputStream)} in-memory buffering. */
  public static final long DEFAULT_MAX_SINGLE_ENTRY_BYTES = 64L * 1024 * 1024;

  /**
   * Extract the single regular file from a {@code .tar.zst} stream as bytes — for the digests
   * archive, whose tar wraps exactly one {@code <network>-e<epoch>-i<immutable>.digests.json}. The
   * caller owns closing {@code tarZst}. Uses {@link #DEFAULT_MAX_SINGLE_ENTRY_BYTES} (overridable
   * via {@code -Dcardano.bean.mithril.extract.maxSingleEntryBytes}) for the per-entry and total
   * byte budgets so an in-memory extraction cannot attempt a 16 GiB array.
   */
  public static byte[] extractSingleTarZst(InputStream tarZst) throws IOException {
    ExtractLimits defaults = ExtractLimits.defaults();
    long singleCap =
        ExtractLimits.longProp(
            "cardano.bean.mithril.extract.maxSingleEntryBytes", DEFAULT_MAX_SINGLE_ENTRY_BYTES);
    return extractSingleTarZst(
        tarZst,
        new ExtractLimits(
            Math.min(defaults.maxTotalBytes(), singleCap),
            Math.min(defaults.maxEntryBytes(), singleCap),
            defaults.maxEntries(),
            defaults.maxRatio(),
            defaults.ratioFloorBytes()));
  }

  /**
   * Extract the single regular file from a {@code .tar.zst} stream under explicit {@code limits} —
   * bounding the entry size instead of an unbounded {@code readAllBytes} (BOOT-01).
   */
  public static byte[] extractSingleTarZst(InputStream tarZst, ExtractLimits limits)
      throws IOException {
    if (limits.maxEntryBytes() > Integer.MAX_VALUE - 8L) {
      throw new IllegalArgumentException(
          "single-entry maxEntryBytes exceeds byte[] capacity: " + limits.maxEntryBytes());
    }
    CountingInputStream counting = new CountingInputStream(tarZst);
    long entryCount = 0;
    long totalOut = 0;
    try (ZstdCompressorInputStream zstd = new ZstdCompressorInputStream(counting);
        CountingInputStream metered = new CountingInputStream(zstd);
        TarArchiveInputStream tar = new TarArchiveInputStream(metered)) {
      TarArchiveEntry entry;
      long payloadEnd = 0;
      while ((entry = nextEntryBounded(tar, metered)) != null) {
        if (++entryCount > limits.maxEntries()) {
          throw new IOException(
              "archive exceeds the entry-count budget (" + limits.maxEntries() + ")");
        }
        // ZD194: entries ahead of the file (directories, PAX headers) are charged like
        // extractTarZst charges them.
        String entryName = entry.getName();
        if (entryName.length() > MAX_ENTRY_NAME_CHARS) {
          throw new IOException(
              "archive entry name exceeds the entry-name budget (" + MAX_ENTRY_NAME_CHARS + ")");
        }
        totalOut =
            chargeEntryMetadata(
                entryName, metered.count() - payloadEnd, totalOut, counting, limits);
        if (!entry.isDirectory()) {
          var os = new java.io.ByteArrayOutputStream();
          boundedCopy(tar, os, entryName, totalOut, counting, limits);
          return os.toByteArray();
        }
        payloadEnd = metered.count();
      }
    }
    throw new IOException("archive contained no regular file");
  }

  /**
   * Read a regular non-symbolic-link file while observing at most {@code maximum + 1} bytes on a
   * single open descriptor.
   */
  public static byte[] readBoundedRegularFile(Path path, long maximum, String description)
      throws IOException {
    if (maximum < 1 || maximum >= Integer.MAX_VALUE) {
      throw new IllegalArgumentException("maximum must be in [1," + (Integer.MAX_VALUE - 1) + "]");
    }
    if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(description + " is not a regular file: " + path);
    }
    byte[] buffer = new byte[64 * 1024];
    var bytes = new java.io.ByteArrayOutputStream((int) Math.min(maximum, buffer.length));
    long observed = 0;
    try (InputStream input = Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      while (observed <= maximum) {
        int wanted = (int) Math.min(buffer.length, maximum + 1 - observed);
        int read = input.read(buffer, 0, wanted);
        if (read < 0) {
          return bytes.toByteArray();
        }
        bytes.write(buffer, 0, read);
        observed += read;
      }
    }
    throw new IllegalArgumentException(
        description + " exceeds its byte ceiling of " + maximum + ": " + path);
  }

  /**
   * Stream one entry from {@code tar} to {@code os}, enforcing the per-entry cap, the running total
   * cap and the decompression-ratio guard on every chunk. Returns the new running total. Throws
   * (before writing the offending bytes) on any breach.
   */
  private static long boundedCopy(
      TarArchiveInputStream tar,
      OutputStream os,
      String name,
      long totalSoFar,
      CountingInputStream counting,
      ExtractLimits limits)
      throws IOException {
    byte[] buf = new byte[64 * 1024];
    long entryOut = 0;
    long total = totalSoFar;
    int n;
    while ((n = tar.read(buf)) != -1) {
      entryOut += n;
      if (entryOut > limits.maxEntryBytes()) {
        throw new IOException(
            "archive entry '"
                + name
                + "' exceeds the per-entry budget ("
                + limits.maxEntryBytes()
                + " bytes)");
      }
      total = addAccountedBytes(total, n, counting, limits);
      os.write(buf, 0, n);
    }
    return total;
  }

  /**
   * Tar/PAX header bytes accounted for one entry: one 512-byte header block plus the entry-name
   * bytes (STO2-1). Returns the new running total, enforcing the total cap and the
   * decompression-ratio guard exactly as payload bytes are enforced.
   */
  private static long chargeEntryMetadata(
      String name,
      long consumedHeaderBytes,
      long totalSoFar,
      CountingInputStream counting,
      ExtractLimits limits)
      throws IOException {
    long estimate = 512L + name.getBytes(UTF_8).length;
    return addAccountedBytes(
        totalSoFar, Math.max(estimate, consumedHeaderBytes), counting, limits);
  }

  /**
   * Maximum tar/PAX header bytes (header block, PAX records, long-name records, padding) accepted
   * between two entries' payloads (ZD20). Legitimate headers are a few KiB; the reader allocates
   * PAX records in memory, so the bound is enforced while reading, not after.
   */
  static final long MAX_ENTRY_METADATA_BYTES = 1024L * 1024;

  /** Aggregate cap on the entry-name characters retained in the returned path list (ZD86). */
  static final long MAX_TOTAL_NAME_CHARS = 64L * 1024 * 1024;

  /** {@code tar.getNextEntry()} with the header bytes it consumes bounded while being read. */
  private static TarArchiveEntry nextEntryBounded(
      TarArchiveInputStream tar, CountingInputStream metered) throws IOException {
    metered.limit = metered.count + MAX_ENTRY_METADATA_BYTES;
    try {
      return tar.getNextEntry();
    } finally {
      metered.limit = Long.MAX_VALUE;
    }
  }

  /**
   * Add {@code delta} accounted bytes (entry payload or header metadata) to the running total,
   * enforcing the total cap and the decompression-ratio guard. Returns the new running total.
   * Throws (before the caller writes anything further) on any breach.
   */
  private static long addAccountedBytes(
      long totalSoFar, long delta, CountingInputStream counting, ExtractLimits limits)
      throws IOException {
    long total = totalSoFar + delta;
    if (total > limits.maxTotalBytes()) {
      throw new IOException(
          "archive exceeds the total decompressed budget (" + limits.maxTotalBytes() + " bytes)");
    }
    // Ratio guard: once we have produced a non-trivial amount, a decompressed:compressed ratio
    // above the cap means a decompression bomb — reject before writing more.
    long compressed = counting.count();
    if (total >= limits.ratioFloorBytes()
        && compressed > 0
        && exceedsRatio(total, compressed, limits.maxRatio())) {
      throw new IOException(
          "archive decompression ratio "
              + (total / Math.max(1, compressed))
              + "x exceeds the budget ("
              + limits.maxRatio()
              + "x) — refusing a likely decompression bomb");
    }
    return total;
  }

  /**
   * Whether {@code total} decompressed bytes from {@code compressed} wire bytes exceeds the {@code
   * maxRatio} budget. {@code compressed * maxRatio} is evaluated saturating (CON-20): {@code
   * maxRatio} arrives via the {@code -Dcardano.bean.mithril.extract.maxRatio} operator override,
   * validated only as {@code > 0}, so a huge override overflows the signed 64-bit product negative
   * and corrupts the check — a legitimate archive is then refused (or the guard misfires). A true
   * bound past {@link Long#MAX_VALUE} exceeds every observable total, so the guard stays silent and
   * the absolute per-entry/total caps still bound the archive.
   */
  private static boolean exceedsRatio(long total, long compressed, long maxRatio) {
    final long bound;
    try {
      bound = Math.multiplyExact(compressed, maxRatio);
    } catch (ArithmeticException overflow) {
      return false;
    }
    return total > bound;
  }

  /**
   * Resolve {@code name} under {@code base}, rejecting any entry that escapes it (path traversal).
   */
  private static Path resolveWithinBase(Path base, String name) throws IOException {
    Path resolved = base.resolve(name).normalize();
    if (!resolved.startsWith(base)) {
      throw new IOException("archive entry escapes the target directory (path traversal): " + name);
    }
    // MI-ARCHLINK: startsWith() above is LEXICAL — it proves the written-out path spells a
    // descendant of base, not that walking it stays inside base. L-17 added a symlink check on the
    // resolved leaf and its comment claims to cover a target that may "sit under" a pre-planted
    // symlink, but it only ever examined the leaf. An attacker who can create one entry inside base
    // before extraction (a shared host, or a target directory that persists between runs) plants
    // `base/evil -> /etc`; the archive then carries `evil/passwd`. Lexically that is under base;
    // createDirectories(parent) succeeds through the link; isSymbolicLink(leaf) is false because
    // /etc/passwd is a regular file — and deleteIfExists() removes it before the write even starts,
    // so the entry is destructive whether or not the copy completes.
    //
    // Walk every intermediate component, exactly as
    // MithrilAncillaryVerifier.requireNoLinkedComponent
    // does for signed ancillary paths. Directories this extraction created are ordinary
    // directories, not links, so they pass.
    Path at = base;
    for (Path component : base.relativize(resolved)) {
      at = at.resolve(component);
      if (Files.isSymbolicLink(at)) {
        throw new IOException(
            "archive entry resolves through a symbolic link at "
                + at
                + " (path traversal): "
                + name);
      }
    }
    return resolved;
  }

  /** A {@link FilterInputStream} that counts the bytes consumed from the wrapped stream. */
  private static final class CountingInputStream extends FilterInputStream {
    private long count;

    /** Reads fail once {@code count} passes this (ZD20); {@code Long.MAX_VALUE} = unbounded. */
    long limit = Long.MAX_VALUE;

    CountingInputStream(InputStream in) {
      super(in);
    }

    private void checkLimit() throws IOException {
      if (count > limit) {
        throw new IOException(
            "archive entry header metadata exceeds the "
                + MAX_ENTRY_METADATA_BYTES
                + "-byte budget");
      }
    }

    long count() {
      return count;
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b != -1) {
        count++;
        checkLimit();
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n > 0) {
        count += n;
        checkLimit();
      }
      return n;
    }

    @Override
    public long skip(long n) throws IOException {
      long s = super.skip(n);
      if (s > 0) {
        count += s;
        checkLimit();
      }
      return s;
    }
  }
}

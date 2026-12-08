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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * The {@code CardanoDatabase} v2 additive frontier ({@code
 * lode/plan/2026-12-05-mithril-additive-signing.md} §3.3, step 4): a persistent, append-only Merkle
 * frontier that lets a pruned node sign {@code CardanoDatabase} v2 without retaining {@code [0, N]}.
 *
 * <p>A legacy v1 digest over {@code [0, N]} cannot be resumed without an unpadded SHA-256 midstate,
 * but v2 builds a <b>Merkle tree over per-chunk digests</b> ({@code H(chunk_0), ..., H(chunk_N)}),
 * so the state at chunk {@code K} is just the MMR peak list ({@code ~20} hashes, {@code < 1 KB}).
 * This frontier starts at a certified base chunk {@code K} ( {@code baseEnd}: chunks {@code [0, K)}
 * are covered by certified base peaks, the inductive trust anchor of plan §4 item 1 — the same
 * boundary already accepted when bootstrapping via {@code mithril-download}), and every newly
 * sealed chunk {@code K, K+1, ... N} is appended from the node's own sealed chunks as it becomes
 * immutable (via {@link IncrementalTrioDigester}, which reconstructs the exact Haskell ImmutableDB
 * chunk-triplet bytes). The MMR append ({@link MithrilMmr#appendLeaves}) is identical to the
 * from-genesis fold, so a frontier that chains off the <em>correct</em> certified peaks bags to the
 * <em>exact</em> upstream {@code CardanoDatabase} v2 root — the same root {@link
 * FileImmutableDigestCache#merkleRoot} computes from genesis. Chain off wrong peaks and every root
 * is wrong with no error, which is why bootstrapping is an explicit, operator-visible step.
 *
 * <h2>Implements {@link ImmutableDigestCache}</h2>
 *
 * <p>The frontier <em>is</em> the cache for the post-base range, so {@link CdbMessageBuilder},
 * {@link CdbCacheExtender} and {@link IncrementalTrioDigester} work unchanged: {@code
 * contiguousFrom0()} is the total coverage from genesis (certified prefix plus appended chunks),
 * {@code merkleRoot(upTo)} folds the base peaks plus the retained trios, and {@code append} takes
 * exactly the next chunk. Two deliberate limits document what a pruned node does <em>not</em>
 * hold: {@code digest} serves only the appended range (the certified prefix survives as peaks, not
 * per-file digests), and {@code merkleRoot} below {@code baseEnd - 1} is refused — peaks cannot be
 * un-folded. Both fail closed, never silently partial.
 *
 * <h2>Exact digest rule (what "exact v2 root" pins)</h2>
 *
 * <p>One leaf per physical file: the ASCII of the 64-char lowercase-hex {@code SHA-256(file bytes)}
 * string (never the decoded bytes), ordered by file number then {@code .chunk < .primary <
 * .secondary} — byte-identical to {@link ImmutableDigestCache.Trio#leaves()} and {@link
 * CardanoDatabaseDigests#rootHex}. Interior merges are {@code Blake2s256(left || right)}, the final
 * bag folds right-to-left as {@code Blake2s256(right || left)} ({@link MithrilMmr#bag}). A height-0
 * peak is therefore always 64 bytes and any higher peak always 32 — enforced on every decode.
 *
 * <h2>Persistence and crash discipline</h2>
 *
 * <p>Two files under the Mithril dir: {@code cdb-frontier.bin} (header with the base peaks, then
 * one {@code chunkNo + trio} record per appended chunk) and {@code cdb-frontier.ckpt} (record
 * count, sealed end, current peaks, CRC32). Every commit appends the record bytes and fsyncs the
 * data file <b>first</b>, then replaces the checkpoint atomically — the same order {@link
 * FileImmutableDigestCache} and {@link CardanoTransactionsFrontier} use, so a crash leaves at most
 * one uncommitted tail record, which the next open logs at WARNING and the next append overwrites.
 * Anything more (a torn record inside the committed prefix, a CRC failure, peaks that do not refold
 * from the base peaks plus the committed records, a discontinuous chunk sequence) is refused loudly
 * — never self-healed. A crash between a {@link #truncateTo} file rewrite and its checkpoint is
 * likewise refused on the next open: the operator re-bootstraps from the certified peaks (cheap —
 * the peaks plus a few sealed chunks) and re-appends.
 */
public final class CardanoDatabaseFrontier implements ImmutableDigestCache, AutoCloseable {

  private static final System.Logger LOG =
      System.getLogger(CardanoDatabaseFrontier.class.getName());

  /** Data file name under the Mithril dir. */
  static final String DATA_NAME = "cdb-frontier.bin";

  /** Checkpoint file name under the Mithril dir. */
  static final String CKPT_NAME = "cdb-frontier.ckpt";

  static final byte[] DATA_MAGIC = {'B', 'N', 'C', 'D', 'B', 'F', 'R', '1'};
  static final byte[] CKPT_MAGIC = {'B', 'N', 'C', 'D', 'B', 'F', 'C', '1'};
  static final int VERSION = 1;

  /** One record: {@code chunkNo(8) + chunk(32) + primary(32) + secondary(32)}. */
  static final int RECORD_SIZE = 8 + ImmutableDigestCache.CHUNK_RECORD_SIZE;

  /** A height-0 peak's node length: the ASCII of a 64-char digest hex string. */
  static final int LEAF_NODE_LEN = 64;

  /** The data file of {@code dir}, or null when no frontier was ever bootstrapped there. */
  static Path dataFile(Path dir) {
    return dir.resolve(DATA_NAME);
  }

  static Path checkpointFile(Path dir) {
    return dir.resolve(CKPT_NAME);
  }

  /** Whether {@code dir} holds a bootstrapped frontier. */
  public static boolean exists(Path dir) {
    return Files.isRegularFile(dataFile(dir));
  }

  private final Path dir;
  private final int networkMagic;
  private final FileChannel data;

  // Committed state (the checkpoint is authoritative; the fields mirror it after every commit).
  private final long baseEnd;
  private final List<MithrilMmr.Peak> basePeaks;
  private final List<Trio> records = new ArrayList<>();
  private List<MithrilMmr.Peak> peaks;
  private long committedDataEnd;
  private boolean warnedTail;

  private byte[] memoRoot;
  private long memoUpTo = -1;

  private boolean closed;

  private CardanoDatabaseFrontier(
      Path dir,
      int networkMagic,
      FileChannel data,
      long baseEnd,
      List<MithrilMmr.Peak> basePeaks,
      List<Trio> records,
      List<MithrilMmr.Peak> peaks,
      long committedDataEnd) {
    this.dir = dir;
    this.networkMagic = networkMagic;
    this.data = data;
    this.baseEnd = baseEnd;
    this.basePeaks = List.copyOf(basePeaks);
    this.records.addAll(records);
    this.peaks = peaks;
    this.committedDataEnd = committedDataEnd;
  }

  // ------------------------------------------------------------ bootstrap / open ---

  /**
   * Bootstrap a frontier covering chunks {@code [0, baseEnd)} from the certified MMR peaks over
   * exactly those chunks' leaves. The peaks are the inductive trust anchor (plan §4 item 1): every
   * root this frontier ever bags chains off them, so they must come from a certified source — e.g.
   * {@link #basePeaksFromDigests} over the aggregator-published digest list at the base beacon.
   * Garbage in, garbage out, with no error — exactly like trusting a Mithril snapshot.
   *
   * @param baseEnd the first chunk number NOT covered by {@code basePeaks}; {@code 0} takes no
   *     peaks (nothing precedes it) and behaves like an empty from-genesis cache
   * @param basePeaks the certified peaks over chunks {@code [0, baseEnd)}; height-0 peaks carry
   *     64-byte ASCII-hex leaves, higher peaks 32-byte digests, in strictly descending height
   * @throws IllegalArgumentException if the base/peak rules above are violated
   * @throws IOException if the files cannot be created (an existing frontier is never overwritten
   *     — delete it explicitly first)
   */
  public static CardanoDatabaseFrontier bootstrap(
      Path dir, int networkMagic, long baseEnd, List<MithrilMmr.Peak> basePeaks)
      throws IOException {
    if (baseEnd < 0) {
      throw new IllegalArgumentException(
          "frontier baseEnd must be non-negative, got " + baseEnd);
    }
    List<MithrilMmr.Peak> peaks = basePeaks == null ? List.of() : List.copyOf(basePeaks);
    if ((baseEnd == 0) != peaks.isEmpty()) {
      throw new IllegalArgumentException(
          "frontier at baseEnd 0 takes no base peaks (nothing precedes it);"
              + " a baseEnd above zero requires the certified peaks covering [0, baseEnd)");
    }
    checkPeakShapes(peaks);
    return create(dir, networkMagic, baseEnd, peaks, List.of());
  }

  /**
   * Derive the certified base peaks covering chunks {@code [0, baseEnd)} from an
   * aggregator-published digest list (the {@code immutable_file_name -> lowercase-hex
   * SHA-256(file)} map behind {@link CardanoDatabaseDigests#rootHexFromDigests}). This is the
   * seeding path: the operator fetches the certified digest list at the base beacon and bootstraps
   * with {@link #bootstrap(dir, networkMagic, baseEnd, basePeaksFromDigests(digests, baseEnd))}.
   *
   * <p>The map must cover <em>exactly</em> chunks {@code [0, baseEnd)}, three files each — a gap, an
   * extra file at or past {@code baseEnd}, or a malformed digest is refused fail-closed, since any
   * of those would silently certify a partial tree.
   */
  public static List<MithrilMmr.Peak> basePeaksFromDigests(
      Map<String, String> fileNameToDigestHex, long baseEnd) {
    if (fileNameToDigestHex == null) {
      throw new IllegalArgumentException("digest map must not be null");
    }
    if (baseEnd < 0) {
      throw new IllegalArgumentException(
          "frontier baseEnd must be non-negative, got " + baseEnd);
    }
    if (baseEnd == 0) {
      if (!fileNameToDigestHex.isEmpty()) {
        throw new IllegalArgumentException(
            "frontier baseEnd 0 covers nothing — the digest map must be empty");
      }
      return List.of();
    }
    List<byte[]> leaves = new ArrayList<>((int) (baseEnd * 3));
    for (long chunk = 0; chunk < baseEnd; chunk++) {
      for (String kind : new String[] {"chunk", "primary", "secondary"}) {
        String hex = fileNameToDigestHex.get(chunkName(chunk, kind));
        if (hex == null) {
          throw new IllegalArgumentException(
              "certified digest list is missing " + chunkName(chunk, kind)
                  + " — refusing (a partial prefix would silently certify a partial tree)");
        }
        checkDigestHex(hex, chunkName(chunk, kind));
        leaves.add(hex.getBytes(StandardCharsets.US_ASCII));
      }
    }
    if (fileNameToDigestHex.size() != baseEnd * 3) {
      throw new IllegalArgumentException(
          "certified digest list holds "
              + fileNameToDigestHex.size()
              + " entries for baseEnd "
              + baseEnd
              + " (expected exactly "
              + (baseEnd * 3)
              + ") — refusing");
    }
    return MithrilMmr.appendLeaves(List.of(), leaves);
  }

  private static String chunkName(long chunk, String kind) {
    return String.format("%05d", chunk) + "." + kind;
  }

  private static void checkDigestHex(String hex, String fileName) {
    if (hex.length() != LEAF_NODE_LEN) {
      throw new IllegalArgumentException(
          "digest for " + fileName + " must be 64 lowercase-hex chars, got length "
              + hex.length());
    }
    for (int i = 0; i < hex.length(); i++) {
      char c = hex.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        throw new IllegalArgumentException(
            "digest for " + fileName + " must be 64 lowercase-hex chars");
      }
    }
  }

  private static CardanoDatabaseFrontier create(
      Path dir,
      int networkMagic,
      long baseEnd,
      List<MithrilMmr.Peak> basePeaks,
      List<Trio> records)
      throws IOException {
    Files.createDirectories(dir);
    Path dataPath = dataFile(dir);
    Path ckptPath = checkpointFile(dir);
    if (Files.exists(dataPath) || Files.exists(ckptPath)) {
      throw new IOException(
          "frontier already exists at " + dir + " — delete it explicitly to re-bootstrap");
    }
    FileChannel data =
        FileChannel.open(
            dataPath,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE);
    try {
      byte[] header = encodeHeader(networkMagic, baseEnd, basePeaks);
      writeFully(data, 0, header);
      long offset = header.length;
      for (long i = 0; i < records.size(); i++) {
        byte[] encoded = encodeRecord(baseEnd + i, records.get((int) i));
        writeFully(data, offset, encoded);
        offset += encoded.length;
      }
      data.force(true);
      List<MithrilMmr.Peak> peaks = refold(basePeaks, records);
      writeCheckpoint(ckptPath, records.size(), baseEnd + records.size(), peaks);
      forceDirectory(dir);
      return new CardanoDatabaseFrontier(
          dir, networkMagic, data, baseEnd, basePeaks, records, peaks, offset);
    } catch (IOException | RuntimeException e) {
      try {
        data.close();
      } catch (IOException ignored) {
        // The create already failed; the close failure carries no additional signal.
      }
      throw e;
    }
  }

  /**
   * Open a bootstrapped frontier, verifying everything a restart may trust: both files' magic and
   * versions, the network magic, the base-peak shapes, the checkpoint CRC, the record count against
   * the data file (at most one uncommitted tail record beyond it is tolerated, logged once at
   * WARNING and overwritten by the next append), the chunk sequence's continuity from {@code
   * baseEnd}, and — the load-bearing check — that the checkpoint's peaks exactly equal the peaks
   * refolded from the base peaks plus the committed records. Any disagreement is refused loudly,
   * never self-healed.
   */
  public static CardanoDatabaseFrontier open(Path dir, int networkMagic) throws IOException {
    Path dataPath = dataFile(dir);
    Path ckptPath = checkpointFile(dir);
    if (!Files.isRegularFile(dataPath)) {
      throw new IOException("no frontier at " + dir + " (" + DATA_NAME + " missing)");
    }
    if (!Files.isRegularFile(ckptPath)) {
      throw new IOException(
          "frontier data without a checkpoint at " + dir + " — refusing (fail closed)");
    }
    byte[] data = Files.readAllBytes(dataPath);
    byte[] ckpt = Files.readAllBytes(ckptPath);
    Header header = Header.decode(data, networkMagic);
    Checkpoint checkpoint = Checkpoint.decode(ckpt);
    if (checkpoint.sealedEnd != header.baseEnd + checkpoint.recordCount) {
      throw new IOException(
          "frontier checkpoint sealedEnd "
              + checkpoint.sealedEnd
              + " != baseEnd "
              + header.baseEnd
              + " + recordCount "
              + checkpoint.recordCount
              + " — refusing (fail closed)");
    }
    List<Trio> records = new ArrayList<>();
    int pos = header.endOffset;
    for (long i = 0; i < checkpoint.recordCount; i++) {
      long chunkNo = header.baseEnd + i;
      records.add(readRecord(data, pos, chunkNo));
      pos += RECORD_SIZE;
    }
    long committedEnd = pos;
    boolean tail = false;
    if (data.length > committedEnd) {
      long rest = data.length - committedEnd;
      if (rest > RECORD_SIZE) {
        throw new IOException(
            "frontier data holds more than one uncommitted tail record past the checkpoint —"
                + " refusing (fail closed)");
      }
      tail = true;
      LOG.log(
          System.Logger.Level.WARNING,
          "frontier: ignoring one uncommitted tail record ("
              + rest
              + " bytes) past the checkpoint — an interrupted append, never committed data");
    }
    List<MithrilMmr.Peak> peaks = refold(header.basePeaks, records);
    if (!peaksEqual(peaks, checkpoint.peaks)) {
      throw new IOException(
          "frontier checkpoint peaks do not refold from the base peaks plus the committed"
              + " records — refusing (fail closed)");
    }
    FileChannel channel =
        FileChannel.open(dataPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
    CardanoDatabaseFrontier frontier =
        new CardanoDatabaseFrontier(
            dir,
            networkMagic,
            channel,
            header.baseEnd,
            header.basePeaks,
            records,
            peaks,
            committedEnd);
    frontier.warnedTail = tail;
    return frontier;
  }

  // ------------------------------------------------------------- file layout ---

  /**
   * The parsed {@code cdb-frontier.bin} header (magic through base peaks); {@code endOffset} is
   * the first record's offset.
   */
  private record Header(long baseEnd, List<MithrilMmr.Peak> basePeaks, int endOffset) {
    static Header decode(byte[] data, int networkMagic) throws IOException {
      try {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        byte[] magic = new byte[DATA_MAGIC.length];
        buf.get(magic);
        if (!Arrays.equals(magic, DATA_MAGIC)) {
          throw new IllegalArgumentException("bad magic");
        }
        int version = buf.getInt();
        if (version != VERSION) {
          throw new IllegalArgumentException("unsupported version " + version);
        }
        int fileMagic = buf.getInt();
        if (fileMagic != networkMagic) {
          throw new IllegalArgumentException(
              "network magic " + fileMagic + " != " + networkMagic + " (wrong network's store)");
        }
        buf.position(buf.position() + 8); // reserved
        long baseEnd = buf.getLong();
        if (baseEnd < 0) {
          throw new IllegalArgumentException("baseEnd " + baseEnd + " is negative");
        }
        int peakCount = buf.getInt();
        if (peakCount < 0) {
          throw new IllegalArgumentException("base peak count " + peakCount + " is negative");
        }
        List<MithrilMmr.Peak> peaks = new ArrayList<>(peakCount);
        for (int i = 0; i < peakCount; i++) {
          peaks.add(readPeak(buf));
        }
        if (baseEnd == 0 && !peaks.isEmpty()) {
          throw new IllegalArgumentException("a baseEnd-0 frontier carries no base peaks");
        }
        if (baseEnd > 0 && peaks.isEmpty()) {
          throw new IllegalArgumentException(
              "a frontier above zero needs the certified base peaks covering [0, baseEnd)");
        }
        checkPeakStack(peaks);
        return new Header(baseEnd, List.copyOf(peaks), buf.position());
      } catch (IllegalArgumentException e) {
        throw new IOException("frontier header invalid: " + e.getMessage(), e);
      } catch (RuntimeException e) {
        throw new IOException("frontier header truncated", e);
      }
    }
  }

  private static byte[] encodeHeader(
      int networkMagic, long baseEnd, List<MithrilMmr.Peak> basePeaks) {
    int size = 8 + 4 + 4 + 8 + 8 + 4;
    for (MithrilMmr.Peak p : basePeaks) {
      size += 4 + 4 + p.node().length;
    }
    ByteBuffer buf = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
    buf.put(DATA_MAGIC);
    buf.putInt(VERSION);
    buf.putInt(networkMagic);
    buf.putLong(0L); // reserved
    buf.putLong(baseEnd);
    buf.putInt(basePeaks.size());
    for (MithrilMmr.Peak p : basePeaks) {
      writePeak(buf, p);
    }
    return buf.array();
  }

  /** The parsed {@code cdb-frontier.ckpt} (magic through peaks, CRC-verified). */
  private record Checkpoint(long recordCount, long sealedEnd, List<MithrilMmr.Peak> peaks) {
    static Checkpoint decode(byte[] bytes) throws IOException {
      try {
        if (bytes.length < 8 + 4 + 8 + 8 + 4 + 4) {
          throw new IllegalArgumentException("too short to be a checkpoint");
        }
        int bodyLen = bytes.length - 4;
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bodyLen);
        int expected =
            ByteBuffer.wrap(bytes, bodyLen, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        if ((int) crc.getValue() != expected) {
          throw new IllegalArgumentException("CRC32 mismatch (corrupt checkpoint)");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes, 0, bodyLen).order(ByteOrder.BIG_ENDIAN);
        byte[] magic = new byte[CKPT_MAGIC.length];
        buf.get(magic);
        if (!Arrays.equals(magic, CKPT_MAGIC)) {
          throw new IllegalArgumentException("bad magic");
        }
        int version = buf.getInt();
        if (version != VERSION) {
          throw new IllegalArgumentException("unsupported version " + version);
        }
        long recordCount = buf.getLong();
        long sealedEnd = buf.getLong();
        if (recordCount < 0 || sealedEnd < 0) {
          throw new IllegalArgumentException("record count or sealed end is negative");
        }
        int peakCount = buf.getInt();
        if (peakCount < 0) {
          throw new IllegalArgumentException("peak count " + peakCount + " is negative");
        }
        List<MithrilMmr.Peak> peaks = new ArrayList<>(peakCount);
        for (int i = 0; i < peakCount; i++) {
          peaks.add(readPeak(buf));
        }
        if (buf.hasRemaining()) {
          throw new IllegalArgumentException("trailing bytes after the peaks");
        }
        checkPeakStack(peaks);
        return new Checkpoint(recordCount, sealedEnd, List.copyOf(peaks));
      } catch (IllegalArgumentException e) {
        throw new IOException("frontier checkpoint invalid: " + e.getMessage(), e);
      } catch (RuntimeException e) {
        throw new IOException("frontier checkpoint truncated", e);
      }
    }
  }

  private static void writeCheckpoint(
      Path ckptPath, long recordCount, long sealedEnd, List<MithrilMmr.Peak> peaks)
      throws IOException {
    int size = 8 + 4 + 8 + 8 + 4;
    for (MithrilMmr.Peak p : peaks) {
      size += 4 + 4 + p.node().length;
    }
    ByteBuffer body = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN);
    body.put(CKPT_MAGIC);
    body.putInt(VERSION);
    body.putLong(recordCount);
    body.putLong(sealedEnd);
    body.putInt(peaks.size());
    for (MithrilMmr.Peak p : peaks) {
      writePeak(body, p);
    }
    byte[] bodyBytes = body.array();
    CRC32 crc = new CRC32();
    crc.update(bodyBytes);
    ByteBuffer out =
        ByteBuffer.allocate(bodyBytes.length + 4).order(ByteOrder.BIG_ENDIAN);
    out.put(bodyBytes);
    out.putInt((int) crc.getValue());
    Path tmp = ckptPath.resolveSibling(ckptPath.getFileName() + ".tmp");
    try (FileChannel ch =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      ByteBuffer buf = ByteBuffer.wrap(out.array());
      while (buf.hasRemaining()) {
        ch.write(buf);
      }
      ch.force(true);
    }
    Files.move(tmp, ckptPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    forceDirectory(ckptPath.getParent());
  }

  private static void writePeak(ByteBuffer buf, MithrilMmr.Peak p) {
    buf.putInt(p.height());
    buf.putInt(p.node().length);
    buf.put(p.node());
  }

  private static MithrilMmr.Peak readPeak(ByteBuffer buf) {
    int height = buf.getInt();
    int nodeLen = buf.getInt();
    if (height < 0) {
      throw new IllegalArgumentException("peak height " + height + " is negative");
    }
    int want = height == 0 ? LEAF_NODE_LEN : ImmutableDigestCache.DIGEST_SIZE;
    if (nodeLen != want) {
      throw new IllegalArgumentException(
          "peak at height " + height + " must carry " + want + " bytes, got " + nodeLen);
    }
    byte[] node = new byte[nodeLen];
    buf.get(node);
    return new MithrilMmr.Peak(height, node);
  }

  /**
   * Every peak's node length matches its height (height 0: the 64-byte ASCII-hex leaf; above: the
   * 32-byte digest), and heights descend strictly — the MMR peak-stack invariant. A certified peak
   * list violating it is a caller bug (bootstrap) or corruption (open); both refuse.
   */
  private static void checkPeakShapes(List<MithrilMmr.Peak> peaks) {
    for (MithrilMmr.Peak p : peaks) {
      int want = p.height() == 0 ? LEAF_NODE_LEN : ImmutableDigestCache.DIGEST_SIZE;
      if (p.node().length != want) {
        throw new IllegalArgumentException(
            "peak at height " + p.height() + " must carry " + want + " bytes, got "
                + p.node().length);
      }
    }
    checkPeakStack(peaks);
  }

  private static void checkPeakStack(List<MithrilMmr.Peak> peaks) {
    for (int i = 1; i < peaks.size(); i++) {
      if (peaks.get(i).height() >= peaks.get(i - 1).height()) {
        throw new IllegalArgumentException(
            "peaks must descend strictly in height (an MMR peak stack), got "
                + peaks.get(i - 1).height() + " then " + peaks.get(i).height());
      }
    }
  }

  private static byte[] encodeRecord(long chunkNo, Trio trio) {
    ByteBuffer buf = ByteBuffer.allocate(RECORD_SIZE).order(ByteOrder.BIG_ENDIAN);
    buf.putLong(chunkNo);
    buf.put(trio.encode());
    return buf.array();
  }

  private static Trio readRecord(byte[] data, int pos, long chunkNo) throws IOException {
    try {
      if (pos + RECORD_SIZE > data.length) {
        throw new IllegalArgumentException("record for chunk " + chunkNo + " truncated");
      }
      long stored =
          ByteBuffer.wrap(data, pos, 8).order(ByteOrder.BIG_ENDIAN).getLong();
      if (stored != chunkNo) {
        throw new IllegalArgumentException(
            "record for chunk " + chunkNo + " carries chunk " + stored + " (discontinuity)");
      }
      return Trio.decode(Arrays.copyOfRange(data, pos + 8, pos + RECORD_SIZE));
    } catch (IllegalArgumentException e) {
      throw new IOException("frontier record invalid: " + e.getMessage(), e);
    }
  }

  // ---------------------------------------------------- rollback / accessors ---

  /**
   * Roll a reorg back: drop every committed chunk at {@code chunkNo} or above, refold the peaks
   * from the base peaks plus the retained records, and persist. Rollback across the base is
   * refused: {@code [0, baseEnd)} is the certified trust anchor and this frontier holds no records
   * to refold it from.
   *
   * @param chunkNo the first chunk number to drop; {@code baseEnd <= chunkNo <= contiguousFrom0()}
   */
  public synchronized void truncateTo(long chunkNo) throws IOException {
    requireOpen();
    if (chunkNo < baseEnd) {
      throw new IllegalArgumentException(
          "frontier: truncateTo "
              + chunkNo
              + " is below the base "
              + baseEnd
              + " (the certified trust anchor cannot be rolled back)");
    }
    if (chunkNo > contiguousFrom0()) {
      throw new IllegalArgumentException(
          "frontier: truncateTo "
              + chunkNo
              + " is above contiguousFrom0() "
              + contiguousFrom0());
    }
    if (chunkNo == contiguousFrom0()) {
      return; // nothing to drop
    }
    List<Trio> retained = new ArrayList<>(records.subList(0, (int) (chunkNo - baseEnd)));
    peaks = refold(basePeaks, retained);
    // Truncate first so a crash mid-rewrite cannot leave records past the new end that a later
    // open would read as an uncommitted tail.
    data.truncate(0);
    byte[] header = encodeHeader(networkMagic, baseEnd, basePeaks);
    writeFully(data, 0, header);
    long offset = header.length;
    for (long i = 0; i < retained.size(); i++) {
      byte[] encoded = encodeRecord(baseEnd + i, retained.get((int) i));
      writeFully(data, offset, encoded);
      offset += encoded.length;
    }
    data.force(true);
    committedDataEnd = offset;
    records.clear();
    records.addAll(retained);
    memoRoot = null;
    writeCheckpoint(checkpointFile(dir), retained.size(), chunkNo, peaks);
    LOG.log(
        System.Logger.Level.WARNING,
        () ->
            "frontier: truncated committed CardanoDatabase state to chunk "
                + chunkNo
                + " ("
                + retained.size()
                + " chunks retained past the base "
                + baseEnd
                + ")");
  }

  /** The base chunk: chunks {@code [0, baseEnd)} are certified peaks, never records. */
  public synchronized long baseEnd() {
    requireOpen();
    return baseEnd;
  }

  /** The certified base peaks covering {@code [0, baseEnd)}. */
  public synchronized List<MithrilMmr.Peak> basePeaks() {
    requireOpen();
    return basePeaks;
  }

  /** The current peak stack (base peaks folded with every committed record), for status lines. */
  public synchronized List<MithrilMmr.Peak> peaks() {
    requireOpen();
    return peaks;
  }

  // ------------------------------------------------------- ImmutableDigestCache ---

  @Override
  public synchronized java.util.Optional<byte[]> digest(long fileNo, DigestKind kind) {
    requireOpen();
    if (kind == null) {
      throw new IllegalArgumentException("kind must not be null");
    }
    if (fileNo < baseEnd || fileNo >= contiguousFrom0()) {
      // Below the base the frontier holds certified peaks, not per-file digests; past the
      // contiguous end nothing is committed. Both are absent, never guessed.
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(records.get((int) (fileNo - baseEnd)).digest(kind).clone());
  }

  @Override
  public synchronized void append(long chunkNo, Trio trio) throws IOException {
    requireOpen();
    if (trio == null) {
      throw new IllegalArgumentException("trio must not be null");
    }
    if (chunkNo != contiguousFrom0()) {
      throw new IllegalArgumentException(
          "append out of order: chunkNo "
              + chunkNo
              + " != contiguousFrom0() "
              + contiguousFrom0()
              + " (appends must continue the frontier with no gap — a pruned node that"
              + " missed a seal must re-bootstrap, never skip)");
    }
    byte[] encoded = encodeRecord(chunkNo, trio);
    writeFully(data, committedDataEnd, encoded);
    data.force(true);
    List<MithrilMmr.Peak> prevPeaks = peaks;
    records.add(trio);
    peaks = MithrilMmr.appendLeaves(peaks, trio.leaves());
    memoRoot = null;
    long newEnd = committedDataEnd + encoded.length;
    try {
      writeCheckpoint(checkpointFile(dir), records.size(), baseEnd + records.size(), peaks);
    } catch (IOException | RuntimeException e) {
      // The record bytes sit past the committed end: uncommitted, ignored by open, overwritten
      // by the next append. Restore the in-memory state to the committed prefix.
      records.remove(records.size() - 1);
      peaks = prevPeaks;
      throw e;
    }
    committedDataEnd = newEnd;
  }

  @Override
  public synchronized long contiguousFrom0() {
    requireOpen();
    return baseEnd + records.size();
  }

  /**
   * The {@code CardanoDatabase} v2 Merkle root over every covered chunk {@code [0, upTo]}: the
   * certified base peaks folded with the retained trios' leaves, then bagged — the exact root
   * {@link FileImmutableDigestCache#merkleRoot} computes from genesis over the same chunks.
   * Requires {@code baseEnd - 1 <= upTo < contiguousFrom0()}: below that the peaks cannot be
   * un-folded, so the request is refused rather than answered from a partial tree.
   */
  @Override
  public synchronized byte[] merkleRoot(long upTo) {
    requireOpen();
    if (upTo < 0 || upTo >= contiguousFrom0()) {
      throw new IllegalArgumentException(
          "merkleRoot(" + upTo + ") requires upTo < contiguousFrom0() (" + contiguousFrom0()
              + ")");
    }
    if (memoRoot != null && memoUpTo == upTo) {
      return memoRoot.clone();
    }
    byte[] root;
    if (upTo == baseEnd - 1) {
      if (peaks.isEmpty() && basePeaks.isEmpty()) {
        throw new IllegalStateException("frontier: no covered chunks and no base peaks — no root");
      }
      root = MithrilMmr.bag(basePeaks);
    } else if (upTo < baseEnd - 1) {
      throw new IllegalArgumentException(
          "merkleRoot(" + upTo + ") is below the certified base (baseEnd " + baseEnd
              + ") — peaks cannot be un-folded, refusing");
    } else {
      List<byte[]> leaves = new ArrayList<>((int) ((upTo - baseEnd + 1) * 3));
      for (long chunk = baseEnd; chunk <= upTo; chunk++) {
        leaves.addAll(records.get((int) (chunk - baseEnd)).leaves());
      }
      root = MithrilMmr.bag(MithrilMmr.appendLeaves(basePeaks, leaves));
    }
    memoUpTo = upTo;
    memoRoot = root.clone();
    return root;
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    data.close();
  }

  // ---------------------------------------------------------------- internals ---

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("frontier is closed");
    }
  }

  private static List<MithrilMmr.Peak> refold(List<MithrilMmr.Peak> base, List<Trio> records) {
    List<MithrilMmr.Peak> peaks = base;
    for (Trio t : records) {
      peaks = MithrilMmr.appendLeaves(peaks, t.leaves());
    }
    return peaks;
  }

  private static boolean peaksEqual(List<MithrilMmr.Peak> a, List<MithrilMmr.Peak> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!a.get(i).equals(b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static void writeFully(FileChannel channel, long position, byte[] bytes)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    while (buf.hasRemaining()) {
      channel.write(buf, position + (bytes.length - buf.remaining()));
    }
  }

  private static void forceDirectory(Path dir) throws IOException {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (UnsupportedOperationException | java.nio.file.AccessDeniedException ignored) {
      // Not forceable here; the rename itself is still atomic.
    }
  }

}

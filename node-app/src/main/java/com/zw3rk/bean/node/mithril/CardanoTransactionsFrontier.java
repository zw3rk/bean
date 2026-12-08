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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * The {@code CardanoTransactions} additive frontier ({@code
 * lode/plan/2026-12-05-mithril-additive-signing.md} §3.2, step 3): a persistent, format-independent
 * accumulator that lets a pruned node sign {@code CardanoTransactions} without genesis history.
 *
 * <p>A from-genesis {@link TxRangeRootStoreFile} covers {@code [0, settledEnd)} and needs every
 * block since genesis to get there — about 56 GB of downloaded history for mainnet. This frontier
 * instead starts at a certified base block {@code B0}: the {@code [0, B0)} prefix is covered by a
 * certified MMR peak list (the "frontier" in the Merkle-mountain-range sense — the peaks exactly
 * are the append-only state), bootstrapped once from certified block-range roots, and every window
 * from {@code B0} on is appended from the node's own validated blocks. The MMR append is identical
 * either way ({@link MithrilMmr#appendLeaves}), so a frontier that chains off the <em>correct</em>
 * certified peaks bags to the <em>exact</em> upstream {@code MKMap} root — the same root the
 * from-genesis store computes. Chain off wrong peaks and every root is wrong with no error, which
 * is why bootstrapping is an explicit, operator-visible step and {@link #truncateTo} can never
 * cross below {@code B0}.
 *
 * <h2>What "format-independent" means</h2>
 *
 * <p>The frontier never touches the Haskell {@code cardano-node} ImmutableDB chunk-triplet bytes —
 * that coupling is what makes {@code CardanoDatabase} v2 additive signing hard (plan §3.3). A
 * {@code CardanoTransactions} leaf is the UTF-8 of a canonical Blake2b-256 {@code txid} hex string,
 * ordered {@code (block_number, transaction_hash)} — the same ordering {@link VolatileTxTail} uses
 * and upstream's {@code ORDER BY block_number, transaction_hash}. The frontier consumes decoded
 * {@code (blockNo, txids)} pairs, so any validated-block source feeds it.
 *
 * <h2>Two feed paths, never mixed</h2>
 *
 * <ul>
 *   <li><b>Block feed</b> ({@link #appendBlock}, {@link #sealUpTo}): validated — possibly still
 *       volatile — blocks buffered per block; each block's {@code parentHash} must chain onto the
 *       previous buffered block (or onto the persisted tip hash). A reorg inside the buffer
 *       truncates the buffer to the fork point; a reorg across committed state is refused — call
 *       {@link #truncateTo} explicitly. {@link #sealUpTo} commits complete 15-block windows whose
 *       last block is at or below the given settled tip: non-empty windows via the exact sub-tree
 *       computation below, empty ones as pure cursor advances (no leaf, as upstream).
 *   <li><b>Window feed</b> ({@link #append}, {@link #appendEmpty}): trusted settled windows,
 *       exactly {@link TxRangeRootStore}'s contract — this is how {@link SettledRangeAppender}
 *       drives the frontier in production. Mixing the two feeds on one instance is refused
 *       fail-closed (a non-empty buffer rejects a window append): pick one feed per boot.
 * </ul>
 *
 * <h2>Exact digest rule (what "exact MKMap root" pins)</h2>
 *
 * <p>A window's sub-tree root is {@link MithrilMmr#computeRoot} over the window's leaves (one leaf
 * per transaction: the UTF-8 bytes of its lowercase-hex {@code txid}, sorted by {@code
 * (block_number, hex)} — byte-identical to {@link VolatileTxTail#leavesFor} on the same blocks).
 * The master leaf per window is {@code Blake2s256(ASCII "{start}-{end}" || subRoot)} and interior
 * merges are {@code Blake2s256(left || right)}, both via {@link
 * TxRangeRootStoreFile#mapLeafFor}'s exact derivation; the final bag folds right-to-left as {@code
 * Blake2s256(right || left)} (ckb's {@code bag_rhs_peaks}, via {@link MithrilMmr#bag}). A single
 * leaf's raw 64-byte root is carried unhashed exactly as {@link TxRangeRootStore} v2 requires.
 *
 * <h2>Persistence and crash discipline</h2>
 *
 * <p>Two files under the Mithril dir: {@code ctx-frontier.bin} (header with the base peaks,
 * then the post-base range records) and {@code ctx-frontier.ckpt} (record count, {@code
 * settledEnd}, current peaks, tip hash, CRC32). Every commit appends the record bytes and fsyncs
 * the data file <b>first</b>, then replaces the checkpoint atomically — the same order {@link
 * TxRangeRootStoreFile} uses, so a crash leaves at most one uncommitted tail record, which the
 * next open logs at WARNING and the next append overwrites. Anything more (a torn record inside
 * the committed prefix, a CRC failure, peaks that do not refold from the records) is refused
 * loudly — never self-healed. The open-window block buffer is memory-only and re-syncs from the
 * chain after a restart; {@link #settledEnd}, the peaks and the committed records are what a
 * restart trusts.
 */
public final class CardanoTransactionsFrontier implements TxRangeRootStore, AutoCloseable {

  private static final System.Logger LOG =
      System.getLogger(CardanoTransactionsFrontier.class.getName());

  /** Data file name under the Mithril dir. */
  static final String DATA_NAME = "ctx-frontier.bin";

  /** Checkpoint file name under the Mithril dir. */
  static final String CKPT_NAME = "ctx-frontier.ckpt";

  static final byte[] DATA_MAGIC = {'B', 'N', 'C', 'T', 'X', 'F', 'R', '1'};
  static final byte[] CKPT_MAGIC = {'B', 'N', 'C', 'T', 'X', 'F', 'C', '1'};
  static final int VERSION = 1;

  /** A block hash / txid is always 32 bytes (Blake2b-256); anything else is rejected at ingest. */
  static final int HASH_LEN = 32;

  /**
   * One buffered validated block: its number, its parent's hash (the chain link {@link
   * #appendBlock} checks), its own hash (the next block's link), and its canonical txids.
   */
  private record BufferedBlock(
      long blockNo, byte[] parentHash, byte[] blockHash, List<byte[]> txids) {
    BufferedBlock {
      txids = List.copyOf(txids);
    }
  }

  /**
   * What {@link #sealUpTo} committed.
   *
   * @param windows how many complete windows were appended as sub-tree roots
   * @param empty how many complete windows were advanced over with no transaction
   */
  public record Sealed(int windows, int empty) {}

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
  private final long baseBlock;
  private final List<MithrilMmr.Peak> basePeaks;
  private final List<TxRangeRootStore.RangeRoot> records = new ArrayList<>();
  private List<MithrilMmr.Peak> peaks;
  private long settledEnd;
  private long recordCount;
  private long committedDataEnd;
  private byte[] tipHash; // hash of block settledEnd - 1; zeros when unknown (never null)
  private boolean warnedTail;

  // The open window: validated but not yet sealed blocks, by block number. Memory-only.
  private final TreeMap<Long, BufferedBlock> buffer = new TreeMap<>();

  private boolean closed;

  private CardanoTransactionsFrontier(
      Path dir,
      int networkMagic,
      FileChannel data,
      long baseBlock,
      List<MithrilMmr.Peak> basePeaks,
      List<TxRangeRootStore.RangeRoot> records,
      List<MithrilMmr.Peak> peaks,
      long settledEnd,
      long committedDataEnd,
      byte[] tipHash) {
    this.dir = dir;
    this.networkMagic = networkMagic;
    this.data = data;
    this.baseBlock = baseBlock;
    this.basePeaks = List.copyOf(basePeaks);
    this.records.addAll(records);
    this.peaks = peaks;
    this.settledEnd = settledEnd;
    this.recordCount = records.size();
    this.committedDataEnd = committedDataEnd;
    this.tipHash = tipHash.clone();
  }

  // ---------------------------------------------------------------- bootstrap / open ---

  /**
   * Bootstrap a frontier at {@code baseBlock} ({@code B0}) from the certified MMR peaks covering
   * {@code [0, baseBlock)}. The peaks are the inductive trust anchor (plan §4 item 1): every root
   * this frontier ever bags chains off them, so they must come from a certified checkpoint (an
   * aggregator-published frontier root set, or a one-time verified import) — garbage in, garbage
   * out, with no error, exactly like trusting a Mithril snapshot.
   *
   * @param baseBlock the first block number NOT covered by {@code basePeaks}; grid-aligned (a
   *     multiple of {@link TxRangeRootStore#BLOCK_RANGE_LENGTH})
   * @param basePeaks the certified peaks over {@code [0, baseBlock)}; empty iff {@code baseBlock
   *     == 0} (no history to cover needs no peaks, and a non-empty peak list at zero would be a
   *     caller bug)
   * @throws IllegalArgumentException if the grid/trust-anchor rules above are violated
   * @throws IOException if the files cannot be created (an existing frontier is never overwritten
   *     — delete it explicitly first)
   */
  public static CardanoTransactionsFrontier bootstrap(
      Path dir, int networkMagic, long baseBlock, List<MithrilMmr.Peak> basePeaks)
      throws IOException {
    if (baseBlock < 0 || baseBlock % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "frontier baseBlock must be grid-aligned and non-negative, got " + baseBlock);
    }
    List<MithrilMmr.Peak> peaks =
        basePeaks == null ? List.of() : List.copyOf(basePeaks);
    if ((baseBlock == 0) != peaks.isEmpty()) {
      throw new IllegalArgumentException(
          "frontier at baseBlock 0 takes no base peaks (nothing precedes it);"
              + " a baseBlock above zero requires the certified peaks covering [0, baseBlock)");
    }
    for (MithrilMmr.Peak p : peaks) {
      if (p.node().length != TxRangeRootStore.HASH_SIZE) {
        throw new IllegalArgumentException(
            "frontier base peaks are Blake2s digests ("
                + TxRangeRootStore.HASH_SIZE
                + " bytes); got "
                + p.node().length);
      }
    }
    return create(dir, networkMagic, baseBlock, peaks, List.of(), baseBlock, new byte[HASH_LEN]);
  }

  /**
   * Bootstrap a frontier from a complete list of certified per-range roots for {@code [0,
   * lastEnd)}. Convenience for modest spans (tests, a fresh chain): the records are folded into
   * peaks exactly as {@link #append} would fold them, so the result is byte-identical to having
   * appended them one by one. For mainnet-scale history prefer {@link #bootstrap} with certified
   * peaks (this call folds every record through the MMR, linearly).
   *
   * <p>The list must be ascending, grid-aligned, non-overlapping, and is trusted as <em>complete
   * </em> for {@code [0, lastEnd)}: gaps are read as certified-empty windows (upstream skips
   * those), and {@code settledEnd} becomes the last record's end. A trailing run of certified-
   * empty windows is unknowable from the list alone — end the list at the last non-empty window.
   */
  public static CardanoTransactionsFrontier bootstrapFromRoots(
      Path dir, int networkMagic, List<TxRangeRootStore.RangeRoot> roots) throws IOException {
    List<TxRangeRootStore.RangeRoot> sorted =
        roots == null ? List.of() : List.copyOf(roots);
    long previousStart = -TxRangeRootStore.BLOCK_RANGE_LENGTH;
    long lastEnd = 0;
    for (TxRangeRootStore.RangeRoot r : sorted) {
      if (r.start() % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0
          || r.start() <= previousStart
          || (previousStart >= 0 && r.start() < lastEnd)) {
        throw new IllegalArgumentException(
            "frontier roots must be ascending, grid-aligned and non-overlapping, got start "
                + r.start()
                + " after "
                + previousStart);
      }
      previousStart = r.start();
      lastEnd = r.start() + TxRangeRootStore.BLOCK_RANGE_LENGTH;
    }
    List<MithrilMmr.Peak> peaks = List.of();
    for (TxRangeRootStore.RangeRoot r : sorted) {
      peaks =
          MithrilMmr.appendLeaves(
              peaks, List.of(TxRangeRootStoreFile.mapLeafFor(r.start(), r.root())));
    }
    return create(dir, networkMagic, 0, List.of(), sorted, lastEnd, new byte[HASH_LEN]);
  }

  private static CardanoTransactionsFrontier create(
      Path dir,
      int networkMagic,
      long baseBlock,
      List<MithrilMmr.Peak> basePeaks,
      List<TxRangeRootStore.RangeRoot> records,
      long settledEnd,
      byte[] tipHash)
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
      byte[] header = encodeHeader(networkMagic, baseBlock, basePeaks);
      writeFully(data, 0, header);
      long offset = header.length;
      for (TxRangeRootStore.RangeRoot r : records) {
        byte[] encoded = r.encode();
        writeFully(data, offset, encoded);
        offset += encoded.length;
      }
      data.force(true);
      List<MithrilMmr.Peak> peaks = refold(basePeaks, records);
      writeCheckpoint(ckptPath, records.size(), settledEnd, peaks, tipHash);
      forceDirectory(dir);
      return new CardanoTransactionsFrontier(
          dir, networkMagic, data, baseBlock, basePeaks, records, peaks, settledEnd,
          offset, tipHash);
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
   * versions, the network magic, the grid alignment, the checkpoint CRC, the record count against
   * the data file (at most one uncommitted tail record beyond it is tolerated, logged once at
   * WARNING and overwritten by the next append), every record's own validity, and — the load-
   * bearing check — that the checkpoint's peaks exactly equal the peaks refolded from the base
   * peaks plus the committed records. Any disagreement is refused loudly, never self-healed.
   */
  public static CardanoTransactionsFrontier open(Path dir, int networkMagic) throws IOException {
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
    // Parse exactly recordCount records from the committed prefix; anything past it is at most
    // one uncommitted tail (a crash between the data fsync and the checkpoint replace).
    List<TxRangeRootStore.RangeRoot> records = new ArrayList<>();
    int pos = header.endOffset;
    for (long i = 0; i < checkpoint.recordCount; i++) {
      TxRangeRootStore.RangeRoot r = readRecord(data, pos, i);
      if (r.start() < header.baseBlock
          || (i > 0 && r.start() <= records.get(records.size() - 1).start())
          || r.start() + TxRangeRootStore.BLOCK_RANGE_LENGTH > checkpoint.settledEnd) {
        throw new IOException(
            "frontier record " + i + " (start " + r.start() + ") breaks the ascending,"
                + " post-base, within-settledEnd order — refusing (fail closed)");
      }
      records.add(r);
      pos += r.encodedSize();
    }
    long committedEnd = pos;
    if (data.length > committedEnd) {
      // At most one complete-or-torn record past the committed prefix; anything more is damage.
      int rest = data.length - pos;
      if (rest > 9 + TxRangeRootStore.RAW_SINGLE_LEAF_SIZE) {
        throw new IOException(
            "frontier data holds more than one uncommitted tail record past the checkpoint —"
                + " refusing (fail closed)");
      }
      LOG.log(
          System.Logger.Level.WARNING,
          "frontier: ignoring one uncommitted tail record ("
              + rest
              + " bytes) past the checkpoint — an interrupted append, never committed data");
    }
    if (checkpoint.settledEnd < header.baseBlock
        || checkpoint.settledEnd % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IOException(
          "frontier checkpoint settledEnd " + checkpoint.settledEnd + " is below the base or"
              + " not grid-aligned — refusing (fail closed)");
    }
    List<MithrilMmr.Peak> peaks = refold(header.basePeaks, records);
    if (!peaksEqual(peaks, checkpoint.peaks)) {
      throw new IOException(
          "frontier checkpoint peaks do not refold from the base peaks plus the committed"
              + " records — refusing (fail closed)");
    }
    FileChannel channel =
        FileChannel.open(dataPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
    CardanoTransactionsFrontier frontier =
        new CardanoTransactionsFrontier(
            dir,
            networkMagic,
            channel,
            header.baseBlock,
            header.basePeaks,
            records,
            peaks,
            checkpoint.settledEnd,
            committedEnd,
            checkpoint.tipHash);
    if (data.length > committedEnd) {
      frontier.warnedTail = true;
    }
    return frontier;
  }

  // ------------------------------------------------------------- file layout ---

  /** The parsed {@code ctx-frontier.bin} header (magic through base peaks); {@code endOffset} is
   * the first record's offset. */
  private record Header(long baseBlock, List<MithrilMmr.Peak> basePeaks, int endOffset) {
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
        int blockRangeLength = buf.getInt();
        if (blockRangeLength != TxRangeRootStore.BLOCK_RANGE_LENGTH) {
          throw new IllegalArgumentException(
              "blockRangeLength " + blockRangeLength + " != " + TxRangeRootStore.BLOCK_RANGE_LENGTH);
        }
        int leafKind = buf.getInt();
        if (leafKind != TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS) {
          throw new IllegalArgumentException("leafKind " + leafKind + " is not CTx");
        }
        buf.position(buf.position() + 8); // reserved
        long baseBlock = buf.getLong();
        if (baseBlock < 0 || baseBlock % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
          throw new IllegalArgumentException("baseBlock " + baseBlock + " is not grid-aligned");
        }
        int peakCount = buf.getInt();
        int peakBytes = TxRangeRootStore.PEAK_SIZE;
        if (peakCount < 0 || peakCount > (buf.remaining() / peakBytes)) {
          throw new IllegalArgumentException("base peak count " + peakCount + " overruns the file");
        }
        List<MithrilMmr.Peak> peaks = new ArrayList<>(peakCount);
        for (int i = 0; i < peakCount; i++) {
          int height = buf.getInt();
          byte[] node = new byte[TxRangeRootStore.HASH_SIZE];
          buf.get(node);
          peaks.add(new MithrilMmr.Peak(height, node));
        }
        if (baseBlock == 0 && !peaks.isEmpty()) {
          throw new IllegalArgumentException("a baseBlock-0 frontier carries no base peaks");
        }
        if (baseBlock > 0 && peaks.isEmpty()) {
          throw new IllegalArgumentException(
              "a frontier above genesis needs the certified base peaks covering [0, baseBlock)");
        }
        return new Header(baseBlock, List.copyOf(peaks), buf.position());
      } catch (IllegalArgumentException e) {
        throw new IOException("frontier header invalid: " + e.getMessage(), e);
      } catch (RuntimeException e) {
        throw new IOException("frontier header truncated", e);
      }
    }
  }

  private static byte[] encodeHeader(
      int networkMagic, long baseBlock, List<MithrilMmr.Peak> basePeaks) {
    ByteBuffer buf =
        ByteBuffer.allocate(
                8 + 4 + 4 + 4 + 4 + 8 + 8 + 4 + basePeaks.size() * TxRangeRootStore.PEAK_SIZE)
            .order(ByteOrder.BIG_ENDIAN);
    buf.put(DATA_MAGIC);
    buf.putInt(VERSION);
    buf.putInt(networkMagic);
    buf.putInt(TxRangeRootStore.BLOCK_RANGE_LENGTH);
    buf.putInt(TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS);
    buf.putLong(0L); // reserved
    buf.putLong(baseBlock);
    buf.putInt(basePeaks.size());
    for (MithrilMmr.Peak p : basePeaks) {
      buf.putInt(p.height());
      buf.put(p.node());
    }
    return buf.array();
  }

  /** The parsed {@code ctx-frontier.ckpt} (magic through peaks, CRC-verified). */
  private record Checkpoint(
      long recordCount, long settledEnd, byte[] tipHash, List<MithrilMmr.Peak> peaks) {
    static Checkpoint decode(byte[] bytes) throws IOException {
      try {
        if (bytes.length < 8 + 4 + 8 + 8 + HASH_LEN + 4 + 4) {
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
        long settledEnd = buf.getLong();
        byte[] tipHash = new byte[HASH_LEN];
        buf.get(tipHash);
        int peakCount = buf.getInt();
        int peakBytes = bodyLen - (8 + 4 + 8 + 8 + HASH_LEN + 4);
        if (recordCount < 0
            || peakBytes % TxRangeRootStore.PEAK_SIZE != 0
            || peakCount != peakBytes / TxRangeRootStore.PEAK_SIZE) {
          throw new IllegalArgumentException("record or peak count does not match length");
        }
        List<MithrilMmr.Peak> peaks = new ArrayList<>(peakCount);
        for (int i = 0; i < peakCount; i++) {
          int height = buf.getInt();
          byte[] node = new byte[TxRangeRootStore.HASH_SIZE];
          buf.get(node);
          peaks.add(new MithrilMmr.Peak(height, node));
        }
        return new Checkpoint(recordCount, settledEnd, tipHash, List.copyOf(peaks));
      } catch (IllegalArgumentException e) {
        throw new IOException("frontier checkpoint invalid: " + e.getMessage(), e);
      } catch (RuntimeException e) {
        throw new IOException("frontier checkpoint truncated", e);
      }
    }
  }

  private static void writeCheckpoint(
      Path ckptPath, long recordCount, long settledEnd, List<MithrilMmr.Peak> peaks, byte[] tipHash)
      throws IOException {
    ByteBuffer body =
        ByteBuffer.allocate(
                8 + 4 + 8 + 8 + HASH_LEN + 4 + peaks.size() * TxRangeRootStore.PEAK_SIZE)
            .order(ByteOrder.BIG_ENDIAN);
    body.put(CKPT_MAGIC);
    body.putInt(VERSION);
    body.putLong(recordCount);
    body.putLong(settledEnd);
    body.put(tipHash);
    body.putInt(peaks.size());
    for (MithrilMmr.Peak p : peaks) {
      body.putInt(p.height());
      body.put(p.node());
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

  private static TxRangeRootStore.RangeRoot readRecord(byte[] data, int pos, long index)
      throws IOException {
    try {
      if (pos + 9 > data.length) {
        throw new IllegalArgumentException("record " + index + " truncated");
      }
      int rootLen = data[pos + 8] & 0xFF;
      if (rootLen != TxRangeRootStore.HASH_SIZE
          && rootLen != TxRangeRootStore.RAW_SINGLE_LEAF_SIZE) {
        throw new IllegalArgumentException(
            "record " + index + " has an invalid root length " + rootLen);
      }
      if (pos + 9 + rootLen > data.length) {
        throw new IllegalArgumentException("record " + index + " root overruns the file");
      }
      long start = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.BIG_ENDIAN).getLong();
      if (start < 0 || start % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
        throw new IllegalArgumentException(
            "record " + index + " start " + start + " is not grid-aligned");
      }
      return new TxRangeRootStore.RangeRoot(
          start, Arrays.copyOfRange(data, pos + 9, pos + 9 + rootLen));
    } catch (IllegalArgumentException e) {
      throw new IOException("frontier record invalid: " + e.getMessage(), e);
    }
  }

  // ---------------------------------------------------------------- block feed ---

  /**
   * Buffer one validated block's canonical txids. Blocks must arrive in order from {@link
   * #settledEnd()} with each block's {@code parentHash} chaining onto the previous block (the
   * persisted tip hash for the first buffered block, when known): a reorg inside the buffer
   * truncates the buffer to the fork point when the fork point is still buffered, and is refused
   * fail-closed otherwise — call {@link #truncateTo} and re-feed. A block below {@link
   * #settledEnd()} is already committed and refused; re-feeding the identical block is idempotent.
   *
   * @param blockNo the block's number ({@code >= settledEnd()})
   * @param parentHash the block's parent hash (32 bytes; empty only for block 0)
   * @param blockHash the block's own hash (32 bytes)
   * @param txids the block's canonical Blake2b-256 txids, in any order (leaves sort them)
   */
  public synchronized void appendBlock(
      long blockNo, byte[] parentHash, byte[] blockHash, List<byte[]> txids) {
    requireOpen();
    if (blockNo < settledEnd) {
      throw new IllegalArgumentException(
          "frontier: block " + blockNo + " is below settledEnd " + settledEnd + " (already"
              + " committed — a reorg across committed state needs truncateTo)");
    }
    byte[] parent = copyHash(parentHash, "parentHash", blockNo == 0);
    byte[] hash = copyHash(blockHash, "blockHash", false);
    List<byte[]> ids = copyTxids(txids, blockNo);
    BufferedBlock dup = buffer.get(blockNo);
    if (dup != null
        && Arrays.equals(dup.blockHash(), hash)
        && txidsEqual(dup.txids(), ids)) {
      return; // idempotent re-feed (a retry after a crash before sealUpTo)
    }
    // A re-feed with different content is a competing history for the same height — it falls
    // through to the fork handling below (truncate to the fork point when it is buffered),
    // never silently overwrites.
    if (!buffer.isEmpty()) {
      long lastNo = buffer.lastKey();
      BufferedBlock last = buffer.get(lastNo);
      if (!(blockNo == lastNo + 1 && Arrays.equals(parent, last.blockHash()))) {
        // A reorg inside the buffer: truncate to the fork point when it is still buffered.
        Long fork = null;
        for (var e : buffer.entrySet()) {
          if (Arrays.equals(e.getValue().blockHash(), parent)) {
            fork = e.getKey();
          }
        }
        if (fork != null && blockNo == fork + 1) {
          buffer.tailMap(fork + 1).clear();
          LOG.log(
              System.Logger.Level.WARNING,
              "frontier: reorg inside the buffer — truncated to block " + fork);
        } else {
          throw new IllegalArgumentException(
              "frontier: block "
                  + blockNo
                  + " does not chain onto the buffered tip "
                  + lastNo
                  + " (and its parent is not a buffered block) — refusing; truncateTo the fork"
                  + " point and re-feed");
        }
      }
    } else if (!isZero(tipHash)) {
      if (blockNo != settledEnd || !Arrays.equals(parent, tipHash)) {
        throw new IllegalArgumentException(
            "frontier: block "
                + blockNo
                + " does not continue the frontier tip (settledEnd "
                + settledEnd
                + ") — refusing; truncateTo the fork point and re-feed");
      }
    } else if (blockNo != settledEnd) {
      LOG.log(
          System.Logger.Level.WARNING,
          "frontier: first block after open is "
              + blockNo
              + " while settledEnd is "
              + settledEnd
              + " — the tip hash is unknown (fresh bootstrap), so continuity is trusted once;"
              + " a skipped window seals as a hole and fails closed at sealUpTo");
    }
    buffer.put(blockNo, new BufferedBlock(blockNo, parent, hash, ids));
  }

  /**
   * Commit every complete 15-block window whose last block is at or below {@code settledTip}: a
   * window with transactions is appended as its exact sub-tree root (see the class Javadoc), an
   * all-empty one advances the cursor with no leaf (as upstream). Stops at the first window the
   * buffer does not yet fully cover (the chain has simply not been fed that far — not an error);
   * a <em>hole</em> (buffered blocks past a window whose own blocks are missing) is refused
   * fail-closed, since sealing over it would silently sign a partial tree.
   *
   * @param settledTip the highest settled block number; only windows with {@code end - 1 <=
   *     settledTip} are committed (volatile windows stay buffered)
   */
  public synchronized Sealed sealUpTo(long settledTip) throws IOException {
    requireOpen();
    int windows = 0;
    int empty = 0;
    long len = TxRangeRootStore.BLOCK_RANGE_LENGTH;
    while (settledEnd + len - 1 <= settledTip) {
      long start = settledEnd;
      long end = start + len;
      if (!buffer.isEmpty() && buffer.lastKey() >= end && !hasAll(start, end)) {
        throw new IllegalStateException(
            "frontier: cannot seal window ["
                + start
                + ","
                + end
                + "): buffered blocks skip over it (a hole) — refusing; truncateTo the fork"
                + " point and re-feed");
      }
      if (!hasAll(start, end)) {
        break; // not fed yet — the chain will get here on a later call
      }
      List<byte[]> leaves = leavesForWindow(start, end);
      // The buffer is drained before the commit so a crash between commit and drain cannot
      // double-cover: the checkpoint alone decides what is committed.
      byte[] windowTip = buffer.get(end - 1).blockHash();
      for (long b = start; b < end; b++) {
        buffer.remove(b);
      }
      if (leaves.isEmpty()) {
        commitEmpty(start);
        empty++;
      } else {
        commitWindow(start, MithrilMmr.computeRoot(leaves), windowTip);
        windows++;
      }
    }
    return new Sealed(windows, empty);
  }

  /**
   * Roll a reorg back: drop every buffered block at {@code blockNo} or above, and — when {@code
   * blockNo} is below {@link #settledEnd()} — also drop every committed window starting at or
   * above it, refold the peaks from the base peaks plus the retained records, and persist.
   * Rollback across the base is refused: {@code [0, B0)} is the certified trust anchor and this
   * frontier holds no records to refold it from. After a committed-state rollback the tip hash is
   * unknown, so the next {@link #appendBlock} trusts continuity once (logged at WARNING) — the
   * explicit rollback call itself is the trust event.
   *
   * @param blockNo the first block number to drop; grid-aligned, {@code baseBlock <= blockNo}
   */
  public synchronized void truncateTo(long blockNo) throws IOException {
    requireOpen();
    if (blockNo % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "frontier: truncateTo " + blockNo + " is not grid-aligned");
    }
    if (blockNo < baseBlock) {
      throw new IllegalArgumentException(
          "frontier: truncateTo "
              + blockNo
              + " is below the base "
              + baseBlock
              + " (the certified trust anchor cannot be rolled back)");
    }
    buffer.tailMap(blockNo).clear();
    if (blockNo >= settledEnd) {
      return; // buffered blocks only — committed state untouched, tip hash still valid
    }
    List<TxRangeRootStore.RangeRoot> retained = new ArrayList<>();
    for (TxRangeRootStore.RangeRoot r : records) {
      if (r.start() < blockNo) {
        retained.add(r);
      }
    }
    records.clear();
    records.addAll(retained);
    recordCount = retained.size();
    peaks = refold(basePeaks, retained);
    settledEnd = blockNo;
    tipHash = new byte[HASH_LEN]; // unknown after a committed rollback (see Javadoc)
    committedDataEnd = writeFrom(retained);
    writeCheckpoint(
        checkpointFile(dir), recordCount, settledEnd, peaks, tipHash);
    LOG.log(
        System.Logger.Level.WARNING,
        () ->
            "frontier: truncated committed state to "
                + blockNo
                + " ("
                + retained.size()
                + " windows retained) — the next appendBlock trusts continuity once");
  }

  /** The base block (B0): no record below it exists and none can be rolled back to. */
  public synchronized long baseBlock() {
    requireOpen();
    return baseBlock;
  }

  /** The certified base peaks covering {@code [0, baseBlock)}. */
  public synchronized List<MithrilMmr.Peak> basePeaks() {
    requireOpen();
    return basePeaks;
  }

  // ------------------------------------------------------- TxRangeRootStore ---

  @Override
  public synchronized void append(long start, byte[] root) throws IOException {
    requireOpen();
    if (!buffer.isEmpty()) {
      throw new IllegalStateException(
          "frontier: window append while "
              + buffer.size()
              + " blocks are buffered — one feed path per boot (drain the buffer via sealUpTo"
              + " first)");
    }
    if (start != settledEnd) {
      throw new IllegalArgumentException(
          "append: start " + start + " must equal settledEnd() exactly (" + settledEnd + ")");
    }
    if (start % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "append: start " + start + " is not a multiple of BLOCK_RANGE_LENGTH ("
              + TxRangeRootStore.BLOCK_RANGE_LENGTH + ")");
    }
    TxRangeRootStore.RangeRoot record = new TxRangeRootStore.RangeRoot(start, root);
    // A window append carries no block hash: the tip becomes unknown first, so the checkpoint
    // the commit writes already says so.
    tipHash = new byte[HASH_LEN];
    commitRecord(record);
  }

  @Override
  public synchronized void appendEmpty(long windowStart) throws IOException {
    requireOpen();
    if (!buffer.isEmpty()) {
      throw new IllegalStateException(
          "frontier: window append while "
              + buffer.size()
              + " blocks are buffered — one feed path per boot");
    }
    if (windowStart != settledEnd) {
      throw new IllegalArgumentException(
          "appendEmpty: windowStart "
              + windowStart
              + " must equal settledEnd() exactly ("
              + settledEnd
              + ")");
    }
    if (windowStart % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "appendEmpty: windowStart " + windowStart + " is not a multiple of BLOCK_RANGE_LENGTH ("
              + TxRangeRootStore.BLOCK_RANGE_LENGTH + ")");
    }
    tipHash = new byte[HASH_LEN];
    commitEmpty(windowStart);
  }

  @Override
  public synchronized List<TxRangeRootStore.Peak> peaks() {
    requireOpen();
    return toStorePeaks(peaks);
  }

  @Override
  public synchronized long settledEnd() {
    requireOpen();
    return settledEnd;
  }

  /**
   * The settled MKMap root: this frontier's peaks bagged into one digest — the exact {@code
   * CardanoTransactions} root for the settled prefix {@code [0, settledEnd)}, covering the
   * certified {@code [0, B0)} base plus every appended window.
   */
  public synchronized byte[] settledRoot() {
    if (peaks.isEmpty()) {
      throw new IllegalStateException("frontier: no settled ranges and no base peaks — no root");
    }
    return MithrilMmr.bag(peaks);
  }

  @Override
  public synchronized byte[] rootWithTail(List<TxRangeRootStore.RangeRoot> tail) {
    if (tail == null) {
      throw new IllegalArgumentException("tail must not be null");
    }
    List<MithrilMmr.Peak> working = peaks;
    long previousStart = -1;
    boolean first = true;
    for (TxRangeRootStore.RangeRoot r : tail) {
      if (r.start() % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start " + r.start() + " is not BLOCK_RANGE_LENGTH-aligned");
      }
      if (r.start() < settledEnd) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start "
                + r.start()
                + " is below settledEnd() "
                + settledEnd
                + " — already appended, would double-count");
      }
      if (!first && r.start() <= previousStart) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start "
                + r.start()
                + " is out of order or duplicates a prior tail element (previous start "
                + previousStart
                + ")");
      }
      working =
          MithrilMmr.appendLeaves(
              working, List.of(TxRangeRootStoreFile.mapLeafFor(r.start(), r.root())));
      previousStart = r.start();
      first = false;
    }
    if (working.isEmpty()) {
      throw new IllegalStateException(
          "rootWithTail: no settled ranges and an empty tail — no root");
    }
    return MithrilMmr.bag(working);
  }

  @Override
  public synchronized List<TxRangeRootStore.Peak> rebuildPeaksAt(long prefixEnd) {
    if (prefixEnd < baseBlock) {
      throw new IllegalArgumentException(
          "frontier: rebuildPeaksAt "
              + prefixEnd
              + " is below the base "
              + baseBlock
              + " (nothing retained to refold it from)");
    }
    List<MithrilMmr.Peak> rebuilt = basePeaks;
    for (TxRangeRootStore.RangeRoot r : records) {
      if (r.start() >= prefixEnd) {
        break; // ascending — nothing further can satisfy start < prefixEnd
      }
      rebuilt =
          MithrilMmr.appendLeaves(
              rebuilt, List.of(TxRangeRootStoreFile.mapLeafFor(r.start(), r.root())));
    }
    return toStorePeaks(rebuilt);
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      data.close();
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "frontier: failed to close the data file: " + e);
    }
  }

  // ---------------------------------------------------------------- internals ---

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("frontier is closed");
    }
  }

  private boolean hasAll(long start, long end) {
    for (long b = start; b < end; b++) {
      if (!buffer.containsKey(b)) {
        return false;
      }
    }
    return true;
  }

  /**
   * One window's MKMap leaves over the buffered blocks {@code [start, end)}: the UTF-8 bytes of
   * each txid's lowercase-hex string, ordered {@code (block_number, transaction_hash)} —
   * byte-identical to {@link VolatileTxTail#leavesFor} on the same blocks (and to upstream's
   * {@code ORDER BY block_number, transaction_hash}).
   */
  private List<byte[]> leavesForWindow(long start, long end) {
    record Keyed(long blockNo, String hex) {}
    List<Keyed> keyed = new ArrayList<>();
    HexFormat hex = HexFormat.of();
    for (long b = start; b < end; b++) {
      BufferedBlock block = buffer.get(b);
      if (block == null) {
        throw new IllegalStateException("frontier: window block " + b + " is not buffered");
      }
      for (byte[] txid : block.txids()) {
        keyed.add(new Keyed(b, hex.formatHex(txid)));
      }
    }
    keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::hex));
    List<byte[]> leaves = new ArrayList<>(keyed.size());
    for (Keyed k : keyed) {
      leaves.add(k.hex().getBytes(StandardCharsets.US_ASCII));
    }
    return leaves;
  }

  private void commitWindow(long start, byte[] root, byte[] windowTip) throws IOException {
    // The tip hash is published before the commit so the checkpoint never carries a stale one.
    tipHash = windowTip.clone();
    commitRecord(new TxRangeRootStore.RangeRoot(start, root));
  }

  private void commitRecord(TxRangeRootStore.RangeRoot record) throws IOException {
    byte[] encoded = record.encode();
    writeFully(data, committedDataEnd, encoded);
    data.force(true);
    List<MithrilMmr.Peak> newPeaks =
        MithrilMmr.appendLeaves(
            peaks,
            List.of(TxRangeRootStoreFile.mapLeafFor(record.start(), record.root())));
    long newEnd = committedDataEnd + encoded.length;
    long newSettled = record.start() + TxRangeRootStore.BLOCK_RANGE_LENGTH;
    writeCheckpoint(checkpointFile(dir), recordCount + 1, newSettled, newPeaks, tipHash);
    records.add(record);
    peaks = newPeaks;
    recordCount++;
    committedDataEnd = newEnd;
    settledEnd = newSettled;
  }

  private void commitEmpty(long windowStart) throws IOException {
    long newSettled = windowStart + TxRangeRootStore.BLOCK_RANGE_LENGTH;
    writeCheckpoint(checkpointFile(dir), recordCount, newSettled, peaks, tipHash);
    settledEnd = newSettled;
  }

  /** Rewrite the data file from the header plus {@code retained}, for {@link #truncateTo}. */
  private long writeFrom(List<TxRangeRootStore.RangeRoot> retained) throws IOException {
    byte[] header = encodeHeader(networkMagic, baseBlock, basePeaks);
    // Truncate first so a crash mid-rewrite cannot leave records past the new end that a later
    // open would read as an uncommitted tail.
    data.truncate(0);
    writeFully(data, 0, header);
    long offset = header.length;
    for (TxRangeRootStore.RangeRoot r : retained) {
      byte[] encoded = r.encode();
      writeFully(data, offset, encoded);
      offset += encoded.length;
    }
    data.force(true);
    return offset;
  }

  private static List<MithrilMmr.Peak> refold(
      List<MithrilMmr.Peak> base, List<TxRangeRootStore.RangeRoot> records) {
    List<MithrilMmr.Peak> peaks = base;
    for (TxRangeRootStore.RangeRoot r : records) {
      peaks =
          MithrilMmr.appendLeaves(
              peaks, List.of(TxRangeRootStoreFile.mapLeafFor(r.start(), r.root())));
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

  private static List<TxRangeRootStore.Peak> toStorePeaks(List<MithrilMmr.Peak> peaks) {
    List<TxRangeRootStore.Peak> out = new ArrayList<>(peaks.size());
    for (MithrilMmr.Peak p : peaks) {
      out.add(new TxRangeRootStore.Peak(p.height(), p.node()));
    }
    return List.copyOf(out);
  }

  private static byte[] copyHash(byte[] hash, String name, boolean allowEmpty) {
    if (hash == null || (hash.length == 0 && !allowEmpty)) {
      throw new IllegalArgumentException("frontier: " + name + " must not be null or empty");
    }
    if (hash.length != 0 && hash.length != HASH_LEN) {
      throw new IllegalArgumentException(
          "frontier: " + name + " must be " + HASH_LEN + " bytes, got " + hash.length);
    }
    return hash.clone();
  }

  private static List<byte[]> copyTxids(List<byte[]> txids, long blockNo) {
    if (txids == null) {
      throw new IllegalArgumentException("frontier: txids must not be null (block " + blockNo
          + ")");
    }
    List<byte[]> ids = new ArrayList<>(txids.size());
    for (byte[] t : txids) {
      if (t == null || t.length != HASH_LEN) {
        throw new IllegalArgumentException(
            "frontier: every txid must be a canonical Blake2b-256 hash (" + HASH_LEN + " bytes)"
                + " — block " + blockNo + " carries a "
            + (t == null ? "null" : t.length + "-byte") + " value");
      }
      ids.add(t.clone());
    }
    return ids;
  }

  private static boolean txidsEqual(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean isZero(byte[] hash) {
    for (byte b : hash) {
      if (b != 0) {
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

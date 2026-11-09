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
package com.zw3rk.bean.node.bench;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A fixed, versioned corpus of real blocks — the harness's reproducible input (see {@code
 * lode/plan/sync-measurement-harness.md} §2). Identical bytes feed every run, on every machine, so
 * a before/after number reflects the code, not the chain.
 *
 * <p>On-disk layout (a directory), mirroring the codebase's binary-index idiom ({@code
 * ImmutableDb}, {@code RawUtxoStore}) rather than a parsed text format:
 *
 * <ul>
 *   <li>{@code blocks.dat} — the raw whole-block CBOR bytes, concatenated in chain order (each
 *       block exactly as stored in {@code ChainDb.Block.body}).
 *   <li>{@code blocks.idx} — the binary index and the Java-side source of truth: a magic+version
 *       header, the block count, the slot range, the snapshot start point, the tip, a SHA-256 of
 *       {@code blocks.dat}, then one fixed-shape record per block ({@code slot, blockNo, offset,
 *       len}).
 *   <li>{@code manifest.json} — a human/{@code jq}-readable mirror of the header metadata, written
 *       by {@link Json}. <b>Never read back in Java</b> — the binary index is authoritative.
 * </ul>
 *
 * <p>The SHA-256 here is a <em>file-integrity</em> checksum via the JDK, not a consensus primitive
 * — it guards against a corrupted/edited corpus silently changing the measured workload. The blocks
 * are streamed on export and read per-block via a {@link FileChannel} on load (kept warm by the OS
 * page cache), so neither path holds the whole corpus in the heap.
 */
public final class BlockCorpus implements AutoCloseable {

  /** {@code "BCOR"} — identifies a cardano-bean benchmark block corpus index. */
  static final int MAGIC = 0x42434F52;

  static final int VERSION = 1;
  private static final HexFormat HEX = HexFormat.of();

  /** A single block to export: chain position, identity hash, and the raw whole-block CBOR. */
  public record ExportBlock(long slot, long blockNo, byte[] hash, byte[] raw) {
    public ExportBlock {
      hash = hash.clone();
      raw = raw.clone();
    }
  }

  /** Provenance recorded alongside the blocks (the snapshot they follow + capture metadata). */
  public record ExportMeta(
      String network,
      long snapshotSlot,
      byte[] snapshotHash,
      String sourceCommit,
      String capturedAt) {
    public ExportMeta {
      snapshotHash = snapshotHash.clone();
    }
  }

  // ── loaded state (the idx, in memory; blocks.dat read lazily via the channel) ──
  private final String network;
  private final long startSlot;
  private final long endSlot;
  private final long snapshotSlot;
  private final byte[] snapshotHash;
  private final long tipSlot;
  private final long tipBlockNo;
  private final byte[] tipHash;
  private final long[] slots;
  private final long[] blockNos;
  private final long[] offsets;
  private final int[] lens;
  private final FileChannel data;

  private BlockCorpus(
      String network,
      long startSlot,
      long endSlot,
      long snapshotSlot,
      byte[] snapshotHash,
      long tipSlot,
      long tipBlockNo,
      byte[] tipHash,
      long[] slots,
      long[] blockNos,
      long[] offsets,
      int[] lens,
      FileChannel data) {
    this.network = network;
    this.startSlot = startSlot;
    this.endSlot = endSlot;
    this.snapshotSlot = snapshotSlot;
    this.snapshotHash = snapshotHash;
    this.tipSlot = tipSlot;
    this.tipBlockNo = tipBlockNo;
    this.tipHash = tipHash;
    this.slots = slots;
    this.blockNos = blockNos;
    this.offsets = offsets;
    this.lens = lens;
    this.data = data;
  }

  // ── export ─────────────────────────────────────────────────────────────

  /**
   * Stream {@code blocks} (in chain order) into a fresh corpus directory. The blocks are written to
   * {@code blocks.dat} as they arrive (SHA-256 computed incrementally), the index is buffered
   * (tiny) and written last, and a {@code manifest.json} mirror is emitted. The slot range and tip
   * are derived from the stream; at least one block is required.
   */
  public static void export(Path dir, ExportMeta meta, Iterator<ExportBlock> blocks)
      throws IOException {
    Files.createDirectories(dir);
    MessageDigest sha = sha256();

    // Buffered idx records (small): slot, blockNo, offset, len per block.
    var recSlots = new java.util.ArrayList<Long>();
    var recBlockNos = new java.util.ArrayList<Long>();
    var recOffsets = new java.util.ArrayList<Long>();
    var recLens = new java.util.ArrayList<Integer>();

    long startSlot = -1;
    long endSlot = -1;
    long tipSlot = -1;
    long tipBlockNo = -1;
    byte[] tipHash = new byte[0];
    long offset = 0;

    try (OutputStream raw =
            Files.newOutputStream(
                dir.resolve("blocks.dat"),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        OutputStream out = new BufferedOutputStream(raw)) {
      while (blocks.hasNext()) {
        ExportBlock b = blocks.next();
        if (startSlot < 0) startSlot = b.slot();
        endSlot = b.slot();
        tipSlot = b.slot();
        tipBlockNo = b.blockNo();
        tipHash = b.hash();
        out.write(b.raw());
        sha.update(b.raw());
        recSlots.add(b.slot());
        recBlockNos.add(b.blockNo());
        recOffsets.add(offset);
        recLens.add(b.raw().length);
        offset += b.raw().length;
      }
    }
    if (recSlots.isEmpty()) {
      throw new IllegalArgumentException("cannot export an empty corpus (no blocks)");
    }
    byte[] datSha = sha.digest();
    long count = recSlots.size();

    try (DataOutputStream idx =
        new DataOutputStream(
            new BufferedOutputStream(
                Files.newOutputStream(
                    dir.resolve("blocks.idx"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)))) {
      idx.writeInt(MAGIC);
      idx.writeInt(VERSION);
      idx.writeLong(count);
      idx.writeLong(startSlot);
      idx.writeLong(endSlot);
      idx.writeLong(meta.snapshotSlot());
      idx.writeInt(meta.snapshotHash().length);
      idx.write(meta.snapshotHash());
      idx.writeLong(tipSlot);
      idx.writeLong(tipBlockNo);
      idx.writeInt(tipHash.length);
      idx.write(tipHash);
      idx.write(datSha); // 32 bytes
      for (int i = 0; i < count; i++) {
        idx.writeLong(recSlots.get(i));
        idx.writeLong(recBlockNos.get(i));
        idx.writeLong(recOffsets.get(i));
        idx.writeInt(recLens.get(i));
      }
    }

    Map<String, Object> m = new LinkedHashMap<>();
    m.put("network", meta.network());
    m.put("startSlot", startSlot);
    m.put("endSlot", endSlot);
    m.put("blockCount", count);
    m.put("totalBytes", offset);
    m.put("blocksSha256", HEX.formatHex(datSha));
    Map<String, Object> snap = new LinkedHashMap<>();
    snap.put("slot", meta.snapshotSlot());
    snap.put("hash", HEX.formatHex(meta.snapshotHash()));
    m.put("snapshotPoint", snap);
    Map<String, Object> tip = new LinkedHashMap<>();
    tip.put("slot", tipSlot);
    tip.put("blockNo", tipBlockNo);
    tip.put("hash", HEX.formatHex(tipHash));
    m.put("expectedTip", tip);
    m.put("sourceCommit", meta.sourceCommit());
    m.put("capturedAt", meta.capturedAt());
    Files.writeString(dir.resolve("manifest.json"), Json.write(m) + "\n", StandardCharsets.UTF_8);
  }

  // ── load ───────────────────────────────────────────────────────────────

  /**
   * Open a corpus directory: read the index, then verify {@code blocks.dat} still hashes to the
   * recorded SHA-256 (a single streaming pass). Throws if the magic/version is wrong, the index is
   * truncated, or the data has been altered — a tampered corpus must never silently change the
   * workload.
   */
  public static BlockCorpus load(Path dir) throws IOException {
    Path idxPath = dir.resolve("blocks.idx");
    Path datPath = dir.resolve("blocks.dat");

    String network;
    long startSlot, endSlot, snapshotSlot, tipSlot, tipBlockNo, count;
    byte[] snapshotHash, tipHash, storedSha;
    long[] slots, blockNos, offsets;
    int[] lens;

    try (DataInputStream idx =
        new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(idxPath)))) {
      int magic = idx.readInt();
      if (magic != MAGIC) {
        throw new IOException(
            String.format(
                "not a block corpus index (magic 0x%08X, expected 0x%08X)", magic, MAGIC));
      }
      int version = idx.readInt();
      if (version != VERSION) {
        throw new IOException("unsupported corpus version " + version);
      }
      count = idx.readLong();
      if (count <= 0 || count > Integer.MAX_VALUE) {
        throw new IOException("corrupt corpus: block count " + count);
      }
      startSlot = idx.readLong();
      endSlot = idx.readLong();
      snapshotSlot = idx.readLong();
      snapshotHash = readBytes(idx);
      tipSlot = idx.readLong();
      tipBlockNo = idx.readLong();
      tipHash = readBytes(idx);
      storedSha = new byte[32];
      idx.readFully(storedSha);
      int n = (int) count;
      slots = new long[n];
      blockNos = new long[n];
      offsets = new long[n];
      lens = new int[n];
      for (int i = 0; i < n; i++) {
        slots[i] = idx.readLong();
        blockNos[i] = idx.readLong();
        offsets[i] = idx.readLong();
        lens[i] = idx.readInt();
      }
    }
    // manifest.json is a human/jq mirror only — never parsed here.
    network = readManifestNetwork(dir);

    // Verify blocks.dat integrity before handing out a single byte.
    verifySha(datPath, storedSha);
    // The SHA covers blocks.dat only; the record table is trusted nowhere else, so bound every
    // record to the verified data file (ZD169).
    validateRecords(offsets, lens, Files.size(datPath));

    FileChannel data = FileChannel.open(datPath, StandardOpenOption.READ);
    return new BlockCorpus(
        network,
        startSlot,
        endSlot,
        snapshotSlot,
        snapshotHash,
        tipSlot,
        tipBlockNo,
        tipHash,
        slots,
        blockNos,
        offsets,
        lens,
        data);
  }

  /** Refuses a record table whose offset/length pair falls outside the {@code dataSize} bytes. */
  static void validateRecords(long[] offsets, int[] lens, long dataSize) throws IOException {
    for (int i = 0; i < offsets.length; i++) {
      if (offsets[i] < 0 || lens[i] <= 0 || offsets[i] > dataSize - lens[i]) {
        throw new IOException(
            "corrupt corpus: block record "
                + i
                + " (offset "
                + offsets[i]
                + ", length "
                + lens[i]
                + ") is outside blocks.dat ("
                + dataSize
                + " bytes)");
      }
    }
  }

  // ── accessors ────────────────────────────────────────────────────────────

  public int size() {
    return slots.length;
  }

  public String network() {
    return network;
  }

  public long startSlot() {
    return startSlot;
  }

  public long endSlot() {
    return endSlot;
  }

  public long snapshotSlot() {
    return snapshotSlot;
  }

  /**
   * @return a defensive copy of the snapshot point hash the corpus follows.
   */
  public byte[] snapshotHash() {
    return snapshotHash.clone();
  }

  public long tipSlot() {
    return tipSlot;
  }

  public long tipBlockNo() {
    return tipBlockNo;
  }

  /**
   * @return a defensive copy of the tip (last block) hash.
   */
  public byte[] tipHash() {
    return tipHash.clone();
  }

  public long slot(int i) {
    return slots[i];
  }

  public long blockNo(int i) {
    return blockNos[i];
  }

  /** Total bytes across all blocks (== sum of block lengths). */
  public long totalBytes() {
    long total = 0;
    for (int len : lens) {
      total += len;
    }
    return total;
  }

  /** Read the raw whole-block CBOR bytes for block {@code i} (0-based, chain order). */
  public byte[] raw(int i) throws IOException {
    byte[] buf = new byte[lens[i]];
    ByteBuffer bb = ByteBuffer.wrap(buf);
    long pos = offsets[i];
    while (bb.hasRemaining()) {
      int read = data.read(bb, pos + bb.position());
      if (read < 0) {
        throw new IOException("corpus blocks.dat truncated reading block " + i);
      }
    }
    return buf;
  }

  @Override
  public void close() throws IOException {
    data.close();
  }

  // ── helpers ────────────────────────────────────────────────────────────

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0 || len > 1 << 20) {
      throw new IOException("corrupt corpus: byte-field length " + len);
    }
    byte[] b = new byte[len];
    in.readFully(b);
    return b;
  }

  private static void verifySha(Path datPath, byte[] expected) throws IOException {
    MessageDigest sha = sha256();
    byte[] buf = new byte[1 << 16];
    try (var in = Files.newInputStream(datPath)) {
      int r;
      while ((r = in.read(buf)) > 0) {
        sha.update(buf, 0, r);
      }
    }
    byte[] actual = sha.digest();
    if (!MessageDigest.isEqual(actual, expected)) {
      throw new IOException(
          "corpus blocks.dat integrity check failed: SHA-256 "
              + HEX.formatHex(actual)
              + " != recorded "
              + HEX.formatHex(expected)
              + " (the corpus has been altered or truncated)");
    }
  }

  /**
   * Best-effort read of {@code "network"} from the manifest mirror, for display only. The manifest
   * is not authoritative; a missing/odd manifest yields {@code "unknown"} rather than failing the
   * load (the binary index is truth).
   */
  private static String readManifestNetwork(Path dir) {
    try {
      String json = Files.readString(dir.resolve("manifest.json"), StandardCharsets.UTF_8);
      int k = json.indexOf("\"network\"");
      if (k < 0) return "unknown";
      int colon = json.indexOf(':', k);
      int q1 = json.indexOf('"', colon + 1);
      int q2 = json.indexOf('"', q1 + 1);
      return (q1 > 0 && q2 > q1) ? json.substring(q1 + 1, q2) : "unknown";
    } catch (IOException e) {
      return "unknown";
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // never on a JDK
    }
  }
}

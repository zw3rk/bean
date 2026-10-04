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
import java.util.List;
import java.util.Optional;

/**
 * The persistent CardanoDatabase per-immutable-file digest cache (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I3; research draft §7.3). Holds
 * the SHA-256 digest of every immutable file ({@code .chunk}, {@code .primary}, {@code .secondary})
 * from file 0, so a signing attempt never re-hashes history it has already digested once. On
 * mainnet this is ≈0.9 MB, +96 B per sealed file (draft §7.4).
 *
 * <p><b>H2 (REVIEW, high-severity): this cache is a correctness requirement, not an
 * optimisation.</b> The uncached digester re-hashes {@code [0, N]} on every attempt — 232.8 GB on a
 * from-genesis mainnet store — and a from-genesis node would otherwise redo that full digest every
 * 30-second tick for the ~6 h an open {@code CardanoDatabase} message lasts (H2). S0 freezes the v1
 * format and API only; {@link #unavailable()} is the placeholder until MW5 (plan §5 S1) implements
 * it.
 *
 * <h2>v1 on-disk format ({@code cdb-digests.bin} under {@code <db>/mithril/})</h2>
 *
 * <p>A {@link Header} ({@link #HEADER_SIZE} bytes, carrying {@link Header#contiguousFrom0()}
 * explicitly — draft §7.3 "contiguity from chunk 0 is explicit (the count)") followed by one {@link
 * #CHUNK_RECORD_SIZE}-byte {@link Trio} per immutable-file number, at absolute offset {@code
 * HEADER_SIZE + chunkNo * CHUNK_RECORD_SIZE} — the draft's "{@code chunkNo × 96}" is relative to
 * the data region that follows the header. Each trio is {@link DigestKind#CHUNK}, then {@link
 * DigestKind#PRIMARY}, then {@link DigestKind#SECONDARY} (draft §3.3 "Order = (number, path)"),
 * each exactly {@link #DIGEST_SIZE} (SHA-256) bytes.
 *
 * <p>All multi-byte integers are big-endian (matches {@link TxRangeRootStore}).
 *
 * <p><b>Round-2 architect decision item 4 (plan §8) — resolved: a whole-region CRC32 sidecar,
 * checked on open, fail-closed.</b> REVIEW round-4 flagged that this header alone reserves no
 * checksum over the data region, so a torn write or a single bit-flip in a cached {@code SHA-256}
 * digest was undetectable until the aggregator rejected the {@code CardanoDatabase} signature it
 * fed (draft §2.4) — by which point the entity may already have been auto-disabled (plan §2.5). The
 * chosen fix (of the two that round-4 left open) is {@link IntegritySidecar}: a small sidecar file
 * alongside {@code cdb-digests.bin} (conventionally {@code cdb-digests.bin.crc}) holding a CRC32
 * over the <b>entire</b> data region.
 *
 * <p><b>Write order and the bounded uncommitted tail (REVIEW round-2 Medium — the identical rule
 * {@link TxRangeRootStore}'s class Javadoc states for its own {@link
 * TxRangeRootStore.Checkpoint}).</b> An implementation must append a trio and {@code fsync} the
 * data file <b>first</b>, then write {@link IntegritySidecar} via temp-file-plus-atomic-rename —
 * never the other order — so a crash leaves at most one trio beyond the sidecar's committed {@link
 * IntegritySidecar#contiguousFrom0()}: on disk, the header's <b>stored</b> count may therefore
 * exceed the sidecar's committed count by <b>at most one</b> at any time — an on-disk relation
 * between the two files, not a statement about the live accessor below. This one-trio bound is
 * exactly what keeps a crash between a data append and its sidecar write from costing the full
 * rebuild below (232.8 GB on mainnet) — without it, "any disagreement refuses" would turn that
 * ordinary case into a multi-hour re-hash.
 *
 * <p><b>The sidecar's committed count is authoritative (REVIEW round-4 ruling).</b> After any
 * successful open, {@link #contiguousFrom0()} on this interface <b>is</b> the sidecar's committed
 * count {@code n} — never the header's stored count, which is merely an upper bound on it (see
 * {@link Header#contiguousFrom0()}). {@link #digest} and {@link #merkleRoot} serve only {@code [0,
 * n)}. The next {@link #append(long, Trio)} call is necessarily {@code append(n)} (per that
 * method's own contract below); it overwrites the uncommitted tail trio's bytes at {@code
 * HEADER_SIZE + n * CHUNK_RECORD_SIZE} and, once its own fsync-then-sidecar sequence completes,
 * rewrites the header's stored count to {@code n + 1}. Normal open applies one rule, stated
 * identically here and in {@link TxRangeRootStore}'s class Javadoc:
 *
 * <ol>
 *   <li><b>Refuse</b> (throw; no rewrite, no self-heal) when: the sidecar is missing while data
 *       exists; the sidecar's own self-CRC32 (its trailing CRC32 over its own body, distinct from
 *       {@link IntegritySidecar#dataRegionCrc32()}) fails; {@code cdb-digests.bin} holds
 *       <em>fewer</em> complete trios than {@link IntegritySidecar#contiguousFrom0()}; the CRC32
 *       recomputed over exactly the sidecar's committed prefix ({@code [0, contiguousFrom0())})
 *       disagrees with {@link IntegritySidecar#dataRegionCrc32()}; or {@link
 *       Header#contiguousFrom0()} (the header's <b>stored</b> count, on disk — distinct from the
 *       live {@link #contiguousFrom0()} this interface exposes after open, which is always exactly
 *       the sidecar's) exceeds the sidecar's {@link IntegritySidecar#contiguousFrom0()} by <em>more
 *       than one</em>.
 *   <li>Otherwise, an uncommitted tail of <b>at most one</b> trio beyond the sidecar's committed
 *       {@link IntegritySidecar#contiguousFrom0()} is <b>not data</b> — invisible to both {@link
 *       #digest} and {@link #merkleRoot}, which (per the ruling above) serve only {@code [0, n)} —
 *       so it is logged once at {@code WARNING} as an interrupted append, never read, and
 *       overwritten by the next {@link #append} call.
 * </ol>
 *
 * <p>Never self-heal past that bound: an implementation's normal open path must refuse rather than
 * silently rewrite, which would mask exactly the undetectable-corruption gap this sidecar exists to
 * close.
 *
 * <p><b>Explicit rebuild (round-2 architect decision item 4, plan §8).</b> As with {@link
 * TxRangeRootStore}, when open refuses there is no cache instance left to call a recovery method on
 * — {@code rebuild} is necessarily a <b>factory-level</b> operation on the concrete implementation,
 * shaped {@code static <Impl> rebuild(Path dir, ...)}, never reachable from the normal open factory
 * and never invoked automatically; this interface does not declare it, since that factory signature
 * is necessarily concrete-type- and path-specific. Its contract: re-hash every immutable file in
 * {@code [0, contiguousFrom0())} from the chain store, recomputing every {@link Trio} and the full
 * {@link #merkleRoot} from scratch, and rewrite both {@code cdb-digests.bin} and the sidecar. State
 * the cost plainly — on a from-genesis mainnet store this is 232.8 GB of immutable data (H2, plan
 * §3) — which is exactly why this is a separate, explicit, logged, never-automatic operation rather
 * than something {@code open} could ever decide to do on its own.
 */
public interface ImmutableDigestCache {

  /** A SHA-256 digest's length, in bytes. */
  int DIGEST_SIZE = 32;

  /** One immutable file's three digests: {@code chunk(32) + primary(32) + secondary(32)}. */
  int CHUNK_RECORD_SIZE = DigestKind.values().length * DIGEST_SIZE;

  /** {@code cdb-digests.bin}'s magic, ASCII {@code "BNCDBD1\0"} (8 bytes). */
  byte[] MAGIC = {'B', 'N', 'C', 'D', 'B', 'D', '1', 0};

  /** The current (and so far only) format version. */
  int VERSION = 1;

  /** {@code magic(8) + version(4) + networkMagic(4) + contiguousFrom0(8) + reserved(8)}. */
  int HEADER_SIZE = 32;

  /** Which file within an immutable-file trio a digest belongs to (draft §3.3 leaf order). */
  enum DigestKind {
    CHUNK,
    PRIMARY,
    SECONDARY
  }

  /**
   * One immutable file number's three digests — {@code SHA-256(file bytes)} for the {@code .chunk},
   * {@code .primary}, and {@code .secondary} files, each exactly {@link #DIGEST_SIZE} bytes.
   */
  record Trio(byte[] chunk, byte[] primary, byte[] secondary) {

    public Trio {
      chunk = requireDigest(chunk, "chunk").clone(); // byte[]-copy rule: don't alias the caller
      primary = requireDigest(primary, "primary").clone();
      secondary = requireDigest(secondary, "secondary").clone();
    }

    private static byte[] requireDigest(byte[] b, String name) {
      if (b == null || b.length != DIGEST_SIZE) {
        throw new IllegalArgumentException(
            name
                + " digest must be "
                + DIGEST_SIZE
                + " bytes, got "
                + (b == null ? "null" : b.length));
      }
      return b;
    }

    /** The digest for {@code kind} within this trio. */
    public byte[] digest(DigestKind kind) {
      return switch (kind) {
        case CHUNK -> chunk;
        case PRIMARY -> primary;
        case SECONDARY -> secondary;
      };
    }

    /**
     * Encode as the {@link #CHUNK_RECORD_SIZE}-byte on-disk record, kind order {@link DigestKind}.
     */
    public byte[] encode() {
      ByteBuffer buf = ByteBuffer.allocate(CHUNK_RECORD_SIZE).order(ByteOrder.BIG_ENDIAN);
      buf.put(chunk).put(primary).put(secondary);
      return buf.array();
    }

    /** Decode one {@link #CHUNK_RECORD_SIZE}-byte record. */
    public static Trio decode(byte[] bytes) {
      if (bytes.length != CHUNK_RECORD_SIZE) {
        throw new IllegalArgumentException(
            "digest-trio record must be " + CHUNK_RECORD_SIZE + " bytes, got " + bytes.length);
      }
      byte[] chunk = java.util.Arrays.copyOfRange(bytes, 0, DIGEST_SIZE);
      byte[] primary = java.util.Arrays.copyOfRange(bytes, DIGEST_SIZE, 2 * DIGEST_SIZE);
      byte[] secondary = java.util.Arrays.copyOfRange(bytes, 2 * DIGEST_SIZE, 3 * DIGEST_SIZE);
      return new Trio(chunk, primary, secondary);
    }

    /** The leaves {@link MithrilMmr#computeRoot} expects for this trio, in draft §3.3 order. */
    public List<byte[]> leaves() {
      return List.of(hexAscii(chunk), hexAscii(primary), hexAscii(secondary));
    }

    private static byte[] hexAscii(byte[] digest) {
      return java.util.HexFormat.of()
          .formatHex(digest)
          .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /**
     * Value equality over all three digests via {@link java.util.Arrays#equals(byte[], byte[])}
     * (the record's default would compare each by reference, per the byte[]-copy rule).
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof Trio t
          && java.util.Arrays.equals(chunk, t.chunk)
          && java.util.Arrays.equals(primary, t.primary)
          && java.util.Arrays.equals(secondary, t.secondary);
    }

    @Override
    public int hashCode() {
      int h = java.util.Arrays.hashCode(chunk);
      h = 31 * h + java.util.Arrays.hashCode(primary);
      h = 31 * h + java.util.Arrays.hashCode(secondary);
      return h;
    }

    @Override
    public String toString() {
      java.util.HexFormat hex = java.util.HexFormat.of();
      return "Trio[chunk="
          + hex.formatHex(chunk)
          + ", primary="
          + hex.formatHex(primary)
          + ", secondary="
          + hex.formatHex(secondary)
          + "]";
    }
  }

  /**
   * {@code cdb-digests.bin}'s fixed header.
   *
   * @param networkMagic the Cardano network magic this cache was built for
   * @param contiguousFrom0 how many immutable files, starting at 0, have a trio with no gap (draft
   *     §7.3's "contiguity from chunk 0 is explicit") — but only an upper bound on the committed
   *     count; the interface's {@link #contiguousFrom0()} returns the {@link IntegritySidecar}'s
   *     committed count after open, and this field is rewritten to it on the next {@link
   *     #append(long, Trio)}
   */
  record Header(int networkMagic, long contiguousFrom0) {

    public Header {
      if (contiguousFrom0 < 0) {
        throw new IllegalArgumentException(
            "contiguousFrom0 must be non-negative: " + contiguousFrom0);
      }
    }

    public byte[] encode() {
      ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
      buf.put(MAGIC);
      buf.putInt(VERSION);
      buf.putInt(networkMagic);
      buf.putLong(contiguousFrom0);
      // 8 reserved bytes, left zero.
      return buf.array();
    }

    public static Header decode(byte[] bytes) {
      if (bytes.length != HEADER_SIZE) {
        throw new IllegalArgumentException(
            "cdb-digests.bin header must be " + HEADER_SIZE + " bytes, got " + bytes.length);
      }
      ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
      byte[] magic = new byte[MAGIC.length];
      buf.get(magic);
      if (!java.util.Arrays.equals(magic, MAGIC)) {
        throw new IllegalArgumentException("cdb-digests.bin: bad magic");
      }
      int version = buf.getInt();
      if (version != VERSION) {
        throw new IllegalArgumentException("cdb-digests.bin: unsupported version " + version);
      }
      int networkMagic = buf.getInt();
      long contiguousFrom0 = buf.getLong();
      return new Header(networkMagic, contiguousFrom0);
    }
  }

  /** The digest of {@code fileNo}'s {@code kind} file, if cached. */
  Optional<byte[]> digest(long fileNo, DigestKind kind);

  /**
   * Append {@code chunkNo}'s trio. {@code chunkNo} must equal {@link #contiguousFrom0()} exactly
   * (sequential, no gaps — the whole point of the cache is an unbroken run from 0).
   */
  void append(long chunkNo, Trio trio) throws IOException;

  /**
   * How many immutable files, from 0, have a cached trio with no gap. After any successful open
   * this is exactly the {@link IntegritySidecar}'s committed count (REVIEW round-4 ruling: the
   * sidecar's committed count is authoritative, never the on-disk {@link Header}'s stored count —
   * class Javadoc above).
   */
  long contiguousFrom0();

  /**
   * The {@code cardano_database_merkle_root} over every cached trio's leaves (draft §3.3) for file
   * numbers {@code [0, upTo]} inclusive. Requires {@code upTo < contiguousFrom0()}.
   */
  byte[] merkleRoot(long upTo);

  /**
   * {@code cdb-digests.bin.crc}'s magic, ASCII {@code "BNCDBX1\0"} (8 bytes) — distinct from {@link
   * #MAGIC} and from every {@link TxRangeRootStore} magic.
   */
  byte[] SIDECAR_MAGIC = {'B', 'N', 'C', 'D', 'B', 'X', '1', 0};

  /** The current (and so far only) sidecar format version. */
  int SIDECAR_VERSION = 1;

  /**
   * {@code cdb-digests.bin.crc} — round-2 architect decision item 4 (plan §8): the whole-region
   * CRC32 sidecar (class Javadoc above). Self-verifying the same way {@link
   * TxRangeRootStore.Checkpoint} is (a trailing CRC32 over its own body), so a reader can tell "the
   * sidecar itself is torn/corrupt" from "the data region it describes no longer matches it".
   *
   * @param contiguousFrom0 the digest count {@code dataRegionCrc32} was computed over — this
   *     <b>is</b> the interface's live {@link #contiguousFrom0()} after any successful open (REVIEW
   *     round-4 ruling: the sidecar's committed count is authoritative, never the header's stored
   *     one); the class Javadoc's write-order rule instead bounds how far the <em>header's
   *     stored</em> count ({@link Header#contiguousFrom0()}, an on-disk field, not this live
   *     accessor) may exceed it (at most one trio, the ordinary crash-mid-append case — logged and
   *     overwritten, never a refusal) versus by more (refused)
   * @param dataRegionCrc32 {@code CRC32} over {@code cdb-digests.bin}'s entire <b>committed</b>
   *     data region — every byte from offset {@link #HEADER_SIZE} up to {@code HEADER_SIZE +
   *     contiguousFrom0 × CHUNK_RECORD_SIZE} (this record's own {@code contiguousFrom0}, not the
   *     header's separately-stored count, which per the write-order rule may be one trio ahead) —
   *     recomputed over exactly that span and compared on every open
   */
  record IntegritySidecar(long contiguousFrom0, int dataRegionCrc32) {

    public IntegritySidecar {
      if (contiguousFrom0 < 0) {
        throw new IllegalArgumentException(
            "contiguousFrom0 must be non-negative: " + contiguousFrom0);
      }
    }

    /** {@code magic(8) + version(4) + contiguousFrom0(8) + dataRegionCrc32(4) + selfCrc32(4)}. */
    public byte[] encode() {
      int bodySize = 8 + 4 + 8 + 4;
      ByteBuffer body = ByteBuffer.allocate(bodySize).order(ByteOrder.BIG_ENDIAN);
      body.put(SIDECAR_MAGIC);
      body.putInt(SIDECAR_VERSION);
      body.putLong(contiguousFrom0);
      body.putInt(dataRegionCrc32);
      byte[] bodyBytes = body.array();
      java.util.zip.CRC32 crc = new java.util.zip.CRC32();
      crc.update(bodyBytes);
      ByteBuffer out = ByteBuffer.allocate(bodySize + 4).order(ByteOrder.BIG_ENDIAN);
      out.put(bodyBytes);
      out.putInt((int) crc.getValue());
      return out.array();
    }

    /**
     * Decode, verifying the trailing self-CRC32 first. Throws {@link IllegalArgumentException} on
     * any mismatch (a torn or corrupt sidecar file) — this is distinct from, and checked before,
     * any comparison of {@link #dataRegionCrc32} against a freshly recomputed value (the caller's
     * job once this returns successfully).
     */
    public static IntegritySidecar decode(byte[] bytes) {
      int expectedBodyLen = 8 + 4 + 8 + 4;
      if (bytes.length != expectedBodyLen + 4) {
        throw new IllegalArgumentException(
            "cdb-digests.bin.crc: must be "
                + (expectedBodyLen + 4)
                + " bytes, got "
                + bytes.length);
      }
      byte[] body = java.util.Arrays.copyOfRange(bytes, 0, expectedBodyLen);
      java.util.zip.CRC32 crc = new java.util.zip.CRC32();
      crc.update(body);
      int expectedCrc =
          ByteBuffer.wrap(bytes, expectedBodyLen, 4).order(ByteOrder.BIG_ENDIAN).getInt();
      if ((int) crc.getValue() != expectedCrc) {
        throw new IllegalArgumentException("cdb-digests.bin.crc: CRC32 mismatch (corrupt sidecar)");
      }
      ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
      byte[] magic = new byte[SIDECAR_MAGIC.length];
      buf.get(magic);
      if (!java.util.Arrays.equals(magic, SIDECAR_MAGIC)) {
        throw new IllegalArgumentException("cdb-digests.bin.crc: bad magic");
      }
      int version = buf.getInt();
      if (version != SIDECAR_VERSION) {
        throw new IllegalArgumentException("cdb-digests.bin.crc: unsupported version " + version);
      }
      long contiguousFrom0 = buf.getLong();
      int dataRegionCrc32 = buf.getInt();
      return new IntegritySidecar(contiguousFrom0, dataRegionCrc32);
    }
  }

  /**
   * The S0 placeholder: reports zero cached digests and refuses every mutation. MW5 replaces every
   * call site with the real {@code cdb-digests.bin}-backed implementation in S1 (plan §5).
   */
  static ImmutableDigestCache unavailable() {
    return new ImmutableDigestCache() {
      @Override
      public Optional<byte[]> digest(long fileNo, DigestKind kind) {
        return Optional.empty();
      }

      @Override
      public void append(long chunkNo, Trio trio) throws IOException {
        throw new IOException(
            "ImmutableDigestCache not yet implemented (S0 interface freeze only)");
      }

      @Override
      public long contiguousFrom0() {
        return 0;
      }

      @Override
      public byte[] merkleRoot(long upTo) {
        throw new UnsupportedOperationException(
            "ImmutableDigestCache not yet implemented (S0 interface freeze only)");
      }
    };
  }
}

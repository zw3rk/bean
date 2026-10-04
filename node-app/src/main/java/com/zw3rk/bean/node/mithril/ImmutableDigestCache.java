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
 * <p><b>REVIEW round-4 — no integrity check over the data region.</b> Unlike {@link
 * TxRangeRootStore Checkpoint} (a CRC32 over its whole body), this header reserves no checksum, so
 * a torn write or a single bit-flip in a cached {@code SHA-256} digest is undetectable until the
 * aggregator rejects the {@code CardanoDatabase} signature it feeds (draft §2.4) — by which point
 * the entity may already have been auto-disabled (plan §2.5). Owner decision §2.2 (the two small
 * stores are verified on node-1 against certified roots after being copied there) mitigates this
 * for the backfill handover, but it does not cover corruption introduced by {@link #append} during
 * normal incremental operation. An implementation of this interface must therefore do one of the
 * two: (a) add its own checksum over the data region (e.g. a trailing CRC32, mirroring {@link
 * TxRangeRootStore.Checkpoint}) in a versioned successor format, since {@link #VERSION} 1's {@link
 * #HEADER_SIZE} and record layout are frozen by this interface and cannot silently grow a field; or
 * (b) verify {@link #merkleRoot} against a certified {@code cardano_database_merkle_root} on every
 * open and refuse to serve any digest until that check passes. This freeze does not choose between
 * them — MW5 (plan §5 S1) must pick one before shipping an on-disk implementation.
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
   *     §7.3's "contiguity from chunk 0 is explicit"); {@link #contiguousFrom0()} on the interface
   *     returns exactly this value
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

  /** How many immutable files, from 0, have a cached trio with no gap. */
  long contiguousFrom0();

  /**
   * The {@code cardano_database_merkle_root} over every cached trio's leaves (draft §3.3) for file
   * numbers {@code [0, upTo]} inclusive. Requires {@code upTo < contiguousFrom0()}.
   */
  byte[] merkleRoot(long upTo);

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

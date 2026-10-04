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
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * The persistent CardanoTransactions block-range-root store (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I2; research draft §7.3). Holds
 * one Blake2s256 root per non-empty 15-block range from block 0 (draft §3.2 "Root"), settled
 * (immutable-chain) ranges only — the volatile tail is recomputed per signature, never stored
 * (draft §5.2). On mainnet this is ≈37.1 MB, +≈57 KB/epoch (draft §7.4, corrected L1).
 *
 * <p><b>This interface freezes the v1 on-disk format and the API shape only — no implementation
 * ships in S0.</b> MW3 ({@code lode/plan/...} §5 S1) implements it; MW5 (CDB) and the history
 * backfill tool (MW4) are the only other writers. {@link #unavailable()} is the S0 placeholder:
 * every mutating/reading call either reports "nothing here yet" or throws, so code that depends on
 * this interface compiles and fails safely before a real implementation exists, without a null
 * store sprinkled through call sites (draft §7.5 "a missing or partial store gives {@code
 * *_UNAVAILABLE}, never {@code ERROR} loops").
 *
 * <h2>v1 on-disk format (two files under {@code <db>/mithril/})</h2>
 *
 * <p>{@code ctx-ranges.bin} — a {@link Header} ({@link #HEADER_SIZE} bytes) followed by zero or
 * more fixed {@link #RECORD_SIZE}-byte {@link RangeRoot} records, ascending by {@code start},
 * append-only (draft §7.3: "header carries a leaf-kind version"; {@link Header#leafKind()} is that
 * field, reserved for the future {@code CardanoBlocksTransactions} leaf kind, draft §7.7).
 *
 * <p>{@code ctx-ranges.ckpt} — a {@link Checkpoint}: the record count, the settled-end block
 * number, the current MMR peaks (so a restart does not refold the whole table), and a CRC32 over
 * everything before it in the file. On open, an implementation truncates {@code ctx-ranges.bin} to
 * {@link Checkpoint#recordCount()} records and discards a checkpoint whose CRC does not verify
 * (draft §7.5 "Restart. Checkpointed stores... A per-beacon signed ledger prevents duplicates").
 *
 * <p>All multi-byte integers are big-endian (matches {@link ImmutableDigestCache}, {@link
 * ImmutableBlock}, and every other binary format in this package).
 *
 * <p>The master-MMR leaf for each appended range is <b>not</b> the raw {@link RangeRoot#root()}
 * (REVIEW — part of the frozen v1 format, not an implementation choice MW3 is free to make):
 * matching upstream's map-then-tree design, the leaf is {@code Blake2s256(ASCII "{start}-{end}" ||
 * root)} ({@code mktree_node_key + mktree_node_value} in {@code insert_unchecked}, {@code
 * internal/mithril-merkle-tree/src/merkle_map.rs:94-103}; the key's {@code "{start}-{end}"} byte
 * encoding is {@code impl From<BlockRange> for MKTreeNode}, {@code
 * mithril-common/src/entities/block_range.rs:137-145}), and interior nodes merge as {@code
 * Blake2s256(left || right)} ({@code impl Add for &MKTreeNode}, {@code
 * internal/mithril-merkle-tree/src/merkle_tree.rs:107-117}).
 *
 * <p><b>REVIEW round-4 — correction: {@link #peaks()} does not bag anything</b> (it returns the
 * per-mountain peaks left-to-right, unbagged — its own Javadoc below). {@link #rootWithTail} is
 * where the final bagging happens, and it is <b>not</b> "the same way" as the interior-node merge
 * above: it folds the right-most two peaks first, each combine as {@code Blake2s256(right || left)}
 * — operands swapped from the node-merge rule — matching {@code ckb-merkle-mountain-range} v0.6.1's
 * {@code bag_rhs_peaks} (the dependency {@link MithrilMmr} already reproduces bit-for-bit in its
 * own bagging loop, {@link MithrilMmr#computeRoot}). This store's final root must fold the same
 * way: continue the running peak stack {@link #peaks()} returns by appending each tail leaf
 * (merging equal-height peaks exactly as building {@link #peaks()} itself does), then bag whatever
 * peaks remain, right-to-left, each as {@code Blake2s256(right || left)}.
 */
public interface TxRangeRootStore {

  /** A Blake2s256 hash's length, in bytes — every root and peak node in this format. */
  int HASH_SIZE = 32;

  /** Mithril's fixed block-range length (draft §3.2, upstream {@code BlockRange::LENGTH}). */
  int BLOCK_RANGE_LENGTH = 15;

  /** The v1 leaf kind: a block range's transaction-hash Merkle root (draft §7.7). */
  int LEAF_KIND_CARDANO_TRANSACTIONS = 1;

  /** {@code ctx-ranges.bin}'s magic, ASCII {@code "BNCTXR1\0"} (8 bytes). */
  byte[] MAGIC = {'B', 'N', 'C', 'T', 'X', 'R', '1', 0};

  /**
   * {@code ctx-ranges.ckpt}'s magic, ASCII {@code "BNCTXCK1"} (8 bytes) — distinct from {@link
   * #MAGIC}.
   */
  byte[] CHECKPOINT_MAGIC = {'B', 'N', 'C', 'T', 'X', 'C', 'K', '1'};

  /** The current (and so far only) format version. */
  int VERSION = 1;

  /**
   * {@code magic(8) + version(4) + networkMagic(4) + blockRangeLength(4) + leafKind(4) +
   * reserved(8)}.
   */
  int HEADER_SIZE = 32;

  /** {@code start(8) + root(32)} — one range's coordinate and Blake2s256 root. */
  int RECORD_SIZE = 8 + HASH_SIZE;

  /** {@code height(4) + root(32)} — one MMR peak, as {@link MithrilMmr} builds it. */
  int PEAK_SIZE = 4 + HASH_SIZE;

  /**
   * {@code ctx-ranges.bin}'s fixed header.
   *
   * @param networkMagic the Cardano network magic this store was built for (a store from the wrong
   *     network must never be read as if it were another's)
   * @param blockRangeLength {@link #BLOCK_RANGE_LENGTH} at format-freeze time, carried explicitly
   *     so a future change to the constant cannot silently misread an old store
   * @param leafKind {@link #LEAF_KIND_CARDANO_TRANSACTIONS} today; a second value is reserved for a
   *     future {@code CardanoBlocksTransactions} leaf kind (draft §7.7) in a versioned successor
   *     store, never mixed into this one
   */
  record Header(int networkMagic, int blockRangeLength, int leafKind) {

    public byte[] encode() {
      ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
      buf.put(MAGIC);
      buf.putInt(VERSION);
      buf.putInt(networkMagic);
      buf.putInt(blockRangeLength);
      buf.putInt(leafKind);
      // 8 reserved bytes, left zero.
      return buf.array();
    }

    public static Header decode(byte[] bytes) {
      if (bytes.length != HEADER_SIZE) {
        throw new IllegalArgumentException(
            "ctx-ranges.bin header must be " + HEADER_SIZE + " bytes, got " + bytes.length);
      }
      ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
      byte[] magic = new byte[MAGIC.length];
      buf.get(magic);
      if (!java.util.Arrays.equals(magic, MAGIC)) {
        throw new IllegalArgumentException("ctx-ranges.bin: bad magic");
      }
      int version = buf.getInt();
      if (version != VERSION) {
        throw new IllegalArgumentException("ctx-ranges.bin: unsupported version " + version);
      }
      int networkMagic = buf.getInt();
      int blockRangeLength = buf.getInt();
      int leafKind = buf.getInt();
      // REVIEW: carried explicitly "so a future change to the constant cannot silently misread an
      // old store" (class javadoc) only if decode actually checks them — do so here, not just at
      // encode time (proven in logs/s0-round3-red-headercheck.log).
      if (blockRangeLength != BLOCK_RANGE_LENGTH) {
        throw new IllegalArgumentException(
            "ctx-ranges.bin: blockRangeLength "
                + blockRangeLength
                + " != "
                + BLOCK_RANGE_LENGTH
                + " (store built for a different block-range length)");
      }
      if (leafKind != LEAF_KIND_CARDANO_TRANSACTIONS) {
        throw new IllegalArgumentException(
            "ctx-ranges.bin: leafKind "
                + leafKind
                + " != "
                + LEAF_KIND_CARDANO_TRANSACTIONS
                + " (a future leaf-kind store must never be read as this one)");
      }
      return new Header(networkMagic, blockRangeLength, leafKind);
    }
  }

  /**
   * One settled range's root: {@code start} is the range's first block number (the range spans
   * {@code [start, start + BLOCK_RANGE_LENGTH)}); {@code root} is the {@code MKTree} root over that
   * range's tx hashes (draft §3.2 "Per-range root"), exactly {@link #HASH_SIZE} bytes.
   */
  record RangeRoot(long start, byte[] root) {

    public RangeRoot {
      if (start < 0) {
        throw new IllegalArgumentException("range start must be non-negative: " + start);
      }
      if (root == null || root.length != HASH_SIZE) {
        throw new IllegalArgumentException(
            "range root must be "
                + HASH_SIZE
                + " bytes, got "
                + (root == null ? "null" : root.length));
      }
      root = root.clone(); // byte[]-copy rule: a record must not alias its caller's array
    }

    /** Encode as the {@link #RECORD_SIZE}-byte on-disk record. */
    public byte[] encode() {
      ByteBuffer buf = ByteBuffer.allocate(RECORD_SIZE).order(ByteOrder.BIG_ENDIAN);
      buf.putLong(start);
      buf.put(root);
      return buf.array();
    }

    /** Decode one {@link #RECORD_SIZE}-byte record. */
    public static RangeRoot decode(byte[] bytes) {
      if (bytes.length != RECORD_SIZE) {
        throw new IllegalArgumentException(
            "range-root record must be " + RECORD_SIZE + " bytes, got " + bytes.length);
      }
      ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
      long start = buf.getLong();
      byte[] root = new byte[HASH_SIZE];
      buf.get(root);
      return new RangeRoot(start, root);
    }

    /**
     * Value equality: {@code start} plus {@link java.util.Arrays#equals(byte[], byte[])} over
     * {@code root} (the record's default would compare {@code root} by reference, per the
     * byte[]-copy rule).
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof RangeRoot r && start == r.start && java.util.Arrays.equals(root, r.root);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(start) + java.util.Arrays.hashCode(root);
    }

    @Override
    public String toString() {
      return "RangeRoot[start="
          + start
          + ", root="
          + java.util.HexFormat.of().formatHex(root)
          + "]";
    }
  }

  /** One MMR peak over the range-root sequence: {@code height} (0 = leaf) and its node bytes. */
  record Peak(int height, byte[] root) {

    public Peak {
      if (height < 0) {
        throw new IllegalArgumentException("peak height must be non-negative: " + height);
      }
      if (root == null || root.length != HASH_SIZE) {
        throw new IllegalArgumentException(
            "peak root must be "
                + HASH_SIZE
                + " bytes, got "
                + (root == null ? "null" : root.length));
      }
      root = root.clone(); // byte[]-copy rule: a record must not alias its caller's array
    }

    /**
     * Value equality: {@code height} plus {@link java.util.Arrays#equals(byte[], byte[])} over
     * {@code root} — {@link Checkpoint}'s own {@code equals} (via its {@code List<Peak>} component)
     * depends on this being structural, not reference, equality.
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof Peak p && height == p.height && java.util.Arrays.equals(root, p.root);
    }

    @Override
    public int hashCode() {
      return 31 * Integer.hashCode(height) + java.util.Arrays.hashCode(root);
    }

    @Override
    public String toString() {
      return "Peak[height=" + height + ", root=" + java.util.HexFormat.of().formatHex(root) + "]";
    }
  }

  /**
   * {@code ctx-ranges.ckpt}: how many records {@code ctx-ranges.bin} should hold (truncate beyond
   * this on open — an interrupted append leaves a torn tail record), the persisted processing
   * frontier (REVIEW round-4 — see {@link #settledEnd} below; this is the one authoritative
   * definition {@link TxRangeRootStore#settledEnd()} must return verbatim, never re-derive from the
   * records themselves), and the current MMR peaks (left-to-right, as {@link MithrilMmr} would bag
   * them).
   *
   * @param settledEnd <b>REVIEW round-5 (Medium #2) — redefinition, EXCLUSIVE and grid-aligned.</b>
   *     The first block number <b>not yet covered</b> by any processed window: always a multiple of
   *     {@link #BLOCK_RANGE_LENGTH}, {@code 0} if the store is empty. Equivalently, upstream's own
   *     resume point {@code BlockRange::start(highest_stored.end)} ({@code
   *     block_ranges_importer.rs:37-39} @ {@code 3f6cb73f}, verified against {@code
   *     BlockRange::start}'s grid-floor definition, {@code mithril-common/src/entities/
   *     block_range.rs:30-32}) — but <b>persisted</b> as this store's own explicit cursor rather
   *     than re-derived every run. A window {@code [start, start + BLOCK_RANGE_LENGTH)} with {@code
   *     start + BLOCK_RANGE_LENGTH <= settledEnd} has already been either appended (its root is in
   *     {@code ctx-ranges.bin}) or determined to contain zero transactions and so deliberately
   *     skipped (draft §5.3; upstream's own importer takes the same empty-range shortcut, {@code
   *     block_ranges_importer.rs:127-129} @ {@code 3f6cb73f}).
   *     <p><b>This is explicitly NOT "the settled tip block number"</b> (a reading the draft's
   *     §5.1/§5.3 phrasing "bean's settled tip block number" could invite, and round-4's wording
   *     here did not rule out): a tip-style inclusive frontier is not generally 15-aligned, and
   *     reading it as this field's grid-aligned window boundary would silently drop the straddling
   *     window — neither appendable (its end exceeds the tip) nor admissible in {@link
   *     #rootWithTail}'s tail (its start does not clear the tip) — producing a wrong root with no
   *     error. The compact constructor below enforces the alignment invariant so a tip-shaped value
   *     can never reach this field unnoticed.
   *     <p>An implementation must persist this as its own explicit cursor and must never compute it
   *     as "the last record's end": those two diverge exactly when the newest processed range(s)
   *     were empty, and upstream's own resume logic (which re-derives its cursor from the highest
   *     stored record every run, {@code block_ranges_importer.rs:35-46}) tolerates that only by
   *     cheaply re-scanning the gap on every call; this store's checkpoint exists precisely so MW3
   *     does not have to.
   */
  record Checkpoint(long recordCount, long settledEnd, List<Peak> peaks) {

    public Checkpoint {
      if (recordCount < 0) {
        throw new IllegalArgumentException("recordCount must be non-negative: " + recordCount);
      }
      if (settledEnd < 0) {
        throw new IllegalArgumentException("settledEnd must be non-negative: " + settledEnd);
      }
      // REVIEW round-5 (Medium #2): settledEnd is the EXCLUSIVE, grid-aligned processing frontier
      // (Javadoc above) — never a bare "settled tip" block number, which is not generally a
      // multiple of BLOCK_RANGE_LENGTH. Rejecting a misaligned value here, at construction, is what
      // stops that confusion from ever reaching append/rootWithTail, where it would silently drop
      // the straddling window instead of raising.
      if (settledEnd % BLOCK_RANGE_LENGTH != 0) {
        throw new IllegalArgumentException(
            "settledEnd must be a multiple of BLOCK_RANGE_LENGTH ("
                + BLOCK_RANGE_LENGTH
                + "), got "
                + settledEnd
                + " — this is the exclusive window frontier, not a settled-tip block number");
      }
      peaks = List.copyOf(peaks);
    }

    /**
     * {@code magic(8) + version(4) + recordCount(8) + settledEnd(8) + peakCount(4) + peaks(..) +
     * crc32(4)}.
     */
    public byte[] encode() {
      int bodySize = 8 + 4 + 8 + 8 + 4 + peaks.size() * PEAK_SIZE;
      ByteBuffer body = ByteBuffer.allocate(bodySize).order(ByteOrder.BIG_ENDIAN);
      body.put(CHECKPOINT_MAGIC);
      body.putInt(VERSION);
      body.putLong(recordCount);
      body.putLong(settledEnd);
      body.putInt(peaks.size());
      for (Peak p : peaks) {
        body.putInt(p.height());
        body.put(p.root());
      }
      byte[] bodyBytes = body.array();
      CRC32 crc = new CRC32();
      crc.update(bodyBytes);
      ByteBuffer out = ByteBuffer.allocate(bodySize + 4).order(ByteOrder.BIG_ENDIAN);
      out.put(bodyBytes);
      out.putInt((int) crc.getValue());
      return out.array();
    }

    /**
     * Decode, verifying the trailing CRC32. Throws {@link IllegalArgumentException} on any
     * mismatch.
     */
    public static Checkpoint decode(byte[] bytes) {
      if (bytes.length < 8 + 4 + 8 + 8 + 4 + 4) {
        throw new IllegalArgumentException("ctx-ranges.ckpt: too short to be a checkpoint");
      }
      int bodyLen = bytes.length - 4;
      byte[] body = java.util.Arrays.copyOfRange(bytes, 0, bodyLen);
      CRC32 crc = new CRC32();
      crc.update(body);
      int expectedCrc = ByteBuffer.wrap(bytes, bodyLen, 4).order(ByteOrder.BIG_ENDIAN).getInt();
      if ((int) crc.getValue() != expectedCrc) {
        throw new IllegalArgumentException("ctx-ranges.ckpt: CRC32 mismatch (corrupt checkpoint)");
      }
      ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN);
      byte[] magic = new byte[CHECKPOINT_MAGIC.length];
      buf.get(magic);
      if (!java.util.Arrays.equals(magic, CHECKPOINT_MAGIC)) {
        throw new IllegalArgumentException("ctx-ranges.ckpt: bad magic");
      }
      int version = buf.getInt();
      if (version != VERSION) {
        throw new IllegalArgumentException("ctx-ranges.ckpt: unsupported version " + version);
      }
      long recordCount = buf.getLong();
      long settledEnd = buf.getLong();
      int peakCount = buf.getInt();
      // peakCount is untrusted until checked against the body it was decoded from — the CRC32 only
      // proves the bytes were not altered, not that a crafted-but-consistent file has a sane count.
      // Checking it against the actual remaining length before allocating turns a corrupt-but-
      // CRC-valid (or deliberately hostile) count into the documented IllegalArgumentException
      // instead of NegativeArraySizeException / OutOfMemoryError.
      int peakBytes = bodyLen - (8 + 4 + 8 + 8 + 4);
      if (peakBytes % PEAK_SIZE != 0 || peakCount != peakBytes / PEAK_SIZE) {
        throw new IllegalArgumentException("ctx-ranges.ckpt: peak count does not match length");
      }
      List<Peak> peaks = new ArrayList<>(peakCount);
      for (int i = 0; i < peakCount; i++) {
        int height = buf.getInt();
        byte[] root = new byte[HASH_SIZE];
        buf.get(root);
        peaks.add(new Peak(height, root));
      }
      return new Checkpoint(recordCount, settledEnd, peaks);
    }
  }

  /**
   * Append one settled range's root. {@code start} must be strictly greater than every
   * previously-appended {@code start} (ascending, append-only — draft §7.3).
   */
  void append(long start, byte[] root) throws IOException;

  /** The current MMR peaks over every appended range root, left-to-right. */
  List<Peak> peaks();

  /**
   * The persisted, EXCLUSIVE, {@link #BLOCK_RANGE_LENGTH}-aligned processing frontier (0 if empty)
   * — <b>exactly</b> {@link Checkpoint#settledEnd}, never re-derived from {@link #peaks()} or from
   * the last appended {@code start} (see {@link Checkpoint#settledEnd}'s full contract, which this
   * method returns verbatim — REVIEW round-5, Medium #2: this is the first block number <b>not
   * yet</b> covered by a processed window, not a settled-tip block number, and is never a value
   * other than a multiple of {@link #BLOCK_RANGE_LENGTH}). Every window {@code [start, start +
   * BLOCK_RANGE_LENGTH)} with {@code start + BLOCK_RANGE_LENGTH <= settledEnd()} has already been
   * either appended or determined empty; nothing below it is ever revisited.
   */
  long settledEnd();

  /**
   * The full CardanoTransactions map root: this store's settled {@link #peaks()} continued with
   * {@code tail} (the volatile ranges beyond {@link #settledEnd()}, supplied by {@code
   * VolatileTxTail} — draft §5.2, never persisted here) and the result bagged into one root — see
   * the class Javadoc's REVIEW round-4 note for the exact fold (append-then-bag, right-to-left,
   * {@code Blake2s256(right || left)}; not the interior-node merge order).
   *
   * <p><b>REVIEW round-5 (Medium #2) — {@code tail}'s contract, updated for the now-EXCLUSIVE
   * {@link #settledEnd()}</b> (this method has no block-number parameter of its own to bound it
   * against, so the caller, not this store, owns the upper bound): every element's {@code start}
   * must be a multiple of {@link #BLOCK_RANGE_LENGTH} and satisfy {@code start >= settledEnd()} —
   * not {@code >}, since {@link #settledEnd()} is now itself the first not-yet-covered window's
   * start, so the window starting exactly there is a valid, still-unsettled tail element, not an
   * already-appended one; elements must be strictly ascending by {@code start} with no duplicate
   * and no gap other than {@link #BLOCK_RANGE_LENGTH}-aligned empty ranges the caller has already
   * decided to omit (matching this store's own append contract); and no element may be one this
   * store has already appended — that is a caller bug (a stale {@code VolatileTxTail} snapshot
   * taken before {@link #settledEnd()} advanced), since it would double-count a range into the root
   * twice. An implementation must validate this and throw {@link IllegalArgumentException} rather
   * than silently produce a wrong root; it is never this store's job to know the beacon's own block
   * number (upstream's analogous bound is {@code start < up_to_beacon}, {@code
   * GetBlockRangeRootQuery::contains_or_below_block_number}, {@code
   * internal/mithril-persistence/src/database/query/block_range_root/get_block_range_root.rs:20-27} @
   * {@code 3f6cb73f}) — that bound is the caller's to enforce when it builds {@code tail}.
   */
  byte[] rootWithTail(List<RangeRoot> tail);

  /**
   * Recompute and return what the peaks were when the store held exactly the ranges with {@code
   * start < prefixEnd} — <b>not</b> "inclusive" of a range starting exactly at {@code prefixEnd}
   * (REVIEW round-4 correction; {@code prefixEnd} is a beacon block number, matching upstream's own
   * bound exactly, {@code contains_or_below_block_number}'s {@code start < ?} in the citation above
   * — the two readings coincide for every real CTx beacon, since {@code prefixEnd + 1} is always a
   * multiple of {@link #BLOCK_RANGE_LENGTH} and so never equals a range's {@code start}, but an
   * implementation must apply the strict inequality, not an inclusive one, to match upstream for
   * every input). Never mutates the store — M5: lets the shadow comparator verify any past
   * certificate by re-folding a prefix of the table (draft/REVIEW M5, "≤927k leaves, seconds").
   */
  List<Peak> rebuildPeaksAt(long prefixEnd);

  /**
   * The S0 placeholder: an empty, read-only store that answers "nothing settled yet" and refuses
   * every mutation. Exists so code written against this interface during the freeze compiles and
   * fails safely, never silently; MW3 replaces every call site with the real {@code
   * ctx-ranges.bin}-backed implementation in S1.
   */
  static TxRangeRootStore unavailable() {
    return new TxRangeRootStore() {
      @Override
      public void append(long start, byte[] root) throws IOException {
        throw new IOException("TxRangeRootStore not yet implemented (S0 interface freeze only)");
      }

      @Override
      public List<Peak> peaks() {
        return List.of();
      }

      @Override
      public long settledEnd() {
        return 0;
      }

      @Override
      public byte[] rootWithTail(List<RangeRoot> tail) {
        throw new UnsupportedOperationException(
            "TxRangeRootStore not yet implemented (S0 interface freeze only)");
      }

      @Override
      public List<Peak> rebuildPeaksAt(long prefixEnd) {
        return List.of();
      }
    };
  }
}

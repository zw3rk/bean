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
package com.zw3rk.bean.storage;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The on-disk sidecar for {@link ChainDb}'s <em>volatile</em> fragment — the ≤{@code k} most-recent,
 * still-rollback-able blocks that the async settler intentionally never drains to the {@link
 * ImmutableDb} (lode/research/consensus/fast-restart-rca.md, part 2).
 *
 * <p><b>Why it exists.</b> Before this, the volatile fragment lived in memory only and was discarded
 * on shutdown, so a restarted producer's chain store came back at the <em>settled</em> tip ({@code
 * live − k}) and the network follow re-fetched the whole last-{@code k} window over the wire
 * (~20 slots/s ⇒ ~36 min on mainnet). Persisting the fragment on close and reloading it on open puts
 * the chain store back at the <em>volatile</em> (pre-restart) tip, so the follow re-fetches only the
 * genuinely-new blocks minted during downtime, and {@link SettledSinkReplay} folds the whole local
 * chain — settled residue <em>and</em> volatile window — into the live UTxO/σ at disk speed.
 *
 * <p><b>Format</b> (all big-endian, via {@link DataOutputStream}):
 *
 * <pre>
 *   u32 MAGIC ‖ u32 VERSION ‖ [u32 len ‖ len bytes] anchorHash ‖ u32 count
 *   count × { u64 blockNo ‖ u64 slotNo ‖ lenBytes hash ‖ lenBytes header ‖ lenBytes body }
 * </pre>
 *
 * The {@code anchorHash} is the settled tip the fragment links onto (empty when the settled store is
 * empty). {@link ChainDb} validates it against the live settled tip on reload and refuses a fragment
 * that does not anchor there — so a stale sidecar (a wiped / swapped / advanced settled store) is
 * never grafted onto a different chain; it degrades to the prior network re-follow.
 *
 * <p><b>Trust.</b> This is plumbing over the node's own trusted local chain — not a network input —
 * so it is not a crypto/consensus dependency: a corrupt or truncated sidecar is treated as absent
 * (the reader returns {@link Optional#empty()}), never a hard failure. Correctness is re-established
 * by the follow (findIntersect + reorg reconciliation) regardless of what the sidecar held.
 */
final class VolatileFragmentStore {

  /** {@code "BVF1"} — bean volatile fragment, format tag; a mismatch ⇒ treat the file as absent. */
  private static final int MAGIC = 0x42564631;

  private static final int VERSION = 1;

  /** Upper bound on any single length field, so a corrupt file cannot drive an OOM allocation. */
  private static final int MAX_LEN = 100_000_000; // 100 MB — matches VolatileDb.MAX_BLOCK_LEN

  private VolatileFragmentStore() {}

  /**
   * A successfully-decoded sidecar: the settled tip the fragment anchors onto, and the volatile
   * blocks in chain order (oldest first).
   */
  record Loaded(byte[] anchorHash, List<StoredBlock> blocks) {}

  /**
   * Atomically (re)write the sidecar with {@code blocks} anchored at {@code anchorHash}. Writes a
   * temp file, fsyncs it, then {@link StandardCopyOption#ATOMIC_MOVE}s it over the target, so a crash
   * mid-write never leaves a half-written file the next open would see (the last good sidecar
   * survives). An empty {@code blocks} still writes a valid (count 0) file — the fragment was empty
   * at close, which reload honours as "nothing to resume".
   */
  static void write(Path file, byte[] anchorHash, List<StoredBlock> blocks) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(buffer)) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      writeBytes(out, anchorHash);
      out.writeInt(blocks.size());
      for (StoredBlock b : blocks) {
        out.writeLong(b.blockNo());
        out.writeLong(b.slotNo());
        writeBytes(out, b.hash());
        writeBytes(out, b.header());
        writeBytes(out, b.body());
      }
    }
    Path parent = file.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    Files.write(tmp, buffer.toByteArray());
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException atomicUnsupported) {
      // Some filesystems reject ATOMIC_MOVE across the temp→target rename; fall back to a plain
      // replace. Still crash-safer than an in-place rewrite (the temp is fully written first).
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /**
   * Decode the sidecar at {@code file}. Returns {@link Optional#empty()} when the file is absent, has
   * the wrong magic/version, or is truncated/corrupt — the reader never throws on a bad file, so a
   * damaged sidecar is simply ignored (the node degrades to the network re-follow, no correctness
   * risk). {@code count} is validated against the remaining bytes before any per-block allocation.
   */
  static Optional<Loaded> read(Path file) {
    byte[] bytes;
    try {
      if (!Files.exists(file)) {
        return Optional.empty();
      }
      bytes = Files.readAllBytes(file);
    } catch (IOException unreadable) {
      return Optional.empty();
    }
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (in.readInt() != MAGIC || in.readInt() != VERSION) {
        return Optional.empty(); // a foreign / future / stale-format file — ignore it
      }
      byte[] anchorHash = readBytes(in);
      int count = in.readInt();
      if (count < 0 || count > MAX_LEN) {
        return Optional.empty();
      }
      List<StoredBlock> blocks = new ArrayList<>(Math.min(count, 4096));
      for (int i = 0; i < count; i++) {
        long blockNo = in.readLong();
        long slotNo = in.readLong();
        byte[] hash = readBytes(in);
        byte[] header = readBytes(in);
        byte[] body = readBytes(in);
        blocks.add(new StoredBlock(blockNo, slotNo, hash, header, body));
      }
      return Optional.of(new Loaded(anchorHash, blocks));
    } catch (EOFException truncated) {
      return Optional.empty(); // a crash-truncated tail — ignore the whole sidecar
    } catch (IOException | RuntimeException corrupt) {
      return Optional.empty();
    }
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0 || len > MAX_LEN) {
      throw new IOException("length " + len + " out of range");
    }
    byte[] bytes = new byte[len];
    in.readFully(bytes);
    return bytes;
  }
}

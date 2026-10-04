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

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Extends an {@link ImmutableDigestCache} by exactly the newly-sealed immutable files bean's own
 * settled store ({@link ImmutableDb}) can reconstruct right now — the incremental counterpart to
 * the off-box history backfill (plan §5 MW4): where the backfill fills the cache from Mithril's own
 * archives for history bean may not retain, this class keeps the cache current going forward,
 * purely from bean's own blocks (plan §5 MW5 "reconstruct each newly sealed chunk's trio from
 * bean's own blocks and append 3 digests").
 *
 * <p>Reuses {@link MithrilImmutableDigester} / {@link ImmutableFileReconstructor} for the actual
 * byte-exact reconstruction (proven against real data by {@link MithrilImmutableTrioByteExactTest})
 * rather than re-deriving chunk-file framing here; this class is only the "which chunk, from where,
 * append it" orchestration around that proven core.
 *
 * <h2>The M6 contiguity gate</h2>
 *
 * {@link ImmutableDigestCache#append} requires its {@code chunkNo} to equal the cache's current
 * {@link ImmutableDigestCache#contiguousFrom0()} exactly. The chunk bean's store can reconstruct
 * for that slot is reconstructable only when:
 *
 * <ul>
 *   <li>it is <b>sealed</b> — fully below the store's durable settled tip (an open tip chunk would
 *       hash wrong, and isn't a valid Mithril beacon target yet); and
 *   <li>bean's store actually <b>retains every block</b> in it — chunk 0 needs {@link
 *       ImmutableDb#holdsGenesis()}; any later chunk needs the store's earliest retained block to
 *       sit in an <em>earlier</em> chunk (so the opening block of the target chunk is present).
 * </ul>
 *
 * <p>M6: "CDB/backfill on a node with history truncation (ADR-0020) requires {@code holdsGenesis()}
 * or the digest cache" — i.e. a front-pruned/snapshot-bootstrapped node can still extend the cache
 * incrementally for every chunk <em>within its own retained window</em>; it simply cannot fill the
 * gap <em>before</em> that window itself (the cache must already have been seeded up to the start
 * of bean's retained history by the off-box backfill, plan §2 decision 2). {@link #canAppendNext}
 * answers exactly this gate for the cache's current next-needed chunk, without attempting (and
 * therefore without paying for) a reconstruction; {@link #extend} uses it to stop cleanly rather
 * than throw when the gate is not yet open.
 */
public final class IncrementalTrioDigester {

  private final ImmutableChunkInfo info;
  private final MithrilImmutableDigester digester;

  public IncrementalTrioDigester(ImmutableChunkInfo info) {
    if (info == null) {
      throw new IllegalArgumentException("info must not be null");
    }
    this.info = info;
    this.digester = new MithrilImmutableDigester(info);
  }

  /**
   * True iff {@code db} can reconstruct {@code cache}'s next-needed chunk ({@link
   * ImmutableDigestCache#contiguousFrom0()}) right now — sealed below the settled tip, and fully
   * within bean's retained window (the M6 gate, see class javadoc). Never throws for a merely
   * not-yet-ready state, mirroring {@link EntityMessageBuilder#beaconFor}'s contract.
   */
  public boolean canAppendNext(ImmutableDb db, ImmutableDigestCache cache) {
    if (db == null || cache == null) {
      throw new IllegalArgumentException("db and cache must not be null");
    }
    return isSealedAndReconstructable(db, cache.contiguousFrom0());
  }

  /**
   * Append every chunk {@code cache} is missing that {@code db} can currently reconstruct, in
   * ascending chunk order, stopping at the first chunk the M6 gate does not yet allow (not sealed,
   * or a gap bean's own store cannot fill — never a partial/best-effort append of a chunk that did
   * pass the gate). Returns how many chunks were appended (0 when the gate was already closed for
   * the very next chunk).
   */
  public int extend(ImmutableDb db, ImmutableDigestCache cache) throws IOException {
    if (db == null || cache == null) {
      throw new IllegalArgumentException("db and cache must not be null");
    }
    int appended = 0;
    while (true) {
      long next = cache.contiguousFrom0();
      if (!isSealedAndReconstructable(db, next)) {
        break;
      }
      ImmutableFileReconstructor.Trio raw = digester.reconstructChunk(db, next, true);
      cache.append(next, toCacheTrio(raw));
      appended++;
    }
    return appended;
  }

  private boolean isSealedAndReconstructable(ImmutableDb db, long chunkNo) {
    if (db.tipSlot().isEmpty()) {
      return false; // nothing settled yet
    }
    long tipChunk = info.chunkNoOfSlot(db.tipSlot().getAsLong());
    if (tipChunk <= chunkNo) {
      return false; // chunkNo is the open tip chunk (or beyond) — not sealed yet
    }
    if (chunkNo == 0) {
      return db.holdsGenesis();
    }
    if (db.firstSlot().isEmpty()) {
      return false;
    }
    long firstChunk = info.chunkNoOfSlot(db.firstSlot().getAsLong());
    return firstChunk < chunkNo; // the store's retained window starts before this chunk
  }

  /**
   * One {@code SHA-256(file bytes)} digest per physical file (upstream {@code
   * ImmutableFile::compute_raw_hash}, pinned commit {@code 3f6cb73f}, {@code
   * internal/cardano-node/mithril-cardano-node-internal-database/src/entities/
   * immutable_file.rs:126-134}: {@code hasher.finalize()} over the whole file's bytes, no framing)
   * — {@code chunk}, {@code primary}, {@code secondary} each hashed independently, in that order
   * ({@link ImmutableDigestCache.DigestKind}).
   */
  private static ImmutableDigestCache.Trio toCacheTrio(ImmutableFileReconstructor.Trio raw) {
    return new ImmutableDigestCache.Trio(
        sha256(raw.chunk()), sha256(raw.primary()), sha256(raw.secondary()));
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // every JVM ships it
    }
  }
}
